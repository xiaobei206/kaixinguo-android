@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.kadaliao.kaixinguo.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.kadaliao.kaixinguo.model.TimeControl
import com.kadaliao.kaixinguo.model.Video
import com.kadaliao.kaixinguo.model.VideoItem
import com.kadaliao.kaixinguo.model.VideoFailureDetails
import com.kadaliao.kaixinguo.model.sanitizeDiagnosticText
import com.kadaliao.kaixinguo.model.VideoListener
import com.kadaliao.kaixinguo.model.debugLog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue

/**
 * ExoVideo plays the episodes with ExoPlayer, reading each through
 * [CencDataSource]. It is made once, for the whole app: the player's
 * screen, picture in picture and the media session all show the same one.
 */
class ExoVideo(context: Context, registry: StreamRegistry, http: DataSource.Factory) : Video {
    val exo: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(
            // A device whose hardware decoder fails on a stream falls back to another.
            DefaultRenderersFactory(context).setEnableDecoderFallback(true),
        )
        .setMediaSourceFactory(ProgressiveMediaSource.Factory(CencDataSource.Factory(registry, http)))
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()

    override var listener: VideoListener? = null
    override var status = TimeControl.PAUSED
        private set

    init {
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onBandwidthEstimate(eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
                PlaybackDiagnostics.onBandwidthEstimate(bitrateEstimate)
            }
            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                PlaybackDiagnostics.onVideoFormat(format)
            }
            override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                PlaybackDiagnostics.onAudioFormat(format)
            }
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                PlaybackDiagnostics.onDecoderInitialized(decoderName)
            }
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                PlaybackDiagnostics.onDroppedVideoFrames(droppedFrames)
            }
        })
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                PlaybackDiagnostics.recordEvent("ExoPlayer playbackState=" + stateLabel(playbackState) + "；position=" + exo.currentPosition + "ms；buffered=" + exo.bufferedPosition + "ms")
                if (playbackState == Player.STATE_ENDED) listener?.ended()
            }

            override fun onPlayerError(error: PlaybackException) {
                val details = failureDetails(error)
                PlaybackDiagnostics.recordEvent("ExoPlayer error：" + error.errorCodeName + "；" + (error.message ?: error.cause?.message ?: "no message"))
                debugLog { "exo: ${error.errorCodeName}: ${error.cause}" }
                listener?.failed(describe(error), isDecoderFailure(error), details)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    listener?.aspectChanged(aspect)
                }
            }

            override fun onEvents(player: Player, events: Player.Events) {
                val now = computeStatus()
                if (now != status) {
                    status = now
                    listener?.statusChanged()
                }
            }
        })
    }


    private fun failureDetails(error: PlaybackException): VideoFailureDetails {
        val causes = generateSequence(error as Throwable) { it.cause }.take(8).toList()
        val responseException = causes.firstOrNull { reflectedInt(it, "responseCode") != null }
        val dataSpec = causes.firstNotNullOfOrNull { reflectedValue(it, "dataSpec") }
        val uriValue = dataSpec?.let { reflectedValue(it, "uri")?.toString() }
            ?: causes.firstNotNullOfOrNull { reflectedValue(it, "uri")?.toString() }
        val requestUri = uriValue?.let(::safeMediaUri)
        val methodValue = dataSpec?.let { reflectedValue(it, "httpMethod") as? Number }?.toInt()
        val method = when (methodValue) {
            1 -> "GET"
            2 -> "POST"
            3 -> "HEAD"
            else -> dataSpec?.let { reflectedValue(it, "httpMethodString")?.toString() } ?: "未知"
        }
        val statusFromMessage = Regex("""(?i)(?:response code|HTTP)[: ]+([0-9]{3})""")
            .find(causes.joinToString(" ") { it.message.orEmpty() })?.groupValues?.get(1)?.toIntOrNull()
        val httpStatus = responseException?.let { reflectedInt(it, "responseCode") } ?: statusFromMessage
        val headers = responseException?.let { reflectedValue(it, "headerFields") as? Map<*, *> }.orEmpty()
        val allowedHeaders = setOf(
            "content-type", "content-length", "content-range", "accept-ranges", "content-encoding",
            "server", "age", "via", "x-cache", "date", "retry-after", "cf-ray", "x-request-id", "x-tt-logid",
        )
        val safeHeaders = headers.entries.flatMap { (key, value) ->
            val name = key?.toString()?.trim().orEmpty()
            if (name.lowercase() !in allowedHeaders) emptyList()
            else {
                val values = when (value) {
                    is Iterable<*> -> value.mapNotNull { it?.toString() }
                    else -> listOfNotNull(value?.toString())
                }
                values.map { name + ": " + sanitizeDiagnosticText(it) }
            }
        }.take(24)
        val snapshot = PlaybackDiagnostics.snapshot()
        val duration = exo.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it >= 0L }
        val currentItemUri = exo.currentMediaItem?.localConfiguration?.uri?.toString()
        return VideoFailureDetails(
            errorCode = error.errorCode,
            errorCodeName = error.errorCodeName,
            exceptionType = error.javaClass.name,
            exceptionMessage = sanitizeDiagnosticText(error.message ?: error.cause?.message ?: error.toString()),
            causeChain = causes.map { sanitizeDiagnosticText(it.javaClass.name + ": " + (it.message ?: "no message")) },
            stackTrace = error.stackTrace.take(48).map { sanitizeDiagnosticText(it.toString()) },
            mediaUri = currentItemUri?.let(::safeMediaUri),
            requestUri = requestUri,
            requestMethod = method.takeIf { requestUri != null },
            requestPosition = dataSpec?.let { (reflectedValue(it, "position") as? Number)?.toLong() },
            requestLength = dataSpec?.let { (reflectedValue(it, "length") as? Number)?.toLong() },
            httpStatus = httpStatus,
            httpResponseMessage = responseException?.let { reflectedValue(it, "responseMessage")?.toString() }?.let(::sanitizeDiagnosticText),
            responseHeaders = safeHeaders,
            currentPositionMs = exo.currentPosition.coerceAtLeast(0L),
            bufferedPositionMs = exo.bufferedPosition.coerceAtLeast(0L),
            durationMs = duration,
            playbackState = stateLabel(exo.playbackState),
            playWhenReady = exo.playWhenReady,
            isPlaying = exo.isPlaying,
            isLoading = exo.isLoading,
            connectionSpeedBps = snapshot.connectionSpeedBps,
            networkBytesLast20Seconds = snapshot.networkBytesLast20Seconds,
            totalNetworkBytes = snapshot.totalNetworkBytes,
            networkActive = snapshot.networkActive,
            videoCodec = snapshot.videoCodec,
            audioCodec = snapshot.audioCodec,
            decoderName = snapshot.decoderName,
            decoderHardware = snapshot.decoderHardware,
            width = snapshot.width,
            height = snapshot.height,
            frameRate = snapshot.frameRate,
            bitrate = snapshot.bitrate,
            droppedFrames = snapshot.droppedFrames,
            networkSamples = snapshot.networkSamples,
            transferEvents = snapshot.transferEvents,
            sessionEvents = snapshot.sessionEvents,
        )
    }

    private fun reflectedValue(target: Any, name: String): Any? = runCatching {
        val suffix = name.replaceFirstChar { it.uppercase() }
        target.javaClass.methods.firstOrNull { it.name == "get" + suffix && it.parameterCount == 0 }?.invoke(target)
            ?: target.javaClass.fields.firstOrNull { it.name == name }?.get(target)
    }.getOrNull()

    private fun reflectedInt(target: Any, name: String): Int? =
        (reflectedValue(target, name) as? Number)?.toInt()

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
        else -> "UNKNOWN($state)"
    }

    private fun computeStatus(): TimeControl = when {
        !exo.playWhenReady || exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED -> TimeControl.PAUSED
        exo.isPlaying -> TimeControl.PLAYING
        else -> TimeControl.WAITING
    }

    override val hasItem: Boolean get() = exo.currentMediaItem != null

    override val position: Double
        get() = if (hasItem) exo.currentPosition / 1000.0 else Double.NaN

    override val duration: Double
        get() = exo.duration.let { if (it == C.TIME_UNSET || it <= 0) Double.NaN else it / 1000.0 }

    override val wantsToPlay: Boolean get() = exo.playWhenReady

    override var speed: Float
        get() = exo.playbackParameters.speed
        set(value) = exo.setPlaybackSpeed(value)

    override fun load(item: VideoItem, start: Double) {
        PlaybackDiagnostics.beginMedia(item.episodeId, item.uri, item.quality, item.codec, item.width, item.height, item.bitrate)
        val meta = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.subtitle)
            .setSubtitle(item.subtitle)
            .setDisplayTitle(item.title)
            .apply {
                if (item.artwork != null) {
                    setArtworkData(item.artwork, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                } else if (item.artworkUri.isNotEmpty()) {
                    setArtworkUri(Uri.parse(item.artworkUri))
                }
            }
            .build()
        val media = MediaItem.Builder()
            .setUri(item.uri)
            .setMediaId(item.episodeId)
            .setMimeType(MimeTypes.VIDEO_MP4)
            .setMediaMetadata(meta)
            .build()
        exo.setMediaItem(media, (start * 1000).toLong().coerceAtLeast(0))
        exo.prepare()
    }

    override fun clear() {
        exo.stop()
        exo.clearMediaItems()
    }

    override fun play() {
        if (exo.playbackState == Player.STATE_IDLE && exo.currentMediaItem != null) exo.prepare()
        exo.play()
    }

    override fun pause() = exo.pause()

    override fun seek(seconds: Double) = exo.seekTo((seconds * 1000).toLong().coerceAtLeast(0))

    /** The video's picture, as width over height; 9:16 until it is known. Picture in picture follows it. */
    var aspect by mutableFloatStateOf(9f / 16f)
        private set
}

/** Only actual codec failures are eligible for automatic quality reduction. */
private fun isDecoderFailure(e: PlaybackException): Boolean = e.errorCode in setOf(
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
)

/** Says why the video stopped, in the viewer's words. */
private fun describe(e: PlaybackException): String = when (e.errorCode) {
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    -> "这台设备解码不了这一集的视频（HEVC），可以在「⋯ › 清晰度」里换低一档试试"
    else -> "视频加载失败，请重试"
}
