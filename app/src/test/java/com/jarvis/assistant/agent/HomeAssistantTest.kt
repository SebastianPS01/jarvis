package com.jarvis.assistant.agent

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Home Assistant URL rules, service allow-list and wire format, without any real token or server. */
@RunWith(RobolectricTestRunner::class)
class HomeAssistantTest {

    @Test fun privateHttpIsAllowedAndNormalized() {
        assertEquals("http://192.168.3.20:8123", HomeAssistantClient.normalizeBase("192.168.3.20:8123/"))
        assertEquals("http://100.103.247.96:8123", HomeAssistantClient.normalizeBase("http://100.103.247.96:8123"))
        assertEquals("http://olimpo.local:8123", HomeAssistantClient.normalizeBase("olimpo.local:8123"))
        assertEquals("https://olimpo.tail6bc3cd.ts.net", HomeAssistantClient.normalizeBase("olimpo.tail6bc3cd.ts.net"))
        assertEquals("https://casa.example.com", HomeAssistantClient.normalizeBase("https://casa.example.com/"))
    }

    @Test fun publicHttpAndCredentialsAreRefused() {
        for (bad in listOf("http://casa.example.com:8123", "http://8.8.8.8:8123", "https://user:pass@casa.example.com", "", "ftp://192.168.1.2")) {
            try {
                HomeAssistantClient.normalizeBase(bad)
                fail("should refuse $bad")
            } catch (expected: HaException) {
                assertTrue(expected.message!!.isNotBlank())
            }
        }
    }

    @Test fun servicePayloadIsAllowListed() {
        val payload = HomeAssistantClient.servicePayload("light", "turn_on", "light.cocina", """{"brightness_pct":60}""")
        assertEquals("light.cocina", payload.getString("entity_id"))
        assertEquals(60, payload.getInt("brightness_pct"))
        for ((domain, service, entity) in listOf(
            Triple("lock", "open", "lock.puerta"),
            Triple("homeassistant", "restart", "homeassistant.restart"),
            Triple("light", "turn_on", "switch.cocina"),
            Triple("light", "turn_on", "no-es-entidad"),
        )) {
            try {
                HomeAssistantClient.servicePayload(domain, service, entity, null)
                fail("should refuse $domain.$service $entity")
            } catch (expected: HaException) {
                // expected
            }
        }
    }

    @Test fun riskyActionsNeedConfirmation() {
        assertTrue(HomeAssistantClient.isRisky("lock", "unlock"))
        assertTrue(HomeAssistantClient.isRisky("cover", "open_cover"))
        assertTrue(HomeAssistantClient.isRisky("script", "turn_on"))
        assertFalse(HomeAssistantClient.isRisky("light", "turn_on"))
        assertFalse(HomeAssistantClient.isRisky("lock", "lock"))
        assertTrue(SensitiveActions.isYes("sí"))
        assertTrue(SensitiveActions.isYes("Claro."))
        assertFalse(SensitiveActions.isYes("no"))
    }

    @Test fun testAndServiceUseBearerTokenAndApiPaths() {
        val seen = mutableListOf<Triple<String, String, String?>>()
        val client = HomeAssistantClient("http://192.168.1.20:8123", "token-de-prueba") { method, url, token, body ->
            seen += Triple(method, url, body)
            assertEquals("token-de-prueba", token)
            when {
                url.endsWith("/api/config") -> 200 to """{"location_name":"Casa","version":"2026.12.1"}"""
                url.endsWith("/api/services/light/turn_on") -> 200 to
                    """[{"entity_id":"light.cocina","state":"on","attributes":{"friendly_name":"Cocina"}}]"""
                else -> 404 to "{}"
            }
        }
        assertEquals("Conexión correcta con Casa (versión 2026.12.1).", client.test())
        val result = client.callService("light", "turn_on", "light.cocina", null)
        assertTrue(result.contains("light.cocina (Cocina) = on"))
        assertEquals("http://192.168.1.20:8123/api/config", seen[0].second)
        assertEquals("http://192.168.1.20:8123/api/services/light/turn_on", seen[1].second)
    }

    @Test fun unauthorizedTokenGivesSpanishErrorWithoutToken() {
        val client = HomeAssistantClient("https://casa.example.com", "secreto") { _, _, _, _ -> 401 to "unauthorized" }
        try {
            client.test()
            fail("should throw")
        } catch (e: HaException) {
            assertTrue(e.message!!.contains("token"))
            assertFalse(e.message!!.contains("secreto"))
        }
    }

    @Test fun chunkedResponsesAreDecoded() {
        val raw = ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: application/json\r\n\r\n" +
            "7\r\n{\"a\":1}\r\n0\r\n\r\n").toByteArray(Charsets.UTF_8)
        val (code, body) = HomeAssistantClient.parseHttpResponse(raw)
        assertEquals(200, code)
        assertEquals("""{"a":1}""", body)
    }

    /** The private-HTTP socket client against a local mock server, like a LAN Home Assistant. */
    @Test fun privateHttpWorksAgainstLocalServer() {
        val server = MockWebServer()
        try {
            server.enqueue(MockResponse().setBody("""{"location_name":"Casa","version":"2026.12.1"}"""))
            val client = HomeAssistantClient(server.url("/").toString(), "token-de-prueba")
            assertTrue(client.test().contains("Casa"))
            val request = server.takeRequest()
            assertEquals("/api/config", request.path)
            assertEquals("Bearer token-de-prueba", request.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }
}
