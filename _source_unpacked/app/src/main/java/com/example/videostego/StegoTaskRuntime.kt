package com.example.videostego

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Process-scoped state, in-memory fast path, progress bus and cancellation for foreground tasks. */
internal object StegoTaskRuntime {
    data class Snapshot(
        val running: Boolean,
        val isExtract: Boolean,
        val title: String,
        val detail: String,
        val percent: Int,
        val taskId: String = "",
        val terminal: Boolean = false,
        val success: Boolean = false,
        val cancelled: Boolean = false,
        val resultUri: String? = null,
        val byteProgress: Long = 0L,
        val byteTotal: Long = 0L,
        val bytesPerSecond: Long = 0L,
        val pauseSupported: Boolean = false,
        val paused: Boolean = false
    )
    fun interface Listener { fun onChanged(snapshot: Snapshot) }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stego-foreground-task").apply { isDaemon = false }
    }
    private val running = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val pauseRequested = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val pendingRequests = ConcurrentHashMap<String, PersistentStegoTaskRequestStore.Request>()
    @Volatile private var snapshot = Snapshot(false, false, "", "", 0)
    private val byteRateTracker = RollingByteRateTracker(5_000L)
    @Volatile private var lastByteNotifyMs = 0L
    @Volatile private var lastByteTotal = -1L
    @Volatile private var appContext: Context? = null
    @Volatile private var receiverRegistered = false
    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                AppTaskControl.ACTION_CANCEL_STEGO_TASK -> requestCancel()
                AppTaskControl.ACTION_PAUSE_STEGO_TASK -> requestPause()
            }
        }
    }

    fun registerPendingRequest(request: PersistentStegoTaskRequestStore.Request) {
        pendingRequests.put(request.id, request)?.password?.fill('\u0000')
    }

    fun takePendingRequest(taskId: String): PersistentStegoTaskRequestStore.Request? = pendingRequests.remove(taskId)

    fun begin(context: Context, title: String, isExtract: Boolean, taskId: String = "") {
        cancelRequested.set(false)
        pauseRequested.set(false)
        running.set(true)
        byteRateTracker.reset()
        lastByteNotifyMs = 0L
        lastByteTotal = -1L
        snapshot = Snapshot(true, isExtract, title, "正在启动前台任务", 0, taskId)
        notifyListeners()
        val app = context.applicationContext
        appContext = app
        if (!receiverRegistered) synchronized(this) {
            if (!receiverRegistered) {
                val filter = IntentFilter(AppTaskControl.ACTION_CANCEL_STEGO_TASK).apply {
                    addAction(AppTaskControl.ACTION_PAUSE_STEGO_TASK)
                }
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(cancelReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                else {
                    @Suppress("DEPRECATION")
                    app.registerReceiver(cancelReceiver, filter)
                }
                receiverRegistered = true
            }
        }
    }

    fun submit(task: () -> Unit): Future<*> = executor.submit(task)
    fun isRunning(): Boolean = running.get()
    fun requestPause(): Boolean {
        if (!running.get() || !snapshot.pauseSupported || cancelRequested.get()) return false
        pauseRequested.set(true)
        publishProgress("已收到暂停请求，正在提交安全检查点…", snapshot.percent)
        return true
    }
    fun isPauseRequested(): Boolean = pauseRequested.get()
    fun isCancelRequested(): Boolean = cancelRequested.get()
    fun setPauseSupported(supported: Boolean) {
        if (!running.get()) return
        snapshot = snapshot.copy(pauseSupported = supported)
        notifyListeners()
    }
    fun requestCancel(): Boolean {
        if (!running.get()) return false
        pauseRequested.set(false)
        cancelRequested.set(true)
        publishProgress("已收到取消请求，正在安全停止…", snapshot.percent)
        return true
    }
    fun isCancellationRequested(): Boolean = cancelRequested.get() || pauseRequested.get()
    fun currentSnapshot(): Snapshot = snapshot

    /** Publishes real engine byte counters and a rolling-window throughput estimate. */
    fun publishByteProgress(detail: String, percent: Int, completedBytes: Long, totalBytes: Long) {
        if (!running.get()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val completed = completedBytes.coerceAtLeast(0L)
        val total = totalBytes.coerceAtLeast(0L)
        val clampedPercent = percent.coerceIn(0, 100)
        val truncatedDetail = detail.take(300)
        val domainChanged = total != lastByteTotal || completed < snapshot.byteProgress
        if (total <= 0L) {
            byteRateTracker.reset()
            lastByteTotal = 0L
            snapshot = snapshot.copy(
                detail = truncatedDetail, percent = clampedPercent, terminal = false,
                byteProgress = 0L, byteTotal = 0L, bytesPerSecond = 0L
            )
            lastByteNotifyMs = now
            notifyListeners()
            return
        }
        if (domainChanged) {
            byteRateTracker.reset()
            lastByteTotal = total
        }
        val rate = byteRateTracker.add(now, completed)
        val prev = snapshot
        val mustNotify = domainChanged ||
            clampedPercent != prev.percent ||
            completed >= total ||
            truncatedDetail != prev.detail && clampedPercent <= 10 ||
            now - lastByteNotifyMs >= 80L
        snapshot = prev.copy(
            detail = truncatedDetail,
            percent = maxOf(prev.percent, clampedPercent),
            terminal = false,
            byteProgress = completed,
            byteTotal = total,
            bytesPerSecond = rate
        )
        if (mustNotify) {
            lastByteNotifyMs = now
            notifyListeners()
        }
    }

    fun addListener(listener: Listener): AutoCloseable {
        listeners.add(listener)
        listener.onChanged(snapshot)
        return AutoCloseable { listeners.remove(listener) }
    }

    fun publishProgress(detail: String, percent: Int) {
        if (!running.get()) return
        snapshot = snapshot.copy(
            detail = detail.take(300), percent = percent.coerceIn(0, 100), terminal = false
        )
        notifyListeners()
    }

    fun finish(
        success: Boolean = false,
        cancelled: Boolean = false,
        detail: String = "任务已结束",
        resultUri: String? = null,
        paused: Boolean = false
    ) {
        running.set(false)
        snapshot = snapshot.copy(
            running = false,
            detail = detail.take(300),
            percent = if (success) 100 else snapshot.percent,
            terminal = true,
            success = success,
            cancelled = cancelled,
            resultUri = resultUri,
            paused = paused,
            pauseSupported = false
        )
        notifyListeners()
        cancelRequested.set(false)
        pauseRequested.set(false)
        val app = appContext
        if (app != null && receiverRegistered) synchronized(this) {
            if (receiverRegistered) {
                runCatching { app.unregisterReceiver(cancelReceiver) }
                receiverRegistered = false
            }
        }
    }

    private fun notifyListeners() {
        val current = snapshot
        listeners.forEach { listener -> runCatching { listener.onChanged(current) } }
    }
}
