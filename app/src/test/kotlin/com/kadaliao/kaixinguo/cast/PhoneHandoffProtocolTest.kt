package com.kadaliao.kaixinguo.cast

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun rejectsControlCharactersInTransferIds() {
        val badProbe = JSONObject()
            .put("protocol", 1)
            .put("type", "device_info")
            .put("transferId", "probe\u0001id")
            .toString()
        assertNull(parsePhoneDeviceInfoRequest(badProbe))

        val badPlay = JSONObject(body(target = deviceId))
            .put("transferId", "transfer\n1")
            .toString()
        assertNull(parsePhoneHandoffRequest(badPlay, deviceId))
    }

    @Test
    fun mapsRedmiCertificationCodesToReadableMarketNames() {
        assertEquals("Redmi K50", RelayDeviceNames.readableModelName("Xiaomi 22041211AC"))
        assertEquals("REDMI K80 Pro ALSC", RelayDeviceNames.readableModelName("24127RK2CC"))
        assertEquals("REDMI K90 Pro Max ALSC", RelayDeviceNames.readableModelName("25102RK69C"))
    }

    @Test
    fun usesHumanModelNameAndKeepsOnlyExistingCodeInPhoneDetail() {
        assertEquals(
            "Redmi K50",
            RelayDeviceNames.discoveredDisplayName("开心果 Android", "Xiaomi", "22041211AC", true, "service"),
        )
        assertEquals(
            "编号 a21521",
            RelayDeviceNames.detail("Redmi K50", "Xiaomi", "Redmi K50", "a21521", true),
        )
    }

    @Test
    fun parsesDeviceInfoProbeAndAppleHardwareModels() {
        val probe = JSONObject()
            .put("protocol", 1)
            .put("type", "device_info")
            .put("transferId", "probe-1")
            .toString()
        assertEquals("probe-1", parsePhoneDeviceInfoRequest(probe)?.transferId)

        val ack = JSONObject()
            .put("protocol", 1)
            .put("type", "device_info_ack")
            .put("transferId", "probe-1")
            .put("accepted", true)
            .put("deviceId", "ios-uuid-1")
            .put("displayName", "iPhone14,2")
            .put("manufacturer", "Apple")
            .put("model", "iPhone14,2")
            .put("shortCode", "99aabb")
            .put("deviceType", "phone")
            .put("platform", "ios")
            .put("appName", "贝小果")
            .toString()
        val parsed = parseDeviceInfoReply(ack, "probe-1")
        assertEquals("ios-uuid-1", parsed.deviceId)
        assertEquals("贝小果", parsed.appName)
        assertEquals("iPhone 13 Pro", RelayDeviceNames.readableModelName(parsed.model))
        assertEquals(
            "iPhone 13 Pro",
            RelayDeviceNames.discoveredDisplayName(parsed.displayName, parsed.manufacturer, parsed.model, true, "beixiaoguo-ios"),
        )
    }

    @Test
    fun preservesOptionalTitleAndSenderFieldsOnPlayRequest() {
        val raw = JSONObject(body(target = deviceId, episode = 5, positionMs = 83_000L))
            .put("seriesTitle", "测试剧名")
            .put("senderName", "客厅电视")
            .put("senderDeviceId", "tv-1")
            .put("senderDeviceType", "tv")
            .toString()
        val parsed = parsePhoneHandoffRequest(raw, deviceId)
        assertNotNull(parsed)
        assertEquals("测试剧名", parsed!!.payload.seriesTitle)
        assertEquals("客厅电视", parsed.payload.senderName)
        assertEquals("tv", parsed.payload.senderDeviceType)
        assertEquals("01:23", RelayDeviceNames.formatPositionMs(parsed.payload.positionMs))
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
    @Test
    fun clampsTailHandoffPositionAwayFromImmediateEof() {
        assertEquals(0.0, clampHandoffPositionSeconds(Double.NaN, 120.0), 0.0)
        assertEquals(42.5, clampHandoffPositionSeconds(42.5, 120.0), 0.001)
        assertEquals(118.0, clampHandoffPositionSeconds(119.5, 120.0), 0.001)
        assertEquals(118.0, clampHandoffPositionSeconds(125.0, 120.0), 0.001)
        assertEquals(1.0, clampHandoffPositionSeconds(1.0, 1.5), 0.001)
    }

    @Test
    fun sanitizesTransferIdsForRejectedReplies() {
        assertEquals("transfer-1", sanitizeHandoffTransferId("\u0000 transfer\n-1\u0007"))
        assertEquals(80, sanitizeHandoffTransferId("x".repeat(100)).length)
    }

    @Test
    fun playAckRequiresExactTypeAndPlayingStateAndAddsSenderPlatform() {
        assertEquals("iPhone 17 Pro Max", RelayDeviceNames.readableModelName("iPhone18,2"))
        val payload = TvHandoffPayload(seriesId = "s-1", episode = 3, positionMs = 5000L)
        assertEquals("android", payload.toJson("tx-1", "tv-1").getString("senderPlatform"))
        fun line(type: String?, state: String?): String {
            val json = JSONObject().put("protocol", 1).put("transferId", "tx-1").put("deviceId", "tv-1").put("accepted", true)
            if (type != null) json.put("type", type)
            if (state != null) json.put("state", state)
            return json.toString()
        }
        val duplicate = parsePlayAckResponse(line("play_ack", "duplicate"), "tx-1", "tv-1", "客厅电视", "tv", payload, "电视")
        assertFalse(duplicate.accepted)
        assertEquals("duplicate", duplicate.state)
        val missingState = parsePlayAckResponse(line("play_ack", null), "tx-1", "tv-1", "客厅电视", "tv", payload, "电视")
        assertFalse(missingState.accepted)
        assertTrue(runCatching {
            parsePlayAckResponse(line(null, "playing"), "tx-1", "tv-1", "客厅电视", "tv", payload, "电视")
        }.isFailure)
    }


}
