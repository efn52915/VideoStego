package com.example.videostego

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkManager

/**
 * Notification construction for the persistent file-task worker. Kept outside the worker so
 * the WorkManager lifecycle adapter is not responsible for Android notification plumbing.
 * This factory deliberately preserves the established channel/notification IDs and intent
 * flags so existing task notifications continue to reopen the current file-manager screen.
 */
internal object PersistentFileTaskNotificationFactory {
    private const val CHANNEL_ID = "persistent_file_tasks"
    private const val NOTIFICATION_ID = 73210

    fun create(
        context: Context,
        taskId: java.util.UUID,
        title: String,
        progress: Int,
        detail: String = "前台文件任务正在执行",
        indeterminate: Boolean = false
    ): ForegroundInfo {
        ensureChannel(context)
        val openIntent = Intent(context, FileManagerActivity::class.java).apply {
            // SINGLE_TOP preserves the existing browser instance and delivers onNewIntent.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("browse_mode", true)
            putExtra("picker_mode", false)
            putExtra("return_selection_target", 0)
            putExtra("open_task_center", true)
        }
        val pending = PendingIntent.getActivity(
            context, 73107, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancel = WorkManager.getInstance(context).createCancelPendingIntent(taskId)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_filemanager)
            .setContentTitle(title)
            .setContentText(detail.take(120))
            .setContentIntent(pending)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(0, "取消任务", cancel)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    fun postFallback(context: Context, info: ForegroundInfo) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, info.notification)
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "持久化文件任务", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
}
