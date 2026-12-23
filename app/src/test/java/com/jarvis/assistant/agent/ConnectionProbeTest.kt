package com.jarvis.assistant.agent

import com.jarvis.assistant.PROVIDERS
import com.jarvis.assistant.ProviderConfig
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** The connection test must be a plain bounded chat that surfaces the real provider error. */
@RunWith(RobolectricTestRunner::class)
class ConnectionProbeTest {
    private val server = MockWebServer()
    private val bodies = CopyOnWriteArrayList<JSONObject>()
    private var refuse429 = false

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "GET") return MockResponse().setBody(
                    """{"models":[{"name":"models/gemini-2.5-flash-lite","supportedGenerationMethods":["generateContent"]}]}""")
                bodies += JSONObject(request.body.readUtf8())
                if (refuse429) return MockResponse().setResponseCode(429).setBody(
                    """[{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[
                    {"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[{"quotaId":"GenerateRequestsPerMinutePerProjectPerModel-FreeTier"}]},
                    {"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"25s"}]}}]""")
                return MockResponse().setBody(
                    """{"choices":[{"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}""")
            }
        }
        server.start()
    }

    @After fun stop() = server.shutdown()

    private fun config(model: String) = ProviderConfig(
        PROVIDERS.first { it.id == "gemini" },
        server.url("/v1beta/openai").toString().trimEnd('/'), "key-probe", model, "",
        runtimeClient = okhttp3.OkHttpClient(),
    )

    @Test
    fun probePayloadIsBoundedAndHasNoTools() {
        assertEquals("OK", Llm.test(config("gemini-2.5-flash-lite")))
        val body = bodies.single()
        assertFalse(body.has("tools"))
        assertEquals(512, body.getInt("max_tokens"))
        assertEquals("none", body.getString("reasoning_effort"))
    }

    @Test
    fun probeSurfaces429AtOnceWithoutWaitingOrSwitching() {
        refuse429 = true
        val started = System.nanoTime()
        try {
            Llm.test(config("gemini-2.5-flash-lite"))
            fail("expected the real 429")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("HTTP 429"))
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("probe waited ${elapsedMs}ms", elapsedMs < 10_000)
        assertEquals(1, bodies.size) // one request: no model switch, no retry after waiting
    }
}
