package com.example.videostego.core

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.spec.SecretKeySpec

/**
 * Starts the existing Argon2id derivation while the caller performs independent carrier I/O.
 * The KDF parameters and output format are unchanged; this only overlaps CPU work with copying.
 */
internal class AsyncArgon2KeyDerivation(
    password: CharArray,
    salt: ByteArray,
    iterations: Int
) : AutoCloseable {
    private val passwordCopy = password.copyOf()
    private val saltCopy = salt.copyOf()
    private val lifecycleLock = Any()
    private var callableStarted = false
    private var closedBeforeStart = false

    private fun wipeSecrets() {
        passwordCopy.fill('\u0000')
        saltCopy.fill(0)
    }

    private val task = FutureTask {
        val mayRun = synchronized(lifecycleLock) {
            if (closedBeforeStart) false else {
                callableStarted = true
                true
            }
        }
        if (!mayRun) {
            wipeSecrets()
            throw CancellationException("密钥初始化任务已关闭")
        }
        try {
            StegoCrypto.deriveKey(
                passwordCopy,
                saltCopy,
                iterations,
                useArgon2id = true,
                clearPassword = true
            )
        } finally {
            wipeSecrets()
        }
    }

    init {
        try {
            Thread(task, "videostego-argon2id").apply {
                isDaemon = true
                start()
            }
        } catch (error: Throwable) {
            // Thread.start() can fail under resource pressure before the FutureTask
            // callable gets a chance to run its own finally block.
            task.cancel(false)
            synchronized(lifecycleLock) {
                if (!callableStarted) {
                    closedBeforeStart = true
                    wipeSecrets()
                }
            }
            throw error
        }
    }

    @Throws(IOException::class)
    fun await(isCancelled: () -> Boolean): SecretKeySpec {
        while (true) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                task.cancel(true)
                throw CancellationException("用户取消了密钥初始化")
            }
            try {
                return task.get(150L, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Continue polling so cancellation remains responsive while Argon2id runs.
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                task.cancel(true)
                throw CancellationException("密钥初始化已中断")
            } catch (e: ExecutionException) {
                val cause = e.cause ?: e
                when (cause) {
                    is IOException -> throw cause
                    is RuntimeException -> throw cause
                    else -> throw IOException("Argon2id 密钥初始化失败：${cause.message}", cause)
                }
            }
        }
    }

    override fun close() {
        if (!task.isDone) task.cancel(true)
        synchronized(lifecycleLock) {
            // If the callable has not entered the KDF, no worker can still be reading
            // these arrays. If it has started, its finally block owns zeroization.
            if (!callableStarted) {
                closedBeforeStart = true
                wipeSecrets()
            }
        }
    }
}
