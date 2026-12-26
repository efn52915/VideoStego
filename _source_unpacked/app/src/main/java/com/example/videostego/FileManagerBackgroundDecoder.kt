package com.example.videostego

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri

/** Bounds user-selected background images before pixel allocation. */
internal object FileManagerBackgroundDecoder {
    private const val MAX_DIMENSION = 2048
    private const val MAX_PIXELS = 4_194_304L

    fun decode(resolver: ContentResolver, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsInput = resolver.openInputStream(uri) ?: return null
        boundsInput.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (true) {
            val width = bounds.outWidth.toLong() / sample
            val height = bounds.outHeight.toLong() / sample
            if (width <= MAX_DIMENSION && height <= MAX_DIMENSION && width * height <= MAX_PIXELS) break
            if (sample >= (1 shl 29)) break
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }
}
