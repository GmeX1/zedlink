package dev.zedlink.app

import org.junit.Assert.*
import org.junit.Test

class GatewayClientErrorTest {
    private fun assertNoSensitiveTerms(message: String) {
        val lower = message.lowercase()
        assertFalse("Unexpected term in error message: $message", lower.contains("vpn"))
        assertFalse("Unexpected term in error message: $message", lower.contains("block"))
        assertFalse("Unexpected term in error message: $message", lower.contains("censor"))
    }

    @Test fun remoteTunnelStatusesReportTunnelErrors() {
        for (status in listOf(502, 503, 504)) {
            val err = GatewayClient.classifyNonJsonResponse(status, "text/html", isDirectLan = false)
            assertEquals("TUNNEL_ERROR", err.code)
            assertTrue(err.message.orEmpty().lowercase().contains("tunnel"))
            assertNoSensitiveTerms(err.message.orEmpty())
        }
        val notFound = GatewayClient.classifyNonJsonResponse(404, "text/plain", isDirectLan = false)
        assertEquals("TUNNEL_NOT_FOUND", notFound.code)
        assertTrue(notFound.message.orEmpty().lowercase().contains("tunnel"))
        assertNoSensitiveTerms(notFound.message.orEmpty())
    }

    @Test fun remoteNonJsonNetworkResponsesReportNetworkError() {
        for (status in listOf(200, 302, 403, 451)) {
            val err = GatewayClient.classifyNonJsonResponse(status, "text/html", isDirectLan = false)
            assertEquals("NETWORK_ERROR", err.code)
            assertTrue(err.message.orEmpty().lowercase().contains("network"))
            assertNoSensitiveTerms(err.message.orEmpty())
        }
    }

    @Test fun directLanResponsesKeepGatewaySpecificCodes() {
        val redirect = GatewayClient.classifyNonJsonResponse(302, "text/plain", isDirectLan = true)
        assertEquals("GATEWAY_REDIRECT", redirect.code)
        assertEquals("Gateway redirects are not allowed.", redirect.message)

        val serverError = GatewayClient.classifyNonJsonResponse(500, "text/plain", isDirectLan = true)
        assertEquals("HTTP_500", serverError.code)
        assertEquals("Gateway returned HTTP 500.", serverError.message)

        val invalid = GatewayClient.classifyNonJsonResponse(200, "application/json", isDirectLan = true)
        assertEquals("INVALID_RESPONSE", invalid.code)
        assertEquals("Gateway returned an invalid response.", invalid.message)
    }
}
