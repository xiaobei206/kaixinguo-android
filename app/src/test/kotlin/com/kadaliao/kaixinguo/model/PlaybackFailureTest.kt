package com.kadaliao.kaixinguo.model

import dev.openhongguo.ErrorCode
import dev.openhongguo.OpenhongguoException
import com.kadaliao.kaixinguo.DebugCategory
import com.kadaliao.kaixinguo.DebugCenter
import com.kadaliao.kaixinguo.DebugPreset
import com.kadaliao.kaixinguo.DebugVerbosity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackFailureTest {
    @Test
    fun sanitizerRedactsSecretWithoutConsumingFollowingFields() {
        val safe = sanitizeDiagnosticText("token=very-secret status=ready attempt=3")
        assertFalse(safe.contains("very-secret"))
        assertTrue(safe.contains("status=ready"))
        assertTrue(safe.contains("attempt=3"))
    }

    @Test
    fun sdkDiagnosticsKeepsPatchedProfileIdentityEvents() {
        val catalog = "catalog profile: unique-catalog-profile-test"
        val playback = "active playback profile refreshed: unique-playback-profile-test"
        SdkDiagnostics.record(catalog)
        SdkDiagnostics.record(playback)
        val messages = SdkDiagnostics.snapshot().map { it.message }
        assertTrue(messages.any { it.contains("unique-catalog-profile-test") })
        assertTrue(messages.any { it.contains("unique-playback-profile-test") })
    }

    @Test
    fun preservesServerBusinessCodeAndMessageFromSdkError() {
        val error = OpenhongguoException(
            ErrorCode.PARAM_INVALID,
            "openhongguo: invalid request (code 100103, PARAM_INVALID)",
        )
        val failure = PlaybackFailure.from(error, "episode-1", emptyList())

        assertEquals("100103", failure.serverBusinessCode)
        assertEquals("PARAM_INVALID", failure.serverErrorName)
        assertEquals("invalid request", failure.serverErrorMessage)
        assertEquals("PARAM_INVALID", failure.sdkCode)
        assertFalse(failure.canRefreshDevice)
    }

    @Test
    fun emptyAnonymousResponseDoesNotInventServerBusinessCode() {
        val error = OpenhongguoException(
            ErrorCode.ANONYMOUS_LIMITED,
            "openhongguo: anonymous response was empty",
        )
        val failure = PlaybackFailure.from(error, "episode-2", emptyList())

        assertNull(failure.serverBusinessCode)
        assertNull(failure.serverErrorMessage)
        assertTrue(failure.canRefreshDevice)
        assertTrue(failure.responseBodyNote.contains("响应体为空"))
    }

    @Test
    fun associatesHttpStatusAndEndpointWithTheMostRecentPlaybackRequest() {
        val trace = SdkApiTrace(
            time = "2026-11-21T01:00:00Z",
            message = "HTTP POST https://api.example/novel/player/video_model/v1/ -> 200",
            method = "POST",
            endpoint = "api.example/novel/player/video_model/v1/",
            httpStatus = 200,
        )
        val failure = PlaybackFailure.from(
            OpenhongguoException(ErrorCode.ANONYMOUS_LIMITED, "openhongguo: anonymous response was empty"),
            "episode-3",
            listOf(trace),
        )

        assertEquals(200, failure.httpStatus)
        assertEquals("api.example/novel/player/video_model/v1/", failure.endpoint)
    }
    @Test
    fun media3HttpRangeFailureExportsRequestNetworkCodecAndCauseDetails() {
        val detail = VideoFailureDetails(
            errorCode = 2000,
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            exceptionType = "HttpDataSource.InvalidResponseCodeException",
            exceptionMessage = "Response code: 416",
            causeChain = listOf(
                "HttpDataSource.InvalidResponseCodeException: Response code: 416",
                "java.io.IOException: range not satisfiable",
            ),
            stackTrace = listOf("at androidx.media3.datasource.DefaultHttpDataSource.open"),
            mediaUri = "kaixinguo-stream://episode/episode-1",
            requestUri = "https://cdn.example/video/episode-1.mp4",
            requestMethod = "GET",
            requestPosition = 65536L,
            requestLength = 65536L,
            httpStatus = 416,
            httpResponseMessage = "Range Not Satisfiable",
            responseHeaders = listOf(
                "Content-Type: video/mp4",
                "Content-Range: bytes */123456",
                "Accept-Ranges: bytes",
                "Server: openresty",
            ),
            currentPositionMs = 12000L,
            bufferedPositionMs = 12500L,
            durationMs = 360000L,
            playbackState = "BUFFERING",
            playWhenReady = true,
            isPlaying = false,
            isLoading = true,
            connectionSpeedBps = 1024L,
            networkBytesLast20Seconds = 65536L,
            totalNetworkBytes = 262144L,
            networkActive = false,
            videoCodec = "hvc1",
            audioCodec = "mp4a.40.2",
            decoderName = "c2.qti.hevc.decoder",
            decoderHardware = true,
            width = 1920,
            height = 1080,
            frameRate = 30f,
            bitrate = 2500000,
            droppedFrames = 7L,
            networkSamples = listOf(1024L, 2048L, 0L),
            transferEvents = listOf("GET https://cdn.example/video/episode-1.mp4 range=65536+65536 received=0 bytes duration=90 ms"),
            sessionEvents = listOf("Media3 error ERROR_CODE_IO_BAD_HTTP_STATUS"),
        )

        val report = PlaybackFailure.fromVideoError(detail, "episode-1", emptyList()).toReport()

        assertTrue(report.contains("ERROR_CODE_IO_BAD_HTTP_STATUS"))
        assertTrue(report.contains("HTTP 状态码：416"))
        assertTrue(report.contains("Range 起始偏移：65536"))
        assertTrue(report.contains("Content-Range: bytes */123456"))
        assertTrue(report.contains("c2.qti.hevc.decoder"))
        assertTrue(report.contains("累计丢帧：7"))
        assertTrue(report.contains("received=0 bytes"))
    }

    @Test
    fun fallbackReportExistsEvenWhenFailureHasNoMediaException() {
        val report = PlaybackFailure.fallback("视频加载失败", "episode-2", emptyList()).toReport()
        assertTrue(report.contains("PLAYER_FAILURE_NO_MEDIA_DIAGNOSTIC"))
        assertTrue(report.contains("应用版本："))
        assertTrue(report.contains("网络状态："))
        assertTrue(report.contains("建议刷新匿名设备重试：false"))
    }

    @Test
    fun media3FailureReportNeverExportsUrlQueryCredentials() {
        val detail = VideoFailureDetails(
            errorCode = 2000, errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            exceptionType = "java.io.IOException",
            exceptionMessage = "failed https://cdn.example/video.mp4?token=super-secret&signature=also-secret",
            causeChain = emptyList(), stackTrace = emptyList(),
            mediaUri = null, requestUri = "https://cdn.example/video.mp4",
            requestMethod = "GET", requestPosition = 0L, requestLength = -1L,
            httpStatus = null, httpResponseMessage = null, responseHeaders = emptyList(),
            currentPositionMs = 0L, bufferedPositionMs = 0L, durationMs = null,
            playbackState = "BUFFERING", playWhenReady = true, isPlaying = false, isLoading = true,
            connectionSpeedBps = 0L, networkBytesLast20Seconds = 0L, totalNetworkBytes = 0L,
            networkActive = false, videoCodec = "", audioCodec = "", decoderName = "",
            decoderHardware = null, width = 0, height = 0, frameRate = 0f, bitrate = 0,
            droppedFrames = 0L, networkSamples = emptyList(), transferEvents = emptyList(), sessionEvents = emptyList(),
        )
        val report = PlaybackFailure.fromVideoError(detail, "episode-3", emptyList()).toReport()

        assertFalse(report.contains("super-secret"))
        assertFalse(report.contains("also-secret"))
        assertTrue(report.contains("<query-redacted>"))
    }

    @Test
    fun fallbackRecovers110001HttpResponseFromRecentSdkPlaybackTrace() {
        val trace = SdkApiTrace(
            time = "2026-12-03T11:42:35.413288Z",
            message = "playback response method=POST url=https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_detail/v1/ status=200 transferred_bytes=125 decoded_bytes=125 content_type=application/json content_encoding= duration_ms=126 stage=server_business_error server_trace=x-tt-logid=trace-110001",
        )
        val failure = PlaybackFailure.fallback(
            "openhongguo: 未知异常 (code 110001, unknown)",
            "episode-110001",
            listOf(trace),
        )
        val report = failure.toReport()

        assertEquals("110001", failure.serverBusinessCode)
        assertEquals("unknown", failure.serverErrorName)
        assertEquals("未知异常", failure.serverErrorMessage)
        assertEquals(200, failure.httpStatus)
        assertEquals("POST", failure.requestMethod)
        assertEquals("api5-normal-sinfonlinea.fqnovel.com/novel/player/video_detail/v1/", failure.endpoint)
        assertEquals(125, failure.responseBytes)
        assertEquals(125, failure.decodedResponseBytes)
        assertEquals("application/json", failure.responseContentType)
        assertTrue(failure.canRefreshDevice)
        assertTrue(report.contains("stage=server_business_error"))
        assertTrue(report.contains("建议刷新匿名设备重试：true"))
    }


    @Test
    fun debugCenterExportsUnifiedHeaderAndPresets() {
        assertEquals(40, DebugVerbosity.COMPACT.exportLimitPerCategory)
        assertEquals(250, DebugVerbosity.DETAILED.exportLimitPerCategory)
        assertEquals(setOf(DebugCategory.PLAYBACK), DebugPreset.PLAYBACK_TRANSITION.categories)
        assertEquals(setOf(DebugCategory.HANDOFF), DebugPreset.HANDOFF_DEBUG.categories)
        val report = DebugCenter.buildReport("snapshot=ok", emptySet())
        assertTrue(report.contains("=== BEIXIAOGUO DIAGNOSTIC REPORT v1 ==="))
        assertTrue(report.contains("app=kaixinguo-android"))
        assertEquals(6, DebugCenter.shortFingerprint("550e8400-e29b-41d4-a716-446655440000").length)
    }


}
