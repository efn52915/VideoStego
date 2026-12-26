package com.example.videostego.security

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Environment
import android.text.format.Formatter
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.concurrent.thread

/**
 * 隐私保险箱管理器：
 * 将敏感文件移入应用私有目录（noBackupFilesDir/privacy_vault），
 * 不会被系统相册、文件管理器扫描，也不参与系统云备份；
 * 可随时还原到 Download 或执行安全粉碎。
 */
internal object PrivacyVaultHelper {

    fun vaultDir(context: Context): File =
        File(context.noBackupFilesDir, "privacy_vault").apply { if (!exists()) mkdirs() }

    fun moveIntoVault(activity: Activity, file: File, onDone: () -> Unit) {
        if (!file.exists() || !file.isFile) {
            Toast.makeText(activity, "目前支持将单个文件移入隐私保险箱", Toast.LENGTH_SHORT).show()
            return
        }
        val destDir = vaultDir(activity)
        val target = uniqueFile(destDir, file.name)
        val dlg = AlertDialog.Builder(activity)
            .setTitle("正在移入隐私保险箱...")
            .setMessage(file.name)
            .setCancelable(false)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        thread(name = "fm-vault-in") {
            val ok = try {
                if (file.renameTo(target)) true else {
                    copyFile(file, target)
                    file.delete()
                }
            } catch (_: Exception) {
                false
            }
            activity.runOnUiThread {
                if (dlg.isShowing) dlg.dismiss()
                Toast.makeText(
                    activity,
                    if (ok) "已安全移入隐私保险箱" else "移入失败，请检查权限或剩余空间",
                    Toast.LENGTH_SHORT
                ).show()
                if (ok) onDone()
            }
        }
    }

    fun showVaultBrowser(activity: Activity) {
        val openAction = {
            val dir = vaultDir(activity)
            val files = ArrayList<File>()
            runCatching {
                java.nio.file.Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        val file = path.toFile()
                        if (!java.nio.file.Files.isSymbolicLink(path) && file.isFile) files += file
                    }
                }
            }
            files.sortByDescending { it.lastModified() }
            if (files.isEmpty()) {
                Toast.makeText(activity, "隐私保险箱为空（长按文件可移入）", Toast.LENGTH_SHORT).show()
            } else {
                val labels = files.map { "${it.name}\n${Formatter.formatFileSize(activity, it.length())}" }.toTypedArray()
                AlertDialog.Builder(activity)
                    .setTitle("隐私保险箱（${files.size} 项）")
                    .setItems(labels) { _, idx ->
                        val chosen = files[idx]
                        val ops = arrayOf("还原到 Download 目录", "安全粉碎删除（不可恢复）")
                        AlertDialog.Builder(activity)
                            .setTitle(chosen.name)
                            .setItems(ops) { _, op ->
                                when (op) {
                                    0 -> restoreToDownload(activity, chosen)
                                    1 -> thread(name = "fm-vault-shred") {
                                        val ok = AppSecurityExtras.shredFile(chosen, 1)
                                        activity.runOnUiThread {
                                            Toast.makeText(activity, if (ok) "已粉碎删除" else "删除失败", Toast.LENGTH_SHORT).show()
                                            showVaultBrowser(activity)
                                        }
                                    }
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity, accentNegativeAsDanger = true) }
                    }
                    .setNegativeButton("关闭", null)
                    .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
            }
        }
        if (AppLockManager.isEnabled(activity) && !AppLockManager.isCurrentlyUnlocked()) {
            AppLockManager.promptVerify(activity, "访问隐私保险箱需验证 PIN") { openAction() }
        } else {
            openAction()
        }
    }

    private fun restoreToDownload(activity: Activity, vaultFile: File) {
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dl.exists()) dl.mkdirs()
        val dest = uniqueFile(dl, vaultFile.name)
        thread(name = "fm-vault-out") {
            val ok = try {
                if (vaultFile.renameTo(dest)) true else {
                    copyFile(vaultFile, dest)
                    vaultFile.delete()
                }
            } catch (_: Exception) {
                false
            }
            activity.runOnUiThread {
                Toast.makeText(
                    activity,
                    if (ok) "已还原至 Download/${dest.name}" else "还原失败",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$i$ext")
            i++
        }
        return candidate
    }

    private fun copyFile(src: File, dst: File) {
        val buf = ByteArray(1024 * 1024)
        FileInputStream(src).use { input ->
            FileOutputStream(dst).use { out ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) out.write(buf, 0, n)
                }
                out.flush()
            }
        }
    }
}
