package com.kadaliao.kaixinguo.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSpeedTest {
    @Test
    fun speedOptionsIncludeTwoPointFiveBetweenTwoAndThree() {
        assertEquals(
            listOf(0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f, 4f, 5f),
            Player.speeds,
        )
        assertTrue(Player.speeds.all { it > 0f })
        assertEquals(Player.speeds.size, Player.speeds.distinct().size)
        assertEquals(Player.speeds, Player.speeds.sorted())
    }
    
    @Test
    fun fineSpeedSnapsToTenthsAndStaysWithinTheSliderRange() {
        assertEquals(2.6f, Player.snapSpeed(2.64f), 0.0001f)
        assertEquals(2.7f, Player.snapSpeed(2.66f), 0.0001f)
        assertEquals(0.5f, Player.snapSpeed(0.1f), 0.0001f)
        assertEquals(5f, Player.snapSpeed(5.8f), 0.0001f)
        assertEquals(44, Player.SPEED_SLIDER_STEPS)
    }

    @Test
    fun speedTextHidesBinaryFloatArtifacts() {
        assertEquals("0.9", Player.speedText(0.90000004f))
        assertEquals("0.7", Player.speedText(0.69999999f))
        assertEquals("0.75", Player.speedText(0.75f))
        assertEquals("1.25", Player.speedText(1.25f))
        assertEquals("2.6", Player.speedText(Player.snapSpeed(2.64f)))
        assertEquals("5", Player.speedText(5f))
    }
}
