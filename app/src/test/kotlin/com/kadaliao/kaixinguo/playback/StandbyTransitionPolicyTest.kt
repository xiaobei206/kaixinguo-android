package com.kadaliao.kaixinguo.playback

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StandbyTransitionPolicyTest {
    @Test
    fun firstFramePrerenderNeverStartsMutedStandbyPlayback() {
        val plan = standbyWarmupPlan(prerenderFirstFrame = true)
        assertFalse(plan.playWhenReady)
        assertTrue(plan.attachSurface)
        assertTrue(plan.observeFirstFrame)
        val disabled = standbyWarmupPlan(prerenderFirstFrame = false)
        assertFalse(disabled.attachSurface)
        assertFalse(disabled.observeFirstFrame)
        assertFalse(disabled.playWhenReady)
    }

    @Test
    fun inactiveSlotMetadataCanBeRestoredAfterBeginMediaResetsDiagnostics() {
        val metadata = SlotPlaybackMetadata()
        val video = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1920)
            .setHeight(1080)
            .build()
        val audio = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()
        metadata.videoFormat = video
        metadata.audioFormat = audio
        metadata.decoderName = "c2.android.avc.decoder"

        var seenVideo: Format? = null
        var seenAudio: Format? = null
        var seenDecoder = ""
        metadata.replay(
            onVideoFormat = { seenVideo = it },
            onAudioFormat = { seenAudio = it },
            onDecoderInitialized = { seenDecoder = it },
        )

        assertSame(video, seenVideo)
        assertSame(audio, seenAudio)
        org.junit.Assert.assertEquals("c2.android.avc.decoder", seenDecoder)
    }

    @Test
    fun clearingSlotMetadataPreventsStaleFormatsFromLeakingIntoNextEpisode() {
        val metadata = SlotPlaybackMetadata()
        metadata.videoFormat = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build()
        metadata.audioFormat = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
        metadata.decoderName = "old-decoder"

        metadata.clear()

        assertTrue(metadata.videoFormat == null)
        assertTrue(metadata.audioFormat == null)
        assertTrue(metadata.decoderName.isEmpty())
    }
}
