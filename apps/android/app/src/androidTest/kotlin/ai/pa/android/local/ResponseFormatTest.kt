package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Real HTTP, synthetic data only. Start trials/r1-format-fixture.py on host port 9918. */
@Suppress("DEPRECATION")
class ResponseFormatTest : InstrumentationTestCase() {
    fun testJsonContractAndCompletedRetryDoNotDuplicate() = runBlocking {
        isolatedCase("json-contract") { case ->
            val before = requestCounts("json-contract")
            case.runtime.send(INPUT)
            val state = awaitTerminal(case)
            assertSucceeded(case, state)
            assertOneJsonRequest("json-contract", before)
            val stable = case.store.snapshot()
            val after = requestCounts("json-contract")
            case.runtime.retryChat()
            delay(300)
            assertFalse("completed retry must stay inactive", case.runtime.isChatBusy())
            assertTrue("completed retry must preserve state", stable == case.store.snapshot())
            assertEquals("completed retry must not call HTTP", after, requestCounts("json-contract"))
        }
    }

    fun testPlainTextGivesExplicitFormatError() = runBlocking {
        failureCase("plain", listOf("格式", "JSON"))
    }

    fun testMissingArraysFailsBeforeWrites() = runBlocking {
        failureCase("missing", listOf("格式", "JSON"))
    }

    fun testTruncatedResponseGivesLengthError() = runBlocking {
        failureCase("truncated", listOf("截断", "长度"))
    }

    fun testReasoningOnlyIsNotAReply() = runBlocking {
        failureCase("reasoning-only", listOf("空", "正文", "内容", "推理", "JSON", "格式"))
    }

    fun testBlankJsonWithNullReasoningIsNotReasoningOnly() = runBlocking {
        failureCase("blank-json", listOf("空白", "JSON")) { error ->
            assertTrue("blank JSON diagnostic must mention whitespace", error.contains("空白"))
            assertTrue("blank JSON diagnostic must identify JSON mode", error.contains("JSON"))
            assertFalse("JSON null reasoning must not be reported as thinking-only", error.contains("仅返回思考"))
        }
    }

    fun testEmptyReasoningIsNotReasoningOnly() = runBlocking {
        failureCase("empty-reasoning", listOf("空白", "JSON")) { error ->
            assertTrue("empty JSON diagnostic must mention whitespace", error.contains("空白"))
            assertTrue("empty JSON diagnostic must identify JSON mode", error.contains("JSON"))
            assertFalse("empty reasoning must not be reported as thinking-only", error.contains("仅返回思考"))
        }
    }

    fun testUnsupported400DoesNotLeakBodyOrRetry() = runBlocking {
        failureCase("unsupported", listOf("400", "JSON"))
    }

    fun testContentFilterDoesNotCommitEvenValidJson() = runBlocking {
        failureCase("content-filter", listOf("过滤", "审核", "策略", "content_filter"))
    }

    fun testExplicitRetryUsesSameUserTurnWithJsonContract() = runBlocking {
        isolatedCase("plain") { case ->
            val plainBefore = requestCounts("plain")
            case.runtime.send(INPUT)
            val failed = awaitTerminal(case)
            assertFailed(case, failed, listOf("格式", "JSON"))
            assertOneJsonRequest("plain", plainBefore)
            val originalUser = events(failed, "user").single()
            val contractBefore = requestCounts("json-contract")
            val plainAfter = requestCounts("plain")
            case.settings.save(ENDPOINT, "json-contract", TOKEN, false)
            case.runtime.retryChat()
            val recovered = awaitTerminal(case)
            assertSucceeded(case, recovered)
            assertTrue("explicit retry must reuse the original user event",
                originalUser == events(recovered, "user").single())
            assertEquals("explicit retry must not re-request the old model",
                plainAfter, requestCounts("plain"))
            assertOneJsonRequest("json-contract", contractBefore)
            assertEquals("only one completed plan after recovery", 1, array(recovered, "chatPlans").size)
            assertEquals("original operation must own recovered plan", text(originalUser, "id"),
                text(array(recovered, "chatPlans").single().jsonObject, "operation_id"))
        }
    }

    private data class Case(
        val store: LocalStore,
        val settings: ModelSettings,
        val runtime: LocalRuntime,
        val documents: Map<String, String>,
    )

    private suspend fun isolatedCase(model: String, action: suspend (Case) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "response-format-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(isolated)
        val settings = ModelSettings(isolated).apply { save(ENDPOINT, model, TOKEN, false) }
        val runtime = LocalRuntime(isolated, store, settings)
        var passed = false
        try {
            action(Case(store, settings, runtime, documents(store)))
            passed = true
        } finally {
            runtime.close()
            isolated.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
            // Metadata only: never log input, response bodies, auth, settings, or exceptions.
            Log.i("PA_FORMAT", buildJsonObject {
                put("test", name ?: "ResponseFormatTest")
                put("model", model)
                put("status", if (passed) "passed" else "failed")
            }.toString())
        }
    }

    private suspend fun failureCase(
        model: String,
        errorTerms: List<String>,
        assertError: (String) -> Unit = {},
    ) {
        isolatedCase(model) { case ->
            val before = requestCounts(model)
            case.runtime.send(INPUT)
            val state = awaitTerminal(case)
            assertFailed(case, state, errorTerms)
            assertError(text(state, "error"))
            assertOneJsonRequest(model, before)
        }
    }

    private suspend fun awaitTerminal(case: Case): JsonObject = withTimeout(30_000) {
        var state = case.store.snapshot()
        while (text(state, "chatStatus") in setOf("running", "queued") || case.runtime.isChatBusy()) {
            delay(25)
            state = case.store.snapshot()
        }
        state
    }

    private fun assertSucceeded(case: Case, state: JsonObject) {
        assertEquals("normal question must succeed", "idle", text(state, "chatStatus"))
        assertEquals("exactly one reply", 1, events(state, "reply").size)
        assertEquals("normal question reply", REPLY, text(events(state, "reply").single(), "content"))
        assertEquals("successful question has no error", "", text(state, "error"))
        assertInputPreserved(state)
        assertNoActionWrites(case, state)
        assertTrue("no pending plan", array(state, "chatPlans").none {
            text(it.jsonObject, "status") == "pending"
        })
        assertEquals("single completed plan", 1, array(state, "chatPlans").size)
        assertEquals("plan completed", "completed", text(array(state, "chatPlans").single().jsonObject, "status"))
        assertNoSecrets(state)
    }

    private fun assertFailed(case: Case, state: JsonObject, errorTerms: List<String>) {
        assertEquals("bad response must fail", "failed", text(state, "chatStatus"))
        assertTrue("bad response must not append a reply", events(state, "reply").isEmpty())
        assertInputPreserved(state)
        assertNoActionWrites(case, state)
        assertTrue("invalid response must not persist an executable plan", array(state, "chatPlans").isEmpty())
        val error = text(state, "error")
        assertTrue("error must be explicit and understandable", error.isNotBlank())
        assertTrue("error must identify the expected format/transport failure",
            errorTerms.any { error.contains(it, ignoreCase = true) })
        assertNoSecrets(state)
    }

    private fun assertInputPreserved(state: JsonObject) {
        val users = events(state, "user")
        assertEquals("one preserved user turn", 1, users.size)
        assertEquals("input preserved", INPUT, text(users.single(), "content"))
    }

    private fun assertNoActionWrites(case: Case, state: JsonObject) {
        for (key in listOf("tasks", "todos", "proposals")) {
            assertTrue("question must not create $key", array(state, key).isEmpty())
        }
        assertTrue("personal document content must stay unchanged", case.documents == documents(case.store))
    }

    private fun assertNoSecrets(state: JsonObject) {
        val serialized = state.toString()
        assertFalse("provider body marker must not leak", serialized.contains(FIXTURE_SECRET))
        assertFalse("synthetic key must not leak", serialized.contains(TOKEN))
        assertFalse("reasoning must not become stored reply/error", serialized.contains(REASONING_TEXT))
    }

    private fun documents(store: LocalStore): Map<String, String> = store.listFiles().associate { item ->
        val path = text(item, "path")
        path to text(store.readFile(path), "content")
    }

    private suspend fun assertOneJsonRequest(model: String, before: Map<String, Int>) {
        // A bounded settling window also catches implicit immediate fallbacks/retries.
        delay(300)
        val after = requestCounts(model)
        assertEquals("one explicit action must cause exactly one POST", 1,
            after.values.sum() - before.values.sum())
        assertEquals("main request requires response_format.type=json_object", 1,
            (after["json_object"] ?: 0) - (before["json_object"] ?: 0))
        Log.i("PA_FORMAT", buildJsonObject {
            put("model", model); put("format", "json_object"); put("count", 1)
        }.toString())
    }

    private fun requestCounts(model: String): Map<String, Int> {
        val connection = URL("$REPORT_URL?model=$model").openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        try {
            assertEquals("start the synthetic HTTP fixture on host port 9918", 200, connection.responseCode)
            val report = connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            assertEquals("fixture report must be aggregate-only", setOf("requests"), report.keys)
            return array(report, "requests").associate { item ->
                val row = item.jsonObject
                assertEquals("request report must exclude auth and messages", setOf("model", "format", "count"), row.keys)
                assertEquals("fixture model isolation", model, text(row, "model"))
                text(row, "format") to row["count"]!!.jsonPrimitive.int
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun array(value: JsonObject, key: String) = value[key]!!.jsonArray
    private fun text(value: JsonObject, key: String) = value[key]?.jsonPrimitive?.content.orEmpty()
    private fun events(state: JsonObject, type: String) = array(state, "events").map { it.jsonObject }
        .filter { text(it, "type") == type }

    companion object {
        private const val ENDPOINT = "http://10.0.2.2:9918/v1"
        private const val REPORT_URL = "http://10.0.2.2:9918/report"
        private const val TOKEN = "synthetic-r1-key"
        private const val FIXTURE_SECRET = "fixture-secret-must-not-leak"
        private const val REASONING_TEXT = "fixture reasoning text is not a user reply"
        private const val INPUT = "你是谁？"
        private const val REPLY = "我是你的手机个人助理"
    }
}
