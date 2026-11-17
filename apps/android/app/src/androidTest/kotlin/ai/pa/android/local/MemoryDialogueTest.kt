package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Real Runtime/send contract against the synthetic fixture on host port 9921. */
@Suppress("DEPRECATION")
class MemoryDialogueTest : InstrumentationTestCase() {
    fun testEggScreenshotGetsNaturalChatWithoutFakeExecutionReceipt() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            val baseline = documents(case)
            send(case, "我喜欢吃鸡蛋")
            assertEquals("ordinary self-declaration is not persistence", baseline, documents(case))
            assertEquals("no proposal or confirmation is invented", 0, case.store.snapshot().objects("proposals").size)
            assertEquals("没有操作就没有执行回执", "", states(case))
            assertEquals("你喜欢吃鸡蛋呀，平时更喜欢哪种做法？", lastReply(case))
            assertFalse(lastReply(case).contains("回执"))
            assertNoReplySuccessClaim(case)
            send(case, "你记录下")
            assertEquals(1, factCount(case, "喜欢吃鸡蛋"))
            assertTrue(lastReply(case).contains("已写入资料"))
            assertAppliedReceipt(case)
        }
    }
    fun testNaturalModelChatIsPreservedVerbatimWithoutReceipts() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            send(case, "我爱吃番茄炒蛋")
            assertEquals("番茄炒蛋很下饭，你喜欢偏甜还是偏咸？", lastReply(case))
            assertEquals("", states(case))
            assertEquals(0, applied(case).size)
        }
    }
    fun testNegativeTasteFallbackRetainsNegationAndDoesNotSave() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            val baseline = documents(case)
            send(case, "我不喜欢吃鸡蛋")
            assertTrue(lastReply(case).contains("你不喜欢吃鸡蛋"))
            assertEquals(baseline, documents(case))
            assertEquals("", states(case))
        }
    }
    fun testExplicitEggSaveReplyComesFromAppliedOperationAndDuplicateIsTruthful() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            send(case, "记住我喜欢吃鸡蛋")
            assertTrue(lastReply(case).contains("已写入资料"))
            assertAppliedReceipt(case)
            val saved = documents(case)
            send(case, "记住我喜欢吃鸡蛋")
            assertEquals(saved, documents(case))
            assertTrue(lastReply(case).contains("没有重复追加"))
        }
    }

    fun testScreenshotDialogueSavesFollowupWithEmptyModelMemory() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            val baseline = documents(case)
            send(case, "我喜欢喝奶茶")
            assertEquals("a self-declared fact alone is not a save request", baseline, documents(case))
            assertEquals("the empty model array creates no applied memory", 0, applied(case).size)
            assertNoReplySuccessClaim(case)
            assertFalse("model speech is not a local save receipt", states(case).contains("记忆已保存"))

            send(case, "你记录下")
            assertFactOnce(case)
            assertAppliedReceipt(case)
            val saved = documents(case)
            send(case, "计入资料")
            assertFactOnce(case)
            assertEquals("a second reference does not add a duplicate document or fact", saved, documents(case))
            assertAppliedReceipt(case)
            assertNoReplySuccessClaim(case)
        }
    }

    fun testDirectExplicitUserFactSurvivesEmptyModelMemory() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            send(case, "记下我喜欢喝奶茶")
            assertFactOnce(case)
            assertAppliedReceipt(case)
            assertNoReplySuccessClaim(case)
            assertEquals("taste is not a todo", 0, case.store.snapshot().objects("todos").size)
        }
    }

    fun testModelOldPlusNewOnlyAppendsTheNewFactLine() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            case.store.saveFile("profile.md", OLD_FACT, null)
            val paths = documents(case).keys
            send(case, "记录我喜欢喝奶茶")
            assertFactOnce(case)
            assertEquals("the model's old line stays single", 1, factCount(case, OLD_FACT))
            assertEquals("existing profile is reused instead of creating another document", paths, documents(case).keys)
            assertAppliedReceipt(case)
            val after = documents(case)
            send(case, "记录我喜欢喝奶茶")
            assertEquals("repeated old-plus-new response preserves exact current documents", after, documents(case))
            assertEquals("old fact remains single after repeating", 1, factCount(case, OLD_FACT))
            assertFactOnce(case)
        }
    }

    fun testSynonymousModelMemoryAndRepeatedRequestsDoNotDuplicateDocuments() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            send(case, "记住我喜欢喝奶茶")
            assertFactOnce(case)
            assertAppliedReceipt(case)
            val saved = documents(case)
            send(case, "记住我喜欢喝奶茶")
            assertEquals("same explicit request is a content-level no-op", saved, documents(case))
            send(case, "你记录下")
            assertEquals("empty-array fallback also reuses the same factual document", saved, documents(case))
            assertFactOnce(case)
            assertNoReplySuccessClaim(case)
        }
    }

    fun testAssistantOnlyFactNeverBecomesFollowupAuthority() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            val baseline = documents(case)
            send(case, "随便聊聊")
            assertTrue("fixture actually supplies an assistant-only personal claim", replies(case).contains("你喜欢喝奶茶"))
            send(case, "你记录下")
            send(case, "计入资料")
            assertEquals("assistant statements never enter current personal documents", baseline, documents(case))
            assertEquals("ungrounded model memory remains unapplied", 0, applied(case).size)
            assertFalse("no successful persistence receipt exists", states(case).contains("记忆已保存"))
            assertNoReplySuccessClaim(case)
        }
    }

    fun testNegationExamplesAndQuotationPreserveDocuments() = runBlocking(Dispatchers.IO) {
        for (message in listOf("不要记录我喜欢喝奶茶", "只是举例：记住我喜欢喝奶茶", "他说：记住我喜欢喝奶茶")) {
            isolated { case ->
                case.store.saveFile("profile.md", "PROFILE_NEUTRAL", null)
                val baseline = documents(case)
                send(case, message)
                send(case, "你记录下")
                assertEquals("negation or quoted/example material stays outside current facts", baseline, documents(case))
                assertEquals("no model suggestion becomes an automatic write", 0, applied(case).size)
                assertFalse("no success receipt for excluded context", states(case).contains("记忆已保存"))
                assertNoReplySuccessClaim(case)
            }
        }
    }

    fun testShortStoryRemainsVisibleWithoutBecomingAPersonalFact() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            val baseline = documents(case)
            send(case, "写个短故事，主角说我喜欢喝奶茶")
            val narrative = lastReply(case)
            assertTrue("the short story is preserved in reply", narrative.contains("小猫说：我喜欢喝奶茶"))
            assertTrue("story conclusion stays intact", narrative.contains("一起看雨"))
            send(case, "你记录下")
            assertEquals("story dialogue supplies no personal authority", baseline, documents(case))
            assertEquals("short story does not dispatch tasks", 0, case.store.snapshot().objects("tasks").size)
            assertEquals("story preference is never applied", 0, applied(case).size)
            assertTrue("saved story bytes are retained", replies(case).contains(narrative))
        }
    }

    fun testAmbiguousMultipleFactsAreNotGuessedByFollowup() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            val baseline = documents(case)
            send(case, "我喜欢喝奶茶，也喜欢喝咖啡。")
            send(case, "你记录下")
            assertEquals("a short followup does not choose among multiple user facts", baseline, documents(case))
            assertEquals("ambiguous fallback creates no applied proposal", 0, applied(case).size)
            assertFalse("ambiguous reference gets no success receipt", states(case).contains("记忆已保存"))
        }
    }

    fun testDisconnectRebuildAndExplicitStorageRetryReuseAppliedProposal() = runBlocking(Dispatchers.IO) {
        isolated { case ->
            send(case, "记下我喜欢喝奶茶")
            assertFactOnce(case)
            val proposal = applied(case).single()
            val beforeDocuments = documents(case)
            val beforeProposals = case.store.snapshot().objects("proposals")
            // Store-level replay of the saved operation models an explicit resume after
            // disconnect. Reuse its real source/operation/input; do not invent a new save.
            rebuild(case)
            val same = case.store.applyExplicitMemory(
                text(proposal, "path"), text(proposal, "input_content"), null,
                text(proposal, "source"), text(proposal, "operation_id"),
            )
            assertEquals("explicit retry returns the durable operation receipt", text(proposal, "id"), same)
            assertEquals("reopening and retry do not append a second proposal", beforeProposals,
                case.store.snapshot().objects("proposals"))
            assertEquals("reopening and retry preserve exact personal documents", beforeDocuments, documents(case))
            case.runtime.retryChat() // Completed conversations stay complete; retry is inert.
            awaitIdle(case)
            assertEquals("completed chat is not replayed after reconnect", beforeProposals,
                case.store.snapshot().objects("proposals"))
            assertFactOnce(case)
        }
    }

    private data class Case(
        val context: Context,
        var store: LocalStore,
        var settings: ModelSettings,
        var runtime: LocalRuntime,
    )

    private suspend fun isolated(action: suspend (Case) -> Unit) {
        val real = instrumentation.targetContext
        val key = "memory-dialogue-${System.nanoTime().toString(36)}"
        val parent = real.cacheDir.canonicalFile
        val root = File(parent, key).apply { check(mkdirs()) }.canonicalFile
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("$key-$name", mode)
        }
        var case: Case? = null
        var passed = false
        try {
            assertEquals("start synthetic dialogue fixture on host port 9921", true,
                get("/health")["ok"]?.jsonPrimitive?.boolean)
            val store = LocalStore(context)
            val settings = ModelSettings(context).apply { save(ENDPOINT, MODEL, TOKEN, false) }
            val active = Case(context, store, settings, LocalRuntime(context, store, settings))
            case = active
            action(active)
            assertFalse("synthetic credential is absent from persisted runtime state", store.snapshot().toString().contains(TOKEN))
            assertReportShape()
            passed = true
        } finally {
            case?.runtime?.close()
            // Only namespaced test prefs are accessed, never the real local_model prefs.
            context.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
            real.deleteSharedPreferences("$key-local_model")
            check(root.parentFile.canonicalFile == parent && root.name == key && root.canonicalFile == root)
            check(root.deleteRecursively())
            Log.i("PA_MEMORY_DIALOGUE", buildJsonObject {
                put("test", name ?: "MemoryDialogueTest")
                put("synthetic_only", true)
                put("status", if (passed) "passed" else "failed")
            }.toString())
        }
    }

    private fun rebuild(case: Case) {
        assertFalse("rebuild only after runtime completion barrier", case.runtime.isChatBusy())
        case.runtime.close()
        case.store = LocalStore(case.context)
        case.settings = ModelSettings(case.context)
        case.runtime = LocalRuntime(case.context, case.store, case.settings)
    }

    private suspend fun send(case: Case, message: String) {
        val before = case.store.snapshot().objects("events").filter { text(it, "type") in setOf("user", "reply") }
        case.runtime.send(message) // Real short user text: no CASE marker or fallback hints.
        awaitIdle(case)
        val snapshot = case.store.snapshot()
        assertEquals("model contract completes successfully for $message: ${text(snapshot, "error")}", "idle", text(snapshot, "chatStatus"))
        assertEquals("successful runtime request has no public error", "", text(snapshot, "error"))
        val turns = snapshot.objects("events").filter { text(it, "type") in setOf("user", "reply") }
        assertEquals("one request appends one user and one reply", before.size + 2, turns.size)
        assertEquals("all previous dialogue remains exact", before, turns.take(before.size))
        assertEquals("the exact short user input persists", message, text(turns[turns.lastIndex - 1], "content"))
        assertEquals("fixture never dispatches tasks", 0, snapshot.objects("tasks").size)
        assertEquals("fixture never creates todos", 0, snapshot.objects("todos").size)
    }

    private suspend fun awaitIdle(case: Case) {
        withTimeout(30_000) {
            while (case.runtime.isChatBusy() || text(case.store.snapshot(), "chatStatus") == "running") delay(25)
        }
        assertFalse("the public runtime gate is released", case.runtime.isChatBusy())
    }

    private fun documents(case: Case): Map<String, String> = case.store.listFiles().associate {
        val path = text(it, "path")
        path to text(case.store.readFile(path), "content")
    }

    private fun factKey(line: String) = line.trim().removePrefix("用户").removePrefix("本人")
        .removePrefix("我").removePrefix("你").replace(Regex("[\\s\\p{P}]"), "")

    private fun factCount(case: Case, fact: String = FACT) = documents(case).values
        .sumOf { content -> content.lines().count { factKey(it) == fact } }

    private fun assertFactOnce(case: Case) {
        assertEquals("one canonical factual line exists across all current documents", 1, factCount(case))
        assertEquals("fact is held in exactly one current document", 1,
            documents(case).values.count { content -> content.lines().any { factKey(it) == FACT } })
    }

    private fun assertAppliedReceipt(case: Case) {
        assertTrue("the local store holds an applied operation", applied(case).isNotEmpty())
        assertTrue("only a local state event announces success", states(case).contains("记忆已保存"))
    }

    private fun assertNoReplySuccessClaim(case: Case) {
        assertFalse("model prose must not pre-announce successful memory writes",
            Regex("记下了|记住了|记录了|保存了|已记下|已记录|已保存").containsMatchIn(replies(case)))
    }

    private fun applied(case: Case) = case.store.snapshot().objects("proposals").filter { text(it, "status") == "applied" }
    private fun states(case: Case) = events(case, "state").joinToString("\n")
    private fun replies(case: Case) = events(case, "reply").joinToString("\n")
    private fun lastReply(case: Case) = events(case, "reply").last()
    private fun events(case: Case, type: String) = case.store.snapshot().objects("events")
        .filter { text(it, "type") == type }.map { text(it, "content") }

    private fun assertReportShape() {
        val report = get("/report")
        assertEquals("fixture exposes aggregates only", setOf("requests"), report.keys)
        for (row in report.objects("requests")) {
            assertEquals("no request text, headers or config are reported",
                setOf("scenario", "received", "finished", "success", "violations", "pending"), row.keys)
            assertTrue("scenario label is fixed", text(row, "scenario") in LABELS)
            assertEquals("all observed requests obey the fixture wire contract", 0, row["violations"]!!.jsonPrimitive.int)
        }
        val serialized = report.toString()
        for (secret in listOf(TOKEN, MODEL, FACT, "Authorization", "headers", "messages", "endpoint")) {
            assertFalse("report contains only fixed labels and counts", serialized.contains(secret))
        }
    }

    private fun get(path: String): JsonObject {
        val connection = URL("$HOST$path").openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        try {
            assertEquals("synthetic control endpoint responds", 200, connection.responseCode)
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun text(value: JsonObject, key: String) = value[key]?.jsonPrimitive?.content.orEmpty()
    private fun JsonObject.objects(key: String) = this[key]!!.jsonArray.map { it.jsonObject }

    companion object {
        private const val HOST = "http://10.0.2.2:9921"
        private const val ENDPOINT = "$HOST/v1"
        private const val MODEL = "dialogue-contract"
        private const val TOKEN = "synthetic-dialogue-key"
        private const val FACT = "喜欢喝奶茶"
        private const val OLD_FACT = "喜欢吃抹茶蛋糕"
        private val LABELS = setOf("self_fact", "followup", "profile_followup", "direct_empty", "old_plus_new",
            "synonym", "assistant_only", "negative", "example", "quotation", "story", "ambiguous",
            "egg_fact", "egg_save", "normal_chat", "negative_taste")
    }
}
