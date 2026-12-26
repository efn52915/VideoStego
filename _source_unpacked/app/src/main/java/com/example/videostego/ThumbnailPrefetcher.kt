package com.example.videostego

import android.graphics.Bitmap
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor

/** One row worth warming; mirrors the key layout the row binder uses for L1/L2 lookups. */
internal data class PrefetchThumbnailRequest(
    val file: File,
    val key: String,
    val length: Long,
    val modified: Long
)

/**
 * Viewless warm-up of the shared thumbnail caches for rows beside the visible window.
 *
 * Unlike row binding this never touches a ViewHolder or the UI thread: it only fills the
 * in-memory LruCache and the on-disk JPEG cache, so a later bind is served from cache and
 * does not re-decode a video frame or re-run BitmapFactory. Best-effort by design:
 * failures are swallowed, duplicates are deduped by key, and stale generations are dropped.
 */
internal class ThumbnailPrefetcher(
    private val executor: ThreadPoolExecutor,
    private val isCurrentGeneration: (Int) -> Boolean,
    private val isKeyInFlight: (String) -> Boolean,
    private val loadCached: (String) -> Bitmap?,
    private val decode: (File) -> Bitmap?,
    private val sourceStillMatches: (File, Long, Long) -> Boolean,
    private val putMemory: (String, Bitmap) -> Unit,
    private val putDisk: (String, Bitmap) -> Unit
) {
    private val queued = ConcurrentHashMap.newKeySet<String>()
    // Serialize the final memory-cache publish with cancelAll(). The Activity advances
    // its generation before calling cancelAll(), then trims LruCache after this lock exits.
    private val publishLock = Any()

    fun warmup(requests: List<PrefetchThumbnailRequest>, generation: Int, maxItems: Int) {
        if (requests.isEmpty()) return
        if (!isCurrentGeneration(generation)) return
        var scheduled = 0
        for (request in requests) {
            if (scheduled >= maxItems) break
            if (queued.size >= MAX_INFLIGHT) break
            if (loadCached(request.key) != null) continue
            if (isKeyInFlight(request.key)) continue
            if (!queued.add(request.key)) continue
            val task = object : FutureTask<Void>(Runnable { runOne(request, generation) }, null) {}
            try {
                executor.execute(task)
                scheduled++
            } catch (_: RejectedExecutionException) {
                queued.remove(request.key)
                task.cancel(false)
                break
            }
        }
    }

    /** Drop queued keys; running tasks still finish but become no-ops when generation moves. */
    fun cancelAll() {
        synchronized(publishLock) { queued.clear() }
    }

    private fun runOne(request: PrefetchThumbnailRequest, generation: Int) {
        try {
            if (!isCurrentGeneration(generation)) return
            val bitmap = loadCached(request.key) ?: decode(request.file) ?: return
            if (bitmap.isRecycled) return
            // A UI-hidden/memory-trim event may invalidate this warm-up while a slow
            // decoder is running. Recheck after decode, before retaining either cache copy.
            if (!sourceStillMatches(request.file, request.length, request.modified)) {
                bitmap.recycle()
                return
            }
            val memoryPublished = synchronized(publishLock) {
                if (!isCurrentGeneration(generation)) {
                    false
                } else {
                    putMemory(request.key, bitmap)
                    true
                }
            }
            if (!memoryPublished) {
                bitmap.recycle()
                return
            }
            // Disk cache is regenerable and independent of the in-memory trim. Recheck
            // generation so an obsolete warm-up does not continue doing flash I/O.
            if (isCurrentGeneration(generation)) putDisk(request.key, bitmap)
        } catch (_: Exception) {
            // Warm-up is invisible to the user; never log or surface a per-row failure.
        } finally {
            queued.remove(request.key)
        }
    }

    private companion object {
        const val MAX_INFLIGHT = 8
    }
}
