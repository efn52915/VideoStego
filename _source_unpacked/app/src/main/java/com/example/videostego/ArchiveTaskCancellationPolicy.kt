package com.example.videostego

import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.AsynchronousCloseException

/**
 * Detects user/worker cancellation even when stream close failures wrap the original
 * interruption or attach it as a suppressed exception. Socket timeouts remain failures.
 */
internal object ArchiveTaskCancellationPolicy {
    fun isCancellation(error: Throwable): Boolean {
        val pending = ArrayDeque<Throwable>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        pending.add(error)
        while (pending.isNotEmpty() && seen.size < MAX_THROWABLES) {
            val current = pending.removeFirst()
            if (!seen.add(current)) continue
            if (current is InterruptedException || current is CancellationException ||
                current is ClosedByInterruptException || current is AsynchronousCloseException ||
                (current is InterruptedIOException && current !is SocketTimeoutException)) {
                return true
            }
            current.cause?.let(pending::addLast)
            current.suppressed.forEach(pending::addLast)
        }
        return false
    }

    private const val MAX_THROWABLES = 64
}
