package dev.zedlink.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogTest {
    @Test fun sanitizesSecretsUrlsAndPrivateIps() {
        val raw = "Failed Bearer superSecretToken123 to https://my-host.shares.zrok.io/v1/rpc " +
            "from 192.168.1.42 and 100.101.23.36 token=0123456789abcdef0123456789abcdef0123456789abcdef"
        val clean = DiagnosticLog.sanitize(raw)
        assertFalse(clean.contains("superSecretToken123"))
        assertFalse(clean.contains("my-host.shares.zrok.io"))
        assertFalse(clean.contains("192.168.1.42"))
        assertFalse(clean.contains("100.101.23.36"))
        assertFalse(clean.contains("0123456789abcdef0123456789abcdef"))
        assertTrue(clean.contains("Bearer <redacted>"))
        assertTrue(clean.contains("<url>"))
        assertTrue(clean.contains("<ip>"))
        assertTrue(clean.contains("<hex>"))
    }

    @Test fun sanitizesHostsAndIpv6WithoutRedactingTimestamps() {
        val raw = "2026-12-22T14:55:00Z failed connecting to my-node.shares.zrok.io, laptop.tail123.ts.net, host.local, fd7a:115c:a1e0::53 and ::1"
        val clean = DiagnosticLog.sanitize(raw)
        assertTrue(clean.contains("2026-12-22T14:55:00Z"))
        assertFalse(clean.contains("zrok.io"))
        assertFalse(clean.contains("ts.net"))
        assertFalse(clean.contains("host.local"))
        assertFalse(clean.contains("fd7a:115c"))
        assertTrue(clean.contains("<host>"))
        assertTrue(clean.contains("<ip>"))
    }

    @Test fun formatsReportWithHeadersEventsAndOptionalCrash() {
        val report = DiagnosticLog.buildReportText(
            headerLines = listOf("App version: 0.4.3 (35)", "Route kind: direct_lan"),
            events = listOf("2026-12-18T15:00:00Z [send] failed code=INVALID_REQUEST has_text=false images=1"),
            lastCrash = "java.lang.IllegalStateException: boom",
        )
        assertTrue(report.contains("=== ZedLink Diagnostic Log ==="))
        assertTrue(report.contains("App version: 0.4.3 (35)"))
        assertTrue(report.contains("failed code=INVALID_REQUEST"))
        assertTrue(report.contains("--- Last Uncaught Crash ---"))
        assertTrue(report.contains("IllegalStateException"))
    }
}
