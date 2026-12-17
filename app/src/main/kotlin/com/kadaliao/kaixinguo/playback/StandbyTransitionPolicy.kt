package com.kadaliao.kaixinguo.playback

import androidx.media3.common.Format

/**
 * Preparing a standby player is always a paused operation. A first-frame request
 * observes whether Media3 can render a frame with an attached Surface; it never
 * authorizes muted playback while the Surface is absent.
 */
internal data class StandbyWarmupPlan(
    val playWhenReady: Boolean,
    val attachSurface: Boolean,
    val observeFirstFrame: Boolean,
)

internal fun standbyWarmupPlan(prerenderFirstFrame: Boolean): StandbyWarmupPlan =
    StandbyWarmupPlan(
        playWhenReady = false,
        attachSurface = prerenderFirstFrame,
        observeFirstFrame = prerenderFirstFrame,
    )

/** Decoder / input formats observed while this slot was inactive, retained across media handoff. */
internal class SlotPlaybackMetadata {
    var videoFormat: Format? = null
    var audioFormat: Format? = null
    var decoderName: String = ""

    fun clear() {
        videoFormat = null
        audioFormat = null
        decoderName = ""
    }

    fun replay(
        onVideoFormat: (Format) -> Unit,
        onAudioFormat: (Format) -> Unit,
        onDecoderInitialized: (String) -> Unit,
    ) {
        videoFormat?.let(onVideoFormat)
        audioFormat?.let(onAudioFormat)
        if (decoderName.isNotBlank()) onDecoderInitialized(decoderName)
    }
}
