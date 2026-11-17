package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Pure payload checks: no settings, credentials, network requests, or provider calls. */
@Suppress("DEPRECATION")
class DeepSeekPolicyTest : InstrumentationTestCase() {
    fun testOfficialFlashDisablesThinking() {
        for (endpoint in listOf("https://api.deepseek.com/v1", "https://api.deepseek.com:443/v1")) {
            assertThinkingDisabled(payload(endpoint, "deepseek-flash"))
        }
    }

    fun testOfficialV4ProDisablesThinking() {
        for (endpoint in listOf("https://api.deepseek.com/v1", "https://api.deepseek.com:443/v1")) {
            assertThinkingDisabled(payload(endpoint, "deepseek-v4-pro"))
        }
    }

    fun testOfficialBaseWithoutV1DisablesThinkingForBothModels() {
        for (model in MODELS) {
            for (endpoint in listOf("https://api.deepseek.com", "https://api.deepseek.com/")) {
                assertThinkingDisabled(payload(endpoint, model))
            }
        }
    }

    fun testUnknownAndLegacyModelsDoNotAddThinking() {
        for (model in listOf("unknown-model", "deepseek-chat", "deepseek-reasoner", "deepseek-flash-extra")) {
            assertNoThinking(payload(OFFICIAL, model))
        }
    }

    fun testLookalikeDomainsDoNotAddThinking() {
        for (endpoint in listOf(
            "https://api.deepseek.com.example.test/v1",
            "https://api-deepseek.com/v1",
            "https://deepseek.com/v1",
        )) {
            for (model in MODELS) assertNoThinking(payload(endpoint, model))
        }
    }

    fun testThirdPartyEndpointsDoNotAddThinking() {
        for (endpoint in listOf("https://gateway.example.test/v1", "https://api.openai.com/v1")) {
            for (model in MODELS) assertNoThinking(payload(endpoint, model))
        }
    }

    fun testNon443PortsAndHttpDoNotAddThinking() {
        for (endpoint in listOf(
            "https://api.deepseek.com:8443/v1",
            "https://api.deepseek.com:80/v1",
            "http://api.deepseek.com/v1",
            "http://api.deepseek.com:443/v1",
        )) {
            for (model in MODELS) assertNoThinking(payload(endpoint, model))
        }
    }

    fun testJsonObjectSwitchPreservesCommonFieldsAndMessageOrder() {
        val messages = listOf(
            CloudModel.Message("system", "Return JSON with a reply."),
            CloudModel.Message("user", "synthetic question"),
        )
        for (endpoint in listOf(OFFICIAL, "https://gateway.example.test/v1")) {
            for (jsonObject in listOf(false, true)) {
                val config = ModelConfig(endpoint = endpoint, model = "deepseek-flash", apiKey = "synthetic-key")
                val result = cloudRequestPayload(config, messages, jsonObject)
                val expectedKeys = mutableSetOf("model", "messages", "temperature", "max_tokens")
                if (endpoint == OFFICIAL) expectedKeys += "thinking"
                if (jsonObject) expectedKeys += "response_format"
                assertEquals("only expected request fields", expectedKeys, result.keys)
                assertEquals("model preserved", "deepseek-flash", result["model"]!!.jsonPrimitive.content)
                assertEquals("temperature preserved", 0.3, result["temperature"]!!.jsonPrimitive.double, 0.0)
                assertEquals("token limit preserved", 4096, result["max_tokens"]!!.jsonPrimitive.int)
                assertEquals("message roles, text and order preserved", JsonArray(messages.map { message ->
                    buildJsonObject { put("role", message.role); put("content", message.content) }
                }), result["messages"])
                if (jsonObject) {
                    assertEquals("JSON mode enabled", buildJsonObject { put("type", "json_object") },
                        result["response_format"])
                } else {
                    assertFalse("text mode omits response_format", result.containsKey("response_format"))
                }
                if (endpoint == OFFICIAL) assertThinkingDisabled(result) else assertNoThinking(result)
                assertFalse("API key must not enter request payload", result.toString().contains(config.apiKey))
            }
        }
    }

    private fun payload(endpoint: String, model: String): JsonObject = cloudRequestPayload(
        ModelConfig(endpoint = endpoint, model = model), emptyList(), false,
    )

    private fun assertThinkingDisabled(payload: JsonObject) {
        assertEquals("official supported model must disable thinking",
            buildJsonObject { put("type", "disabled") }, payload["thinking"])
        assertEquals("thinking object contains only type", setOf("type"), payload["thinking"]!!.jsonObject.keys)
    }

    private fun assertNoThinking(payload: JsonObject) {
        assertFalse("unsupported origin or model must omit thinking", payload.containsKey("thinking"))
    }

    companion object {
        private const val OFFICIAL = "https://api.deepseek.com/v1"
        private val MODELS = listOf("deepseek-flash", "deepseek-v4-pro")
    }
}
