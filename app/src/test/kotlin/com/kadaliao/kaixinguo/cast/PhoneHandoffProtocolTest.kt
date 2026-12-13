package com.kadaliao.kaixinguo.cast

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneHandoffProtocolTest {
    private val deviceId = "receiver-device-123"

    @Test
    fun acceptsMatchingPlayRequestAndPreservesResumePosition() {
        val request = parsePhoneHandoffRequest(
            body(target = deviceId, episode = 7, positionMs = 91_250L),
            deviceId,
        )

        assertNotNull(request)
        assertEquals("transfer-1", request!!.transferId)
        assertEquals("series-abc", request.payload.seriesId)
        assertEquals(7, request.payload.episode)
        assertEquals(91_250L, request.payload.positionMs)
    }

    @Test
    fun rejectsRequestForAnotherDevice() {
        assertNull(parsePhoneHandoffRequest(body(target = "somebody-else"), deviceId))
    }

    @Test
    fun rejectsUnsupportedProtocolAndType() {
        assertNull(parsePhoneHandoffRequest(body(target = deviceId, protocol = 2), deviceId))
        assertNull(parsePhoneHandoffRequest(body(target = deviceId, type = "diagnostic"), deviceId))
    }

    @Test
    fun rejectsInvalidEpisodeAndResumePosition() {
        assertNull(parsePhoneHandoffRequest(body(target = deviceId, episode = 0), deviceId))
        assertNull(parsePhoneHandoffRequest(body(target = deviceId, positionMs = -1L), deviceId))
    }

    @Test
    fun rejectsMalformedAndOversizedRequests() {
        assertNull(parsePhoneHandoffRequest("{", deviceId))
        assertNull(parsePhoneHandoffRequest(" ".repeat(9 * 1024), deviceId))
    }

    private fun body(
        target: String,
        episode: Int = 2,
        positionMs: Long = 12_000L,
        protocol: Int = 1,
        type: String = "play",
    ): String = JSONObject()
        .put("protocol", protocol)
        .put("type", type)
        .put("transferId", "transfer-1")
        .put("targetDeviceId", target)
        .put("seriesId", "series-abc")
        .put("episode", episode)
        .put("positionMs", positionMs)
        .toString()
}
