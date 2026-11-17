package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** Real synthetic HTTP only. Start the 9918 fixture and adb reverse tcp:9918 tcp:9918. */
@Suppress("DEPRECATION")
class ModelDiagnosticTest : InstrumentationTestCase() {
    fun testPlainTextProbeUsesOneFixedRequestAndOnlyStatistics() = runBlocking {
        diagnosticCase("diag-contract", false) { summary ->
            assertSuccessfulStatistics(summary, "stop", "invalid")
            assertMetric(summary, "content_chars", "2")
            assertMetric(summary, "nonblank_chars", "2")
            assertMetric(summary, "reasoning_chars", "0")
            assertFalse("plain response text must stay private", summary.contains("OK"))
        }
    }

    fun testJsonProbeUsesOneFixedRequestAndRecognizesFourFieldPlan() = runBlocking {
        diagnosticCase("diag-contract", true) { summary ->
            assertSuccessfulStatistics(summary, "stop", "valid")
            assertTrue("JSON content length must be counted", metric(summary, "content_chars").toInt() > 0)
            assertTrue("JSON nonblank length must be counted", metric(summary, "nonblank_chars").toInt() > 0)
            assertMetric(summary, "reasoning_chars", "0")
            assertFalse("JSON example reply must stay private", summary.contains("OK"))
        }
    }

    fun testBlankJsonCountsWhitespaceWithoutTreatingNullAsReasoning() = runBlocking {
        diagnosticCase("blank-json", true) { summary ->
            assertSuccessfulStatistics(summary, "stop", "invalid")
            assertMetric(summary, "content_chars", "3")
            assertMetric(summary, "nonblank_chars", "0")
            assertMetric(summary, "reasoning_chars", "0")
        }
    }

    fun testReasoningOnlyCountsReasoningWithoutReturningIt() = runBlocking {
        diagnosticCase("reasoning-only", true) { summary ->
            assertSuccessfulStatistics(summary, "stop", "invalid")
            assertMetric(summary, "content_chars", "0")
            assertMetric(summary, "nonblank_chars", "0")
            assertTrue("nonempty reasoning must be counted", metric(summary, "reasoning_chars").toInt() > 0)
            assertMetric(summary, "reasoning_chars", REASONING_TEXT.length.toString())
        }
    }

    fun testTruncatedJsonRetainsLengthFinishReasonWithoutReturningPartialBody() = runBlocking {
        diagnosticCase("truncated", true) { summary ->
            assertSuccessfulStatistics(summary, "length", "invalid")
            assertTrue("partial content length must be counted", metric(summary, "content_chars").toInt() > 0)
        }
    }

    fun testUnsupportedJsonReturnsSafeHttp400WithoutFallback() = runBlocking {
        diagnosticCase("unsupported", true) { summary ->
            assertTrue("HTTP errors must yield a visible diagnostic", summary.isNotBlank())
            assertTrue("diagnostic must retain only the safe HTTP status", summary.contains("HTTP 400"))
            assertFalse("raw provider error message must stay private", summary.contains("response_format json_object unsupported"))
            assertFalse("raw provider error type must stay private", summary.contains("invalid_request_error"))
        }
    }

    fun testContentFilterIsReportedEvenWhenResponseHasValidPlanShape() = runBlocking {
        diagnosticCase("content-filter", true) { summary ->
            assertSuccessfulStatistics(summary, "content_filter", "valid")
        }
    }

    fun testAbortedIsReportedWithoutReturningContent() = runBlocking {
        diagnosticCase("aborted", true) { summary ->
            assertSuccessfulStatistics(summary, "aborted", "valid")
        }
    }

    fun testInsufficientSystemResourceIsReportedWithoutReturningContent() = runBlocking {
        diagnosticCase("insufficient-system-resource", true) { summary ->
            assertSuccessfulStatistics(summary, "insufficient_system_resource", "valid")
        }
    }

    private suspend fun diagnosticCase(model: String, jsonObject: Boolean, check: (String) -> Unit) {
        val real = instrumentation.targetContext
        val prefix = "model-diagnostic-${System.nanoTime()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = throw AssertionError("diagnostics must not access local records")
            override fun getCacheDir(): File = throw AssertionError("diagnostics must not access cache files")
            override fun getDatabasePath(name: String): File = throw AssertionError("diagnostics must not access databases")
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                assertEquals("diagnostics only use isolated model preferences", "local_model", name)
                return real.getSharedPreferences("$prefix-$name", mode)
            }
        }
        val prefs = isolated.getSharedPreferences("local_model", Context.MODE_PRIVATE)
        // Private-looking synthetic sentinels must never enter the fixed HTTP probe or its summary.
        assertTrue("seed isolated preferences", prefs.edit()
            .putString("personal_document", PERSONAL_TEXT)
            .putString("chat_history", CHAT_TEXT).commit())
        val settings = ModelSettings(isolated)
        var passed = false
        try {
            settings.save(ENDPOINT, model, TOKEN, false)
            val beforePrefs = prefs.all.toMap()
            val beforeRequests = requestCounts(model)
            val summary = CloudModel(settings).diagnose(settings.load(), jsonObject)
            assertNoRawContent(summary)
            check(summary)
            assertTrue("diagnostics must preserve settings and private sentinels", beforePrefs == prefs.all.toMap())
            assertOneRequest(model, jsonObject, beforeRequests)
            passed = true
        } finally {
            prefs.edit().clear().commit()
            // Never log summary text, fixture response bodies, keys, settings or exceptions.
            Log.i("PA_DIAGNOSTIC", buildJsonObject {
                put("test", name ?: "ModelDiagnosticTest")
                put("model", model)
                put("format", if (jsonObject) "json_object" else "text")
                put("status", if (passed) "passed" else "failed")
            }.toString())
        }
    }

    private fun assertSuccessfulStatistics(summary: String, finish: String, shape: String) {
        assertMetric(summary, "finish_reason", finish)
        assertMetric(summary, "plan_shape", shape)
        assertMetric(summary, "prompt_tokens", "11")
        assertMetric(summary, "completion_tokens", "7")
        assertMetric(summary, "total_tokens", "18")
        for (key in listOf("content_chars", "nonblank_chars", "reasoning_chars")) {
            assertTrue("$key must be a nonnegative count", metric(summary, key).toInt() >= 0)
        }
    }

    private fun assertNoRawContent(summary: String) {
        for (raw in listOf(FIXTURE_SECRET, REASONING_TEXT, TOKEN, PERSONAL_TEXT, CHAT_TEXT,
            REPLY, "我是你的手机个人", "\"reply\"", "\"choices\"", "\"reasoning_content\"")) {
            assertFalse("diagnostics must exclude raw fixture, personal and credential content", summary.contains(raw))
        }
    }

    private fun assertMetric(summary: String, key: String, expected: String) {
        assertEquals("diagnostic metric $key", expected, metric(summary, key))
    }

    private fun metric(summary: String, key: String): String {
        val values = Regex("\\b${Regex.escape(key)}=([A-Za-z0-9_]+)")
            .findAll(summary).map { it.groupValues[1] }.toList()
        assertEquals("diagnostic must contain exactly one $key metric", 1, values.size)
        return values.single()
    }

    private suspend fun assertOneRequest(model: String, jsonObject: Boolean, before: Map<String, Int>) {
        // Catch immediate implicit retries/fallbacks without persisting any request bodies.
        delay(300)
        val after = requestCounts(model)
        assertEquals("one diagnostic action must cause exactly one POST", 1,
            after.values.sum() - before.values.sum())
        val expectedFormats = if (jsonObject) listOf("json_object") else listOf("missing", "text")
        assertEquals("probe response_format must match the selected mode", 1,
            expectedFormats.sumOf { (after[it] ?: 0) - (before[it] ?: 0) })
        Log.i("PA_DIAGNOSTIC", buildJsonObject {
            put("model", model)
            put("format", if (jsonObject) "json_object" else "text")
            put("count", 1)
        }.toString())
    }

    private fun requestCounts(model: String): Map<String, Int> {
        val connection = URL("$REPORT_URL?model=$model").openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        try {
            assertEquals("start the synthetic fixture and reverse port 9918", 200, connection.responseCode)
            val report = connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            assertEquals("fixture report must stay aggregate-only", setOf("requests"), report.keys)
            return report["requests"]!!.jsonArray.associate { item ->
                val row = item.jsonObject
                assertEquals("report excludes raw data and credentials", setOf("model", "format", "count"), row.keys)
                assertEquals("fixture requests are isolated by model", model, row["model"]!!.jsonPrimitive.content)
                row["format"]!!.jsonPrimitive.content to row["count"]!!.jsonPrimitive.int
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val ENDPOINT = "http://127.0.0.1:9918/v1"
        private const val REPORT_URL = "http://127.0.0.1:9918/report"
        private const val TOKEN = "synthetic-r1-key"
        private const val FIXTURE_SECRET = "fixture-secret-must-not-leak"
        private const val REASONING_TEXT = "fixture reasoning text is not a user reply"
        private const val PERSONAL_TEXT = "diagnostic private personal document sentinel"
        private const val CHAT_TEXT = "diagnostic private chat history sentinel"
        private const val REPLY = "我是你的手机个人助理"
    }
}
