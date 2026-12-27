package com.example.videostego.archive

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Runs JNI in an isolated process so native chdir()/signals cannot affect the UI process. */
internal class NativeSevenZipService : Service() {
    // One native engine at a time; a bounded queue prevents an unbounded backlog of
    // Binder requests from retaining large argument lists and archive paths in memory.
    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
        { runnable -> Thread(runnable, "sevenzip-native-engine").apply { isDaemon = true } }
    )
    private val cancellations = ConcurrentHashMap<Int, AtomicBoolean>()
    private val messenger by lazy { Messenger(Handler(Looper.getMainLooper(), ::handleMessage)) }
    private var nativeReady = false

    override fun onCreate() {
        super.onCreate()
        nativeReady = NativeSevenZipBridge.loadNativeEngine()
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handleMessage(message: Message): Boolean {
        when (message.what) {
            NativeSevenZipBridge.MSG_RUN -> {
                val requestId = message.arg1
                val reply = message.replyTo ?: return true
                val args = message.data.getStringArrayList(NativeSevenZipBridge.KEY_ARGS)?.toTypedArray() ?: emptyArray()
                val workingDirectory = message.data.getString(NativeSevenZipBridge.KEY_WORKING_DIRECTORY).orEmpty()
                val cancelled = AtomicBoolean(false)
                cancellations[requestId] = cancelled
                try {
                    executor.execute {
                        var failureMessage: String? = null
                        val code = try {
                            if (!nativeReady) throw IllegalStateException("ARM64 原生 7-Zip 库加载失败")
                            if (args.isEmpty() || args.size > 128 || args.sumOf { it.length.toLong() } > 64L * 1024L ||
                                workingDirectory.isBlank() || workingDirectory.length > 4096) {
                                throw IllegalArgumentException("7-Zip IPC 参数无效或超过限制")
                            }
                            NativeSevenZipBridge.nativeRun(
                                args, workingDirectory,
                                NativeSevenZipCancel { cancelled.get() },
                                NativeSevenZipOutput { line ->
                                    val update = Message.obtain(null, NativeSevenZipBridge.MSG_OUTPUT, requestId, 0).apply {
                                        data = android.os.Bundle().apply { putString("line", line.take(2048)) }
                                    }
                                    try { reply.send(update) } catch (_: RemoteException) { cancelled.set(true) }
                                }
                            )
                        } catch (error: Throwable) {
                            failureMessage = "7-Zip 服务执行失败：${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(1024)
                            -1
                        } finally {
                            cancellations.remove(requestId)
                        }
                        failureMessage?.let { detail ->
                            val update = Message.obtain(null, NativeSevenZipBridge.MSG_OUTPUT, requestId, 0).apply {
                                data = android.os.Bundle().apply { putString("line", detail) }
                            }
                            runCatching { reply.send(update) }
                        }
                        runCatching { reply.send(Message.obtain(null, NativeSevenZipBridge.MSG_FINISHED, requestId, code)) }
                    }
                } catch (_: RejectedExecutionException) {
                    cancellations.remove(requestId)
                    val update = Message.obtain(null, NativeSevenZipBridge.MSG_OUTPUT, requestId, 0).apply {
                        data = android.os.Bundle().apply { putString("line", "7-Zip 服务队列已满，请稍后重试") }
                    }
                    runCatching { reply.send(update) }
                    runCatching { reply.send(Message.obtain(null, NativeSevenZipBridge.MSG_FINISHED, requestId, -1)) }
                }
            }
            NativeSevenZipBridge.MSG_CANCEL -> cancellations[message.arg1]?.set(true)
        }
        return true
    }

    override fun onDestroy() {
        cancellations.values.forEach { it.set(true) }
        executor.shutdownNow()
        super.onDestroy()
    }
}
