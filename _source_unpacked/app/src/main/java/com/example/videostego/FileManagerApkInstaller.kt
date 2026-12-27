package com.example.videostego

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.example.videostego.tools.StorageAnalyzerTools
import java.io.File
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Owns APK install intent preparation and the unknown-sources permission round trip.
 * FileManagerActivity remains responsible for navigation; this component owns only
 * package-install workflow state and its bounded background preparation queue.
 */
internal class FileManagerApkInstaller(private val activity: FileManagerActivity) {
    private var pendingInstallPath: String? = null
    private var pendingUsePackageInstallerAction: Boolean = true

    private val installExecutor = ThreadPoolExecutor(
        1, 1, 20L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(2),
        ThreadFactory { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "fm-apk-install").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    fun showChooser(file: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        val options = arrayOf(
            "使用隐匿文件管家安装",
            "使用系统安装器",
            "选择其他安装方式",
            "查看 APK 信息"
        )
        android.app.AlertDialog.Builder(activity)
            .setTitle(file.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> installWithPermissionCheck(file, usePackageInstallerAction = true)
                    1 -> installWithPermissionCheck(file, usePackageInstallerAction = false)
                    2 -> openWithSystemChooser(file)
                    3 -> StorageAnalyzerTools.showApkInfoDialog(activity, file)
                }
            }
            .setNegativeButton("取消", null)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        activity.rememberRecent(file)
    }

    fun installWithPermissionCheck(file: File, usePackageInstallerAction: Boolean = true) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !canInstallPackages()) {
            pendingInstallPath = file.absolutePath
            pendingUsePackageInstallerAction = usePackageInstallerAction
            android.app.AlertDialog.Builder(activity)
                .setTitle("需要安装权限")
                .setMessage("安装 APK 需要允许“安装未知应用”。请在系统设置中开启后返回继续安装。")
                .setPositiveButton("去设置") { _, _ ->
                    val settings = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                    runCatching {
                        activity.startActivityForResult(settings, REQUEST_INSTALL_UNKNOWN_APPS)
                    }.onFailure {
                        clearPendingInstall()
                        activity.toast("无法打开安装权限设置：${it.message}")
                    }
                }
                .setNegativeButton("取消") { _, _ -> clearPendingInstall() }
                .setOnCancelListener { clearPendingInstall() }
                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
            return
        }
        launchSystemInstall(file, usePackageInstallerAction)
    }

    fun onPermissionSettingsResult() {
        val path = pendingInstallPath
        val usePackageInstallerAction = pendingUsePackageInstallerAction
        clearPendingInstall()
        if (path != null) {
            val apk = File(path)
            if (canInstallPackages()) launchSystemInstall(apk, usePackageInstallerAction)
            else activity.toast("未授予安装未知应用权限，无法安装 APK")
        }
    }

    fun shutdown() {
        installExecutor.shutdownNow()
        clearPendingInstall()
    }

    private fun clearPendingInstall() {
        pendingInstallPath = null
        pendingUsePackageInstallerAction = true
    }

    private fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.packageManager.canRequestPackageInstalls() else true

    private fun launchSystemInstall(file: File, usePackageInstallerAction: Boolean) {
        dispatchInstallIntent(file, usePackageInstallerAction, chooser = false)
    }

    private fun openWithSystemChooser(file: File) {
        dispatchInstallIntent(file, usePackageInstallerAction = false, chooser = true)
    }

    /** File validation and FileProvider path resolution stay off the main thread. */
    private fun dispatchInstallIntent(file: File, usePackageInstallerAction: Boolean, chooser: Boolean) {
        val task = FutureTask {
            val uriResult = runCatching {
                if (!file.isFile || !file.canRead()) throw IOException("APK 文件不可读或已损坏")
                androidx.core.content.FileProvider.getUriForFile(
                    activity.applicationContext, "${activity.packageName}.fileprovider", file
                )
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val uri = uriResult.getOrNull()
                if (uri == null) {
                    val error = uriResult.exceptionOrNull()
                    activity.toast("无法准备 APK 安装：${error?.message ?: error?.javaClass?.simpleName ?: "未知错误"}")
                    return@runOnUiThread
                }
                val intent = Intent(
                    if (usePackageInstallerAction) Intent.ACTION_INSTALL_PACKAGE else Intent.ACTION_VIEW
                ).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (usePackageInstallerAction) putExtra(Intent.EXTRA_RETURN_RESULT, true)
                }
                runCatching {
                    activity.startActivity(if (chooser) Intent.createChooser(intent, "选择安装方式") else intent)
                }.onFailure { error ->
                    activity.toast("无法启动安装：${error.message ?: "没有可用的安装器"}")
                }
            }
        }
        try {
            installExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
            activity.toast("APK 安装准备队列繁忙，请稍后重试")
        }
    }

    companion object {
        const val REQUEST_INSTALL_UNKNOWN_APPS = 73109
    }
}
