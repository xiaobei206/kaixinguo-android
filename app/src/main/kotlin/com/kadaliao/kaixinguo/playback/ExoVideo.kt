@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.kadaliao.kaixinguo.playback

import android.content.Context
import android.media.MediaCodec
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter
import com.kadaliao.kaixinguo.model.EpisodeTransitionMode
import com.kadaliao.kaixinguo.model.TimeControl
import com.kadaliao.kaixinguo.model.Video
import com.kadaliao.kaixinguo.model.VideoFailureDetails
import com.kadaliao.kaixinguo.model.VideoItem
import com.kadaliao.kaixinguo.model.VideoListener
import com.kadaliao.kaixinguo.model.debugLog
import com.kadaliao.kaixinguo.model.sanitizeDiagnosticText

/** Owns the active slot; the standby player is lazy so classic mode keeps one decoder. */
class ExoVideo(
    private val context: Context,
    private val registry: StreamRegistry,
    private val http: DataSource.Factory,
) : Video {
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()
    private val slots = arrayOfNulls<ExoPlayer>(2)
    private val slotMeta = arrayOf(SlotPlaybackMetadata(), SlotPlaybackMetadata())
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingOldSlotStop: Runnable? = null
    override var activeSlot by mutableIntStateOf(0)
        private set
    val exo: ExoPlayer get() = slots[activeSlot]!!
    fun playerAt(slot: Int): ExoPlayer? = slots.getOrNull(slot)
    var transitionMode by mutableStateOf(EpisodeTransitionMode.CLASSIC)
        private set
    var shouldAttachStandbySurface by mutableStateOf(false)
        private set
    var onActivePlayerChanged: ((ExoPlayer) -> Unit)? = null

    override var listener: VideoListener? = null
    override var status: TimeControl = TimeControl.PAUSED
        private set
    override var lastSwitchLatencyMs by mutableStateOf<Long?>(null)
        private set

    private var queuedItemMeta: VideoItem? = null
    private var standbyItemMeta: VideoItem? = null
    private var standbyReadyEpisodeId: String? = null
    private var standbyFirstFrameEpisodeId: String? = null
    private var standbyPrerenderFirstFrame = false
    private var switchMeasureStartNanos = 0L
    private var measuringFirstFrame = false
    private var suppressStatusCallbacks = false

    init { slots[0] = buildPlayer(0, handleAudioFocus = true, fastStart = false) }

    private fun buildPlayer(slot: Int, handleAudioFocus: Boolean, fastStart: Boolean): ExoPlayer {
        val builder = ExoPlayer.Builder(context)
            .setRenderersFactory(DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setMediaSourceFactory(ProgressiveMediaSource.Factory(CencDataSource.Factory(registry, http)))
            .setAudioAttributes(audioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
        if (fastStart) {
            builder.setLoadControl(
                DefaultLoadControl.Builder().setBufferDurationsMs(1_000, 15_000, 250, 500).build(),
            )
        }
        return builder.build().also { attachListeners(it, slot) }
    }

    private fun ensureStandbyPlayer(): ExoPlayer {
        val slot = 1 - activeSlot
        return slots[slot] ?: buildPlayer(slot, handleAudioFocus = false, fastStart = true).also { slots[slot] = it }
    }

    private fun replaySlotDiagnostics(slot: Int) {
        slotMeta[slot].replay(
            onVideoFormat = { PlaybackDiagnostics.onVideoFormat(it) },
            onAudioFormat = { PlaybackDiagnostics.onAudioFormat(it) },
            onDecoderInitialized = { PlaybackDiagnostics.onDecoderInitialized(it) },
        )
    }

    private fun attachListeners(player: ExoPlayer, slot: Int) {
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onBandwidthEstimate(eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
                if (slot == activeSlot) PlaybackDiagnostics.onBandwidthEstimate(bitrateEstimate)
            }
            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                slotMeta[slot].videoFormat = format
                if (slot == activeSlot) PlaybackDiagnostics.onVideoFormat(format)
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    val color = format.colorInfo?.let {
                        "cs=${it.colorSpace},cr=${it.colorRange},ct=${it.colorTransfer},bits=${it.lumaBitdepth}"
                    } ?: "none"
                    val reuse = decoderReuseEvaluation?.let {
                        "reuse=${it.result},discard=${it.discardReasons},codec=${it.decoderName}"
                    } ?: "reuse=none"
                    DebugCenter.record(
                        DebugCategory.PLAYBACK,
                        "VIDEO_FORMAT slot=${slot} active=${slot == activeSlot} mime=${format.sampleMimeType.orEmpty()} " +
                            "codecs=${format.codecs.orEmpty()} size=${format.width}x${format.height} fps=${format.frameRate} " +
                            "bitrate=${format.bitrate} color=[$color] $reuse mode=${transitionMode.id}",
                    )
                }
            }
            override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                slotMeta[slot].audioFormat = format
                if (slot == activeSlot) PlaybackDiagnostics.onAudioFormat(format)
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    DebugCenter.record(
                        DebugCategory.PLAYBACK,
                        "AUDIO_FORMAT slot=${slot} mime=${format.sampleMimeType.orEmpty()} codecs=${format.codecs.orEmpty()} " +
                            "rate=${format.sampleRate} ch=${format.channelCount} bitrate=${format.bitrate}",
                    )
                }
            }
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                slotMeta[slot].decoderName = decoderName
                if (slot == activeSlot) PlaybackDiagnostics.onDecoderInitialized(decoderName)
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    DebugCenter.record(
                        DebugCategory.PLAYBACK,
                        "VIDEO_DECODER_INIT slot=${slot} decoder=${decoderName} init_ms=${initializationDurationMs} mode=${transitionMode.id}",
                    )
                }
            }
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (slot == activeSlot) PlaybackDiagnostics.onDroppedVideoFrames(droppedFrames)
                if (droppedFrames > 0 && DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    DebugCenter.recordVerbose(DebugCategory.PLAYBACK, "VIDEO_DROPPED slot=${slot} frames=${droppedFrames} window_ms=${elapsedMs}")
                }
            }
            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    DebugCenter.record(DebugCategory.PLAYBACK, "AUDIO_DECODER_INIT slot=${slot} decoder=${decoderName} init_ms=${initializationDurationMs}")
                }
            }
            override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    val msg = "VIDEO_CODEC_ERROR slot=${slot} " + describeCodecThrowable(videoCodecError)
                    if (slot == activeSlot) PlaybackDiagnostics.recordEvent(msg)
                    DebugCenter.record(DebugCategory.PLAYBACK, msg)
                }
            }
            override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    val msg = "AUDIO_CODEC_ERROR slot=${slot} " + describeCodecThrowable(audioCodecError)
                    if (slot == activeSlot) PlaybackDiagnostics.recordEvent(msg)
                    DebugCenter.record(DebugCategory.PLAYBACK, msg)
                }
            }
            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    val msg = "AUDIO_SINK_ERROR slot=${slot} " + describeCodecThrowable(audioSinkError)
                    if (slot == activeSlot) PlaybackDiagnostics.recordEvent(msg)
                    DebugCenter.record(DebugCategory.PLAYBACK, msg)
                }
            }
            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    val msg = "AUDIO_UNDERRUN slot=${slot} buffer_bytes=${bufferSize} buffer_ms=${bufferSizeMs} since_feed_ms=${elapsedSinceLastFeedMs}"
                    if (slot == activeSlot) PlaybackDiagnostics.recordEvent(msg)
                    DebugCenter.record(DebugCategory.PLAYBACK, msg)
                }
            }
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (slot != activeSlot) {
                    val prepared = standbyItemMeta
                    if (playbackState == Player.STATE_READY && prepared != null && player.currentMediaItem?.mediaId == prepared.episodeId) {
                        standbyReadyEpisodeId = prepared.episodeId
                        PlaybackDiagnostics.recordEvent("双核副播放器缓冲就绪：episode=" + prepared.episodeId)
                    }
                    return
                }
                PlaybackDiagnostics.recordEvent("ExoPlayer[slot=" + slot + "] playbackState=" + stateLabel(playbackState) +
                    "；position=" + player.currentPosition + "ms；buffered=" + player.bufferedPosition + "ms")
                if (playbackState == Player.STATE_ENDED && player.mediaItemCount > 0 &&
                    player.currentMediaItemIndex >= player.mediaItemCount - 1
                ) listener?.ended()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (slot != activeSlot || reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || mediaItem == null) return
                val queued = queuedItemMeta?.takeIf { it.episodeId == mediaItem.mediaId } ?: return
                queuedItemMeta = null
                val oldIndex = player.currentMediaItemIndex
                if (oldIndex > 0) player.removeMediaItems(0, oldIndex)
                // A queued transition may reuse the existing decoder and emit no new first-frame event.
                lastSwitchLatencyMs = 0L
                switchMeasureStartNanos = 0L
                measuringFirstFrame = false
                PlaybackDiagnostics.beginMedia(queued.episodeId, queued.uri, queued.quality, queued.codec, queued.width, queued.height, queued.bitrate)
                replaySlotDiagnostics(slot)
                PlaybackDiagnostics.recordEvent("方案 A 队列自动衔接至 episode=" + queued.episodeId)
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) DebugCenter.record(DebugCategory.PLAYBACK, "QUEUE_TRANSITION slot=" + slot + " episode=" + queued.episodeId)
                listener?.transitionedToQueued(queued.episodeId)
            }

            override fun onRenderedFirstFrame() {
                if (slot == activeSlot) {
                    if (measuringFirstFrame && switchMeasureStartNanos > 0L) {
                        lastSwitchLatencyMs = ((System.nanoTime() - switchMeasureStartNanos) / 1_000_000L).coerceAtLeast(0L)
                        measuringFirstFrame = false
                        if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                            DebugCenter.record(
                                DebugCategory.PLAYBACK,
                                "FIRST_FRAME_RENDERED slot=${slot} elapsed_ms=${lastSwitchLatencyMs ?: -1L} mode=${transitionMode.id}",
                            )
                        }
                    }
                    return
                }
                val prepared = standbyItemMeta ?: return
                // Ignore incidental frame callbacks when prerender is disabled. In that mode
                // this slot has no TextureView surface and its handoff must wait for foreground play.
                if (!standbyPrerenderFirstFrame || player.currentMediaItem?.mediaId != prepared.episodeId) return
                // Handle the first prerendered frame once, then pause without consuming playback time.
                if (standbyFirstFrameEpisodeId == prepared.episodeId) return
                standbyFirstFrameEpisodeId = prepared.episodeId
                PlaybackDiagnostics.recordEvent("双核副播放器首帧已渲染：episode=" + prepared.episodeId)
                standbyPrerenderFirstFrame = false
                player.pause()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (slot != activeSlot) {
                    val failedEpisodeId = standbyItemMeta?.episodeId
                        ?.takeIf { player.currentMediaItem?.mediaId == it }
                    PlaybackDiagnostics.recordEvent("双核副播放器预热失败，已静默回退：" + error.errorCodeName)
                    debugLog { "standby exo failed silently: " + error.errorCodeName }
                    clearStandby()
                    if (failedEpisodeId != null) listener?.standbyFailed(failedEpisodeId)
                    return
                }
                val details = failureDetails(player, error)
                val codecInfo = describeCodecThrowable(error)
                PlaybackDiagnostics.recordEvent("ExoPlayer error：" + error.errorCodeName + "；" + codecInfo)
                if (DebugCenter.isEnabled(DebugCategory.PLAYBACK)) {
                    DebugCenter.record(
                        DebugCategory.PLAYBACK,
                        "PLAYER_ERROR slot=${slot} code=${error.errorCodeName}(${error.errorCode}) " + codecInfo,
                    )
                }
                debugLog { "exo: " + error.errorCodeName + ": " + error.cause }
                listener?.failed(describe(error), isDecoderFailure(error), details)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (slot == activeSlot && videoSize.width > 0 && videoSize.height > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    listener?.aspectChanged(aspect)
                }
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (slot != activeSlot) return
                val now = computeStatus(this@ExoVideo.exo)
                if (now != status) {
                    status = now
                    if (!suppressStatusCallbacks) listener?.statusChanged()
                }
            }
        })
    }

    override fun configureTransitionEngine(mode: EpisodeTransitionMode) {
        if (transitionMode == mode) return
        transitionMode = mode
        if (mode != EpisodeTransitionMode.QUEUE) clearQueuedNext()
        if (mode != EpisodeTransitionMode.DUAL_RELAY) {
            clearStandby()
            val standbySlot = 1 - activeSlot
            slots[standbySlot]?.release()
            slots[standbySlot] = null
        }
    }

    private fun buildMediaItem(item: VideoItem): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(item.title).setArtist(item.subtitle).setSubtitle(item.subtitle).setDisplayTitle(item.title)
            .apply {
                if (item.artwork != null) setArtworkData(item.artwork, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                else if (item.artworkUri.isNotEmpty()) setArtworkUri(Uri.parse(item.artworkUri))
            }.build()
        return MediaItem.Builder().setUri(item.uri).setMediaId(item.episodeId).setMimeType(MimeTypes.VIDEO_MP4)
            .setMediaMetadata(metadata).build()
    }

    override fun queueNext(item: VideoItem) {
        if (transitionMode != EpisodeTransitionMode.QUEUE || exo.mediaItemCount == 0) return
        if (exo.mediaItemCount > 1) exo.removeMediaItems(1, exo.mediaItemCount)
        queuedItemMeta = item
        exo.addMediaItem(buildMediaItem(item))
        PlaybackDiagnostics.recordEvent("方案 A 已将下集排入队列：episode=" + item.episodeId)
    }

    override fun clearQueuedNext() {
        queuedItemMeta = null
        val current = slots[activeSlot] ?: return
        if (current.mediaItemCount > 1) current.removeMediaItems(1, current.mediaItemCount)
    }

    override fun prepareStandby(item: VideoItem, prerenderFirstFrame: Boolean) {
        if (transitionMode != EpisodeTransitionMode.DUAL_RELAY) return
        pendingOldSlotStop?.let(mainHandler::removeCallbacks)
        pendingOldSlotStop = null
        val standbySlot = 1 - activeSlot
        val standby = ensureStandbyPlayer()
        slotMeta[standbySlot].clear()
        val warmup = standbyWarmupPlan(prerenderFirstFrame)
        shouldAttachStandbySurface = warmup.attachSurface
        standbyItemMeta = item
        standbyReadyEpisodeId = null
        standbyFirstFrameEpisodeId = null
        standbyPrerenderFirstFrame = warmup.observeFirstFrame
        standby.setAudioAttributes(audioAttributes, false)
        standby.volume = 0f
        standby.playWhenReady = warmup.playWhenReady
        standby.setMediaItem(buildMediaItem(item), 0L)
        standby.prepare()
        // Never play the muted standby merely to force a first frame. With no Surface
        // (screen off / TextureView not attached), that silently consumes the next episode.
        PlaybackDiagnostics.recordEvent("方案 B 副核开始预热：episode=" + item.episodeId + "；prerender=" + prerenderFirstFrame)
    }

    override fun clearStandby() {
        pendingOldSlotStop?.let(mainHandler::removeCallbacks)
        pendingOldSlotStop = null
        standbyItemMeta = null
        standbyReadyEpisodeId = null
        standbyFirstFrameEpisodeId = null
        standbyPrerenderFirstFrame = false
        shouldAttachStandbySurface = false
        val standbySlot = 1 - activeSlot
        slotMeta[standbySlot].clear()
        val standby = slots[standbySlot] ?: return
        standby.pause()
        standby.stop()
        standby.clearMediaItems()
    }

    override fun isStandbyReady(episodeId: String): Boolean {
        val standby = slots[1 - activeSlot] ?: return false
        return standbyReadyEpisodeId == episodeId && standby.currentMediaItem?.mediaId == episodeId && standby.playbackState == Player.STATE_READY
    }

    override fun isStandbyFirstFrameRendered(episodeId: String): Boolean = standbyFirstFrameEpisodeId == episodeId

    override fun swapToStandby(episodeId: String, speed: Float): Boolean {
        val meta = standbyItemMeta?.takeIf { it.episodeId == episodeId } ?: return false
        val oldSlot = activeSlot
        val newSlot = 1 - oldSlot
        val oldPlayer = slots[oldSlot] ?: return false
        val newPlayer = slots[newSlot] ?: return false
        if (newPlayer.currentMediaItem?.mediaId != episodeId ||
            newPlayer.playbackState != Player.STATE_READY ||
            standbyReadyEpisodeId != episodeId
        ) return false

        val firstFrameReady = standbyFirstFrameEpisodeId == episodeId
        val startedAt = System.nanoTime()
        suppressStatusCallbacks = true
        try {
            oldPlayer.pause()
            oldPlayer.setAudioAttributes(audioAttributes, false)
            oldPlayer.volume = 0f
            // A future refactor or older player state must not hand off after consuming the intro.
            if (newPlayer.currentPosition > 250L) newPlayer.seekTo(0L)
            newPlayer.setAudioAttributes(audioAttributes, true)
            newPlayer.volume = 1f
            newPlayer.setPlaybackSpeed(speed)
            activeSlot = newSlot
            shouldAttachStandbySurface = false
            standbyItemMeta = null
            standbyReadyEpisodeId = null
            standbyFirstFrameEpisodeId = null
            standbyPrerenderFirstFrame = false
            queuedItemMeta = null
            newPlayer.play()
            status = computeStatus(newPlayer)
            if (firstFrameReady) {
                // This measures handoff dispatch; the new TextureView already holds a prerendered frame.
                lastSwitchLatencyMs = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
                measuringFirstFrame = false
                switchMeasureStartNanos = 0L
            } else {
                switchMeasureStartNanos = startedAt
                measuringFirstFrame = true
            }
            PlaybackDiagnostics.beginMedia(meta.episodeId, meta.uri, meta.quality, meta.codec, meta.width, meta.height, meta.bitrate)
            replaySlotDiagnostics(newSlot)
            PlaybackDiagnostics.recordEvent("方案 B 双核接力完成：newSlot=" + newSlot + "；episode=" + meta.episodeId + "；firstFrameReady=" + firstFrameReady)
            val size = newPlayer.videoSize
            if (size.width > 0 && size.height > 0) {
                aspect = size.width * size.pixelWidthHeightRatio / size.height
                // Player metadata is committed by the caller immediately after this method returns.
                // Defer the aspect callback until that commit has completed.
                mainHandler.post {
                    if (activeSlot == newSlot && slots[newSlot]?.currentMediaItem?.mediaId == episodeId) {
                        listener?.aspectChanged(aspect)
                    }
                }
            }
            // PlaybackService must switch its MediaSession to the new ExoPlayer here.
            onActivePlayerChanged?.invoke(newPlayer)
            pendingOldSlotStop?.let(mainHandler::removeCallbacks)
            val stopTask = object : Runnable {
                override fun run() {
                    if (pendingOldSlotStop === this) pendingOldSlotStop = null
                    if (activeSlot == newSlot && slots[oldSlot] === oldPlayer && standbyItemMeta == null) {
                        runCatching { oldPlayer.stop(); oldPlayer.clearMediaItems() }
                        slotMeta[oldSlot].clear()
                    }
                }
            }
            pendingOldSlotStop = stopTask
            mainHandler.postDelayed(stopTask, 80L)
            return true
        } finally {
            suppressStatusCallbacks = false
        }
    }

    override fun load(item: VideoItem, start: Double) {
        clearQueuedNext()
        clearStandby()
        slotMeta[activeSlot].clear()
        switchMeasureStartNanos = System.nanoTime()
        measuringFirstFrame = true
        PlaybackDiagnostics.beginMedia(item.episodeId, item.uri, item.quality, item.codec, item.width, item.height, item.bitrate)
        exo.setAudioAttributes(audioAttributes, true)
        exo.volume = 1f
        exo.setMediaItem(buildMediaItem(item), (start * 1000).toLong().coerceAtLeast(0L))
        exo.prepare()
    }

    override fun clear() {
        clearQueuedNext()
        clearStandby()
        exo.stop()
        exo.clearMediaItems()
    }

    override fun play() {
        if (exo.playbackState == Player.STATE_IDLE && exo.currentMediaItem != null) exo.prepare()
        exo.play()
    }
    override fun pause() = exo.pause()
    override fun seek(seconds: Double) = exo.seekTo((seconds * 1000).toLong().coerceAtLeast(0L))
    override val hasItem: Boolean get() = exo.currentMediaItem != null
    override val position: Double get() = if (hasItem) exo.currentPosition / 1000.0 else Double.NaN
    override val duration: Double get() = exo.duration.let { if (it == C.TIME_UNSET || it <= 0L) Double.NaN else it / 1000.0 }
    override val wantsToPlay: Boolean get() = exo.playWhenReady
    override var speed: Float
        get() = exo.playbackParameters.speed
        set(value) = exo.setPlaybackSpeed(value)

    var aspect by mutableFloatStateOf(9f / 16f)
        private set

    private fun computeStatus(player: ExoPlayer): TimeControl = when {
        !player.playWhenReady || player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED -> TimeControl.PAUSED
        player.isPlaying -> TimeControl.PLAYING
        else -> TimeControl.WAITING
    }

    private fun failureDetails(player: ExoPlayer, error: PlaybackException): VideoFailureDetails {
        val causes = generateSequence(error as Throwable) { it.cause }.take(8).toList()
        val responseException = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        val dataSpec = causes.firstNotNullOfOrNull { (it as? HttpDataSource.HttpDataSourceException)?.dataSpec }
        val requestUri = dataSpec?.uri?.toString()?.let(::safeMediaUri)
        val method = dataSpec?.httpMethodString ?: "未知"
        val statusFromMessage = Regex("""(?i)(?:response code|HTTP)[: ]+([0-9]{3})""")
            .find(causes.joinToString(" ") { it.message.orEmpty() })?.groupValues?.get(1)?.toIntOrNull()
        val httpStatus = responseException?.responseCode ?: statusFromMessage
        val allowedHeaders = setOf("content-type", "content-length", "content-range", "accept-ranges", "content-encoding",
            "server", "age", "via", "x-cache", "date", "retry-after", "cf-ray", "x-request-id", "x-tt-logid")
        val safeHeaders = responseException?.headerFields.orEmpty().entries.flatMap { (rawName, rawValues) ->
            val name = rawName?.trim().orEmpty()
            if (name.lowercase() !in allowedHeaders) emptyList()
            else rawValues.orEmpty().filterNotNull().map { name + ": " + sanitizeDiagnosticText(it) }
        }.take(24)
        val snapshot = PlaybackDiagnostics.snapshot()
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it >= 0L }
        val currentItemUri = player.currentMediaItem?.localConfiguration?.uri?.toString()
        return VideoFailureDetails(
            errorCode = error.errorCode, errorCodeName = error.errorCodeName, exceptionType = error.javaClass.name,
            exceptionMessage = sanitizeDiagnosticText(error.message ?: error.cause?.message ?: error.toString()),
            causeChain = causes.map { sanitizeDiagnosticText(it.javaClass.name + ": " + (it.message ?: "no message")) } +
                describeCodecThrowable(error)
                    .takeIf { it.contains("codec_err=") || it.contains("init_codec=") || it.contains("dec_codec=") }
                    ?.let { listOf("codec_diagnostics: " + it) }.orEmpty(),
            stackTrace = error.stackTrace.take(48).map { sanitizeDiagnosticText(it.toString()) },
            mediaUri = currentItemUri?.let(::safeMediaUri), requestUri = requestUri,
            requestMethod = method.takeIf { requestUri != null }, requestPosition = dataSpec?.position,
            requestLength = dataSpec?.length, httpStatus = httpStatus,
            httpResponseMessage = responseException?.responseMessage?.let(::sanitizeDiagnosticText),
            responseHeaders = safeHeaders, currentPositionMs = player.currentPosition.coerceAtLeast(0L),
            bufferedPositionMs = player.bufferedPosition.coerceAtLeast(0L), durationMs = duration,
            playbackState = stateLabel(player.playbackState), playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying, isLoading = player.isLoading,
            connectionSpeedBps = snapshot.connectionSpeedBps, networkBytesLast20Seconds = snapshot.networkBytesLast20Seconds,
            totalNetworkBytes = snapshot.totalNetworkBytes, networkActive = snapshot.networkActive,
            videoCodec = snapshot.videoCodec, audioCodec = snapshot.audioCodec, decoderName = snapshot.decoderName,
            decoderHardware = snapshot.decoderHardware, width = snapshot.width, height = snapshot.height,
            frameRate = snapshot.frameRate, bitrate = snapshot.bitrate, droppedFrames = snapshot.droppedFrames,
            networkSamples = snapshot.networkSamples, transferEvents = snapshot.transferEvents, sessionEvents = snapshot.sessionEvents,
        )
    }

    private fun safeMediaUri(raw: String): String = runCatching {
        val uri = Uri.parse(raw)
        val scheme = uri.scheme ?: "unknown"
        val host = uri.host.orEmpty()
        val path = uri.encodedPath.orEmpty().take(300)
        sanitizeDiagnosticText(if (host.isNotBlank()) "$scheme://$host$path" else "$scheme:$path")
    }.getOrElse { sanitizeDiagnosticText(raw.substringBefore('?').substringBefore('#')) }

    private fun stateLabel(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN(" + state + ")"
    }
}

private fun describeCodecThrowable(error: Throwable): String {
    val parts = mutableListOf("chain=" + DebugCenter.errorTypeChain(error))
    var cursor: Throwable? = error
    var depth = 0
    while (cursor != null && depth < 8) {
        when (cursor) {
            is MediaCodecRenderer.DecoderInitializationException -> {
                parts += "init_mime=" + cursor.mimeType.orEmpty()
                parts += "init_codec=" + (cursor.codecInfo?.name ?: "none")
                parts += "init_diag=" + cursor.diagnosticInfo.orEmpty()
            }
            is MediaCodecDecoderException -> {
                parts += "dec_codec=" + (cursor.codecInfo?.name ?: "none")
                parts += "dec_diag=" + cursor.diagnosticInfo.orEmpty()
            }
            is MediaCodec.CodecException -> {
                parts += "codec_err=" + cursor.errorCode
                parts += "recoverable=" + cursor.isRecoverable
                parts += "transient=" + cursor.isTransient
                parts += "codec_diag=" + cursor.diagnosticInfo.orEmpty()
            }
        }
        val next = cursor.cause
        if (next === cursor) break
        cursor = next
        depth++
    }
    return parts.joinToString(" ")
}

private fun isDecoderFailure(e: PlaybackException): Boolean = e.errorCode in setOf(
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
)

private fun describe(e: PlaybackException): String = when (e.errorCode) {
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    -> "这台设备解码不了这一集的视频（HEVC），可以在「⋯ › 清晰度」里换低一档试试"
    else -> "视频加载失败，请重试"
}
