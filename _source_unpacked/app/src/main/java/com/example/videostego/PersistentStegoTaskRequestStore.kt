package com.example.videostego

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Durable, validated manifest for a long-running steganography task.
 *
 * The manifest contains only app-private staged input paths and an Android-Keystore
 * encrypted password. Plaintext passwords are never serialized into WorkManager Data
 * or this JSON file.
 */
internal object PersistentStegoTaskRequestStore {
    private const val DIRECTORY = "persistent_stego_tasks"
    private const val VERSION = 2
    private const val LEGACY_VERSION = 1
    private const val MAX_INPUTS = 2048
    private const val MAX_NAME_LENGTH = 180

    enum class Operation { EMBED, EXTRACT }

    data class Request(
        val id: String,
        val operation: Operation,
        val inputFiles: List<File>,
        val sourceFiles: List<File>,
        val outputTreeUri: Uri?,
        val outputName: String,
        val tag: String,
        val hashIterations: Int,
        val createdAtMs: Long,
        val password: CharArray,
        val sourceDocumentUris: List<Uri?> = emptyList()
    ) {
        override fun toString(): String =
            "Request(id=$id, operation=$operation, inputs=${inputFiles.size}, password=[REDACTED])"
    }

    /**
     * Writes a complete request atomically and reads it back before returning its ID.
     * On any validation or read-back failure, both the manifest and its staging file
     * are removed so callers cannot enqueue a partially committed task.
     */
    @Synchronized
    fun create(
        context: Context,
        operation: Operation,
        inputFiles: List<File>,
        outputTreeUri: Uri?,
        outputName: String,
        tag: String,
        hashIterations: Int,
        password: CharArray,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        require(inputFiles.isNotEmpty()) { "后台任务没有输入文件" }
        require(inputFiles.size <= MAX_INPUTS) { "后台任务输入文件数量超出限制" }
        require(password.isNotEmpty()) { "后台任务密码不能为空" }
        require(tag.toByteArray(Charsets.UTF_8).size == 6) { "暗号必须是6字节" }
        require(hashIterations in 10_000..2_000_000) { "密码派生参数无效" }
        require(outputName.isNotBlank() && outputName.length <= MAX_NAME_LENGTH) { "输出文件名无效" }
        require(!outputName.contains('/') && !outputName.contains('\\')) { "输出文件名不能包含路径" }
        if (operation == Operation.EMBED) {
            require(outputTreeUri?.scheme == "content") { "隐藏任务缺少有效的 SAF 输出目录" }
        }

        val app = context.applicationContext
        val inputRoot = inputRoot(app)
        val checkedInputs = inputFiles.map { validateStagedInput(it, inputRoot) }
        val encryptedSecret = PersistentTaskSecret.encrypt(password)
        val id = UUID.randomUUID().toString()
        val root = taskRoot(app)
        if (!root.exists() && !root.mkdirs()) {
            encryptedSecret.fill(0)
            throw IOException("无法创建后台任务目录")
        }

        val manifest = File(root, "$id.json")
        val staging = File(root, ".$id.json.part")
        try {
            if (manifest.exists() || Files.isSymbolicLink(manifest.toPath()) || Files.isSymbolicLink(staging.toPath())) {
                throw IOException("后台任务记录路径已存在或不安全")
            }
            val json = JSONObject()
                .put("version", VERSION)
                .put("id", id)
                .put("operation", operation.name)
                .put("inputs", JSONArray().also { array ->
                    checkedInputs.forEach { array.put(it.absolutePath) }
                })
                .put("outputTreeUri", outputTreeUri?.toString())
                .put("outputName", outputName)
                .put("tag", tag)
                .put("hashIterations", hashIterations)
                .put("createdAtMs", nowMs)
                .put("encryptedPassword", Base64.encodeToString(encryptedSecret, Base64.NO_WRAP))
            FileOutputStream(staging).use { output ->
                output.write(json.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            publishManifest(staging, manifest, replaceExisting = false)

            // Validate the committed bytes, not merely the in-memory values.
            load(app, id)?.let { loaded ->
                try {
                    require(loaded.operation == operation)
                    require(loaded.inputFiles.map { it.canonicalPath } == checkedInputs.map { it.canonicalPath })
                    require(loaded.outputName == outputName && loaded.tag == tag)
                    require(loaded.hashIterations == hashIterations)
                } finally {
                    loaded.password.fill('\u0000')
                }
            } ?: throw IOException("后台任务记录回读失败")
            return id
        } catch (error: Exception) {
            staging.delete()
            manifest.delete()
            throw error
        } finally {
            encryptedSecret.fill(0)
        }
    }

    /** Create a durable request before copying large inputs. Source files are app-owned
     * files selected/copied by the picker; the worker performs the expensive copy. */
    @Synchronized
    fun createPreparation(
        context: Context,
        sourceFiles: List<File>,
        outputTreeUri: Uri,
        outputName: String,
        tag: String,
        hashIterations: Int,
        password: CharArray,
        operation: Operation = Operation.EMBED,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        require(sourceFiles.size in (if (operation == Operation.EMBED) 2..MAX_INPUTS else 1..MAX_INPUTS)) { "后台任务输入数量无效" }
        val checked = sourceFiles.map { source ->
            require(source.isFile && source.length() > 0L) { "输入文件无效：${source.name}" }
            source.canonicalFile
        }
        require(outputTreeUri.scheme == "content") { "隐藏任务缺少有效的 SAF 输出目录" }
        require(password.isNotEmpty()) { "后台任务密码不能为空" }
        require(tag.toByteArray(Charsets.UTF_8).size == 6) { "暗号必须是6字节" }
        require(hashIterations in 10_000..2_000_000) { "密码派生参数无效" }
        require(outputName.isNotBlank() && outputName.length <= MAX_NAME_LENGTH &&
            !outputName.contains('/') && !outputName.contains('\\')) { "输出文件名无效" }
        val encryptedSecret = PersistentTaskSecret.encrypt(password)
        val id = UUID.randomUUID().toString()
        val root = taskRoot(context.applicationContext)
        if (!root.exists() && !root.mkdirs()) {
            encryptedSecret.fill(0)
            throw IOException("无法创建后台任务目录")
        }
        val manifest = File(root, "$id.json")
        val part = File(root, ".$id.json.part")
        try {
            if (manifest.exists() || Files.isSymbolicLink(manifest.toPath()) || Files.isSymbolicLink(part.toPath())) {
                throw IOException("后台准备任务记录路径已存在或不安全")
            }
            val json = JSONObject()
                .put("version", VERSION).put("id", id)
                .put("operation", operation.name)
                .put("inputs", JSONArray())
                .put("sourceFiles", JSONArray().also { a -> checked.forEach { a.put(it.absolutePath) } })
                .put("sourceDocumentUris", JSONArray().also { a ->
                    PersistentTaskInputStore.sourceDocumentUrisForFiles(context.applicationContext, checked)
                        .forEach { uri -> a.put(uri?.toString() ?: JSONObject.NULL) }
                })
                .put("outputTreeUri", outputTreeUri.toString())
                .put("outputName", outputName).put("tag", tag)
                .put("hashIterations", hashIterations).put("createdAtMs", nowMs)
                .put("encryptedPassword", Base64.encodeToString(encryptedSecret, Base64.NO_WRAP))
            FileOutputStream(part).use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
            publishManifest(part, manifest, replaceExisting = false)
            // The committed manifest is structurally checked here. Normal foreground
            // execution receives the already-held in-memory request and must not perform
            // a second Keystore decrypt merely to start the task. Process-restart recovery
            // still decrypts the saved secret when the service reloads the manifest.
            val committed = JSONObject(manifest.readText(Charsets.UTF_8))
            if (committed.optString("id") != id ||
                committed.optString("operation") != operation.name ||
                committed.optString("encryptedPassword").isBlank()) {
                throw IOException("后台准备任务记录校验失败")
            }
            return id
        } catch (e: Exception) {
            part.delete(); manifest.delete(); throw e
        } finally { encryptedSecret.fill(0) }
    }

    /** Atomically replace source references with verified durable staged inputs. */
    @Synchronized
    fun commitPreparedInputs(context: Context, id: String, stagedFiles: List<File>) {
        require(stagedFiles.size in 1..MAX_INPUTS) { "暂存输入数量无效" }
        require(isValidId(id)) { "后台任务编号无效" }
        val app = context.applicationContext
        val inputRoot = inputRoot(app)
        val checked = stagedFiles.map { validateStagedInput(it, inputRoot) }
        val root = taskRoot(app).canonicalFile
        val manifest = File(root, "$id.json")
        if (manifest.parentFile?.canonicalFile != root || !manifest.isFile || Files.isSymbolicLink(manifest.toPath()) ||
            manifest.length() !in 2..(2L * 1024 * 1024)) throw IOException("后台任务记录不存在或路径不安全")
        val json = JSONObject(manifest.readText(Charsets.UTF_8))
        require(json.optString("id") == id)
        require(json.optString("operation") == Operation.EMBED.name || json.optString("operation") == Operation.EXTRACT.name)
        json.put("inputs", JSONArray().also { a -> checked.forEach { a.put(it.absolutePath) } })
        json.put("sourceFiles", JSONArray())
        val part = File(manifest.parentFile, ".$id.commit")
        if (Files.isSymbolicLink(part.toPath())) throw IOException("输入准备暂存路径不安全")
        if (part.exists() && !part.delete()) throw IOException("无法清理旧的输入准备暂存文件")
        try {
            FileOutputStream(part).use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
            publishManifest(part, manifest, replaceExisting = true)
        } finally { part.delete() }
    }

    @Synchronized
    fun load(
        context: Context,
        id: String,
        onStage: ((String) -> Unit)? = null
    ): Request? {
        fun stage(message: String) { runCatching { onStage?.invoke(message) } }
        stage("正在定位后台任务记录")
        if (!isValidId(id)) { stage("任务记录编号无效"); return null }
        val root = taskRoot(context.applicationContext).canonicalFile
        val manifest = File(root, "$id.json")
        stage("正在检查任务记录文件")
        if (manifest.parentFile?.canonicalFile != root || Files.isSymbolicLink(manifest.toPath()) ||
            !manifest.isFile || manifest.length() !in 2..(2L * 1024 * 1024)) {
            stage("任务记录文件不存在或大小异常")
            return null
        }
        return try {
            stage("正在读取任务清单")
            val json = JSONObject(manifest.readText(Charsets.UTF_8))
            stage("正在校验任务清单版本")
            val manifestVersion = json.optInt("version", -1)
            if (manifestVersion !in LEGACY_VERSION..VERSION || json.optString("id") != id) {
                stage("任务清单版本或编号不匹配"); return null
            }
            val operation = Operation.valueOf(json.getString("operation"))
            val inputArray = json.optJSONArray("inputs") ?: JSONArray()
            val sourceArray = json.optJSONArray("sourceFiles") ?: JSONArray()
            if (inputArray.length() > MAX_INPUTS || sourceArray.length() > MAX_INPUTS ||
                (inputArray.length() == 0 && sourceArray.length() == 0) ||
                (inputArray.length() > 0 && sourceArray.length() > 0)) {
                stage("任务输入清单无效"); return null
            }
            stage("正在校验输入文件路径")
            val inputRoot = inputRoot(context.applicationContext)
            val inputs = ArrayList<File>(inputArray.length())
            for (index in 0 until inputArray.length()) inputs += validateStagedInput(File(inputArray.getString(index)), inputRoot)
            val sources = ArrayList<File>(sourceArray.length())
            for (index in 0 until sourceArray.length()) {
                val source = File(sourceArray.getString(index)).canonicalFile
                if (!source.isFile || source.length() <= 0L) {
                    stage("源输入文件不存在或为空：${source.name}"); return null
                }
                sources += source
            }
            val sourceUriArray = json.optJSONArray("sourceDocumentUris") ?: JSONArray()
            if ((manifestVersion >= 2 && sourceUriArray.length() != sources.size) ||
                (sourceUriArray.length() != 0 && sourceUriArray.length() != sources.size)) {
                stage("SAF 来源引用数量与任务输入不匹配"); return null
            }
            val sourceUris = ArrayList<Uri?>(sourceUriArray.length())
            for (index in 0 until sourceUriArray.length()) {
                if (sourceUriArray.isNull(index)) sourceUris += null else {
                    val sourceUri = runCatching { Uri.parse(sourceUriArray.getString(index)) }.getOrNull()
                    if (sourceUri?.scheme != "content") { stage("SAF 来源 URI 无效"); return null }
                    sourceUris += sourceUri
                }
            }
            val outputName = json.getString("outputName")
            if (outputName.isBlank() || outputName.length > MAX_NAME_LENGTH ||
                outputName.contains('/') || outputName.contains('\\')) {
                stage("任务输出文件名无效"); return null
            }
            val tag = json.getString("tag")
            if (tag.toByteArray(Charsets.UTF_8).size != 6) { stage("任务暗号格式无效"); return null }
            val iterations = json.getInt("hashIterations")
            if (iterations !in 10_000..2_000_000) { stage("密码派生参数无效"); return null }
            val createdAt = json.getLong("createdAtMs")
            if (createdAt <= 0L) { stage("任务创建时间无效"); return null }
            val uriString = json.optString("outputTreeUri").takeIf { it.isNotBlank() && it != "null" }
            val outputUri = uriString?.let(Uri::parse)
            if (operation == Operation.EMBED && outputUri?.scheme != "content") {
                stage("任务输出目录 URI 无效"); return null
            }

            stage("正在调用 Android Keystore 解密任务密码")
            val encrypted = Base64.decode(json.getString("encryptedPassword"), Base64.NO_WRAP)
            val password = PersistentTaskSecret.decryptAndWipe(encrypted)
                ?: throw IllegalStateException("后台任务密码为空")
            stage("任务记录读取完成")
            Request(id, operation, inputs, sources, outputUri, outputName, tag, iterations, createdAt, password, sourceUris)
        } catch (error: Exception) {
            stage("任务记录读取失败：${error.javaClass.simpleName}")
            null
        }
    }

    /**
     * Returns staged input paths referenced by structurally valid task manifests.
     * This deliberately does not decrypt passwords or require staged files to exist;
     * it is used by conservative orphan cleanup and must never mutate task state.
     */
    @Synchronized
    fun referencedInputPaths(context: Context): Set<String> {
        val app = context.applicationContext
        val root = inputRoot(app)
        val referenced = linkedSetOf<String>()
        // Stream manifests one at a time. If the directory cannot be enumerated, fail
        // closed: callers use this set to decide which staged inputs may be deleted.
        // Returning an empty set on an I/O error could incorrectly classify every input
        // as orphaned and destroy data needed by a resumable task.
        try {
            Files.newDirectoryStream(taskRoot(app).toPath()).use { manifests ->
                for (path in manifests) {
                    val manifest = path.toFile()
                    if (manifest.name.startsWith(".") || !manifest.name.endsWith(".json")) continue
                    runCatching {
                        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                            Files.size(path) !in 2..(2L * 1024 * 1024)) return@runCatching
                        val json = JSONObject(manifest.readText(Charsets.UTF_8))
                        if (json.optInt("version", -1) !in LEGACY_VERSION..VERSION) return@runCatching
                        val id = json.optString("id")
                        if (!isValidId(id) || manifest.name != "$id.json") return@runCatching
                        val inputs = json.optJSONArray("inputs") ?: JSONArray()
                        val sources = json.optJSONArray("sourceFiles") ?: JSONArray()
                        if (inputs.length() > MAX_INPUTS || sources.length() > MAX_INPUTS) return@runCatching
                        for (array in listOf(inputs, sources)) {
                            for (index in 0 until array.length()) {
                                val candidate = File(array.getString(index)).canonicalFile
                                if (candidate.parentFile == root && !Files.isSymbolicLink(candidate.toPath())) {
                                    referenced += candidate.absolutePath
                                }
                            }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            throw IllegalStateException("无法安全枚举隐写任务清单，已中止暂存输入清理", error)
        }
        return referenced
    }

    /** Cleanup staged inputs without decrypting the task secret a second time. */
    @Synchronized
    fun cleanupTaskFiles(context: Context, id: String): Boolean {
        if (!isValidId(id)) return false
        val app = context.applicationContext
        val inputRoot = inputRoot(app)
        val manifest = File(taskRoot(app), "$id.json")
        var allDeleted = true
        val taskInputPaths = mutableListOf<String>()
        if (Files.isSymbolicLink(manifest.toPath())) return false
        if (manifest.isFile && manifest.length() in 2..(2L * 1024 * 1024)) {
            runCatching {
                val json = JSONObject(manifest.readText(Charsets.UTF_8))
                if (json.optString("id") == id) {
                    // `sourceFiles` are the user's saved workspace selections. They are
                    // not task-owned and must survive success, cancellation and retry cleanup.
                    val inputs = json.optJSONArray("inputs") ?: JSONArray()
                    for (index in 0 until inputs.length()) taskInputPaths += inputs.getString(index)
                }
            }.onFailure { allDeleted = false }
        }
        if (!TaskInputCleanup.cleanupTaskOwnedInputs(inputRoot, id, taskInputPaths)) allDeleted = false
        if (allDeleted) allDeleted = delete(app, id)
        return allDeleted
    }


    fun hasTaskRecord(context: Context, id: String): Boolean {
        if (!isValidId(id)) return false
        val root = taskRoot(context.applicationContext).canonicalFile
        val manifest = File(root, "$id.json")
        return manifest.parentFile?.canonicalFile == root && !Files.isSymbolicLink(manifest.toPath()) &&
            manifest.isFile && manifest.length() in 2..(2L * 1024 * 1024)
    }

    /**
     * Recovery-only structural validation. This intentionally does not decrypt the password:
     * a temporarily unavailable Keystore must remain retryable rather than being mislabeled
     * as a corrupt/missing request.
     */
    @Synchronized
    fun hasStructurallyValidTaskRecord(context: Context, id: String): Boolean {
        if (!isValidId(id)) return false
        val root = taskRoot(context.applicationContext).canonicalFile
        val manifest = File(root, "$id.json")
        if (manifest.parentFile?.canonicalFile != root || Files.isSymbolicLink(manifest.toPath()) ||
            !manifest.isFile || manifest.length() !in 2..(2L * 1024 * 1024)) return false
        return runCatching {
            val json = JSONObject(manifest.readText(Charsets.UTF_8))
            val inputs = json.optJSONArray("inputs") ?: JSONArray()
            val sources = json.optJSONArray("sourceFiles") ?: JSONArray()
            val sourceUris = json.optJSONArray("sourceDocumentUris") ?: JSONArray()
            val structurallyValid = PersistentStegoTaskManifestPolicy.isStructurallyValid(
                requestedId = id,
                manifestId = json.optString("id"),
                version = json.optInt("version", -1),
                operation = json.optString("operation"),
                inputCount = inputs.length(),
                sourceCount = sources.length(),
                sourceUriCount = sourceUris.length(),
                outputTreeUri = json.optString("outputTreeUri").takeUnless { it == "null" }.orEmpty(),
                outputName = json.optString("outputName"),
                tag = json.optString("tag"),
                hashIterations = json.optInt("hashIterations", -1),
                createdAtMs = json.optLong("createdAtMs", -1L),
                encryptedPasswordPresent = json.optString("encryptedPassword").isNotBlank()
            )
            if (!structurallyValid) return@runCatching false

            // Validate paths and URI shape without opening Keystore. This mirrors load()'s
            // filesystem checks so malformed paths do not enter an endless retry loop.
            val inputRoot = inputRoot(context.applicationContext)
            for (index in 0 until inputs.length()) {
                validateStagedInput(File(inputs.getString(index)), inputRoot)
            }
            for (index in 0 until sources.length()) {
                val source = File(sources.getString(index)).canonicalFile
                if (!source.isFile || source.length() <= 0L) return@runCatching false
            }
            for (index in 0 until sourceUris.length()) {
                if (sourceUris.isNull(index)) continue
                if (runCatching { Uri.parse(sourceUris.getString(index)).scheme == "content" }.getOrDefault(false).not()) {
                    return@runCatching false
                }
            }
            val encrypted = Base64.decode(json.getString("encryptedPassword"), Base64.NO_WRAP)
            val encryptedValid = encrypted.isNotEmpty()
            encrypted.fill(0)
            encryptedValid
        }.getOrDefault(false)
    }

    @Synchronized
    fun delete(context: Context, id: String): Boolean {
        if (!isValidId(id)) return false
        val root = taskRoot(context.applicationContext)
        val manifest = File(root, "$id.json")
        val staging = File(root, ".$id.json.part")
        val a = !manifest.exists() || manifest.delete()
        val b = !staging.exists() || staging.delete()
        return a && b
    }

    private fun publishManifest(staging: File, target: File, replaceExisting: Boolean) {
        try {
            if (replaceExisting) Files.move(
                staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            ) else Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            if (replaceExisting) {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else if (!staging.renameTo(target)) {
                throw IOException("后台任务记录提交失败")
            }
        }
    }

    private fun taskRoot(context: Context): File {
        val parent = context.noBackupFilesDir.canonicalFile
        val root = File(context.noBackupFilesDir, DIRECTORY)
        if (Files.isSymbolicLink(root.toPath()) || root.canonicalFile.parentFile != parent) {
            throw IOException("后台任务记录根目录不安全")
        }
        return root
    }

    private fun inputRoot(context: Context): File {
        val parent = context.noBackupFilesDir.canonicalFile
        val root = File(context.noBackupFilesDir, "persistent_task_inputs")
        if (Files.isSymbolicLink(root.toPath()) || root.canonicalFile.parentFile != parent) {
            throw IOException("后台任务输入根目录不安全")
        }
        return root.canonicalFile
    }

    private fun validateStagedInput(candidate: File, inputRoot: File): File {
        require(!Files.isSymbolicLink(candidate.toPath())) { "后台任务输入文件不能是符号链接" }
        val canonical = candidate.canonicalFile
        require(canonical.parentFile == inputRoot) { "后台任务输入文件不在受信任的暂存目录中" }
        require(canonical.isFile && canonical.length() > 0L) { "后台任务输入文件不存在或为空：${candidate.name}" }
        require(!java.nio.file.Files.isSymbolicLink(canonical.toPath())) { "后台任务输入文件不能是符号链接" }
        return canonical
    }

    private fun isValidId(id: String): Boolean =
        runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
}
