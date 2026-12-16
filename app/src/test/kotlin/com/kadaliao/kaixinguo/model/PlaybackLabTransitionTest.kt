package com.kadaliao.kaixinguo.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlaybackLabTransitionTest {
    @Test
    fun transitionSettingsRoundTripAndClamp() {
        val config = PlaybackLabConfig(
            profileId = PlaybackLabPreset.CUSTOM.id,
            transitionModeId = EpisodeTransitionMode.DUAL_RELAY.id,
            queueLeadSeconds = 999,
            queueCrossSeason = false,
            relayLeadSeconds = 1,
            relayPrerenderFirstFrame = false,
            relayHandoffLeadMs = 307,
            suppressControlsOnAutoNext = true,
        ).normalized()
        assertEquals(120, config.queueLeadSeconds)
        assertEquals(3, config.relayLeadSeconds)
        assertEquals(300, config.relayHandoffLeadMs)
        assertEquals(EpisodeTransitionMode.DUAL_RELAY, config.transitionMode)
        assertEquals(config, PlaybackLabConfig.fromJson(JSONObject(config.toJson().toString())))
    }

    @Test
    fun legacySchemaKeepsClassicTransitionEngine() {
        val migrated = PlaybackLabConfig.fromJson(
            JSONObject().put("schemaVersion", 5).put("profileId", PlaybackLabPreset.FLAGSHIP.id),
        )
        assertEquals(EpisodeTransitionMode.CLASSIC, migrated.transitionMode)
        assertFalse(migrated.suppressControlsOnAutoNext)
    }
}
