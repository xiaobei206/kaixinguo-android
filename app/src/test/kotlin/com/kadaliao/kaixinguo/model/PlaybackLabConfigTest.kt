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
    fun legacySingleProfileMigratesToIndependentMobileAndWifiProfiles() {
        val legacy = JSONObject()
            .put("schemaVersion", 3)
            .put("profileId", PlaybackLabPreset.DEFAULT.id)
            .put("prewarmEnabled", true)
            .put("delaySeconds", 9)
            .put("resourceDepth", 1)
            .put("ramLimitMiB", 128)
            .put("diskModeId", DiskCacheMode.ON_DEMAND.id)
            .put("diskLimitMiB", 1024)
            .put("mediaPrefetchEnabled", false)
            .put("prefetchLimitMiB", 128)

        val settings = PlaybackLabSettings.fromJson(legacy)

        assertEquals(2, settings.mobileConfig.backCacheEpisodes)
        assertEquals(0, settings.mobileConfig.mediaPrefetchDepth)
        assertEquals(1, settings.wifiConfig.resourceDepth)
        assertEquals(0, settings.wifiConfig.mediaPrefetchDepth)
        assertEquals(2, settings.wifiConfig.backCacheEpisodes)
        assertEquals(DiskCacheMode.ON_DEMAND, settings.wifiConfig.diskMode)
        assertFalse(settings.wifiConfig.mediaPrefetchEnabled)
        assertEquals(128, settings.wifiConfig.prefetchLimitMiB)
        assertEquals(128, settings.wifiConfig.ramLimitMiB)
        assertEquals(1024, settings.wifiConfig.diskLimitMiB)
    }

    @Test
    fun legacyGeneratedAggressiveWifiProfileMigratesButCustomWifiProfileIsPreserved() {
        val mobile = PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT)
        val generatedWifi = mobile.copy(
            profileId = PlaybackLabPreset.CUSTOM.id,
            delaySeconds = 5,
            resourceDepth = 5,
            ramLimitMiB = 512,
            diskModeId = DiskCacheMode.ACTIVE.id,
            diskLimitMiB = 4096,
            mediaPrefetchEnabled = true,
            prefetchLimitMiB = 0,
            mediaPrefetchDepth = 30,
            backCacheEpisodes = 0,
        )
        val legacySaved = JSONObject()
            .put("schemaVersion", 4)
            .put("mobileConfig", mobile.toJson())
            .put("wifiConfig", generatedWifi.toJson())

        val migrated = PlaybackLabSettings.fromJson(legacySaved)
        assertEquals(PlaybackLabPreset.DEFAULT.id, migrated.wifiConfig.profileId)
        assertEquals(DiskCacheMode.ON_DEMAND, migrated.wifiConfig.diskMode)
        assertFalse(migrated.wifiConfig.mediaPrefetchEnabled)
        assertEquals(1, migrated.wifiConfig.resourceDepth)

        val editedWifi = generatedWifi.copy(mediaPrefetchDepth = 12)
        val explicitlyCustomized = JSONObject()
            .put("schemaVersion", 4)
            .put("mobileConfig", mobile.toJson())
            .put("wifiConfig", editedWifi.toJson())
        assertEquals(editedWifi, PlaybackLabSettings.fromJson(explicitlyCustomized).wifiConfig)
    }

    @Test
    fun networkProfilesRoundTripIndependently() {
        val mobile = PlaybackLabConfig.forPreset(PlaybackLabPreset.DEFAULT).copy(backCacheEpisodes = 2)
        val wifi = PlaybackLabConfig.forPreset(PlaybackLabPreset.CUSTOM).copy(
            profileId = PlaybackLabPreset.CUSTOM.id,
            resourceDepth = 5,
            diskModeId = DiskCacheMode.ACTIVE.id,
            ramLimitMiB = 512,
            diskLimitMiB = 4096,
            mediaPrefetchEnabled = true,
            mediaPrefetchDepth = 30,
            backCacheEpisodes = 0,
            prefetchLimitMiB = 0,
        )
        val restored = PlaybackLabSettings.fromJson(PlaybackLabSettings(mobile, wifi).toJson())

        assertEquals(mobile, restored.mobileConfig)
        assertEquals(wifi, restored.wifiConfig)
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
