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

/** Synthetic HTTP contract only; this is not real-provider validation. Host fixture: port 9918. */
@Suppress("DEPRECATION")
class MainChatWireTest : InstrumentationTestCase() {
    fun testTwoRuntimeTurnsUseNormalizedHistoryAndOnePostEach() = runBlocking {
        isolatedCase(MODEL) { case ->
            val before = requestCounts(MODEL)
            case.runtime.send("你好")
            val first = awaitTerminal(case)
            assertSucceeded(case, first, listOf("你好"), listOf(REPLY))
            assertEquals("first turn completes one plan", 1, array(first, "chatPlans").size)
            assertOneJsonRequest(MODEL, before)

            val secondBefore = requestCounts(MODEL)
            case.runtime.send("给我写个冷笑话")
            val second = awaitTerminal(case)
            assertSucceeded(case, second, listOf("你好", "给我写个冷笑话"), listOf(REPLY, REPLY))
            assertOneJsonRequest(MODEL, secondBefore)
            assertEquals("one completed plan per user turn", 2, array(second, "chatPlans").size)
            assertEquals("the first persisted reply must stay plain and unchanged",
                events(first, "reply").single(), events(second, "reply").first())
        }
    }

    fun testOldQuotedMultilineModelLikeReplyIsNormalizedOnlyOnWire() = runBlocking {
        isolatedCase(MODEL) { case ->
            val oldReply = "旧回复：\"保留引号\"\n" +
                "{\"reply\":\"旧模型文本\",\"tasks\":[{\"title\":\"不要重放\"}],\"memory\":[],\"todos\":[]}"
            case.store.appendChat("user", "旧问题")
            case.store.appendChat("reply", oldReply)
            val seededReply = events(case.store.snapshot(), "reply").single()
            val before = requestCounts(MODEL)
            case.runtime.send("你好")
            val state = awaitTerminal(case)
            // The fixture rejects raw old text and any assistant plan with nonempty action arrays.
            assertSucceeded(case, state, listOf("旧问题", "你好"), listOf(oldReply, REPLY))
            assertEquals("wire normalization must not rewrite stored history", seededReply,
                events(state, "reply").first())
            assertEquals("seeded history must not create a plan", 1, array(state, "chatPlans").size)
            assertOneJsonRequest(MODEL, before)
        }
    }

    fun testBlankJsonRuntimeFailureShowsMainRequestStatisticsWithoutBodyOrPlan() = runBlocking {
        isolatedCase("blank-json") { case ->
            val before = requestCounts("blank-json")
            case.runtime.send("你好")
            val state = awaitTerminal(case)
            assertEquals("blank JSON must fail the main runtime", "failed", text(state, "chatStatus"))
            assertEquals("failed user turn stays intact", listOf("你好"), contents(state, "user"))
            assertTrue("blank response must not create a reply", events(state, "reply").isEmpty())
            assertTrue("blank response must not save a plan", array(state, "chatPlans").isEmpty())
            assertNoActionWrites(case, state)
            val error = text(state, "error")
            assertTrue("error identifies a blank JSON response", error.contains("空白 JSON"))
            assertTrue("statistics belong to the main request", error.contains("当前请求统计"))
            assertFalse("null reasoning is not thinking-only", error.contains("仅返回思考"))
            for ((key, expected) in mapOf(
                "finish_reason" to "stop", "content_chars" to "3", "nonblank_chars" to "0",
                "reasoning_chars" to "0", "plan_shape" to "invalid", "prompt_tokens" to "11",
                "completion_tokens" to "7", "total_tokens" to "18",
            )) assertMetric(error, key, expected)
            for (raw in listOf(REPLY, "\"reply\"", "\"choices\"", "\"reasoning_content\"", "   ")) {
                assertFalse("runtime diagnostics must exclude the provider body", error.contains(raw))
            }
            assertNoSecrets(state)
            assertOneJsonRequest("blank-json", before)
        }
    }

    fun testRelativeReminderWaitsForLeadThenColloquialAnswerAndSaveConfirmationStayLocal() = runBlocking {
        isolatedCase(MODEL) { case ->
            case.runtime.send("两天后提醒我做个人助手的级联选择器")
            val created = awaitTerminal(case)
            assertEquals("idle", text(created, "chatStatus"))
            val todo = array(created, "todos").single().jsonObject
            assertEquals("pending_time", text(todo, "reminder_status"))
            assertEquals("", text(todo, "reminder_text"))
            val dueAt = text(todo, "due_at")
            assertTrue(dueAt.isNotBlank())
            val waiting = LocalReminderScheduler.syncAll(
                instrumentation.targetContext, case.store,
                scheduleSystemAlarms = false,
            )
            assertFalse(waiting.candidatePlans.containsKey("TODO:${text(todo, "id")}"))

            val beforeLocalTurns = requestCounts(MODEL)
            case.runtime.send("一天吧")
            val updated = awaitTerminal(case)
            assertEquals("idle", text(updated, "chatStatus"))
            val reminded = array(updated, "todos").single().jsonObject
            assertEquals(text(todo, "id"), text(reminded, "id"))
            assertEquals("提前1天", text(reminded, "reminder_text"))
            assertEquals("not_scheduled", text(reminded, "reminder_status"))
            val planned = LocalReminderScheduler.syncAll(
                instrumentation.targetContext, case.store,
                scheduleSystemAlarms = false,
            ).candidatePlans["TODO:${text(todo, "id")}"]
            assertNotNull(planned)
            val expected = if(Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(dueAt)) {
                java.time.LocalDate.parse(dueAt).minusDays(1).atTime(9, 0).atZone(java.time.ZoneId.systemDefault())
            } else {
                java.time.LocalDateTime.parse(dueAt, java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                    .minusDays(1).atZone(java.time.ZoneId.systemDefault())
            }
            assertEquals(expected.toInstant().toEpochMilli(), planned!!.triggerAtMillis)

            case.runtime.send("记下")
            val confirmed = awaitTerminal(case)
            assertEquals("idle", text(confirmed, "chatStatus"))
            assertEquals("existing todo must not be duplicated", 1, array(confirmed, "todos").size)
            assertTrue(events(confirmed, "reply").last().let { text(it, "content").contains("已在待办") })
            kotlinx.coroutines.delay(300)
            val afterLocalTurns = requestCounts(MODEL)
            assertEquals("follow-up answers must not call the model", beforeLocalTurns, afterLocalTurns)
        }
    }

    fun testColloquialLeadDoesNotGuessUnrelatedOrMultipleTodos() = runBlocking {
        isolatedCase(MODEL) { case ->
            case.store.addTodo("独立事项", "明天9点", reminderStatus = "pending_time", dueAt = "2099-01-02 09:00")
            case.runtime.send("一天吧")
            val state = awaitTerminal(case)
            assertEquals("idle", text(state, "chatStatus"))
            assertEquals("", text(array(state, "todos").single().jsonObject, "reminder_text"))
        }
        isolatedCase(MODEL) { case ->
            case.store.appendChat("user", "记录两个事项")
            val event = array(case.store.snapshot(), "events").single().jsonObject
            val operation = text(event, "id")
            case.store.addTodo("事项甲", "明天9点", operationId = "$operation:todo:0", reminderStatus = "pending_time", dueAt = "2099-01-02 09:00")
            case.store.addTodo("事项乙", "明天10点", operationId = "$operation:todo:1", reminderStatus = "pending_time", dueAt = "2099-01-02 10:00")
            case.runtime.send("一天吧")
            val state = awaitTerminal(case)
            assertEquals("idle", text(state, "chatStatus"))
            assertTrue(array(state, "todos").all { text(it.jsonObject, "reminder_text").isEmpty() })
        }
    }

    private data class Case(
        val store: LocalStore,
        val runtime: LocalRuntime,
        val documents: Map<String, String>,
    )

    // Minimal isolated store/preferences pattern copied from ResponseFormatTest.
    private suspend fun isolatedCase(model: String, action: suspend (Case) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "main-chat-wire-${System.nanoTime()}").apply { mkdirs() }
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
            action(Case(store, runtime, documents(store)))
            passed = true
        } finally {
            runtime.close()
            isolated.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
            // Aggregate metadata only: never log inputs, bodies, settings, keys or exceptions.
            Log.i("PA_MAIN_WIRE", buildJsonObject {
                put("test", name ?: "MainChatWireTest")
                put("model", model)
                put("synthetic_only", true)
                put("status", if (passed) "passed" else "failed")
            }.toString())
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

    private fun assertSucceeded(case: Case, state: JsonObject, users: List<String>, replies: List<String>) {
        assertEquals("main request must succeed", "idle", text(state, "chatStatus"))
        assertEquals("user turns preserved exactly", users, contents(state, "user"))
        assertEquals("plain replies preserved exactly", replies, contents(state, "reply"))
        assertEquals("successful main request has no error", "", text(state, "error"))
        assertTrue("every saved plan must be completed", array(state, "chatPlans").all {
            text(it.jsonObject, "status") == "completed"
        })
        assertNoActionWrites(case, state)
        assertNoSecrets(state)
    }

    private fun assertNoActionWrites(case: Case, state: JsonObject) {
        for (key in listOf("tasks", "todos", "proposals")) {
            assertTrue("synthetic chat must not create $key", array(state, key).isEmpty())
        }
        assertEquals("personal documents stay unchanged", case.documents, documents(case.store))
    }

    private fun assertNoSecrets(state: JsonObject) {
        for (raw in listOf(TOKEN, FIXTURE_SECRET, REASONING_TEXT)) {
            assertFalse("state must exclude credentials and raw diagnostic bodies", state.toString().contains(raw))
        }
    }

    private fun documents(store: LocalStore): Map<String, String> = store.listFiles().associate { item ->
        val path = text(item, "path")
        path to text(store.readFile(path), "content")
    }

    private fun assertMetric(summary: String, key: String, expected: String) {
        val values = Regex("\\b${Regex.escape(key)}=([A-Za-z0-9_]+)")
            .findAll(summary).map { it.groupValues[1] }.toList()
        assertEquals("one main-request metric for $key", listOf(expected), values)
    }

    private suspend fun assertOneJsonRequest(model: String, before: Map<String, Int>) {
        delay(300)
        val after = requestCounts(model)
        assertEquals("one user send must cause exactly one POST", 1,
            after.values.sum() - before.values.sum())
        assertEquals("main request requires json_object", 1,
            (after["json_object"] ?: 0) - (before["json_object"] ?: 0))
        Log.i("PA_MAIN_WIRE", buildJsonObject {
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
            assertEquals("fixture report is aggregate-only", setOf("requests"), report.keys)
            return array(report, "requests").associate { item ->
                val row = item.jsonObject
                assertEquals("report excludes auth, messages and bodies", setOf("model", "format", "count"), row.keys)
                assertEquals("fixture requests are isolated by model", model, text(row, "model"))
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
    private fun contents(state: JsonObject, type: String) = events(state, type).map { text(it, "content") }

    companion object {
        private const val ENDPOINT = "http://10.0.2.2:9918/v1"
        private const val REPORT_URL = "http://10.0.2.2:9918/report"
        private const val MODEL = "main-contract"
        private const val TOKEN = "synthetic-r1-key"
        private const val FIXTURE_SECRET = "fixture-secret-must-not-leak"
        private const val REASONING_TEXT = "fixture reasoning text is not a user reply"
        private const val REPLY = "我是你的手机个人助理"
    }
}
