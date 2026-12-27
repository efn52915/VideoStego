package com.example.videostego.archive

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal fun interface NativeSevenZipCancel { fun isCancelled(): Boolean }
internal fun interface NativeSevenZipOutput { fun onOutput(line: String) }

/** Main-process IPC client. The native library is deliberately loaded only in :sevenzip. */
internal object NativeSevenZipBridge {
    internal const val MSG_RUN = 1
    internal const val MSG_CANCEL = 2
    internal const val MSG_OUTPUT = 3
    internal const val MSG_FINISHED = 4
    internal const val KEY_ARGS = "args"
    internal const val KEY_WORKING_DIRECTORY = "working_directory"
    private val requestIds = AtomicInteger(1)

    fun isAvailable(context: Context): Boolean {
        if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" }) return false
        val library = context.applicationInfo.nativeLibraryDir?.let { java.io.File(it, "libvideostego_7zip.so") }
        return library?.isFile == true
    }

    @Throws(IOException::class, InterruptedException::class)
    fun run(
        context: Context,
        args: Array<String>,
        workingDirectory: String,
        cancellation: NativeSevenZipCancel,
        output: NativeSevenZipOutput
    ): Int {
        if (!isAvailable(context)) throw IOException("当前设备没有可用的 ARM64 原生 7-Zip 引擎")
        if (args.isEmpty() || args.size > 128 || args.sumOf { it.length.toLong() } > 64L * 1024L || workingDirectory.length > 4096) {
            throw IOException("7-Zip IPC 参数超过安全限制")
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            throw IllegalStateException("7-Zip IPC 不允许在主线程执行")
        }
        val app = context.applicationContext
        val thread = HandlerThread("sevenzip-ipc-client").apply { start() }
        val finished = CountDownLatch(1)
        val connected = CountDownLatch(1)
        val remote = AtomicReference<Messenger?>()
        val result = AtomicInteger(Int.MIN_VALUE)
        val bindError = AtomicReference<Throwable?>()
        val callbackFailure = AtomicReference<Throwable?>()
        val requestId = requestIds.getAndIncrement()
        val callback = Messenger(Handler(thread.looper) { message ->
            if (message.arg1 != requestId) return@Handler true
            when (message.what) {
                MSG_OUTPUT -> try {
                    output.onOutput(message.data.getString("line").orEmpty())
                } catch (error: Throwable) {
                    callbackFailure.compareAndSet(null, error)
                    remote.get()?.let { service ->
                        runCatching { service.send(Message.obtain(null, MSG_CANCEL, requestId, 0)) }
                    }
                }
                MSG_FINISHED -> { result.set(message.arg2); finished.countDown() }
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                remote.set(Messenger(binder)); connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {
                bindError.compareAndSet(null, IOException("7-Zip 独立服务进程意外断开"))
                connected.countDown(); finished.countDown()
            }
            override fun onBindingDied(name: ComponentName) {
                bindError.compareAndSet(null, IOException("7-Zip 独立服务绑定失效"))
                connected.countDown(); finished.countDown()
            }
        }
        var bound = false
        val watcherStop = AtomicBoolean(false)
        var watcher: Thread? = null
        try {
            bound = app.bindService(Intent(app, NativeSevenZipService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (!bound) throw IOException("无法启动 7-Zip 独立服务")
            if (!connected.await(20, TimeUnit.SECONDS)) throw IOException("等待 7-Zip 独立服务连接超时")
            bindError.get()?.let { throw IOException(it.message, it) }
            val service = remote.get() ?: throw IOException("7-Zip 独立服务未返回 Binder")
            val request = Message.obtain(null, MSG_RUN, requestId, 0).apply {
                data = Bundle().apply {
                    putStringArrayList(KEY_ARGS, ArrayList(args.asList()))
                    putString(KEY_WORKING_DIRECTORY, workingDirectory)
                }
                replyTo = callback
            }
            service.send(request)
            watcher = Thread({
                while (!watcherStop.get() && finished.count > 0) {
                    if (runCatching { cancellation.isCancelled() }.getOrDefault(true)) {
                        runCatching { service.send(Message.obtain(null, MSG_CANCEL, requestId, 0)) }
                    }
                    try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                }
            }, "sevenzip-cancel-watch").apply { isDaemon = true; start() }
            while (!finished.await(200, TimeUnit.MILLISECONDS)) {
                bindError.get()?.let { throw IOException(it.message, it) }
                if (Thread.currentThread().isInterrupted) {
                    runCatching { service.send(Message.obtain(null, MSG_CANCEL, requestId, 0)) }
                    throw InterruptedException("等待 7-Zip 任务时线程被中断")
                }
            }
            bindError.get()?.let { throw IOException(it.message, it) }
            callbackFailure.get()?.let { error ->
                if (error is InterruptedException) throw error
                if (error is IOException) throw error
                throw IOException("7-Zip 进度回调失败", error)
            }
            return result.get().takeIf { it != Int.MIN_VALUE } ?: throw IOException("7-Zip 服务未返回任务结果")
        } catch (error: RemoteException) {
            throw IOException("7-Zip IPC 通信失败：${error.message}", error)
        } catch (error: RuntimeException) {
            throw IOException("7-Zip 独立服务启动或通信失败：${error.message}", error)
        } finally {
            watcherStop.set(true)
            watcher?.interrupt()
            if (bound) runCatching { app.unbindService(connection) }
            thread.quitSafely()
        }
    }

    /** Called only by NativeSevenZipService in the dedicated process. */
    internal fun loadNativeEngine(): Boolean = runCatching { System.loadLibrary("videostego_7zip"); true }.getOrDefault(false)

    internal external fun nativeRun(
        args: Array<String>, workingDirectory: String,
        cancellation: NativeSevenZipCancel, output: NativeSevenZipOutput
    ): Int
}
