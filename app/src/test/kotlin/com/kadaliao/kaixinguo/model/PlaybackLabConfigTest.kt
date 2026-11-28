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
    }

    @Test
    fun settingsAreClampedToTheDisplayedRanges() {
        val config = PlaybackLabConfig(
            profileId = PlaybackLabPreset.CUSTOM.id,
            delaySeconds = 900,
            resourceDepth = -4,
        ).normalized()

        assertEquals(60, config.delaySeconds)
        assertEquals(1, config.resourceDepth)
    }

    @Test
    fun configRoundTripsThroughJson() {
        val expected = PlaybackLabConfig(
            profileId = PlaybackLabPreset.CUSTOM.id,
            prewarmEnabled = false,
            delaySeconds = 17,
            resourceDepth = 4,
        )
        val actual = PlaybackLabConfig.fromJson(JSONObject(expected.toJson().toString()))

        assertEquals(expected, actual)
        assertFalse(actual.prewarmEnabled)
    }

    @Test
    fun unknownProfileFallsBackAndDepthCannotExceedFive() {
        val config = PlaybackLabConfig.fromJson(
            JSONObject().put("profileId", "not-a-profile").put("resourceDepth", 99),
        )

        assertEquals(PlaybackLabPreset.CUSTOM, config.profile)
        assertEquals(5, config.resourceDepth)
        assertTrue(config.prewarmEnabled)
    }
}
