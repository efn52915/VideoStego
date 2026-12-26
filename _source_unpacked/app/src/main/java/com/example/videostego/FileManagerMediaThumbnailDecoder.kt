package com.example.videostego

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.File

/** Isolated bounded decoders for media types that need Android platform renderers. */
internal object FileManagerMediaThumbnailDecoder {
    fun decodePdf(file: File): Bitmap? {
        if (Build.VERSION.SDK_INT < 21 || !file.isFile) return null
        var renderedBitmap: Bitmap? = null
        return try {
            android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                android.graphics.pdf.PdfRenderer(descriptor).use { renderer ->
                    if (renderer.pageCount <= 0) {
                        DiagnosticLog.wThrottled(
                            "FileManagerThumbDecode", "pdf-empty",
                            message = "PDF thumbnail unavailable: document has no renderable pages"
                        )
                        return null
                    }
                    renderer.openPage(0).use { page ->
                        if (Thread.currentThread().isInterrupted) return null
                        val maxSide = 360
                        val scale = minOf(maxSide.toFloat() / page.width.coerceAtLeast(1), maxSide.toFloat() / page.height.coerceAtLeast(1))
                        val width = (page.width * scale).toInt().coerceAtLeast(1)
                        val height = (page.height * scale).toInt().coerceAtLeast(1)
                        renderedBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        page.render(renderedBitmap!!, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        if (Thread.currentThread().isInterrupted) {
                            renderedBitmap?.recycle()
                            renderedBitmap = null
                        }
                        renderedBitmap
                    }
                }
            }
        } catch (error: Exception) {
            renderedBitmap?.let { if (!it.isRecycled) it.recycle() }
            DiagnosticLog.wThrottled(
                "FileManagerThumbDecode", "pdf-error",
                message = "PDF thumbnail rendering failed type=${error.javaClass.simpleName}", error = error
            )
            null
        } catch (error: OutOfMemoryError) {
            renderedBitmap?.let { if (!it.isRecycled) it.recycle() }
            DiagnosticLog.eThrottled(
                "FileManagerThumbDecode", "pdf-oom",
                message = "PDF thumbnail rendering exhausted memory", error = error
            )
            null
        }
    }

    fun decodeAudioArtwork(file: File): Bitmap? {
        val retriever = android.media.MediaMetadataRetriever()
        var decodedBitmap: Bitmap? = null
        return try {
            if (Thread.currentThread().isInterrupted || !file.isFile) return null
            retriever.setDataSource(file.absolutePath)
            val data = retriever.embeddedPicture ?: run {
                DiagnosticLog.dThrottled(
                    "FileManagerThumbDecode", "audio-no-artwork",
                    message = "audio thumbnail unavailable: embedded artwork absent"
                )
                return null
            }
            // Embedded album art can be a multi-megabyte cover image. Decode its bounds
            // first and sample before allocation so scrolling through music folders cannot
            // inflate the heap with full-resolution artwork.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (Thread.currentThread().isInterrupted ||
                !ThumbnailDecodePolicy.isSafeAudioArtworkPayload(data.size, bounds.outWidth, bounds.outHeight)
            ) {
                DiagnosticLog.wThrottled(
                    "FileManagerThumbDecode", "audio-artwork-limit",
                    message = "audio artwork rejected by payload/dimension safety limits bytes=${data.size}"
                )
                return null
            }
            val targetSide = 360
            val sample = ThumbnailSampling.calculateSampleSize(
                bounds.outWidth, bounds.outHeight, targetSide, targetSide
            ).coerceAtLeast(1)
            decodedBitmap = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
                inDither = true
            }) ?: run {
                DiagnosticLog.wThrottled(
                    "FileManagerThumbDecode", "audio-decode-null",
                    message = "audio artwork decode returned null"
                )
                return null
            }
            if (Thread.currentThread().isInterrupted) return null
            val source = decodedBitmap ?: return null
            val scale = minOf(targetSide.toFloat() / source.width, targetSide.toFloat() / source.height, 1f)
            if (scale >= 1f) {
                decodedBitmap = null
                source
            } else {
                val scaled = Bitmap.createScaledBitmap(
                    source,
                    (source.width * scale).toInt().coerceAtLeast(1),
                    (source.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== source && !source.isRecycled) source.recycle()
                decodedBitmap = null
                scaled
            }
        } catch (error: Exception) {
            DiagnosticLog.wThrottled(
                "FileManagerThumbDecode", "audio-error",
                message = "audio artwork decoding failed type=${error.javaClass.simpleName}", error = error
            )
            null
        } catch (error: OutOfMemoryError) {
            DiagnosticLog.eThrottled(
                "FileManagerThumbDecode", "audio-oom",
                message = "audio artwork decoding exhausted memory", error = error
            )
            null
        } finally {
            decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
            runCatching { retriever.release() }
        }
    }

}
