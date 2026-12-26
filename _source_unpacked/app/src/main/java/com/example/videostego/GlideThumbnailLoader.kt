package com.example.videostego

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import java.io.File
import java.util.WeakHashMap

/** Shared thumbnail pipeline for filesystem paths and SAF content URIs. */
internal object GlideThumbnailLoader {
    // RecyclerView may bind the same visible row repeatedly while scrolling or applying
    // payload updates. Keep one request identity per ImageView so identical binds do not
    // cancel and restart an in-flight Glide request. Weak keys avoid retaining recycled rows.
    private val activeRequests = WeakHashMap<ImageView, String>()
    private val requestLock = Any()

    fun load(
        imageView: ImageView,
        source: Any,
        signature: String,
        width: Int,
        height: Int,
        placeholder: Bitmap?,
        centerCrop: Boolean,
        onLoadFailed: (() -> Unit)? = null
    ) {
        val sourceIdentity = when (source) {
            is File -> source.absolutePath
            is Uri -> source.toString()
            else -> source.toString()
        }
        val requestIdentity = "$sourceIdentity|$signature|${width}x$height|${if (centerCrop) 1 else 0}|${placeholder?.width ?: 0}x${placeholder?.height ?: 0}"
        synchronized(requestLock) {
            if (activeRequests[imageView] == requestIdentity) return
            activeRequests[imageView] = requestIdentity
        }

        try {
            var request = Glide.with(imageView)
                .load(source)
                // Directory enumeration takes precedence; thumbnails fill in after the
                // current folder snapshot is ready instead of competing for storage I/O.
                .priority(Priority.LOW)
                .signature(ObjectKey(signature))
                .override(width, height)
                // Quick Win (优化方案 Phase 0): DiskCacheStrategy.ALL 缓存原始数据 + 变换后结果。
                // 缩略图反复滚动时直接命中磁盘缓存，不再重新解码视频帧/图片，命中率显著提升。
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .dontAnimate()
            if (placeholder != null) {
                val fallback = BitmapDrawable(imageView.resources, placeholder)
                request = request.placeholder(fallback).error(fallback)
            }
            if (centerCrop) request.centerCrop() else request.fitCenter()
            request.listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Drawable>,
                    isFirstResource: Boolean
                ): Boolean {
                    // Preserve the decoder/provider cause in logcat. This distinguishes an
                    // unsupported/corrupt source from a lifecycle or scheduling problem.
                    val sourceLabel = sourceExtension(model)
                    if (e != null) {
                        val causes = e.rootCauses.take(3).joinToString(" | ") { cause ->
                            "${cause.javaClass.simpleName}: ${cause.message.orEmpty()}"
                        }
                        DiagnosticLog.wThrottled(
                            "FileManagerGlide", "load-failed:$sourceLabel",
                            message = "thumbnail load failed ext=$sourceLabel message=${e.message.orEmpty()} roots=$causes"
                        )
                    } else {
                        DiagnosticLog.wThrottled(
                            "FileManagerGlide", "load-failed:$sourceLabel",
                            message = "thumbnail load failed ext=$sourceLabel without GlideException"
                        )
                    }
                    synchronized(requestLock) {
                        if (activeRequests[imageView] == requestIdentity) {
                            activeRequests.remove(imageView)
                        }
                    }
                    onLoadFailed?.invoke()
                    return false
                }

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean
                ): Boolean {
                    val sourceLabel = sourceExtension(model)
                    val bitmap = (resource as? BitmapDrawable)?.bitmap
                    DiagnosticLog.dThrottled(
                        "FileManagerThumb", "glide-ready:$sourceLabel",
                        message = "Glide thumbnail ready ext=$sourceLabel dataSource=$dataSource " +
                            "size=${bitmap?.width ?: -1}x${bitmap?.height ?: -1} first=$isFirstResource"
                    )
                    return false
                }
            })
            request.into(imageView)
        } catch (error: Exception) {
            // Glide can reject a request when a row is detached while its Activity is
            // tearing down. Do not leave a stale identity in the weak request map: that
            // would make a later valid bind look like an already-running request and
            // suppress both Glide and the SDK fallback.
            synchronized(requestLock) {
                if (activeRequests[imageView] == requestIdentity) {
                    activeRequests.remove(imageView)
                }
            }
            DiagnosticLog.wThrottled(
                "FileManagerGlide", "request-start-failed:${sourceExtension(source)}",
                message = "thumbnail request could not start ext=${sourceExtension(source)} type=${error.javaClass.simpleName}",
                error = error
            )
            onLoadFailed?.invoke()
        }
    }

    private fun sourceExtension(model: Any?): String = when (model) {
        is File -> model.extension.lowercase(java.util.Locale.ROOT).ifBlank { "unknown" }
        is Uri -> model.lastPathSegment.orEmpty().substringAfterLast('.', "unknown")
            .lowercase(java.util.Locale.ROOT).takeIf { extension ->
                extension.length in 1..12 && extension.all { it in 'a'..'z' || it in '0'..'9' }
            } ?: "unknown"
        else -> model?.javaClass?.simpleName.orEmpty().ifBlank { "unknown" }
    }

    fun clear(imageView: ImageView) {
        synchronized(requestLock) { activeRequests.remove(imageView) }
        runCatching { Glide.with(imageView).clear(imageView) }
    }

    fun isSupportedSource(source: Any): Boolean = source is File || source is Uri
}
