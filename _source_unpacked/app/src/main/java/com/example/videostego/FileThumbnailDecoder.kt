package com.example.videostego

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.Size
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

/**
 * One video-thumbnail implementation shared by the file browser and the hide/extract picker.
 * Keep a fallback FileInputStream open for the entire retriever lifetime: passing its fd and
 * immediately closing the stream invalidates the descriptor on some Android implementations.
 */
internal object FileThumbnailDecoder {
    private val videoDecodeSemaphore = java.util.concurrent.Semaphore(2)
    // Bounded MediaMetadataRetriever pool. A retriever is expensive to construct (it opens
    // the extractor and starts a decoder thread) and must be released exactly once, so a
    // small pool avoids re-creating it per visible tile while still bounding native memory.
    private val retrieverPool = java.util.concurrent.ConcurrentLinkedQueue<MediaMetadataRetriever>()
    private const val MAX_RETRIEVERS_IN_POOL = 2
    internal fun calculateSampleSize(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int): Int =
        ThumbnailSampling.calculateSampleSize(sourceWidth, sourceHeight, targetWidth, targetHeight)

    /** Load an existing on-disk thumbnail with a strict byte and pixel bound. */
    fun cached(file: File, width: Int, height: Int, maxBytes: Long = 2L * 1024L * 1024L): Bitmap? {
        if (!file.isFile || file.length() !in 1L..maxBytes || width <= 0 || height <= 0) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (!ThumbnailDecodePolicy.isSafeImageDimensions(bounds.outWidth, bounds.outHeight)) return null
            var sample = calculateSampleSize(bounds.outWidth, bounds.outHeight, width, height)
            while (sample > 0 && !Thread.currentThread().isInterrupted) {
                try {
                    val decoded = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                        inDither = true
                    })
                    if (decoded != null) return decoded
                } catch (_: OutOfMemoryError) {
                    // Retry at a lower resolution rather than letting a malformed/oversized
                    // cache image take down directory rendering.
                }
                if (sample >= 1 shl 20) break
                sample *= 2
            }
            null
        } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
    }

    /** Decode still images to a bounded software bitmap without first allocating the full image. */
    fun image(file: File, width: Int, height: Int): Bitmap? {
        if (!file.isFile || !file.canRead() || width <= 0 || height <= 0) return null
        if (Thread.currentThread().isInterrupted) return null
        var decoded: Bitmap? = null
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (Thread.currentThread().isInterrupted) return null
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                if (!ThumbnailDecodePolicy.isSafeImageDimensions(bounds.outWidth, bounds.outHeight)) {
                    DiagnosticLog.wThrottled(
                        "FileManagerThumbDecode", "still-dimensions-limit:${file.extension.lowercase(java.util.Locale.ROOT)}",
                        message = "image thumbnail rejected by source-dimension safety limits bounds=${bounds.outWidth}x${bounds.outHeight}"
                    )
                    return null
                }
                var sample = calculateSampleSize(bounds.outWidth, bounds.outHeight, width, height)
                while (sample > 0 && !Thread.currentThread().isInterrupted) {
                    decoded = try {
                        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.RGB_565
                            inDither = true
                        })
                    } catch (_: OutOfMemoryError) {
                        null
                    }
                    if (decoded != null) break
                    if (sample >= 1 shl 20) break
                    sample *= 2
                }
            }
            // Some HEIF/AVIF/WebP decoders do not report bounds through BitmapFactory.
            if (decoded == null && Build.VERSION.SDK_INT >= 28 && !Thread.currentThread().isInterrupted) {
                decoded = runCatching {
                    val source = android.graphics.ImageDecoder.createSource(file)
                    android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        if (!ThumbnailDecodePolicy.isSafeImageDimensions(info.size.width, info.size.height)) {
                            decoder.setTargetSize(1, 1)
                            throw IllegalArgumentException("Image dimensions exceed thumbnail safety limits")
                        }
                        val scale = minOf(width.toFloat() / info.size.width, height.toFloat() / info.size.height, 1f)
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1))
                        decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.isMutableRequired = false
                    }
                }.getOrNull()
            }
            if (Thread.currentThread().isInterrupted) {
                decoded?.recycle()
                return null
            }
            val bitmap = decoded ?: run {
                DiagnosticLog.wThrottled(
                    "FileManagerThumbDecode", "still-null:${file.extension.lowercase(java.util.Locale.ROOT)}",
                    message = "image decode result=false ext=${file.extension.lowercase(java.util.Locale.ROOT)} bounds=${bounds.outWidth}x${bounds.outHeight} decoder=BitmapFactory+ImageDecoder"
                )
                return null
            }
            val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height, 1f)
            if (scale >= 1f) return bitmap
            val scaled = Bitmap.createScaledBitmap(bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true)
            if (scaled !== bitmap) bitmap.recycle()
            return scaled
        } catch (error: Exception) {
            decoded?.let { if (!it.isRecycled) it.recycle() }
            DiagnosticLog.wThrottled(
                "FileManagerThumbDecode", "still-error:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "image decode exception ext=${file.extension.lowercase(java.util.Locale.ROOT)} type=${error.javaClass.simpleName}",
                error = error
            )
            return null
        } catch (error: OutOfMemoryError) {
            decoded?.let { if (!it.isRecycled) it.recycle() }
            DiagnosticLog.eThrottled(
                "FileManagerThumbDecode", "still-oom:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "image decode out-of-memory ext=${file.extension.lowercase(java.util.Locale.ROOT)}",
                error = error
            )
            return null
        }
    }
    private fun fitWithin(bitmap: Bitmap, width: Int, height: Int): Bitmap? {
        val software = if (Build.VERSION.SDK_INT >= 26 && bitmap.config == Bitmap.Config.HARDWARE) {
            val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            // The provider-owned hardware bitmap is no longer useful after a copy attempt.
            // Release it on both success and failure; otherwise repeated failed OEM copies
            // can retain native pixel allocations outside the thumbnail LRU budget.
            if (!bitmap.isRecycled) bitmap.recycle()
            copy ?: return null
        } else {
            bitmap
        }
        if (software.width <= width && software.height <= height) return software
        val scale = minOf(width.toFloat() / software.width, height.toFloat() / software.height, 1f)
        val scaled = try {
            Bitmap.createScaledBitmap(
                software,
                (software.width * scale).toInt().coerceAtLeast(1),
                (software.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        if (scaled !== software && !software.isRecycled) software.recycle()
        return scaled
    }

    private fun loadFromMediaStore(context: Context, file: File, width: Int, height: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < 29) return null
        return runCatching {
            val resolver = context.contentResolver
            val projection = arrayOf(MediaStore.Video.Media._ID)
            val selection = "${MediaStore.MediaColumns.DATA}=?"
            val args = arrayOf(file.absolutePath)
            resolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val id = cursor.getLong(0)
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                val thumb = resolver.loadThumbnail(uri, Size(width, height), CancellationSignal())
                if (thumb != null && !thumb.isRecycled) fitWithin(thumb, width, height) else null
            }
        }.getOrNull()
    }

    fun video(file: File, width: Int, height: Int, context: Context? = null): Bitmap? {
        if (!file.isFile || !file.canRead() || width <= 0 || height <= 0) return null
        if (Thread.currentThread().isInterrupted) return null
        return try {
            videoDecodeSemaphore.acquire()
            try {
                videoUnthrottled(file, width, height, context)
            } finally {
                videoDecodeSemaphore.release()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun videoUnthrottled(file: File, width: Int, height: Int, context: Context? = null): Bitmap? {

        // Prefer the direct-file thumbnail API first. A MediaStore DATA-path lookup for every
        // visible file can be slow on large libraries and may return no row for files that have
        // not yet been indexed. Do not make thumbnail rendering depend on MediaStore indexing.
        if (Build.VERSION.SDK_INT >= 29) {
            val stageStarted = android.os.SystemClock.elapsedRealtime()
            var stageError: Throwable? = null
            val systemThumbnail = try {
                ThumbnailUtils.createVideoThumbnail(file, Size(width, height), CancellationSignal())
            } catch (error: Exception) {
                stageError = error
                null
            } catch (error: OutOfMemoryError) {
                stageError = error
                null
            }
            DiagnosticLog.dThrottled(
                "FileManagerThumbDecode", "video-api29:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "video stage=api29 ext=${file.extension.lowercase(java.util.Locale.ROOT)} result=${systemThumbnail != null} elapsedMs=${android.os.SystemClock.elapsedRealtime() - stageStarted}" + (stageError?.let { " error=${it.javaClass.simpleName}:${it.message.orEmpty()}" } ?: "")
            )
            if (systemThumbnail != null && !systemThumbnail.isRecycled) {
                // Some OEM thumbnail providers ignore the requested Size. Enforce the bound
                // locally before caching/displaying the bitmap so a 4K/8K frame cannot inflate
                // the file browser's memory footprint.
                val bounded = fitWithin(systemThumbnail, width, height)
                if (bounded != null) return bounded
            }
        }

        @Suppress("DEPRECATION")
        val legacyStarted = android.os.SystemClock.elapsedRealtime()
        var legacyError: Throwable? = null
        val legacyThumb = try {
            ThumbnailUtils.createVideoThumbnail(file.absolutePath, MediaStore.Video.Thumbnails.MINI_KIND)
        } catch (error: Exception) {
            legacyError = error
            null
        } catch (error: OutOfMemoryError) {
            legacyError = error
            null
        }
        DiagnosticLog.dThrottled(
            "FileManagerThumbDecode", "video-legacy:${file.extension.lowercase(java.util.Locale.ROOT)}",
            message = "video stage=legacy ext=${file.extension.lowercase(java.util.Locale.ROOT)} result=${legacyThumb != null} elapsedMs=${android.os.SystemClock.elapsedRealtime() - legacyStarted}" + (legacyError?.let { " error=${it.javaClass.simpleName}:${it.message.orEmpty()}" } ?: "")
        )
        if (legacyThumb != null && !legacyThumb.isRecycled) {
            val bounded = fitWithin(legacyThumb, width, height)
            if (bounded != null) return bounded
        }

        // Use the indexed provider only as a fallback after the direct file APIs. This keeps
        // normal local-file browsing independent from MediaStore query latency while retaining
        // compatibility for OEMs whose direct thumbnail provider cannot decode a container.
        if (context != null && !Thread.currentThread().isInterrupted) {
            val mediaStoreStarted = android.os.SystemClock.elapsedRealtime()
            val mediaStoreThumb = loadFromMediaStore(context, file, width, height)
            DiagnosticLog.dThrottled(
                "FileManagerThumbDecode", "video-mediastore:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "video stage=mediaStore ext=${file.extension.lowercase(java.util.Locale.ROOT)} result=${mediaStoreThumb != null} elapsedMs=${android.os.SystemClock.elapsedRealtime() - mediaStoreStarted}"
            )
            if (mediaStoreThumb != null && !mediaStoreThumb.isRecycled) return mediaStoreThumb
        } else {
            DiagnosticLog.dThrottled(
                "FileManagerThumbDecode", "video-mediastore-skipped:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "video stage=mediaStore skipped ext=${file.extension.lowercase(java.util.Locale.ROOT)} context=${context != null} interrupted=${Thread.currentThread().isInterrupted}"
            )
        }

        val retriever = acquireVideoRetriever()
        var retrieverReusable = true
        val retrieverStarted = android.os.SystemClock.elapsedRealtime()
        var descriptorOwner: FileInputStream? = null
        var randomAccessOwner: RandomAccessFile? = null
        try {
            try {
                retriever.setDataSource(file.absolutePath)
            } catch (_: Exception) {
                try {
                    // The stream must remain open until after getFrameAtTime() completes.
                    descriptorOwner = FileInputStream(file)
                    val fd = descriptorOwner!!.fd
                    val len = file.length()
                    try {
                        if (len > 0L) retriever.setDataSource(fd, 0L, len) else retriever.setDataSource(fd)
                    } catch (_: Exception) {
                        retriever.setDataSource(fd)
                    }
                } catch (_: Exception) {
                    val raf = RandomAccessFile(file, "r")
                    randomAccessOwner = raf
                    val totalSize = raf.length()
                    retriever.setDataSource(object : MediaDataSource() {
                        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                            if (position >= totalSize) return -1
                            raf.seek(position)
                            val toRead = minOf(size.toLong(), totalSize - position).toInt()
                            return raf.read(buffer, offset, toRead)
                        }
                        override fun getSize(): Long = totalSize
                        override fun close() {
                            runCatching { raf.close() }
                        }
                    })
                }
            }
            val candidates = longArrayOf(1_000_000L, 0L, 3_000_000L)
            for (timeUs in candidates) {
                if (Thread.currentThread().isInterrupted) return null
                val frame = runCatching {
                    retriever.getScaledFrameAtTime(
                        timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height
                    )
                }.getOrNull() ?: continue
                val bounded = fitWithin(frame, width, height)
                if (bounded != null) return bounded
            }
            // Fallback for OEM decoders / containers where getScaledFrameAtTime returns null:
            // extract a single frame and immediately downscale + recycle the source bitmap.
            val fallbackOptions = intArrayOf(
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                MediaMetadataRetriever.OPTION_CLOSEST,
                MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
                MediaMetadataRetriever.OPTION_NEXT_SYNC
            )
            val fallbackTimes = longArrayOf(1_000_000L, 0L)
            for (option in fallbackOptions) {
                for (timeUs in fallbackTimes) {
                    if (Thread.currentThread().isInterrupted) return null
                    val frame = runCatching {
                        retriever.getFrameAtTime(timeUs, option)
                    }.getOrNull() ?: continue
                    val bounded = fitWithin(frame, width, height)
                    if (bounded != null) return bounded
                }
            }
            if (!Thread.currentThread().isInterrupted) {
                val representative = runCatching { retriever.getFrameAtTime() }.getOrNull()
                if (representative != null) {
                    val bounded = fitWithin(representative, width, height)
                    if (bounded != null) return bounded
                }
            }
            if (!Thread.currentThread().isInterrupted) {
                val embedded = runCatching { retriever.embeddedPicture }.getOrNull()
                if (embedded != null && embedded.isNotEmpty()) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(embedded, 0, embedded.size, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        val sample = calculateSampleSize(bounds.outWidth, bounds.outHeight, width, height)
                        val decoded = runCatching {
                            BitmapFactory.decodeByteArray(embedded, 0, embedded.size, BitmapFactory.Options().apply {
                                inSampleSize = sample
                                inPreferredConfig = Bitmap.Config.RGB_565
                                inDither = true
                            })
                        }.getOrNull()
                        if (decoded != null) {
                            val bounded = fitWithin(decoded, width, height)
                            if (bounded != null) return bounded
                        }
                    }
                }
            }
            DiagnosticLog.wThrottled(
                "FileManagerThumbDecode", "video-final-null:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "video decode final result=false ext=${file.extension.lowercase(java.util.Locale.ROOT)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - retrieverStarted}"
            )
            return null
        } catch (error: Exception) {
            retrieverReusable = false
            DiagnosticLog.wThrottled(
                "FileManagerThumbDecode", "video-final-error:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "video decode exception ext=${file.extension.lowercase(java.util.Locale.ROOT)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - retrieverStarted}",
                error = error
            )
            return null
        } catch (error: OutOfMemoryError) {
            retrieverReusable = false
            DiagnosticLog.eThrottled(
                "FileManagerThumbDecode", "video-final-oom:${file.extension.lowercase(java.util.Locale.ROOT)}",
                message = "video decode out-of-memory ext=${file.extension.lowercase(java.util.Locale.ROOT)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - retrieverStarted}",
                error = error
            )
            return null
        } finally {
            if (retrieverReusable) returnVideoRetriever(retriever) else runCatching { retriever.release() }
            runCatching { descriptorOwner?.close() }
            runCatching { randomAccessOwner?.close() }
        }
    }

    /**
     * Take a pooled retriever when one is free, otherwise construct a fresh one. A pooled
     * instance is only reused after a fully successful decode, so a broken extractor is
     * discarded rather than recycled and failing later tiles.
     */
    private fun acquireVideoRetriever(): MediaMetadataRetriever {
        retrieverPool.poll()?.let { return it }
        return try {
            MediaMetadataRetriever()
        } catch (_: Exception) {
            null
        } ?: throw IllegalStateException("MediaMetadataRetriever 构造失败")
    }

    private fun returnVideoRetriever(retriever: MediaMetadataRetriever) {
        if (retrieverPool.size < MAX_RETRIEVERS_IN_POOL) retrieverPool.offer(retriever)
        else runCatching { retriever.release() }
    }
}
