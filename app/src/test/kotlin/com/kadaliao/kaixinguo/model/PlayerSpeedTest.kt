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
}
