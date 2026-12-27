package com.example.videostego

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile

/**
 * 将脱敏后的崩溃日志与恢复报告打包为诊断 ZIP，并通过 FileProvider 拉起系统分享。
 */
internal object DiagnosticBundleExporter {
    private val exportLock = Any()

    private fun exportDirectory(context: Context): File =
        File(context.cacheDir, "diagnostics_export").apply { if (!exists()) mkdirs() }

    /**
     * Serialize publication and use unique staging files. Full export and task-chain export
     * can be requested from different UI entry points; fixed .tmp/.bak names allowed them to
     * delete or rename each other's in-progress archive.
     */
    private fun writeZipAtomically(target: File, writer: (ZipOutputStream) -> Unit): File? = synchronized(exportLock) {
        val parent = target.parentFile ?: return@synchronized null
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return@synchronized null
        val token = java.util.UUID.randomUUID().toString()
        val temporary = File(parent, target.name + "." + token + ".tmp")
        val backup = File(parent, target.name + "." + token + ".bak")
        var committed = false
        var hadTarget = false
        try {
            check(temporary.createNewFile()) { "无法创建诊断 ZIP 临时文件" }
            FileOutputStream(temporary).use { fileStream ->
                val zip = ZipOutputStream(fileStream)
                try {
                    writer(zip)
                    zip.finish()
                    zip.flush()
                    // Flush ZIP central-directory bytes to the file before validation/publication.
                    fileStream.fd.sync()
                } finally {
                    zip.close()
                }
            }
            check(temporary.isFile && temporary.length() > 0L) { "诊断 ZIP 写入为空" }

            // Read every entry fully so ZipFile checks the central directory and entry CRCs.
            ZipFile(temporary).use { zip ->
                val entries = zip.entries()
                var verified = 0
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    check(!entry.name.startsWith("/") && !entry.name.split('/').any { it == ".." }) {
                        "诊断 ZIP 包含不安全条目路径"
                    }
                    zip.getInputStream(entry).use { input ->
                        val buffer = ByteArray(8192)
                        while (input.read(buffer) != -1) Unit
                    }
                    verified++
                }
                check(verified > 0) { "诊断 ZIP 没有有效条目" }
            }

            hadTarget = target.isFile
            if (hadTarget) check(target.renameTo(backup)) { "无法暂存旧诊断包" }
            if (!temporary.renameTo(target)) {
                if (hadTarget && backup.isFile) backup.renameTo(target)
                error("无法提交诊断 ZIP")
            }
            committed = true
            backup.delete()
        } catch (error: Throwable) {
            temporary.delete()
            if (!target.exists() && hadTarget && backup.isFile && !backup.renameTo(target)) {
                error.addSuppressed(IllegalStateException("新诊断包提交失败，旧诊断包备份恢复也失败"))
            }
            throw error
        }
        target.takeIf { committed && it.isFile && it.length() > 0L }
    }

    private fun ZipOutputStream.addText(name: String, value: String) {
        putNextEntry(ZipEntry(name))
        write(DiagnosticLogSanitizer.sanitize(value).toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    @Suppress("DEPRECATION")
    private fun loadPackageInfo(context: Context): android.content.pm.PackageInfo? = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(android.content.pm.PackageManager.GET_PERMISSIONS.toLong())
            )
        } else {
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
        }
    }.getOrNull()

    private fun environmentSnapshot(context: Context): String = buildString {
        val packageInfo = loadPackageInfo(context)
        appendLine("snapshotSchema=2")
        appendLine("capturedAtEpochMillis=${System.currentTimeMillis()}")
        appendLine("appId=${context.packageName}")
        appendLine("appVersion=${packageInfo?.versionName ?: "unknown"}")
        appendLine("appVersionCode=${if (android.os.Build.VERSION.SDK_INT >= 28) packageInfo?.longVersionCode ?: -1L else (packageInfo?.versionCode ?: -1).toLong()}")
        appendLine("manufacturer=${android.os.Build.MANUFACTURER}")
        appendLine("model=${android.os.Build.MODEL}")
        appendLine("androidRelease=${android.os.Build.VERSION.RELEASE}")
        appendLine("apiLevel=${android.os.Build.VERSION.SDK_INT}")
        appendLine("availableInternalBytes=${context.filesDir.usableSpace}")
        appendLine("totalInternalBytes=${context.filesDir.totalSpace}")
        appendLine("diagnosticWriterHealth=${DiagnosticCenter.healthSummary()}")
        packageInfo?.requestedPermissions.orEmpty().forEach { permission ->
            val granted = runCatching {
                context.packageManager.checkPermission(permission, context.packageName) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            appendLine("permission.$permission=${if (granted) "GRANTED" else "DENIED"}")
        }
        val workInfos = runCatching {
            WorkManager.getInstance(context).getWorkInfosByTag("stego_work").get(2, TimeUnit.SECONDS)
                .filter { it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                    it.state == androidx.work.WorkInfo.State.RUNNING ||
                    it.state == androidx.work.WorkInfo.State.BLOCKED }
                .take(100)
        }.getOrNull()
        if (workInfos == null) {
            appendLine("workManagerSnapshot=UNAVAILABLE_OR_TIMEOUT")
        } else {
            appendLine("activeWorkManagerTaskCount=${workInfos.size}")
            workInfos.forEach { info ->
                appendLine("work.${info.id}.state=${info.state}")
                appendLine("work.${info.id}.runAttemptCount=${info.runAttemptCount}")
            }
        }
    }

    private fun taskJournalSnapshot(context: Context): String =
        PersistentTaskDiagnosticJournal.snapshotAll(context)

    fun exportSanitizedZip(context: Context): File? {
        val snapshot = DiagnosticCenter.readSnapshotAfterDrain(context) ?: return null
        val drainedLog = snapshot.active
        val rotatedText = snapshot.rotated
        val recoveryReport = File(context.filesDir, "archive-edit-recovery/last-recovery-report.txt")
        val logSnapshotCapturedAt = System.currentTimeMillis()
        val taskJournals = taskJournalSnapshot(context)
        val taskSnapshotCapturedAt = System.currentTimeMillis()
        if (drainedLog.isBlank() && rotatedText.isBlank() && taskJournals.isBlank() && (!recoveryReport.isFile || recoveryReport.length() == 0L)) return null

        val outZip = File(exportDirectory(context), "stego_diagnostics_sanitized.zip")
        val activeEventCount = drainedLog.split("========== DIAGNOSTIC EVENT ==========").count { it.isNotBlank() }
        val rotatedEventCount = rotatedText.split("========== DIAGNOSTIC EVENT ==========").count { it.isNotBlank() }
        return writeZipAtomically(outZip) { zos ->
            if (drainedLog.isNotBlank()) zos.addText("stego_crash.log", drainedLog)
            if (rotatedText.isNotBlank()) zos.addText("stego_crash.log.1", rotatedText)
            val recoveryText = runCatching { recoveryReport.takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty() }.getOrDefault("")
            if (recoveryText.isNotBlank()) zos.addText(recoveryReport.name, recoveryText)
            if (taskJournals.isNotBlank()) zos.addText("persistent_task_journals.txt", taskJournals)
            zos.addText("environment_snapshot.txt", environmentSnapshot(context))
            zos.addText(
                "diagnostic_manifest.txt",
                buildString {
                    appendLine("reportType=full_diagnostics")
                    appendLine("createdAtEpochMillis=${System.currentTimeMillis()}")
                    appendLine("currentProcessSessionId=${DiagnosticCenter.processSessionId()}")
                    appendLine("mainLogIncluded=${drainedLog.isNotBlank()}")
                    appendLine("mainLogEventCount=$activeEventCount")
                    appendLine("rotatedLogEventCount=$rotatedEventCount")
                    appendLine("totalEventCount=${activeEventCount + rotatedEventCount}")
                    appendLine("rotatedLogIncluded=${rotatedText.isNotBlank()}")
                    appendLine("recoveryReportsIncluded=${recoveryText.isNotBlank()}")
                    appendLine("taskJournalsIncluded=${taskJournals.isNotBlank()}")
                    appendLine("environmentSnapshotIncluded=true")
                    appendLine("schemaVersion=3")
                    appendLine("logSnapshotCapturedAtEpochMillis=$logSnapshotCapturedAt")
                    appendLine("taskJournalSnapshotCapturedAtEpochMillis=$taskSnapshotCapturedAt")
                    appendLine("snapshotConsistency=bounded_best_effort; central log generations are captured under one lock, task journal is captured immediately afterward under its own lock")
                    appendLine("privacy=all text entries sanitized before ZIP write")
                    appendLine("writerHealth=${DiagnosticCenter.healthSummary()}")
                }
            )
        }
    }

    /** Export a correlated task chain from both active and rotated logs plus its durable journal. */
    fun exportTaskZip(context: Context, taskId: String): File? {
        val requestedId = taskId.trim()
        if (requestedId.isEmpty() || requestedId.length > 80 || !requestedId.matches(Regex("[A-Za-z0-9-]+"))) return null
        val normalized = resolveDiagnosticTaskId(context, requestedId) ?: return null
        val snapshot = DiagnosticCenter.readSnapshotAfterDrain(context) ?: return null
        val all = snapshot.active
        val rotated = snapshot.rotated
        val eventPattern = Regex("(?m)^taskId=${Regex.escape(normalized)}$")
        fun matchingEvents(source: String): List<String> = source
            .split("========== DIAGNOSTIC EVENT ==========")
            .filter { eventPattern.containsMatchIn(it) }
        val mainEntries = matchingEvents(all)
        val rotatedEntries = matchingEvents(rotated)
        val logSnapshotCapturedAt = System.currentTimeMillis()
        val journal = runCatching {
            PersistentTaskDiagnosticJournal.read(context, java.util.UUID.fromString(normalized))
        }.getOrDefault("")
        val taskSnapshotCapturedAt = System.currentTimeMillis()
        if (mainEntries.isEmpty() && rotatedEntries.isEmpty() && journal.isBlank()) return null
        val journalEventCount = Regex("(?m)^eventId=").findAll(journal).count()
        val journalSessionCount = Regex("processSessionId=([^\\s|]+)")
            .findAll(journal).map { it.groupValues[1] }.distinct().count()

        val outDir = exportDirectory(context)
        val outZip = File(outDir, "task_${normalized.take(24)}_diagnostics.zip")
        return writeZipAtomically(outZip) { zos ->
            val historyMapping = DiagnosticTaskCorrelationStore.lookupHistoryId(context, normalized)
            val mappedHistoryId = historyMapping.value.takeUnless { historyMapping.conflict }
            if (requestedId != normalized || mappedHistoryId != null || historyMapping.conflict) {
                zos.addText(
                    "task_id_mapping.txt",
                    "requestedId=$requestedId\ntaskId=$normalized\nhistoryId=${mappedHistoryId ?: "unknown"}\ncorrelationConflict=${historyMapping.conflict}\n"
                )
            }
            if (mainEntries.isNotEmpty()) {
                zos.addText(
                    "task_event_chain_active.log",
                    "========== DIAGNOSTIC EVENT ==========" + mainEntries.joinToString("\n========== DIAGNOSTIC EVENT ==========")
                )
            }
            if (rotatedEntries.isNotEmpty()) {
                zos.addText(
                    "task_event_chain_rotated.log",
                    "========== DIAGNOSTIC EVENT ==========" + rotatedEntries.joinToString("\n========== DIAGNOSTIC EVENT ==========")
                )
            }
            if (journal.isNotBlank()) zos.addText("persistent_task_journal.txt", journal)
            zos.addText("environment_snapshot.txt", environmentSnapshot(context))
            zos.addText(
                "diagnostic_manifest.txt",
                buildString {
                    appendLine("reportType=task_diagnostic_chain")
                    appendLine("schemaVersion=3")
                    appendLine("createdAtEpochMillis=${System.currentTimeMillis()}")
                    appendLine("currentProcessSessionId=${DiagnosticCenter.processSessionId()}")
                    appendLine("logSnapshotCapturedAtEpochMillis=$logSnapshotCapturedAt")
                    appendLine("taskJournalSnapshotCapturedAtEpochMillis=$taskSnapshotCapturedAt")
                    appendLine("snapshotConsistency=bounded_best_effort; log and task journal are protected by separate locks")
                    appendLine("requestedId=$requestedId")
                    appendLine("resolvedTaskId=$normalized")
                    appendLine("historyIdMappingIncluded=${mappedHistoryId != null || requestedId != normalized}")
                    appendLine("historyIdMappingConflict=${historyMapping.conflict}")
                    appendLine("historyId=${mappedHistoryId ?: "unknown"}")
                    appendLine("activeLogEvents=${mainEntries.size}")
                    appendLine("rotatedLogEvents=${rotatedEntries.size}")
                    appendLine("persistentJournalIncluded=${journal.isNotBlank()}")
                    appendLine("persistentJournalEvents=$journalEventCount")
                    appendLine("persistentJournalProcessSessions=$journalSessionCount")
                    appendLine("timelineOrdering=per_source_only; journal records retain append order; active and rotated central logs remain separate; no cross_source total order is asserted")
                    appendLine("coverage=active_log+rotated_log+persistent_task_journal")
                    appendLine("writerHealth=${DiagnosticCenter.healthSummary()}")
                    if (mainEntries.isEmpty() && rotatedEntries.isEmpty()) {
                        appendLine("warning=no_matching_event_in_current_or_rotated_log; journal_only_or_history_expired")
                    }
                }
            )
        }
    }

    /** Resolve a Task Center historyId to the UUID used by the diagnostic event chain. */
    private fun resolveDiagnosticTaskId(context: Context, requestedId: String): String? {
        if (requestedId.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) {
            return requestedId.lowercase(java.util.Locale.ROOT)
        }
        val historyId = requestedId.toLongOrNull()?.takeIf { it > 0L } ?: return null
        // Prefer the explicit durable mapping written before foreground execution.
        // Legacy journal/log scanning remains as a backward-compatible fallback.
        val explicit = DiagnosticTaskCorrelationStore.lookupTaskId(context, historyId)
        if (explicit.conflict) return null
        explicit.value?.let { return it }
        val candidates = linkedSetOf<String>()
        val prefs = context.applicationContext.getSharedPreferences(
            "persistent_task_diagnostic_journal", Context.MODE_PRIVATE
        )
        val index = runCatching { org.json.JSONArray(prefs.getString("journal_ids", "[]")) }
            .getOrNull() ?: org.json.JSONArray()
        val expected = Regex("(?:^|[\\s;])historyId=${Regex.escape(historyId.toString())}(?:$|[\\s;])")
        for (i in index.length() - 1 downTo 0) {
            val candidate = index.optString(i).trim()
            if (!candidate.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) continue
            val journal = prefs.getString(candidate, "").orEmpty()
            if (expected.containsMatchIn(journal)) candidates.add(candidate.lowercase(java.util.Locale.ROOT))
        }
        // The bounded task journal may have aged out or trimmed its enqueue line. Fall back
        // to the central event log, where the service-start event stores both identifiers.
        val snapshot = DiagnosticCenter.readSnapshotAfterDrain(context)
        if (snapshot == null) return candidates.singleOrNull()
        val log = snapshot.active + "\n" + snapshot.rotated
        val marker = Regex("(?m)^historyId=${Regex.escape(historyId.toString())}(?:$|[\\s;])")
        val uuid = Regex("(?m)^taskId=([0-9a-fA-F-]{36})$")
        for (entry in log.split("========== DIAGNOSTIC EVENT ==========")) {
            if (!marker.containsMatchIn(entry)) continue
            val match = uuid.find(entry)?.groupValues?.getOrNull(1) ?: continue
            if (match.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) {
                candidates.add(match.lowercase(java.util.Locale.ROOT))
            }
        }
        return candidates.singleOrNull()
    }

    fun buildShareIntent(context: Context, zipFile: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zipFile)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "隐匿文件管家脱敏诊断日志")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
