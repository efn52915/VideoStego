package com.example.videostego

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.videostego.archive.ArchiveSpeedBenchmark

/** Foreground guard for benchmark work, with an explicit notification cancellation action. */
class ArchiveBenchmarkForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "归档测速", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "归档速度测试后台运行状态"
                    setShowBadge(false)
                }
            )
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        // Keep both CPU execution and the display awake during a user-requested benchmark.
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK or PowerManager.SCREEN_DIM_WAKE_LOCK,
            "VideoStego:ArchiveBenchmark"
        ).apply {
            setReferenceCounted(false)
            acquire(4L * 60L * 60L * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            ArchiveSpeedBenchmark.cancelFromNotification()
            updateNotification("已请求取消；正在结束当前操作并清理临时文件")
            return START_NOT_STICKY
        }
        updateNotification("切换到后台后测试仍会继续；可从通知栏取消")
        return START_NOT_STICKY
    }

    private fun updateNotification(message: String) {
        val cancelIntent = PendingIntent.getService(
            this,
            CANCEL_REQUEST,
            Intent(this, ArchiveBenchmarkForegroundService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("归档速度测试正在运行")
            .setContentText(message)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消测试", cancelIntent)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "archive_benchmark"
        private const val NOTIFICATION_ID = 7318
        private const val CANCEL_REQUEST = 7319
        private const val ACTION_CANCEL = "com.example.videostego.action.CANCEL_ARCHIVE_BENCHMARK"
    }
}
