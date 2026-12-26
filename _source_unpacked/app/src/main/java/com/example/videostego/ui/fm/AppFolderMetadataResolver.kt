package com.example.videostego.ui.fm

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Resolves installed app labels and launcher icons for direct child directories
 * inside Android/data, Android/obb, and Android/media, and draws ZArchiver-style
 * vector folder glyphs for parent ("..") and well-known system folders off the main thread.
 */
internal object AppFolderMetadataResolver {

    data class AppFolderInfo(
        val packageName: String,
        val label: String,
        val folderIcon: Bitmap?
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    // A fixed thread pool backed by an unbounded queue can retain one callback closure
    // (and its recycled ViewHolder) for every package folder visited during fast scrolling.
    // Keep both active work and queued work strictly bounded; rejected work is retryable on
    // the next bind because its pending-callback entry is removed below.
    private const val MAX_PENDING_CALLBACKS_PER_KEY = 4
    private val executor = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(48),
        { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "fm-app-folder-meta").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    private val infoCache = LruCache<String, AppFolderInfo>(512)
    private val glyphCache = LruCache<String, Bitmap>(64)
    private val missingPackages = ConcurrentHashMap.newKeySet<String>()
    private val pendingCallbacks = ConcurrentHashMap<String, MutableList<(AppFolderInfo?) -> Unit>>()

    fun isAndroidAppDataChild(file: File): Boolean {
        val name = file.name
        if (name.isEmpty() || name == "." || name == "..") return false
        val parent = file.parentFile ?: return false
        val parentName = parent.name.lowercase(Locale.ROOT)
        if (parentName != "data" && parentName != "obb" && parentName != "media") return false
        val grandParent = parent.parentFile ?: return false
        return grandParent.name.equals("Android", ignoreCase = true)
    }

    private fun cacheKey(packageName: String, folderTint: Int): String = "$packageName|$folderTint"

    fun getCached(packageName: String, folderTint: Int): AppFolderInfo? =
        synchronized(infoCache) { infoCache.get(cacheKey(packageName, folderTint)) }

    fun isKnownMissing(packageName: String): Boolean = missingPackages.contains(packageName)

    fun lightenColor(color: Int, factor: Float = 0.24f): Int {
        val r = (Color.red(color) + (255 - Color.red(color)) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) + (255 - Color.green(color)) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) + (255 - Color.blue(color)) * factor).toInt().coerceIn(0, 255)
        return Color.argb(Color.alpha(color), r, g, b)
    }

    private fun drawBaseFolder(canvas: Canvas, folderTint: Int, paint: Paint) {
        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.FILL
        paint.color = folderTint
        val folder = Path().apply {
            moveTo(10f, 34f)
            lineTo(48f, 34f)
            lineTo(59f, 47f)
            lineTo(118f, 47f)
            lineTo(118f, 105f)
            lineTo(10f, 105f)
            close()
        }
        canvas.drawPath(folder, paint)
        paint.color = lightenColor(folderTint, 0.28f)
        canvas.drawRoundRect(10f, 42f, 118f, 58f, 8f, 8f, paint)
    }

    /** ZArchiver-style parent directory icon: folder with a crisp upward arrow. */
    fun createParentFolderBitmap(folderTint: Int): Bitmap {
        val key = "parent|$folderTint"
        synchronized(glyphCache) { glyphCache.get(key) }?.let { return it }
        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        drawBaseFolder(canvas, folderTint, paint)

        paint.color = Color.argb(235, 255, 255, 255)
        paint.style = Paint.Style.FILL
        val arrow = Path().apply {
            moveTo(64f, 54f)
            lineTo(88f, 78f)
            lineTo(74f, 78f)
            lineTo(74f, 98f)
            lineTo(54f, 98f)
            lineTo(54f, 78f)
            lineTo(40f, 78f)
            close()
        }
        canvas.drawPath(arrow, paint)
        synchronized(glyphCache) { glyphCache.put(key, bitmap) }
        return bitmap
    }

    /** Returns a semantic vector-badged folder icon for well-known Android directories, or null. */
    fun createSystemFolderBitmap(folderName: String, folderTint: Int): Bitmap? {
        val tag = when (folderName.lowercase(Locale.ROOT)) {
            "android" -> "android"
            "dcim", "camera" -> "camera"
            "download", "downloads" -> "download"
            "pictures", "screenshots", "photos" -> "picture"
            "movies", "video", "videos" -> "movie"
            "music", "audio", "podcasts", "audiobooks", "alarms", "notifications", "ringtones" -> "music"
            "documents", "books", "ebook" -> "doc"
            "bluetooth" -> "bt"
            "recordings", "soundrecorder" -> "mic"
            else -> return null
        }
        val key = "sys|$tag|$folderTint"
        synchronized(glyphCache) { glyphCache.get(key) }?.let { return it }

        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        drawBaseFolder(canvas, folderTint, paint)

        // Subtle right-bottom glyph badge matching ZArchiver's visual language
        paint.color = Color.argb(225, 255, 255, 255)
        paint.style = Paint.Style.FILL
        when (tag) {
            "android" -> {
                // Stylized Android dome head
                val head = RectF(64f, 66f, 102f, 98f)
                canvas.drawArc(head, 180f, 180f, true, paint)
                paint.strokeWidth = 3.5f
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                canvas.drawLine(72f, 68f, 66f, 59f, paint)
                canvas.drawLine(94f, 68f, 100f, 59f, paint)
                paint.style = Paint.Style.FILL
                paint.color = folderTint
                canvas.drawCircle(76f, 75f, 2.8f, paint)
                canvas.drawCircle(90f, 75f, 2.8f, paint)
                paint.color = Color.argb(225, 255, 255, 255)
                canvas.drawRoundRect(64f, 84f, 102f, 97f, 3f, 3f, paint)
            }
            "download" -> {
                val arrow = Path().apply {
                    moveTo(83f, 98f)
                    lineTo(65f, 79f)
                    lineTo(76f, 79f)
                    lineTo(76f, 62f)
                    lineTo(90f, 62f)
                    lineTo(90f, 79f)
                    lineTo(101f, 79f)
                    close()
                }
                canvas.drawPath(arrow, paint)
            }
            "camera" -> {
                canvas.drawRoundRect(62f, 69f, 104f, 96f, 6f, 6f, paint)
                canvas.drawRoundRect(74f, 63f, 92f, 72f, 4f, 4f, paint)
                paint.color = folderTint
                canvas.drawCircle(83f, 82.5f, 8f, paint)
                paint.color = Color.argb(225, 255, 255, 255)
                canvas.drawCircle(83f, 82.5f, 4f, paint)
            }
            "picture" -> {
                canvas.drawRoundRect(62f, 64f, 104f, 96f, 5f, 5f, paint)
                paint.color = folderTint
                val mountain = Path().apply {
                    moveTo(67f, 91f)
                    lineTo(78f, 77f)
                    lineTo(86f, 86f)
                    lineTo(92f, 79f)
                    lineTo(99f, 91f)
                    close()
                }
                canvas.drawPath(mountain, paint)
                canvas.drawCircle(73f, 72f, 3.2f, paint)
            }
            "movie" -> {
                canvas.drawRoundRect(62f, 65f, 104f, 96f, 5f, 5f, paint)
                paint.color = folderTint
                val play = Path().apply {
                    moveTo(78f, 72f)
                    lineTo(93f, 80.5f)
                    lineTo(78f, 89f)
                    close()
                }
                canvas.drawPath(play, paint)
            }
            "music" -> {
                canvas.drawCircle(74f, 90f, 7f, paint)
                canvas.drawCircle(95f, 86f, 7f, paint)
                canvas.drawRect(78f, 64f, 83f, 90f, paint)
                canvas.drawRect(99f, 60f, 104f, 86f, paint)
                canvas.drawRect(78f, 60f, 104f, 67f, paint)
            }
            "doc" -> {
                canvas.drawRoundRect(66f, 62f, 100f, 98f, 4f, 4f, paint)
                paint.color = folderTint
                canvas.drawRect(72f, 71f, 94f, 74.5f, paint)
                canvas.drawRect(72f, 79f, 94f, 82.5f, paint)
                canvas.drawRect(72f, 87f, 88f, 90.5f, paint)
            }
            "bt" -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 4.2f
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                val p = Path().apply {
                    moveTo(74f, 72f)
                    lineTo(92f, 88f)
                    lineTo(82f, 97f)
                    lineTo(82f, 63f)
                    lineTo(92f, 72f)
                    lineTo(74f, 88f)
                }
                canvas.drawPath(p, paint)
            }
            "mic" -> {
                canvas.drawRoundRect(76f, 62f, 90f, 84f, 7f, 7f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3.6f
                paint.strokeCap = Paint.Cap.ROUND
                canvas.drawArc(RectF(70f, 68f, 96f, 90f), 0f, 180f, false, paint)
                canvas.drawLine(83f, 90f, 83f, 98f, paint)
                canvas.drawLine(75f, 98f, 91f, 98f, paint)
            }
        }
        synchronized(glyphCache) { glyphCache.put(key, bitmap) }
        return bitmap
    }

    fun scheduleResolve(
        context: Context,
        packageName: String,
        folderTint: Int,
        onResolved: (AppFolderInfo?) -> Unit
    ) {
        val key = cacheKey(packageName, folderTint)
        getCached(packageName, folderTint)?.let {
            onResolved(it)
            return
        }
        if (missingPackages.contains(packageName)) {
            onResolved(null)
            return
        }

        val shouldStart: Boolean
        synchronized(pendingCallbacks) {
            val list = pendingCallbacks[key]
            if (list != null) {
                // Rebinding the same package row must not retain an unlimited chain of
                // callbacks that capture holders which have already been recycled.
                if (list.size >= MAX_PENDING_CALLBACKS_PER_KEY) list.removeAt(0)
                list.add(onResolved)
                shouldStart = false
            } else {
                pendingCallbacks[key] = mutableListOf(onResolved)
                shouldStart = true
            }
        }
        if (!shouldStart) return

        val appContext = context.applicationContext
        try {
            executor.execute {
                val resolved = resolveSync(appContext, packageName, folderTint)
                if (resolved != null) {
                    synchronized(infoCache) { infoCache.put(key, resolved) }
                } else {
                    missingPackages.add(packageName)
                }
                val callbacks: List<(AppFolderInfo?) -> Unit>
                synchronized(pendingCallbacks) {
                    callbacks = pendingCallbacks.remove(key).orEmpty()
                }
                if (callbacks.isNotEmpty()) {
                    mainHandler.post {
                        for (cb in callbacks) cb(resolved)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Do not leave a permanently pending key after saturation. The fallback folder
            // icon remains visible; a later bind may retry once the bounded queue drains.
            synchronized(pendingCallbacks) { pendingCallbacks.remove(key) }
        }
    }

    private fun resolveSync(context: Context, packageName: String, folderTint: Int): AppFolderInfo? {
        return try {
            val pm = context.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            val label = runCatching { pm.getApplicationLabel(appInfo)?.toString()?.trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: packageName
            val iconDrawable = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
            val badgedIcon = createBadgedFolderBitmap(folderTint, iconDrawable)
            AppFolderInfo(packageName = packageName, label = label, folderIcon = badgedIcon)
        } catch (_: Throwable) {
            null
        }
    }

    private fun createBadgedFolderBitmap(folderTint: Int, appIcon: Drawable?): Bitmap {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        drawBaseFolder(canvas, folderTint, paint)

        if (appIcon != null) {
            val badgeRect = RectF(58f, 53f, 106f, 101f)
            val backingRect = RectF(badgeRect.left - 3f, badgeRect.top - 3f, badgeRect.right + 3f, badgeRect.bottom + 3f)
            paint.color = Color.argb(240, 255, 255, 255)
            canvas.drawRoundRect(backingRect, 11f, 11f, paint)

            val clipPath = Path().apply { addRoundRect(badgeRect, 9f, 9f, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)
            val renderedIcon = drawableToBitmap(appIcon, badgeRect.width().toInt().coerceAtLeast(1))
            canvas.drawBitmap(renderedIcon, null, badgeRect, paint)
            canvas.restore()
        }
        return bitmap
    }

    private fun drawableToBitmap(drawable: Drawable, targetSize: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return drawable.bitmap
        }
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: targetSize
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: targetSize
        val bmp = Bitmap.createBitmap(w.coerceAtMost(256), h.coerceAtMost(256), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawable.setBounds(0, 0, c.width, c.height)
        drawable.draw(c)
        return bmp
    }
}
