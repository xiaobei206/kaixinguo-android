package com.kadaliao.kaixinguo.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class StreamCacheIdentityTest {
    @Test
    fun identityIsStableForSameCanonicalUrlAndKey() {
        val key = ByteArray(16) { it.toByte() }
        val first = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://cdn.example.test/drama/episode.mp4"),
            key,
        )
        val rotatedSignature = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://cdn.example.test/drama/episode.mp4"),
            key.copyOf(),
        )

        assertEquals(first, rotatedSignature)
    }

    @Test
    fun identitySeparatesDifferentSourcesAndDifferentKeys() {
        val key = ByteArray(16) { it.toByte() }
        val baseline = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://cdn.example.test/drama/episode.mp4"),
            key,
        )
        val differentKey = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://cdn.example.test/drama/episode.mp4"),
            key.copyOf().apply { this[0] = (this[0] + 1).toByte() },
        )
        val differentSource = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://other.example.test/drama/episode.mp4"),
            key,
        )
        val clearStream = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://cdn.example.test/drama/episode.mp4"),
            null,
        )

        assertNotEquals(baseline, differentKey)
        assertNotEquals(baseline, differentSource)
        assertNotEquals(baseline, clearStream)
    }

    @Test
    fun identitySeparatesFallbackSourceOrderAndEpisodeCacheIds() {
        val key = byteArrayOf(1, 2, 3)
        val primaryThenBackup = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://cdn.example.test/primary.mp4", "https://cdn.example.test/backup.mp4"),
            key,
        )
        val reversed = streamCacheIdentityDigest(
            "series|episode|720",
            listOf("https://cdn.example.test/backup.mp4", "https://cdn.example.test/primary.mp4"),
            key,
        )
        val differentEpisode = streamCacheIdentityDigest(
            "series|episode-2|720",
            listOf("https://cdn.example.test/primary.mp4", "https://cdn.example.test/backup.mp4"),
            key,
        )

        assertNotEquals(primaryThenBackup, reversed)
        assertNotEquals(primaryThenBackup, differentEpisode)
    }
}
