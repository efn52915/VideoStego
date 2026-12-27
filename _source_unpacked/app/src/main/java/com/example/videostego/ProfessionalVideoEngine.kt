package com.example.videostego

import android.content.Context
import android.net.Uri
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import java.io.File

/**
 * Nagram's app-owned video playback engine/controller.
 *
 * The app owns lifecycle, queue-ready player abstraction, playback controls, progress,
 * subtitle discovery and diagnostics. Media3 ExoPlayer supplies container demuxing,
 * buffering, track selection and dispatch to the Android platform codec implementations.
 * This is a custom application playback engine, not a newly-written H.264/HEVC/AV1 codec.
 */
@OptIn(UnstableApi::class)
internal class ProfessionalVideoEngine(
    context: Context,
    private val file: File,
    private val surfaceView: SurfaceView,
    private val listener: Listener
) {
    data class TrackOption internal constructor(
        val type: Int,
        val title: String,
        val selected: Boolean,
        internal val group: androidx.media3.common.TrackGroup,
        internal val trackIndex: Int
    )

    interface Listener {
        fun onPrepared(durationMs: Int, width: Int, height: Int)
        fun onProgress(positionMs: Int, durationMs: Int)
        fun onStateChanged(state: String)
        fun onError(message: String)
        fun onCompleted()
        fun onCues(cues: List<Cue>)
        fun onDecoderInfo(message: String)
    }

    private val player: ExoPlayer = ExoPlayer.Builder(context.applicationContext)
        .setRenderersFactory(
            DefaultRenderersFactory(context.applicationContext)
                .setEnableDecoderFallback(true)
        )
        .setSeekBackIncrementMs(10_000L)
        .setSeekForwardIncrementMs(10_000L)
        .setHandleAudioBecomingNoisy(true)
        .build()
    private val resumePrefs = context.getSharedPreferences("video_resume", Context.MODE_PRIVATE)
    private val playerPrefs = context.getSharedPreferences("video_player_settings", Context.MODE_PRIVATE)
    private var released = false
    private var pendingPositionMs = 0L
    private var speed = playerPrefs.getFloat("playback_speed", 1.0f).coerceIn(0.5f, 2.0f)
    private var durationMs = 0L
    private var prepared = false
    private var subtitleEnabled = true
    private var lastCues: List<Cue> = emptyList()

    private val analyticsListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            listener.onDecoderInfo("视频解码器：$decoderName · 初始化 ${initializationDurationMs}ms")
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            listener.onDecoderInfo("音频解码器：$decoderName · 初始化 ${initializationDurationMs}ms")
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> listener.onStateChanged("正在缓冲媒体流")
                Player.STATE_READY -> {
                    prepared = true
                    durationMs = player.duration.coerceAtLeast(0L)
                    val video = player.videoSize
                    listener.onPrepared(durationMs.toIntSafe(), video.width, video.height)
                    listener.onStateChanged(if (player.isPlaying) "正在播放" else "已就绪")
                    publishProgress()
                }
                Player.STATE_ENDED -> {
                    listener.onStateChanged("播放完成")
                    listener.onCompleted()
                    publishProgress()
                }
                Player.STATE_IDLE -> if (!released) listener.onStateChanged("播放器空闲")
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (prepared) listener.onStateChanged(if (isPlaying) "正在播放" else "已暂停")
        }

        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            if (prepared) listener.onPrepared(durationMs.toIntSafe(), videoSize.width, videoSize.height)
        }

        override fun onPlayerError(error: PlaybackException) {
            prepared = false
            val cause = error.cause?.message?.takeIf { it.isNotBlank() }
            listener.onError(buildString {
                append("视频播放失败：")
                append(error.errorCodeName)
                cause?.let { append("（").append(it.take(180)).append("）") }
            })
        }

        override fun onCues(cueGroup: CueGroup) {
            if (released) return
            lastCues = cueGroup.cues
            listener.onCues(if (subtitleEnabled) lastCues else emptyList())
        }
    }

    init {
        if (!file.isFile || !file.canRead()) {
            listener.onError("视频文件不存在或不可读取")
        } else {
            listener.onStateChanged("正在初始化专业视频引擎")
            player.addListener(playerListener)
            player.addAnalyticsListener(analyticsListener)
            player.setVideoSurfaceView(surfaceView)
            player.setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            val savedRepeatMode = playerPrefs.getInt("repeat_mode", Player.REPEAT_MODE_OFF)
            player.repeatMode = if (savedRepeatMode == Player.REPEAT_MODE_OFF ||
                savedRepeatMode == Player.REPEAT_MODE_ALL || savedRepeatMode == Player.REPEAT_MODE_ONE) {
                savedRepeatMode
            } else Player.REPEAT_MODE_OFF
            player.playbackParameters = PlaybackParameters(speed, 1.0f)
            player.playWhenReady = true

            try {
                val mediaItem = buildMediaItem(file)
                val resume = resumePrefs.getLong(resumeKey(file), 0L)
                player.setMediaItem(mediaItem, resume.coerceAtLeast(0L))
                listener.onStateChanged("正在解析容器与媒体轨道")
                player.prepare()
                player.play()
            } catch (error: Exception) {
                listener.onError("视频初始化失败：${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    private fun buildMediaItem(video: File): MediaItem {
        val parent = video.parentFile
        val sidecar = parent?.let {
            listOf(
                File(it, video.nameWithoutExtension + ".srt"),
                File(it, video.nameWithoutExtension + ".vtt"),
                File(it, video.nameWithoutExtension + ".SRT"),
                File(it, video.nameWithoutExtension + ".VTT")
            ).distinctBy(File::getAbsolutePath)
                .firstOrNull { candidate -> candidate.isFile && candidate.canRead() && candidate.length() in 1..(8L * 1024L * 1024L) }
        }
        val subtitleConfigurations = sidecar?.let { subtitle ->
            val mime = if (subtitle.extension.equals("vtt", ignoreCase = true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
            listOf(
                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(subtitle))
                    .setMimeType(mime)
                    .setLanguage("und")
                    .setLabel("外挂字幕 · ${subtitle.name}")
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build()
            )
        }.orEmpty()
        return MediaItem.Builder()
            .setUri(Uri.fromFile(video))
            .setSubtitleConfigurations(subtitleConfigurations)
            .build()
    }

    /** Replace the local queue, keeping the currently playing item and position. */
    fun setLocalQueue(files: List<File>, current: File) {
        if (released) return
        val valid = files.filter { it.isFile && it.canRead() }.distinctBy { it.absolutePath }
        val index = valid.indexOfFirst { it.absolutePath == current.absolutePath }
        if (index < 0) return
        val position = player.currentPosition.coerceAtLeast(0L)
        val wasPlaying = player.playWhenReady
        player.setMediaItems(valid.map { buildMediaItem(it) }, index, position)
        player.prepare()
        player.playWhenReady = wasPlaying
    }

    fun queueTitles(): List<String> = if (released) emptyList() else
        (0 until player.mediaItemCount).map { i ->
            player.getMediaItemAt(i).localConfiguration?.uri?.lastPathSegment ?: "视频 ${i + 1}"
        }

    fun cycleRepeatMode(): String {
        if (released) return "顺序"
        player.repeatMode = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        playerPrefs.edit().putInt("repeat_mode", player.repeatMode).apply()
        return when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> "列表循环"
            Player.REPEAT_MODE_ONE -> "单项循环"
            else -> "顺序"
        }
    }

    fun repeatModeLabel(): String = when (if (released) Player.REPEAT_MODE_OFF else player.repeatMode) {
        Player.REPEAT_MODE_ALL -> "列表循环"
        Player.REPEAT_MODE_ONE -> "单项循环"
        else -> "顺序"
    }

    fun queueIndex(): Int = if (released) -1 else player.currentMediaItemIndex

    fun jumpToQueueItem(index: Int) {
        if (released || index !in 0 until player.mediaItemCount) return
        player.seekTo(index, 0L)
        player.play()
    }

    fun play() {
        if (released) return
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
        player.playWhenReady = true
        player.play()
    }

    private fun resumeKey(video: File): String = "${video.absolutePath}|${video.length()}|${video.lastModified()}"

    fun saveResumePosition() {
        if (released || player.currentMediaItem == null) return
        val uri = player.currentMediaItem?.localConfiguration?.uri ?: return
        if (uri.scheme != "file") return
        val path = uri.path ?: return
        val key = resumeKey(File(path))
        val position = player.currentPosition.coerceAtLeast(0L)
        val duration = player.duration
        val edit = resumePrefs.edit()
        if (player.playbackState == Player.STATE_ENDED || (duration > 0 && duration - position < 3000L)) edit.remove(key)
        else if (position > 0L) edit.putLong(key, position)
        edit.apply()
    }

    fun pause() {
        if (released) return
        player.pause()
    }

    fun togglePlayback() {
        if (released) return
        if (player.isPlaying || player.playWhenReady) pause() else play()
    }

    fun seekTo(positionMs: Int) {
        if (released) return
        pendingPositionMs = positionMs.coerceAtLeast(0).toLong()
        player.seekTo(pendingPositionMs)
        publishProgress()
    }

    fun setSpeed(value: Float) {
        if (released) return
        speed = value.coerceIn(0.5f, 2.0f)
        playerPrefs.edit().putFloat("playback_speed", speed).apply()
        runCatching { player.playbackParameters = PlaybackParameters(speed, 1.0f) }
            .onFailure { listener.onStateChanged("当前媒体轨道不支持该播放速度") }
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        if (released) return
        subtitleEnabled = enabled
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            .build()
        listener.onCues(if (enabled) lastCues else emptyList())
    }

    /** Returns supported audio, video and subtitle tracks currently exposed by Media3. */
    fun availableTrackOptions(): List<TrackOption> {
        if (released || !prepared) return emptyList()
        val options = ArrayList<TrackOption>()
        player.currentTracks.groups.forEach { group: Tracks.Group ->
            val type = group.type
            if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_TEXT) return@forEach
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index)) continue
                val format = group.getTrackFormat(index)
                val language = format.language?.takeIf { it.isNotBlank() && it != "und" }
                val label = format.label?.takeIf { it.isNotBlank() }
                val description = when (type) {
                    C.TRACK_TYPE_VIDEO -> listOfNotNull(
                        if (format.width > 0 && format.height > 0) "${format.width}×${format.height}" else null,
                        format.codecs?.takeIf { it.isNotBlank() }
                    ).joinToString(" · ").ifBlank { "视频轨道 ${index + 1}" }
                    C.TRACK_TYPE_AUDIO -> listOfNotNull(
                        language, label,
                        if (format.channelCount > 0) "${format.channelCount} 声道" else null,
                        format.sampleRate.takeIf { it > 0 }?.let { "${it} Hz" }
                    ).joinToString(" · ").ifBlank { "音频轨道 ${index + 1}" }
                    else -> listOfNotNull(language, label).joinToString(" · ").ifBlank { "字幕轨道 ${index + 1}" }
                }
                val typeName = when (type) {
                    C.TRACK_TYPE_VIDEO -> "视频"
                    C.TRACK_TYPE_AUDIO -> "音频"
                    else -> "字幕"
                }
                options += TrackOption(
                    type = type,
                    title = "$typeName：$description",
                    selected = group.isTrackSelected(index),
                    group = group.mediaTrackGroup,
                    trackIndex = index
                )
            }
        }
        return options
    }

    fun selectTrack(option: TrackOption) {
        if (released) return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(option.type)
            .setTrackTypeDisabled(option.type, false)
            .addOverride(TrackSelectionOverride(option.group, option.trackIndex))
            .build()
        if (option.type == C.TRACK_TYPE_TEXT) {
            subtitleEnabled = true
            listener.onCues(lastCues)
        }
    }

    fun useAutomaticTrackSelection(type: Int) {
        if (released) return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(type)
            .setTrackTypeDisabled(type, false)
            .build()
        if (type == C.TRACK_TYPE_TEXT) {
            subtitleEnabled = true
            listener.onCues(lastCues)
        }
    }

    fun currentSpeed(): Float = speed
    fun isPlaying(): Boolean = !released && player.isPlaying

    fun publishProgress() {
        if (released) return
        val position = player.currentPosition.coerceAtLeast(0L)
        val rawDuration = player.duration
        val duration = if (rawDuration == C.TIME_UNSET) durationMs else rawDuration.coerceAtLeast(0L)
        pendingPositionMs = position
        if (duration > 0L) durationMs = duration
        listener.onProgress(position.toIntSafe(), durationMs.toIntSafe())
    }

    fun release() {
        if (released) return
        saveResumePosition()
        released = true
        player.removeListener(playerListener)
        player.removeAnalyticsListener(analyticsListener)
        player.clearVideoSurfaceView(surfaceView)
        player.release()
    }

    private fun Long.toIntSafe(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
}
