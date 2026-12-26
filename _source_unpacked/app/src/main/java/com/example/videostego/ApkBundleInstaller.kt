package com.example.videostego

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.TextView
import android.widget.Toast
import com.example.videostego.ui.fm.FmDialogFactory
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/**
 * Pure Android SDK split-APK bundle installer (.apks / .xapk / .apkm).
 * Zero external dependencies — stays 100% compatible with offline AndroidIDE builds.
 */
internal object ApkBundleInstaller {

    const val ACTION_INSTALL_STATUS = "com.example.videostego.action.APKS_INSTALL_STATUS"

    private val bundleExtensions = setOf("apks", "xapk", "apkm")

    fun isApkBundle(file: File): Boolean =
        file.isFile && file.extension.lowercase(Locale.ROOT) in bundleExtensions

    data class BundleSummary(
        val file: File,
        val apkEntries: List<String>,
        val obbEntries: List<String>,
        val totalApkBytes: Long
    )

    fun promptAndInstall(activity: Activity, bundleFile: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!isApkBundle(bundleFile)) {
            Toast.makeText(activity, "不支持的安装包格式", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(activity, "正在解析分包信息…", Toast.LENGTH_SHORT).show()
        thread(name = "apks-inspect") {
            val summary = runCatching { inspectBundle(bundleFile) }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                summary.onFailure { error ->
                    Toast.makeText(
                        activity,
                        "分包解析失败：${error.message ?: error.javaClass.simpleName}",
                        Toast.LENGTH_LONG
                    ).show()
                }.onSuccess { info ->
                    if (info.apkEntries.isEmpty()) {
                        Toast.makeText(activity, "该安装包内未找到 APK 分包文件", Toast.LENGTH_LONG).show()
                        return@onSuccess
                    }
                    showInstallConfirmDialog(activity, info)
                }
            }
        }
    }

    private fun inspectBundle(file: File): BundleSummary {
        val apks = ArrayList<String>()
        val obbs = ArrayList<String>()
        var totalBytes = 0L
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.contains("..") || name.startsWith("/")) continue
                val lower = name.lowercase(Locale.ROOT)
                when {
                    lower.endsWith(".apk") -> {
                        apks.add(name)
                        if (entry.size > 0L) totalBytes += entry.size
                    }
                    lower.endsWith(".obb") -> obbs.add(name)
                }
            }
        }
        return BundleSummary(file, apks, obbs, totalBytes)
    }

    private fun showInstallConfirmDialog(activity: Activity, info: BundleSummary) {
        val p = FmDialogFactory.palette(activity)
        val dp = { v: Int -> FmDialogFactory.dp(activity, v) }
        val sizeMb = if (info.totalApkBytes > 0L) {
            String.format(Locale.US, "%.1f MB", info.totalApkBytes / (1024.0 * 1024.0))
        } else {
            "未知"
        }
        val detail = buildString {
            append("包文件：").append(info.file.name).append('\n')
            append("APK 分包数量：").append(info.apkEntries.size).append(" 个（约 ").append(sizeMb).append("）\n")
            if (info.obbEntries.isNotEmpty()) {
                append("检测到 OBB 数据包：").append(info.obbEntries.size).append(" 个\n")
                append("提示：Android 13+ 受限目录下需手动解压 OBB 到 Android/obb 对应包名目录。\n")
            }
            append("\n将通过系统 PackageInstaller 原子提交安装会话。")
        }
        val body = TextView(activity).apply {
            text = detail
            textSize = 13.5f
            setTextColor(FmDialogFactory.bodyColor(p))
            setPadding(dp(20), dp(10), dp(20), dp(8))
        }
        val dialog = AlertDialog.Builder(activity)
            .setCustomTitle(FmDialogFactory.themedHeader(activity, "安装分包应用"))
            .setView(body)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始安装") { _, _ -> startSessionInstall(activity, info) }
            .create()
        dialog.setOnShowListener { FmDialogFactory.applyTheme(dialog, activity) }
        dialog.show()
    }

    private fun startSessionInstall(activity: Activity, info: BundleSummary) {
        Toast.makeText(activity, "正在写入分包安装会话…", Toast.LENGTH_SHORT).show()
        thread(name = "apks-install") {
            val appCtx = activity.applicationContext
            val installer = appCtx.packageManager.packageInstaller
            var sessionId = -1
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                if (info.totalApkBytes > 0L) params.setSize(info.totalApkBytes)
                sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    ZipFile(info.file).use { zip ->
                        info.apkEntries.forEachIndexed { idx, entryName ->
                            val entry = zip.getEntry(entryName) ?: return@forEachIndexed
                            val safeSplitName = "split_${idx}_" + entryName.substringAfterLast('/')
                                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                            val expectedSize = if (entry.size > 0L) entry.size else -1L
                            session.openWrite(safeSplitName, 0, expectedSize).use { out ->
                                zip.getInputStream(entry).use { input ->
                                    input.copyTo(out, bufferSize = 64 * 1024)
                                }
                                session.fsync(out)
                            }
                        }
                    }
                    // Use the manifest receiver as the single status handler. Registering a
                    // second dynamic receiver here caused duplicate confirmation launches
                    // and duplicate success/failure toasts because both received the same
                    // package-scoped broadcast. An explicit component also makes delivery
                    // deterministic after the installer Activity has been destroyed.
                    val statusIntent = Intent(appCtx, ApkBundleInstallStatusReceiver::class.java).apply {
                        action = ACTION_INSTALL_STATUS
                        putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                    val sender = PendingIntent.getBroadcast(appCtx, sessionId, statusIntent, flags).intentSender
                    session.commit(sender)
                }
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(activity, "已提交系统安装，请留意系统确认弹窗", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (error: Throwable) {
                if (sessionId != -1) {
                    runCatching { installer.abandonSession(sessionId) }
                }
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(
                            activity,
                            "分包安装失败：${error.message ?: error.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }
}
