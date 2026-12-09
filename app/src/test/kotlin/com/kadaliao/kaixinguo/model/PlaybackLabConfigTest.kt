package com.kadaliao.kaixinguo.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackLabConfigTest {
    @Test
    fun presetsUseExpectedRealPrewarmSettings() {
        assertEquals(9, PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT).delaySeconds)
        assertEquals(1, PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT).resourceDepth)
        assertEquals(5, PlaybackLabConfig.forPreset(PlaybackLabPreset.OPTIMIZED).delaySeconds)
        assertEquals(2, PlaybackLabConfig.forPreset(PlaybackLabPreset.OPTIMIZED).resourceDepth)
        assertEquals(3, PlaybackLabConfig.forPreset(PlaybackLabPreset.FLAGSHIP).delaySeconds)
        assertEquals(2, PlaybackLabConfig.forPreset(PlaybackLabPreset.FLAGSHIP).resourceDepth)
        assertEquals(128, PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT).ramLimitMiB)
        assertFalse(PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT).mediaPrefetchEnabled)
        assertEquals(DiskCacheMode.ON_DEMAND, PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT).diskMode)
        assertEquals(DiskCacheMode.ACTIVE, PlaybackLabConfig.forPreset(PlaybackLabPreset.OPTIMIZED).diskMode)
        assertEquals(DiskCacheMode.OFF, PlaybackLabConfig.forPreset(PlaybackLabPreset.FLAGSHIP).diskMode)
        assertEquals(2048, PlaybackLabConfig.forPreset(PlaybackLabPreset.FLAGSHIP).ramLimitMiB)
    }

    @Test
    fun settingsAreClampedToTheDisplayedRanges() {
        val config = PlaybackLabConfig(
            profileId = PlaybackLabPreset.CUSTOM.id,
            delaySeconds = 900,
            resourceDepth = -4,
            ramLimitMiB = 99999,
            diskLimitMiB = -50,
            prefetchLimitMiB = 9999,
            mediaPrefetchDepth = 999,
            backCacheEpisodes = -4,
        ).normalized()

        assertEquals(60, config.delaySeconds)
        assertEquals(1, config.resourceDepth)
        assertEquals(4096, config.ramLimitMiB)
        assertEquals(0, config.diskLimitMiB)
        assertEquals(1024, config.prefetchLimitMiB)
        assertEquals(50, config.mediaPrefetchDepth)
        assertEquals(0, config.backCacheEpisodes)
    }

    @Test
    fun configRoundTripsThroughJson() {
        val expected = PlaybackLabConfig(
            profileId = PlaybackLabPreset.CUSTOM.id,
            prewarmEnabled = false,
            delaySeconds = 17,
            resourceDepth = 4,
            ramLimitMiB = 1024,
            diskModeId = DiskCacheMode.ACTIVE.id,
            diskLimitMiB = 1536,
            mediaPrefetchEnabled = true,
            prefetchLimitMiB = 0,
            mediaPrefetchDepth = 30,
            backCacheEpisodes = 0,
        )
        val actual = PlaybackLabConfig.fromJson(JSONObject(expected.toJson().toString()))

        assertEquals(expected, actual)
        assertFalse(actual.prewarmEnabled)
        assertEquals(30, actual.mediaPrefetchDepth)
        assertEquals(0, actual.backCacheEpisodes)
        assertEquals(0, actual.prefetchLimitMiB)
    }

    @Test
    fun previousOnDemandConfigsDoNotSuddenlyStartBodyPrefetching() {
        val legacyDefault = PlaybackLabConfig.fromJson(
            JSONObject()
                .put("schemaVersion", 2)
                .put("profileId", PlaybackLabPreset.DEFAULT.id)
                .put("diskModeId", DiskCacheMode.ON_DEMAND.id)
                .put("mediaPrefetchEnabled", true),
        )
        assertFalse(legacyDefault.mediaPrefetchEnabled)

        val legacyOptimized = PlaybackLabConfig.fromJson(
            JSONObject()
                .put("schemaVersion", 2)
                .put("profileId", PlaybackLabPreset.OPTIMIZED.id)
                .put("diskModeId", DiskCacheMode.ACTIVE.id)
                .put("mediaPrefetchEnabled", true),
        )
        assertTrue(legacyOptimized.mediaPrefetchEnabled)
    }

    @Test
    fun unknownProfileFallsBackAndDepthCannotExceedFive() {
        val config = PlaybackLabConfig.fromJson(
            JSONObject().put("profileId", "not-a-profile").put("resourceDepth", 99),
        )

        assertEquals(PlaybackLabPreset.CUSTOM, config.profile)
        assertEquals(5, config.resourceDepth)
        assertTrue(config.prewarmEnabled)
        assertEquals(DiskCacheMode.ON_DEMAND, config.diskMode)
        assertFalse(config.mediaPrefetchEnabled)
    }
}
