package com.example.videostego

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatImageView
import androidx.media3.common.C
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import com.example.videostego.ui.fm.FmDialogFactory
import com.example.videostego.ui.fm.ZArchiverTheme
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Internal, theme-aware viewer for common media and text formats.
 * Video playback uses the app-owned Media3 playback layer backed by Android device codecs;
 * codec and container availability remains device-dependent.
 */
@OptIn(UnstableApi::class)
class MediaViewerActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_PATH = "com.example.videostego.extra.MEDIA_PATH"
        private const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    }

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "internal-media-viewer").apply { isDaemon = true }
    }
    private lateinit var root: LinearLayout
    private lateinit var body: FrameLayout
    private val palette by lazy { ZArchiverTheme.current(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var videoEngine: ProfessionalVideoEngine? = null
    private var videoProgressTask: Runnable? = null
    private var pipControls: View? = null

    override fun onPictureInPictureModeChanged(inPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPictureMode, newConfig)
        if (::root.isInitialized && root.childCount > 0) root.getChildAt(0).visibility = if (inPictureInPictureMode) View.GONE else View.VISIBLE
        pipControls?.visibility = if (inPictureInPictureMode) View.GONE else View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val file = runCatching { File(path).canonicalFile }.getOrNull()
        if (file == null || !file.isFile || !file.canRead()) {
            finish()
            return
        }
        buildShell(file)
        when (file.extension.lowercase()) {
            in FileManagerFileTypeIndex.IMAGE_FILE_EXTENSIONS -> showImage(file)
            in FileManagerFileTypeIndex.VIDEO_FILE_EXTENSIONS -> showVideo(file)
            "pdf" -> showPdf(file)
            in FileManagerFileTypeIndex.ZIP_PREVIEW_TEXT_EXTENSIONS -> showText(file)
            else -> showUnsupported(file)
        }
    }

    private fun buildShell(file: File) {
        val onToolbar = ZArchiverTheme.ensureReadableOn(palette.toolbarOnColor, palette.toolbar)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.canvas)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 12), 0,
                FmDialogFactory.dp(this@MediaViewerActivity, 12), 0)
            setBackgroundColor(palette.toolbar)
        }
        val back = TextView(this).apply {
            text = "‹"
            textSize = 34f
            gravity = Gravity.CENTER
            setTextColor(onToolbar)
            setOnClickListener { finish() }
            contentDescription = "返回"
        }
        val heading = TextView(this).apply {
            text = file.name
            textSize = 16f
            maxLines = 3
            isSingleLine = false
            ellipsize = null
            setTextColor(onToolbar)
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 12), 0, 0, 0)
        }
        bar.addView(back, LinearLayout.LayoutParams(FmDialogFactory.dp(this, 42), FmDialogFactory.dp(this, 56)))
        bar.addView(heading, LinearLayout.LayoutParams(0, FmDialogFactory.dp(this, 56), 1f))
        root.addView(bar)
        body = FrameLayout(this).apply { setBackgroundColor(palette.canvas) }
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        ZArchiverTheme.applySystemBars(this, palette)
    }

    private fun showImage(file: File) {
        val status = TextView(this).apply {
            text = "正在解码图片…"
            gravity = Gravity.CENTER
            setTextColor(palette.muted)
        }
        body.addView(status, FrameLayout.LayoutParams(-1, -1))
        io.execute {
            val bitmap = runCatching { decodeBoundedBitmap(file) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    bitmap?.recycle()
                    return@runOnUiThread
                }
                body.removeAllViews()
                if (bitmap == null) {
                    showMessage("图片无法解码。该格式可能不受当前 Android 设备支持，或文件已损坏。")
                    return@runOnUiThread
                }
                val image = ZoomImageView(this).apply {
                    setImageBitmap(bitmap)
                    contentDescription = file.name
                }
                body.addView(image, FrameLayout.LayoutParams(-1, -1))
            }
        }
    }

    private fun decodeBoundedBitmap(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        var sample = 1
        val maxPixels = getSharedPreferences("professional_file_manager", MODE_PRIVATE)
            .getInt("media_image_max_mp", 18).coerceIn(8, 24) * 1_000_000L
        while (bounds.outWidth / sample > 4096 || bounds.outHeight / sample > 4096 ||
            pixels / (sample.toLong() * sample.toLong()) > maxPixels) {
            sample *= 2
        }
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample.coerceAtLeast(1)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        )
    }

    private fun showVideo(file: File) {
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        val stage = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val surface = android.view.SurfaceView(this).apply { setZOrderMediaOverlay(false) }
        stage.addView(surface, FrameLayout.LayoutParams(-1, -1))

        val subtitle = SubtitleView(this).apply {
            setApplyEmbeddedStyles(true)
            setApplyEmbeddedFontSizes(true)
            setBottomPaddingFraction(0.08f)
            contentDescription = "视频字幕"
        }
        stage.addView(subtitle, FrameLayout.LayoutParams(-1, -1))
        shell.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 12), FmDialogFactory.dp(this@MediaViewerActivity, 8),
                FmDialogFactory.dp(this@MediaViewerActivity, 12), FmDialogFactory.dp(this@MediaViewerActivity, 10))
            setBackgroundColor(palette.surface)
        }
        val seek = SeekBar(this).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(palette.accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(palette.accent)
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun controlButton(label: String): TextView = TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ZArchiverTheme.ensureReadableOn(palette.ink, palette.surface))
            background = ZArchiverTheme.panel(palette.canvas, 10f)
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 6), FmDialogFactory.dp(this@MediaViewerActivity, 8),
                FmDialogFactory.dp(this@MediaViewerActivity, 6), FmDialogFactory.dp(this@MediaViewerActivity, 8))
        }
        val playButton = controlButton("暂停")
        val backButton = controlButton("−10s")
        val forwardButton = controlButton("+10s")
        val speedButton = controlButton("1.0×")
        val subtitleButton = controlButton("字幕开启")
        val trackButton = controlButton("轨道")
        val timeLabel = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 12f
            setTextColor(palette.muted)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 8), 0, 0, 0)
        }
        listOf(playButton, backButton, forwardButton, speedButton, subtitleButton, trackButton).forEachIndexed { index, view ->
            val width = when (index) { 0 -> 52; 1, 2 -> 42; 3 -> 48; 4 -> 58; else -> 42 }
            actionRow.addView(view, LinearLayout.LayoutParams(FmDialogFactory.dp(this, width), FmDialogFactory.dp(this, 40)).apply {
                marginEnd = FmDialogFactory.dp(this@MediaViewerActivity, 4)
            })
        }
        controls.addView(timeLabel, LinearLayout.LayoutParams(-1, -2))
        controls.addView(seek, LinearLayout.LayoutParams(-1, FmDialogFactory.dp(this, 30)))
        controls.addView(actionRow, LinearLayout.LayoutParams(-1, -2))
        val status = TextView(this).apply {
            text = "正在初始化播放引擎"
            textSize = 11f
            setTextColor(palette.muted)
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 4), FmDialogFactory.dp(this@MediaViewerActivity, 4), 0, 0)
        }
        val decoderInfo = TextView(this).apply {
            text = "等待设备解码器信息…"
            textSize = 10f
            setTextColor(palette.muted)
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 4), 0, 0, 0)
        }
        var pipAspectRatio = android.util.Rational(16, 9)
        val pipButton = controlButton("画中画")
        controls.addView(pipButton, LinearLayout.LayoutParams(-1, FmDialogFactory.dp(this, 36)))
        pipButton.setOnClickListener {
            if (android.os.Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                runCatching {
                    val params = android.app.PictureInPictureParams.Builder()
                        .setAspectRatio(pipAspectRatio)
                        .build()
                    if (!enterPictureInPictureMode(params)) throw IllegalStateException("系统拒绝进入画中画")
                }.onFailure { android.widget.Toast.makeText(this, it.message ?: "无法进入画中画", android.widget.Toast.LENGTH_SHORT).show() }
            } else android.widget.Toast.makeText(this, "设备不支持画中画", android.widget.Toast.LENGTH_SHORT).show()
        }
        pipButton.visibility = if (android.os.Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) View.VISIBLE else View.GONE
        pipControls = controls
        val infoButton = controlButton("媒体信息")
        controls.addView(infoButton, LinearLayout.LayoutParams(-1, FmDialogFactory.dp(this, 36)))
        val queueButton = controlButton("同目录播放列表")
        controls.addView(queueButton, LinearLayout.LayoutParams(-1, FmDialogFactory.dp(this, 36)))
        val repeatButton = controlButton("播放模式：顺序")
        controls.addView(repeatButton, LinearLayout.LayoutParams(-1, FmDialogFactory.dp(this, 36)))
        repeatButton.setOnClickListener {
            val mode = videoEngine?.cycleRepeatMode() ?: return@setOnClickListener
            repeatButton.text = "播放模式：$mode"
        }
        var queueLoaded = false
        var queueLoading = false
        val queuePrefs = getSharedPreferences("video_queue", MODE_PRIVATE)
        fun saveQueue(files: List<File>) {
            val paths = org.json.JSONArray()
            files.take(500).forEach { paths.put(it.absolutePath) }
            queuePrefs.edit().putString("paths", paths.toString()).apply()
        }
        // Restore only a queue containing the file explicitly opened by the user.
        // Missing or unreadable files are skipped; never substitute another file.
        val savedPaths = queuePrefs.getString("paths", null)
        if (savedPaths != null) {
            queueLoading = true
            io.execute {
                val restored = runCatching {
                    val array = org.json.JSONArray(savedPaths)
                    (0 until minOf(array.length(), 500)).map { File(array.getString(it)) }
                        .filter { it.isFile && it.canRead() }
                }.getOrDefault(emptyList())
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    queueLoading = false
                    if (restored.any { it.absolutePath == file.absolutePath }) {
                        videoEngine?.setLocalQueue(restored, file)
                        queueLoaded = true
                        queueButton.text = "播放列表 · ${restored.size} 项"
                    }
                }
            }
        }
        fun showQueue() {
            val engine = videoEngine ?: return
            val names = engine.queueTitles()
            if (names.isEmpty()) return
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("同目录视频 · ${names.size} 项")
                .setSingleChoiceItems(names.toTypedArray(), engine.queueIndex()) { dialog, which ->
                    engine.jumpToQueueItem(which)
                    dialog.dismiss()
                }
                .setNegativeButton("关闭", null).show().also { FmDialogFactory.applyTheme(it, this@MediaViewerActivity) }
        }
        queueButton.setOnClickListener {
            if (queueLoaded) {
                showQueue()
            } else if (!queueLoading) {
                queueLoading = true
                queueButton.text = "正在读取视频列表…"
                io.execute {
                    val files = runCatching {
                        file.parentFile?.listFiles()?.filter {
                            it.isFile && it.canRead() && it.extension.lowercase() in FileManagerFileTypeIndex.VIDEO_FILE_EXTENSIONS
                        }?.sortedBy { it.name.lowercase() }.orEmpty()
                    }.getOrDefault(emptyList())
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        queueLoading = false
                        queueButton.text = "同目录播放列表"
                        if (files.any { it.absolutePath == file.absolutePath }) {
                            videoEngine?.setLocalQueue(files, file)
                            queueLoaded = true
                            saveQueue(files)
                            queueButton.text = "播放列表 · ${files.size} 项"
                            showQueue()
                        } else {
                            android.widget.Toast.makeText(this, "无法读取同目录视频列表", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        controls.addView(status)
        controls.addView(decoderInfo)
        shell.addView(controls, LinearLayout.LayoutParams(-1, -2))
        body.addView(shell, FrameLayout.LayoutParams(-1, -1))

        var videoWidth = 0
        var videoHeight = 0
        stage.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0 && videoWidth > 0 && videoHeight > 0 &&
                (w != oldRight - oldLeft || h != oldBottom - oldTop)) {
                val ratio = videoWidth.toFloat() / videoHeight.toFloat()
                val fittedW = min(w.toFloat(), h * ratio).toInt().coerceAtLeast(1)
                val fittedH = min(h.toFloat(), w / ratio).toInt().coerceAtLeast(1)
                surface.layoutParams = FrameLayout.LayoutParams(fittedW, fittedH, Gravity.CENTER)
            }
        }
        var durationMs = 0
        var dragging = false
        var subtitlesEnabled = true
        val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        var speedIndex = getSharedPreferences("video_player_settings", MODE_PRIVATE)
            .getFloat("playback_speed", 1.0f).let { value -> speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - value) } ?: 2 }
        speedButton.text = "${speeds[speedIndex]}×"

        videoEngine = ProfessionalVideoEngine(this, file, surface, object : ProfessionalVideoEngine.Listener {
            override fun onPrepared(durationMsValue: Int, width: Int, height: Int) {
                videoWidth = width
                videoHeight = height
                if (width > 0 && height > 0) {
                    val rawRatio = width.toFloat() / height.toFloat()
                    val clampedRatio = rawRatio.coerceIn(1f / 2.39f, 2.39f)
                    pipAspectRatio = android.util.Rational((clampedRatio * 1000f).toInt().coerceAtLeast(1), 1000)
                }
                durationMs = durationMsValue.coerceAtLeast(0)
                seek.max = durationMs.coerceAtLeast(1)
                status.text = "已就绪 · ${width}×${height} · Media3 / 设备解码器"
                timeLabel.text = "${formatMediaTime(0)} / ${formatMediaTime(durationMs)}"
                if (width > 0 && height > 0) {
                    stage.post {
                        val availableWidth = stage.width.coerceAtLeast(1)
                        val availableHeight = stage.height.coerceAtLeast(1)
                        val ratio = width.toFloat() / height.toFloat()
                        var fittedWidth = availableWidth
                        var fittedHeight = (fittedWidth / ratio).toInt().coerceAtLeast(1)
                        if (fittedHeight > availableHeight) {
                            fittedHeight = availableHeight
                            fittedWidth = (fittedHeight * ratio).toInt().coerceAtLeast(1)
                        }
                        surface.layoutParams = FrameLayout.LayoutParams(fittedWidth, fittedHeight, Gravity.CENTER)
                    }
                }
            }

            override fun onProgress(positionMs: Int, durationMsValue: Int) {
                if (durationMsValue > 0) durationMs = durationMsValue
                if (!dragging && durationMs > 0) seek.progress = positionMs.coerceIn(0, durationMs)
                timeLabel.text = "${formatMediaTime(positionMs)} / ${formatMediaTime(durationMs)}"
            }

            override fun onStateChanged(state: String) {
                status.text = state
                playButton.text = if (videoEngine?.isPlaying() == true) "暂停" else "播放"
            }

            override fun onError(message: String) {
                status.text = message
                subtitle.setCues(emptyList())
            }

            override fun onCompleted() {
                playButton.text = "重播"
            }

            override fun onCues(cues: List<Cue>) {
                subtitle.setCues(if (subtitlesEnabled) cues else emptyList())
            }

            override fun onDecoderInfo(message: String) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) decoderInfo.text = message
                }
            }
        })
        repeatButton.text = "播放模式：${videoEngine?.repeatModeLabel() ?: "顺序"}"
        videoEngine?.currentSpeed()?.let { current ->
            speedIndex = speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - current) } ?: 2
            speedButton.text = "${speeds[speedIndex]}×"
        }
        infoButton.setOnClickListener {
            showVideoInfo(file, videoWidth, videoHeight, durationMs, videoEngine?.currentSpeed() ?: 1.0f)
        }

        // Drag horizontally to seek; vertically on the left for brightness, right for volume.
        var downX = 0f
        var downY = 0f
        var initialPosition = 0
        var initialBrightness = 0f
        var initialVolume = 0
        var gestureAxis = 0
        val audio = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        stage.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y; initialPosition = seek.progress
                    val brightness = window.attributes.screenBrightness
                    initialBrightness = if (brightness >= 0f) brightness else 0.5f
                    initialVolume = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                    gestureAxis = 0
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX; val dy = event.y - downY
                    val threshold = 12f * resources.displayMetrics.density
                    if (gestureAxis == 0 && maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) > threshold)
                        gestureAxis = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) 1 else 2
                    if (gestureAxis == 1 && durationMs > 0) {
                        val target = (initialPosition + dx / view.width.coerceAtLeast(1) * durationMs).toInt().coerceIn(0, durationMs)
                        seek.progress = target
                        timeLabel.text = "${formatMediaTime(target)} / ${formatMediaTime(durationMs)}"
                        dragging = true
                    } else if (gestureAxis == 2) {
                        val delta = -dy / view.height.coerceAtLeast(1)
                        if (downX < view.width / 2f) {
                            val value = (initialBrightness + delta).coerceIn(0.01f, 1f)
                            window.attributes = window.attributes.apply { screenBrightness = value }
                            status.text = "亮度 ${(value * 100).toInt()}%"
                        } else {
                            val maxVolume = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                            val value = (initialVolume + delta * maxVolume).toInt().coerceIn(0, maxVolume)
                            runCatching { audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, value, 0) }
                            status.text = "音量 $value / $maxVolume"
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (gestureAxis == 1 && event.actionMasked == MotionEvent.ACTION_UP) videoEngine?.seekTo(seek.progress)
                    dragging = false
                    if (gestureAxis == 0 && event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                    gestureAxis = 0
                    true
                }
                else -> true
            }
        }
        playButton.setOnClickListener {
            val engine = videoEngine ?: return@setOnClickListener
            if (engine.isPlaying()) engine.pause() else {
                if (durationMs > 0 && seek.progress >= durationMs) engine.seekTo(0)
                engine.play()
            }
            playButton.text = if (engine.isPlaying()) "暂停" else "播放"
        }
        backButton.setOnClickListener { videoEngine?.let { engine -> engine.seekTo((seek.progress - 10_000).coerceAtLeast(0)) } }
        forwardButton.setOnClickListener { videoEngine?.let { engine -> engine.seekTo((seek.progress + 10_000).coerceAtMost(durationMs)) } }
        speedButton.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val value = speeds[speedIndex]
            videoEngine?.setSpeed(value)
            speedButton.text = "${value}×"
        }
        subtitleButton.setOnClickListener {
            subtitlesEnabled = !subtitlesEnabled
            subtitleButton.text = if (subtitlesEnabled) "字幕开启" else "字幕关闭"
            videoEngine?.setSubtitlesEnabled(subtitlesEnabled)
            if (!subtitlesEnabled) subtitle.setCues(emptyList())
        }
        trackButton.setOnClickListener {
            val engine = videoEngine ?: return@setOnClickListener
            val tracks = engine.availableTrackOptions()
            val actions = ArrayList<() -> Unit>()
            val labels = ArrayList<String>()
            listOf(
                C.TRACK_TYPE_VIDEO to "视频轨道：自动选择",
                C.TRACK_TYPE_AUDIO to "音频轨道：自动选择",
                C.TRACK_TYPE_TEXT to "字幕轨道：自动选择"
            ).forEach { (type, label) ->
                labels += label
                actions += {
                    engine.useAutomaticTrackSelection(type)
                    if (type == C.TRACK_TYPE_TEXT) {
                        subtitlesEnabled = true
                        subtitleButton.text = "字幕开启"
                    }
                }
                tracks.filter { it.type == type }.forEach { option ->
                    labels += (if (option.selected) "✓ " else "") + option.title
                    actions += {
                        engine.selectTrack(option)
                        if (type == C.TRACK_TYPE_TEXT) {
                            subtitlesEnabled = true
                            subtitleButton.text = "字幕开启"
                        }
                    }
                }
            }
            if (tracks.isEmpty()) {
                android.widget.Toast.makeText(this, "媒体轨道尚未就绪或设备未识别到可用轨道", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("选择媒体轨道")
                    .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
                    .setNegativeButton("关闭", null)
                    .show().also { FmDialogFactory.applyTheme(it, this@MediaViewerActivity) }
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && durationMs > 0) timeLabel.text = "${formatMediaTime(progress)} / ${formatMediaTime(durationMs)}"
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                videoEngine?.seekTo(bar.progress)
            }
        })

        val ticker = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                videoEngine?.publishProgress()
                mainHandler.postDelayed(this, 300L)
            }
        }
        videoProgressTask = ticker
        mainHandler.post(ticker)
    }

    private fun formatMediaTime(milliseconds: Int): String {
        val seconds = milliseconds.coerceAtLeast(0) / 1000
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val remainder = seconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, remainder)
        else "%02d:%02d".format(minutes, remainder)
    }

    private fun showText(file: File) {
        showMessage("正在读取文本…")
        io.execute {
            val content = runCatching {
                file.inputStream().use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(32 * 1024)
                    var total = 0
                    while (total < MAX_TEXT_BYTES) {
                        val count = input.read(buffer, 0, min(buffer.size, MAX_TEXT_BYTES - total))
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        total += count
                    }
                    val bytes = out.toByteArray()
                    val utf8 = String(bytes, Charsets.UTF_8)
                    if ('\uFFFD' in utf8) String(bytes, java.nio.charset.Charset.forName("GBK")) else utf8
                }
            }.getOrElse { "读取失败：${it.message ?: it.javaClass.simpleName}" }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                body.removeAllViews()
                val text = TextView(this).apply {
                    this.text = content + if (file.length() > MAX_TEXT_BYTES) "\n\n……文件较大，内部预览仅显示前 2 MiB。" else ""
                    textSize = 13f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(ZArchiverTheme.ensureReadableOn(palette.ink, palette.surface))
                    setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 14), FmDialogFactory.dp(this@MediaViewerActivity, 12),
                        FmDialogFactory.dp(this@MediaViewerActivity, 14), FmDialogFactory.dp(this@MediaViewerActivity, 18))
                    setTextIsSelectable(true)
                }
                body.addView(ScrollView(this).apply {
                    setBackgroundColor(palette.surface)
                    addView(text)
                }, FrameLayout.LayoutParams(-1, -1))
            }
        }
    }

    private fun showPdf(file: File) {
        showMessage("正在渲染 PDF 页面…")
        io.execute {
            val rendered = runCatching {
                val pages = ArrayList<Bitmap>()
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                    PdfRenderer(descriptor).use { renderer ->
                        val maxPages = getSharedPreferences("professional_file_manager", MODE_PRIVATE)
                            .getInt("media_pdf_max_pages", 8).coerceIn(4, 16)
                        val count = min(renderer.pageCount, maxPages)
                        for (index in 0 until count) {
                            renderer.openPage(index).use { page ->
                                val scale = min(1.0f, 1000f / max(page.width, page.height).toFloat())
                                val width = (page.width * scale).toInt().coerceAtLeast(1)
                                val height = (page.height * scale).toInt().coerceAtLeast(1)
                                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                bitmap.eraseColor(android.graphics.Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                pages.add(bitmap)
                            }
                        }
                        Triple(renderer.pageCount, count, pages)
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    rendered.getOrNull()?.third?.forEach { it.recycle() }
                    return@runOnUiThread
                }
                body.removeAllViews()
                val result = rendered.getOrNull()
                if (result == null) {
                    showMessage("PDF 无法渲染，请检查文件是否损坏。")
                    return@runOnUiThread
                }
                val (totalPages, count, pages) = result
                val column = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 8), FmDialogFactory.dp(this@MediaViewerActivity, 8),
                        FmDialogFactory.dp(this@MediaViewerActivity, 8), FmDialogFactory.dp(this@MediaViewerActivity, 8))
                }
                pages.forEachIndexed { index, bitmap ->
                    column.addView(TextView(this).apply {
                        text = "第 ${index + 1} 页"
                        textSize = 12f
                        setTextColor(palette.muted)
                        setPadding(0, FmDialogFactory.dp(this@MediaViewerActivity, 8), 0, FmDialogFactory.dp(this@MediaViewerActivity, 4))
                    })
                    column.addView(ImageView(this).apply {
                        setImageBitmap(bitmap)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        background = ZArchiverTheme.panel(palette.surface, 6f)
                    }, LinearLayout.LayoutParams(-1, -2))
                }
                if (totalPages > count) {
                    column.addView(TextView(this).apply {
                        text = "文档共 $totalPages 页，内部预览显示前 $count 页。"
                        setTextColor(palette.muted)
                        setPadding(0, FmDialogFactory.dp(this@MediaViewerActivity, 12), 0, FmDialogFactory.dp(this@MediaViewerActivity, 12))
                    })
                }
                body.addView(ScrollView(this).apply { addView(column) }, FrameLayout.LayoutParams(-1, -1))
            }
        }
    }

    private fun showVideoInfo(file: File, videoWidth: Int, videoHeight: Int, durationMs: Int, speed: Float = 1.0f) {
        val loading = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("媒体信息")
            .setMessage("正在读取容器元数据…")
            .setNegativeButton("关闭", null)
            .create()
        loading.show()
        FmDialogFactory.applyTheme(loading, this)
        io.execute {
            val metadata = FileManagerVideoMetadataReader.read(file) { bytes -> formatMediaBytes(bytes) }
            val text = buildString {
                append("文件名：${file.name}\n")
                append("类型：${file.extension.uppercase(java.util.Locale.ROOT).ifBlank { "未知" }}\n")
                append("大小：${formatMediaBytes(file.length())}\n")
                append("精确大小：${file.length()} B\n")
                append("修改时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(file.lastModified()))}\n")
                append("播放速度：${speed}×\n")
                if (videoWidth > 0 && videoHeight > 0) append("当前分辨率：${videoWidth} × ${videoHeight}\n")
                if (durationMs > 0) append("当前时长：${formatMediaTime(durationMs)}\n")
                if (!metadata.isNullOrBlank()) append("\n容器与轨道信息\n$metadata")
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (loading.isShowing) loading.dismiss()
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("媒体信息 · ${file.name}")
                    .setMessage(text)
                    .setPositiveButton("复制") { _, _ ->
                        val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("媒体信息", text))
                        android.widget.Toast.makeText(this, "媒体信息已复制", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("关闭", null)
                    .show().also { FmDialogFactory.applyTheme(it, this@MediaViewerActivity) }
            }
        }
    }

    private fun formatMediaBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble()
        var index = -1
        do { value /= 1024.0; index++ } while (value >= 1024.0 && index < units.lastIndex)
        return "%.2f %s".format(java.util.Locale.ROOT, value, units[index])
    }

    private fun showUnsupported(file: File) {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 24), FmDialogFactory.dp(this@MediaViewerActivity, 24),
                FmDialogFactory.dp(this@MediaViewerActivity, 24), FmDialogFactory.dp(this@MediaViewerActivity, 24))
        }
        view.addView(TextView(this).apply {
            text = "当前版本没有内置 ${file.extension.uppercase()} 解码器。"
            textSize = 16f
            setTextColor(palette.ink)
            gravity = Gravity.CENTER
        })
        val open = TextView(this).apply {
            text = "使用系统应用打开"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(palette.onAccent)
            background = ZArchiverTheme.panel(palette.accent, 10f)
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 18), FmDialogFactory.dp(this@MediaViewerActivity, 12),
                FmDialogFactory.dp(this@MediaViewerActivity, 18), FmDialogFactory.dp(this@MediaViewerActivity, 12))
            setOnClickListener {
                runCatching {
                    val uri = androidx.core.content.FileProvider.getUriForFile(this@MediaViewerActivity,
                        "$packageName.fileprovider", file)
                    val mime = android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
                    startActivity(android.content.Intent.createChooser(
                        android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, mime)
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), "打开文件"
                    ))
                }.onFailure { showMessage("没有可用应用打开此文件。") }
            }
        }
        view.addView(open, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = FmDialogFactory.dp(this@MediaViewerActivity, 18)
        })
        body.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun showMessage(message: String) {
        body.removeAllViews()
        body.addView(TextView(this).apply {
            text = message
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(palette.muted)
            setPadding(FmDialogFactory.dp(this@MediaViewerActivity, 24), FmDialogFactory.dp(this@MediaViewerActivity, 18),
                FmDialogFactory.dp(this@MediaViewerActivity, 24), FmDialogFactory.dp(this@MediaViewerActivity, 18))
        }, FrameLayout.LayoutParams(-1, -1))
    }

    override fun onPause() {
        videoEngine?.saveResumePosition()
        if (android.os.Build.VERSION.SDK_INT < 26 || !isInPictureInPictureMode) videoEngine?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        videoProgressTask?.let(mainHandler::removeCallbacks)
        videoProgressTask = null
        videoEngine?.release()
        videoEngine = null
        io.shutdownNow()
        super.onDestroy()
    }

    private class ZoomImageView(context: android.content.Context) : AppCompatImageView(context) {
        private val matrix = Matrix()
        private var scale = 1f
        private var lastX = 0f
        private var lastY = 0f
        private var moved = false
        private val scaleDetector = ScaleGestureDetector(context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val next = (scale * detector.scaleFactor).coerceIn(1f, 6f)
                    val factor = next / scale
                    matrix.postScale(factor, factor, detector.focusX, detector.focusY)
                    scale = next
                    imageMatrix = matrix
                    return true
                }
            })

        init {
            scaleType = ScaleType.MATRIX
            setOnTouchListener { _, event ->
                scaleDetector.onTouchEvent(event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lastX = event.x
                        lastY = event.y
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        if (kotlin.math.abs(dx) > 6f || kotlin.math.abs(dy) > 6f) moved = true
                        if (!scaleDetector.isInProgress && scale > 1f) {
                            matrix.postTranslate(dx, dy)
                            imageMatrix = matrix
                        }
                        lastX = event.x
                        lastY = event.y
                    }
                    MotionEvent.ACTION_UP -> if (!moved && !scaleDetector.isInProgress) performClick()
                }
                true
            }
            setOnClickListener {
                if (scale > 1f) {
                    matrix.reset()
                    scale = 1f
                    val drawable = drawable
                    if (drawable != null && width > 0 && height > 0) {
                        val fit = min(width.toFloat() / drawable.intrinsicWidth.coerceAtLeast(1),
                            height.toFloat() / drawable.intrinsicHeight.coerceAtLeast(1))
                        matrix.setScale(fit, fit)
                        matrix.postTranslate((width - drawable.intrinsicWidth * fit) / 2f,
                            (height - drawable.intrinsicHeight * fit) / 2f)
                    }
                    imageMatrix = matrix
                } else {
                    matrix.postScale(2f, 2f, width / 2f, height / 2f)
                    scale = 2f
                    imageMatrix = matrix
                }
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val drawable = drawable ?: return
            val fit = min(w.toFloat() / drawable.intrinsicWidth.coerceAtLeast(1),
                h.toFloat() / drawable.intrinsicHeight.coerceAtLeast(1))
            matrix.reset()
            matrix.setScale(fit, fit)
            matrix.postTranslate((w - drawable.intrinsicWidth * fit) / 2f,
                (h - drawable.intrinsicHeight * fit) / 2f)
            imageMatrix = matrix
            scale = 1f
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }
}
