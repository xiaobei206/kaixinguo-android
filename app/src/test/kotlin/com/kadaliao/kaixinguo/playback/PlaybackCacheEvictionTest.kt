package com.kadaliao.kaixinguo.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackCacheEvictionTest {
    @Test
    fun lockedSpanDoesNotBlockLaterEvictionOrLoopForever() {
        val attempted = mutableListOf<String>()

        val remaining = trimSpanSnapshot(
            candidates = listOf("locked", "removable"),
            currentBytes = 12L,
            limitBytes = 4L,
        ) { span ->
            attempted += span
            when (span) {
                "locked" -> 12L
                else -> 2L
            }
        }

        assertEquals(listOf("locked", "removable"), attempted)
        assertEquals(2L, remaining)
    }

    @Test
    fun failedRemovalIsAttemptedOnceAndLaterCandidatesAreStillTried() {
        val attempted = mutableListOf<String>()

        val remaining = trimSpanSnapshot(
            candidates = listOf("broken", "removable"),
            currentBytes = 12L,
            limitBytes = 4L,
        ) { span ->
            attempted += span
            check(span != "broken")
            3L
        }

        assertEquals(listOf("broken", "removable"), attempted)
        assertEquals(3L, remaining)
    }
}
