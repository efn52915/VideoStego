#!/usr/bin/env python3
"""Move archive benchmark execution, cancellation and result ownership into its foreground service."""
from pathlib import Path

def write_once(path, old, new, label):
    p=Path(path); s=p.read_text(encoding="utf-8")
    if new in s: return
    if old not in s: raise SystemExit(f"{label}: source anchor missing in {path}")
    p.write_text(s.replace(old,new,1),encoding="utf-8")

p="app/src/main/java/com/example/videostego/archive/ArchiveSpeedBenchmark.kt"
s=Path(p).read_text(encoding="utf-8")
for imp in ["import android.os.Handler","import android.os.Looper"]:
    if imp not in s:
        s=s.replace("import android.os.Debug\n","import android.os.Debug\n"+imp+"\n",1)
start=s.index("    private fun start(activity: Activity, sizeBytes: Long) {")
end=s.index("    private fun sha256(file: File): String {",start)
new_start='''    private fun start(activity: Activity, sizeBytes: Long) {
        val runtime = activity.getSharedPreferences("archive_benchmark_runtime", Context.MODE_PRIVATE)
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runtime.edit().putString("status", "starting").putString("message", "正在启动后台测速服务…").remove("report").apply()
        val startIntent = Intent(activity, ArchiveBenchmarkForegroundService::class.java).apply {
            action = ArchiveBenchmarkForegroundService.ACTION_START
            putExtra(ArchiveBenchmarkForegroundService.EXTRA_SIZE_BYTES, sizeBytes)
        }
        try {
            ContextCompat.startForegroundService(activity, startIntent)
        } catch (error: Exception) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Toast.makeText(activity, "无法启动后台测速服务：${error.message ?: error.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            return
        }
        val dialog = ProgressDialog(activity).apply {
            setTitle("归档速度测试")
            setMessage("正在启动后台测速服务…")
            setProgressStyle(ProgressDialog.STYLE_SPINNER)
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            setButton(ProgressDialog.BUTTON_NEGATIVE, "取消") { _, _ -> }
            show()
            getButton(ProgressDialog.BUTTON_NEGATIVE).setOnClickListener {
                activity.startService(Intent(activity, ArchiveBenchmarkForegroundService::class.java).setAction(ArchiveBenchmarkForegroundService.ACTION_CANCEL))
                setMessage("已请求取消，正在停止当前操作并清理临时文件…")
                getButton(ProgressDialog.BUTTON_NEGATIVE).isEnabled = false
            }
        }
        val handler = Handler(Looper.getMainLooper())
        val poller = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (activity.isFinishing) {
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    return
                }
                if (!activity.hasWindowFocus()) {
                    handler.postDelayed(this, 500L)
                    return
                }
                when (runtime.getString("status", "starting")) {
                    "starting", "running", "cancelling" -> {
                        dialog.setMessage(runtime.getString("message", "正在准备测速…") ?: "正在准备测速…")
                        if (runtime.getString("status", "starting") == "cancelling") {
                            dialog.getButton(ProgressDialog.BUTTON_NEGATIVE).isEnabled = false
                        }
                        handler.postDelayed(this, 500L)
                    }
                    "completed" -> {
                        handler.removeCallbacks(this)
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        dialog.dismiss()
                        val report = runtime.getString("report", "") ?: ""
                        AlertDialog.Builder(activity).setTitle("速度测试完成").setMessage(report)
                            .setPositiveButton("复制结果") { _, _ ->
                                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("归档速度测试", report))
                                Toast.makeText(activity, "结果已复制", Toast.LENGTH_SHORT).show()
                            }.setNegativeButton("关闭", null).show()
                    }
                    "cancelled" -> {
                        handler.removeCallbacks(this)
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        dialog.dismiss()
                        val detail = runtime.getString("message", "测试已取消") ?: "测试已取消"
                        Toast.makeText(activity, detail, Toast.LENGTH_LONG).show()
                    }
                    "failed" -> {
                        handler.removeCallbacks(this)
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        dialog.dismiss()
                        AlertDialog.Builder(activity).setTitle("测试未完成")
                            .setMessage(runtime.getString("message", "未知错误") ?: "未知错误")
                            .setPositiveButton("知道了", null).show()
                    }
                    else -> handler.postDelayed(this, 500L)
                }
            }
        }
        handler.post(poller)
    }

    internal fun executeFromService(
        context: Context,
        sizeBytes: Long,
        cancelled: AtomicBoolean,
        update: (String) -> Unit
    ): String {
        activeCancellation.set(cancelled)
        activeWorkerThread.set(Thread.currentThread())
        lastCleanupSucceeded = true
        return try {
            execute(context, sizeBytes, cancelled, update)
        } finally {
            activeWorkerThread.compareAndSet(Thread.currentThread(), null)
            activeCancellation.compareAndSet(cancelled, null)
        }
    }

    internal fun recordServiceCancellation(context: Context, sizeBytes: Long, requestedAtMs: Long) {
        val cleanup = when (lastCleanupSucceeded) {
            true -> "success"
            false -> "failed"
            else -> "unknown"
        }
        runCatching {
            File(context.filesDir, "archive-speed-benchmark-cancellations.log").appendText(
                "status=cancelled; requestedAtMs=$requestedAtMs; finishedAtMs=${System.currentTimeMillis()}; requestedBytes=$sizeBytes; cleanup=$cleanup\\n"
            )
        }
    }

    internal fun serviceCleanupStatus(): String = when (lastCleanupSucceeded) {
        true -> "临时文件已清理"
        false -> "警告：临时文件清理未完成"
        else -> "清理状态未知"
    }

'''
s=s[:start]+new_start+s[end:]

# Make cancellation responsive during large SHA-256 verification passes.
digest_helper = '''internal fun benchmarkSha256(file: File, checkCancelled: () -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
            checkCancelled()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    checkCancelled()
    return digest.digest().joinToString("") { "%02x".format(it) }
}
'''
if "internal fun benchmarkSha256(" not in s:
    s=s.replace("internal object ArchiveSpeedBenchmark {", digest_helper + "\ninternal object ArchiveSpeedBenchmark {", 1)
sha_start = s.index("    private fun sha256(file: File): String {")
sha_end = s.index("\n    private fun elapsed", sha_start)
s = s[:sha_start] + "    private fun sha256(file: File, checkCancelled: () -> Unit): String = benchmarkSha256(file, checkCancelled)\n" + s[sha_end:]
old_verify = "check(sha256(output) == expected)"
new_verify = "check(sha256(output) { checkCancelled() } == expected)"
if old_verify not in s:
    raise SystemExit("cancellable SHA-256 patch: verification call anchor missing")
s=s.replace(old_verify, new_verify, 1)
verify_anchor = "expectedHashes.forEach { (name, expected) ->\n                    val output = File(destination, name)"
if verify_anchor in s:
    s=s.replace(verify_anchor, "expectedHashes.forEach { (name, expected) ->\n                    checkCancelled()\n                    val output = File(destination, name)", 1)

Path(p).write_text(s,encoding="utf-8")

test_path = Path("app/src/test/java/com/example/videostego/archive/ArchiveBenchmarkDigestTest.kt")
test_path.parent.mkdir(parents=True, exist_ok=True)
test_path.write_text(r'''package com.example.videostego.archive

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveBenchmarkDigestTest {
    @Test
    fun cancellationIsCheckedBetweenSha256ReadChunks() {
        val file = File.createTempFile("benchmark-digest-", ".bin")
        try {
            file.outputStream().buffered().use { output ->
                val chunk = ByteArray(256 * 1024) { index -> (index * 31).toByte() }
                repeat(8) { output.write(chunk) }
            }
            var checks = 0
            val failure = runCatching {
                benchmarkSha256(file) {
                    checks += 1
                    if (checks == 3) throw InterruptedException("benchmark cancelled")
                }
            }.exceptionOrNull()
            assertTrue("digest should stop when cancellation is requested", failure is InterruptedException)
            assertEquals("cancellation should be checked once per read cycle", 3, checks)
        } finally {
            file.delete()
        }
    }
}
''', encoding="utf-8")


service='''package com.example.videostego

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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Owns the benchmark worker, cancellation, persistent result state and foreground lifetime. */
class ArchiveBenchmarkForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    @Volatile private var workerThread: Thread? = null
    @Volatile private var cancellation: AtomicBoolean? = null
    private val cancelRequestedAtMs = AtomicLong(0L)
    @Volatile private var foregroundStarted = false
    @Volatile private var latestStartId = 0
    private val runtime by lazy { getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE) }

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
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "VideoStego:ArchiveBenchmark"
        ).apply {
            setReferenceCounted(false)
            acquire(4L * 60L * 60L * 1000L)
        }
        acquireScreenWakeLock(power)
    }

    /**
     * Keep the display awake while the user switches apps during an explicit benchmark.
     * The Activity window flag alone stops working once the benchmark screen is backgrounded.
     */
    @Suppress("DEPRECATION")
    private fun acquireScreenWakeLock(power: PowerManager) {
        screenWakeLock = power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
            "VideoStego:ArchiveBenchmarkScreen"
        ).apply {
            setReferenceCounted(false)
            acquire(4L * 60L * 60L * 1000L)
        }
    }

    @Synchronized
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        updateNotification("正在启动归档测速…", true)
        when (intent?.action) {
            ACTION_START -> startBenchmark(intent.getLongExtra(EXTRA_SIZE_BYTES, 512L * 1024L * 1024L))
            ACTION_CANCEL -> requestCancellation()
            else -> updateNotification(runtime.getString("message", "归档测速后台服务已启动") ?: "归档测速后台服务已启动", true)
        }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun startBenchmark(sizeBytes: Long) {
        if (workerThread?.isAlive == true) {
            updateNotification("归档测速正在运行；可从通知栏取消", true)
            return
        }
        val token = AtomicBoolean(false)
        cancellation = token
        cancelRequestedAtMs.set(0L)
        runtime.edit().putString("status", "running").putString("message", "正在准备测速…")
            .remove("report").apply()
        val worker = Thread({
            val result = runCatching {
                ArchiveSpeedBenchmark.executeFromService(applicationContext, sizeBytes, token) { message ->
                    runtime.edit().putString("message", message).apply()
                    updateNotification(message, true)
                }
            }
            if (token.get()) {
                val requestedAt = cancelRequestedAtMs.get().takeIf { it > 0L } ?: System.currentTimeMillis()
                ArchiveSpeedBenchmark.recordServiceCancellation(applicationContext, sizeBytes, requestedAt)
                val detail = "测试已取消；${ArchiveSpeedBenchmark.serviceCleanupStatus()}"
                runtime.edit().putString("status", "cancelled").putString("message", detail).apply()
                updateNotification(detail, false)
            } else {
                result.fold(
                    onSuccess = { report ->
                        runtime.edit().putString("status", "completed").putString("message", "测速完成").putString("report", report).apply()
                        updateNotification("归档测速已完成，可返回页面查看结果", false)
                    },
                    onFailure = { error ->
                        val detail = error.message ?: error.javaClass.simpleName
                        runtime.edit().putString("status", "failed").putString("message", detail).apply()
                        updateNotification("归档测速失败：$detail", false)
                    }
                )
            }
            synchronized(this) {
                workerThread = null
                cancellation = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(latestStartId)
            }
        }, "archive-speed-benchmark-service")
        workerThread = worker
        worker.start()
    }

    private fun requestCancellation() {
        val token = cancellation
        if (token == null || workerThread?.isAlive != true) {
            updateNotification("当前没有正在运行的测速任务", false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        cancelRequestedAtMs.compareAndSet(0L, System.currentTimeMillis())
        token.set(true)
        runtime.edit().putString("status", "cancelling").putString("message", "已请求取消，正在停止当前操作并清理临时文件…").apply()
        workerThread?.interrupt()
        updateNotification("已请求取消；正在停止当前操作并清理临时文件…", true)
    }

    private fun updateNotification(message: String, ongoing: Boolean) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (ongoing) "归档速度测试正在运行" else "归档速度测试")
            .setContentText(message.take(180))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (ongoing) {
            val cancelIntent = PendingIntent.getService(
                this, CANCEL_REQUEST,
                Intent(this, ArchiveBenchmarkForegroundService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消测试", cancelIntent)
        }
        val notification: Notification = builder.build()
        if (!foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        cancellation?.set(true)
        workerThread?.takeIf { it.isAlive }?.interrupt()
        runCatching { screenWakeLock?.takeIf { it.isHeld }?.release() }
        screenWakeLock = null
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.example.videostego.action.START_ARCHIVE_BENCHMARK"
        const val ACTION_CANCEL = "com.example.videostego.action.CANCEL_ARCHIVE_BENCHMARK"
        const val EXTRA_SIZE_BYTES = "archive_benchmark_size_bytes"
        private const val RUNTIME_PREFS = "archive_benchmark_runtime"
        private const val CHANNEL_ID = "archive_benchmark"
        private const val NOTIFICATION_ID = 7318
        private const val CANCEL_REQUEST = 7319
    }
}
'''
Path("app/src/main/java/com/example/videostego/ArchiveBenchmarkForegroundService.kt").write_text(service,encoding="utf-8")

scan_test = r'''package com.example.videostego.archive

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveScanTimingCallbackTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun source(): File = File(temporary.root, "scan-input.txt").apply {
        writeText("small scan timing fixture\\n".repeat(32))
    }

    @Test
    fun zipCreatorReportsIndependentScanDuration() {
        val input = source()
        var calls = 0
        var elapsedMs = 0L
        val output = File(temporary.root, "scan.zip")
        Zip4jArchiveCreator.createWithProgress(
            output, listOf(input), 1, null, null, input.length(), null, { _, _ -> },
            onScanTiming = { calls++; elapsedMs = it }
        )
        assertTrue(output.isFile && output.length() > 0L)
        assertTrue("ZIP scan callback should fire exactly once", calls == 1)
        assertTrue("ZIP scan duration should be positive", elapsedMs > 0L)
    }

    @Test
    fun sevenZipCreatorReportsIndependentScanDuration() {
        val input = source()
        var calls = 0
        var elapsedMs = 0L
        val output = File(temporary.root, "scan.7z")
        SevenZipArchiveCreator.create(
            listOf(input), output, null, null, context = null,
            onScanTiming = { calls++; elapsedMs = it }
        )
        assertTrue(output.isFile && output.length() > 0L)
        assertTrue("7Z scan callback should fire exactly once", calls == 1)
        assertTrue("7Z scan duration should be positive", elapsedMs > 0L)
    }

    @Test
    fun everyTarFamilyCreatorReportsIndependentScanDuration() {
        val input = source()
        listOf("tar", "tar.gz", "tar.bz2", "tar.xz").forEach { format ->
            var calls = 0
            var elapsedMs = 0L
            val output = File(temporary.root, "scan.$format")
            TarArchiveCreator.create(
                listOf(input), output, format,
                onScanTiming = { calls++; elapsedMs = it }
            )
            assertTrue("$format output should exist", output.isFile && output.length() > 0L)
            assertTrue("$format scan callback should fire exactly once", calls == 1)
            assertTrue("$format scan duration should be positive", elapsedMs > 0L)
        }
    }
}
'''
test_path=Path("app/src/test/java/com/example/videostego/archive/ArchiveScanTimingCallbackTest.kt")
test_path.parent.mkdir(parents=True,exist_ok=True)
test_path.write_text(scan_test,encoding="utf-8")
print("Service-owned benchmark and scan callback regression tests applied.")
