package com.kadaliao.kaixinguo.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticInboxTimeTest {
    @Test
    fun formatsReceivedTimeInTheDeviceLocalTimeZone() {
        val value = "2026-12-10T03:04:05Z"
        val expected = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            .withZone(ZoneId.systemDefault())
            .format(Instant.parse(value))

        assertEquals(expected, formatDiagnosticReceivedAt(value))
    }

    @Test
    fun reportsUnknownTimeForInvalidLegacyValue() {
        assertEquals("接收时间未知", formatDiagnosticReceivedAt("not-a-timestamp"))
    }
}
