package com.kadaliao.kaixinguo.playback

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.BitSet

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

    @Test
    fun bitRangeAccountingCountsOnlyPreviouslyValidBytesAcrossHoles() {
        val bits = BitSet()
        bits.set(2, 8)
        bits.set(10, 13)

        assertEquals(4, countSetBitsForRange(bits, 4, 10))
        assertEquals(6, countSetBitsForRange(bits, 2, 8))
        assertEquals(3, countSetBitsForRange(bits, 10, 20))
        assertEquals(0, countSetBitsForRange(bits, 8, 10))
        assertEquals(0, countSetBitsForRange(bits, 12, 11))
    }

    @Test
    fun uiHiddenDoesNotTrimRamCacheButRealPressureUsesDefinedBudgets() {
        val allocated = 120L

        assertNull(ramTrimTargetBytes(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, allocated))
        assertNull(ramTrimTargetBytes(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE, allocated))
        assertEquals(60L, ramTrimTargetBytes(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, allocated))
        assertEquals(60L, ramTrimTargetBytes(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, allocated))
        assertEquals(30L, ramTrimTargetBytes(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, allocated))
        assertEquals(30L, ramTrimTargetBytes(ComponentCallbacks2.TRIM_MEMORY_MODERATE, allocated))
        assertEquals(0L, ramTrimTargetBytes(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, allocated))
    }
