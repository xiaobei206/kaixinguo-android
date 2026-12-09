package com.kadaliao.kaixinguo.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class TvHandoffReadLineTest {
    @Test
    fun readsNormalLineAndTrimsCrLf() {
        val input = ByteArrayInputStream("""{"accepted":true}""".plus("\r\n").toByteArray())
        assertEquals("""{"accepted":true}""", readLineLimited(input, 8_192))
    }

    @Test
    fun rejectsOversizedResponseBeforeBuildingAnUnboundedString() {
        val oversized = ByteArray(10_000) { 'a'.code.toByte() }
        assertThrows(TvHandoffException::class.java) {
            readLineLimited(ByteArrayInputStream(oversized), 8_192)
        }
    }
}
