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

/** Synthetic host fixture on 9919 only. No real-provider/configuration/user-data access. */
@Suppress("DEPRECATION")
class TaskContinuationTest : InstrumentationTestCase() {
    fun testParallelTasksKeepDomainWireAndFullResultsIsolated() = runBlocking {
        isolatedCase("task-slow") { case ->
            val alpha = create(case, "ALPHA")
            val beta = create(case, "BETA")
            case.runtime.runTask(alpha)
            case.runtime.runTask(beta)
            val held = awaitReport(case) { it.sumOf { row -> row.gateWaiting } == 2 }
            assertEquals("both requests must arrive before either gate is released", 2, held.sumOf { it.received })
            assertEquals("both task workers must run concurrently", "running", text(task(case, alpha), "status"))
            assertEquals("second worker must run concurrently", "running", text(task(case, beta), "status"))
            assertEquals("release both parallel requests", 2, release(case))
            awaitTask(case, alpha, "completed")
            awaitTask(case, beta, "completed")
            val state = case.store.snapshot()
            for ((id, owner) in listOf(alpha to "ALPHA", beta to "BETA")) {
                val saved = task(case, id)
                val result = expectedResult(owner, 1)
                assertEquals("task keeps the complete result", result, text(saved, "result"))
                assertTrue("tail is beyond the main-summary budget", result.indexOf("FULL_RESULT_TAIL_$owner") > 800)
                assertEquals("own tool history keeps the full result", listOf(result), taskContents(saved, "tool_end"))
                assertEquals("reopened store retains full bytes", result,
                    text(task(LocalStore(case.context).snapshot(), id), "result"))
                val summaries = objects(state, "events").filter {
                    text(it, "type") == "state" && text(it, "content").startsWith("任务「$owner」已完成：\n")
                }
                assertEquals("one summary per completed task", 1, summaries.size)
                assertEquals("main state contains exactly the 800-character summary, not the full result",
                    "任务「$owner」已完成：\n${result.take(800)}\n完整结果可在工作页继续查看。", text(summaries.single(), "content"))
                assertFalse("main state excludes the full-result tail", summaries.single().toString().contains("FULL_RESULT_TAIL_$owner"))
            }
            assertUnchangedMainAndDocuments(case)
            assertReport(case, initial = 2, follow = 0, successes = 2)
        }
    }

    fun testCompletedContinuationsUseOnlyOwnFullResultAndOwnFollow() = runBlocking {
        isolatedCase("task-contract") { case ->
            val alpha = create(case, "ALPHA")
            val beta = create(case, "BETA")
            case.runtime.runTask(alpha)
            case.runtime.runTask(beta)
            awaitTask(case, alpha, "completed")
            awaitTask(case, beta, "completed")
            case.runtime.runTask(alpha, "FOLLOW_ALPHA")
            awaitTask(case, alpha, "completed")
            case.runtime.runTask(beta, "FOLLOW_BETA")
            awaitTask(case, beta, "completed")
            assertEquals("alpha follows its own result", expectedResult("ALPHA", 2), text(task(case, alpha), "result"))
            assertEquals("beta follows its own result", expectedResult("BETA", 2), text(task(case, beta), "result"))
            assertEquals("alpha owns one supplemental user turn", listOf("FOLLOW_ALPHA"), taskContents(task(case, alpha), "user"))
            assertEquals("beta owns one supplemental user turn", listOf("FOLLOW_BETA"), taskContents(task(case, beta), "user"))
            assertUnchangedMainAndDocuments(case)
            // The fixture checks complete previous text (including >800-char tail) on both wires,
            // rejects foreign task/domain/follow/result markers and main/global/diary markers.
            assertReport(case, initial = 2, follow = 2, successes = 4)
        }
    }

    fun testFailedContinuationKeepsSuccessAndExplicitRetryDoesNotDuplicateInput() = runBlocking {
        isolatedCase("task-fail-once") { case ->
            val id = create(case, "ALPHA")
            case.runtime.runTask(id)
            awaitTask(case, id, "completed")
            val original = expectedResult("ALPHA", 1)
            case.runtime.runTask(id, "FOLLOW_ALPHA")
            assertEquals("queue/running transition preserves the last success", original, text(task(case, id), "result"))
            val failed = awaitTask(case, id, "failed")
            assertEquals("failed continuation preserves the last successful full result", original, text(failed, "result"))
            assertTrue("failed continuation has a visible error", text(failed, "error").isNotBlank())
            val users = taskEvents(failed, "user")
            val originalMainTurns = mainTurns(case.store.snapshot())
            val requests = awaitReport(case) { rows -> rows.sumOf { it.finished } == 2 && rows.sumOf { it.pending } == 0 }
            assertEquals("one explicit continuation causes exactly one failed POST", 2, requests.sumOf { it.received })
            case.runtime.runTask(id) // Explicit retry: no new message.
            val retried = awaitTask(case, id, "completed")
            assertEquals("retry succeeds using preserved original context", expectedResult("ALPHA", 3), text(retried, "result"))
            assertEquals("explicit retry adds no user/history duplication", users, taskEvents(retried, "user"))
            assertEquals("retry never creates another task", 1, objects(case.store.snapshot(), "tasks").size)
            assertEquals("main user/reply history is unchanged", originalMainTurns, mainTurns(case.store.snapshot()))
            assertEquals("only successful responses append tool_end", listOf(original, expectedResult("ALPHA", 3)), taskContents(retried, "tool_end"))
            assertUnchangedMainAndDocuments(case)
            assertReport(case, initial = 1, follow = 2, successes = 2, failures = 1)
        }
    }

    fun testCancelledContinuationExplicitRetryWinsOverLateOldResponse() = runBlocking {
        isolatedCase("task-slow") { case ->
            val id = create(case, "ALPHA")
            case.runtime.runTask(id)
            awaitGate(case, received = 1)
            assertEquals("release initial response", 1, release(case, "ALPHA", 1))
            awaitTask(case, id, "completed")
            val original = expectedResult("ALPHA", 1)
            case.runtime.runTask(id, "FOLLOW_ALPHA")
            awaitGate(case, received = 2)
            case.runtime.cancelTask(id)
            val cancelled = task(case, id)
            assertEquals("explicit stop is persisted immediately", "cancelled", text(cancelled, "status"))
            assertEquals("stop retains the last successful result", original, text(cancelled, "result"))
            val users = taskEvents(cancelled, "user")
            case.runtime.runTask(id)
            awaitGate(case, received = 3, waiting = 2)
            assertEquals("release retry before the old response", 1, release(case, "ALPHA", 3))
            val newest = awaitTask(case, id, "completed")
            assertEquals("new generation wins", expectedResult("ALPHA", 3), text(newest, "result"))
            val settled = newest
            assertEquals("release the cancelled old response only after retry commits", 1, release(case, "ALPHA", 2))
            awaitReport(case) { rows -> rows.sumOf { it.finished } == 3 && rows.sumOf { it.pending } == 0 }
            // Cancellation is synchronous and generation-invalidating. Report completion is
            // the old server's release barrier; no guessed network sleep is used.
            assertEquals("late response cannot mutate the completed task", settled, task(case, id))
            assertEquals("retry adds no duplicate supplemental turn", users, taskEvents(task(case, id), "user"))
            assertEquals("cancelled response adds no tool_end", 2, taskEvents(task(case, id), "tool_end").size)
            assertUnchangedMainAndDocuments(case)
            assertReport(case, initial = 1, follow = 2, successes = 3)
        }
    }

    fun testRuntimeRebuildRecoversInterruptedWithSuccessAndRetriesOnlyExplicitly() = runBlocking {
        isolatedCase("task-slow") { case ->
            val id = create(case, "ALPHA")
            case.runtime.runTask(id)
            awaitGate(case, received = 1)
            release(case, "ALPHA", 1)
            awaitTask(case, id, "completed")
            val original = expectedResult("ALPHA", 1)
            case.runtime.close()
            // Simulate the valid persisted state at process death using public store APIs,
            // not file corruption or real process termination. Old runtime has no live jobs.
            case.store.appendTaskEvent(id, "user", "FOLLOW_ALPHA")
            case.store.updateTask(id, "running", error = "")
            val beforeRecovery = case.store.snapshot()
            val restored = LocalStore(case.context)
            case.runtime = LocalRuntime(case.context, restored, case.settings)
            assertEquals("runtime startup recovers running work", "interrupted", text(task(case, id), "status"))
            assertEquals("recoverInterrupted preserves complete successful text", original, text(task(case, id), "result"))
            assertEquals("recoverInterrupted preserves task history", taskEvents(task(beforeRecovery, id), "user"), taskEvents(task(case, id), "user"))
            case.runtime.resumeQueued()
            assertEquals("recovery and resumeQueued never auto-retry interrupted work", 1, report(case).sumOf { it.received })
            assertEquals("explicit action is still required", "interrupted", text(task(case, id), "status"))
            case.runtime.runTask(id)
            awaitGate(case, received = 2)
            assertEquals("explicit retry keeps original success in running state", original, text(task(case, id), "result"))
            release(case, "ALPHA", 2)
            val completed = awaitTask(case, id, "completed")
            assertEquals("recovered retry uses original full result and supplemental context", expectedResult("ALPHA", 2), text(completed, "result"))
            assertEquals("recovery/retry creates no task", 1, objects(case.store.snapshot(), "tasks").size)
            assertEquals("recovery/retry adds no user turn", listOf("FOLLOW_ALPHA"), taskContents(completed, "user"))
            assertUnchangedMainAndDocuments(case)
            assertReport(case, initial = 1, follow = 1, successes = 2)
        }
    }

    fun testActiveDoubleClickWithFollowDoesNotPostOrAppendAgain() = runBlocking {
        isolatedCase("task-slow") { case ->
            val id = create(case, "ALPHA")
            case.runtime.runTask(id)
            awaitGate(case, received = 1)
            release(case, "ALPHA", 1)
            awaitTask(case, id, "completed")
            case.runtime.runTask(id, "FOLLOW_ALPHA")
            // Synchronous repeated UI actions, before the first coroutine even needs to POST.
            case.runtime.runTask(id, "FOLLOW_ALPHA_DUPLICATE")
            case.runtime.runTask(id, "FOLLOW_ALPHA_DUPLICATE")
            awaitGate(case, received = 2)
            val held = task(case, id)
            assertEquals("active double click appends no additional user turn", listOf("FOLLOW_ALPHA"), taskContents(held, "user"))
            assertEquals("active continuation retains prior success", expectedResult("ALPHA", 1), text(held, "result"))
            case.runtime.runTask(id, "FOLLOW_ALPHA_DUPLICATE")
            assertEquals("still one supplemental event while HTTP is gated", taskEvents(held, "user"), taskEvents(task(case, id), "user"))
            assertEquals("one initial plus exactly one continuation POST", 2, report(case).sumOf { it.received })
            release(case, "ALPHA", 2)
            val completed = awaitTask(case, id, "completed")
            assertEquals("one new result generation only", expectedResult("ALPHA", 2), text(completed, "result"))
            assertEquals("no user duplication after completion", taskEvents(held, "user"), taskEvents(completed, "user"))
            assertEquals("no task duplication", 1, objects(case.store.snapshot(), "tasks").size)
            assertUnchangedMainAndDocuments(case)
            assertReport(case, initial = 1, follow = 1, successes = 2)
        }
    }

    private data class Case(
        val context: Context,
        val key: String,
        val model: String,
        val store: LocalStore,
        val settings: ModelSettings,
        var runtime: LocalRuntime,
        val documents: Map<String, String>,
        val mainTurns: List<JsonObject>,
    )

    private suspend fun isolatedCase(model: String, action: suspend (Case) -> Unit) {
        val real = instrumentation.targetContext
        val key = "task-${System.nanoTime().toString(36)}"
        val root = File(real.cacheDir, key).apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(isolated)
        store.saveFile("learning/task-context.md", "LEARNING_ONLY", null)
        store.saveFile("life/task-context.md", "LIFE_ONLY", null)
        store.saveFile("life/diary/synthetic.md", "DIARY_ONLY", null)
        store.saveFile("profile.md", "GLOBAL_ONLY GLOBAL_PROFILE_ONLY", null)
        store.appendChat("user", "MAIN_ONLY MAIN_USER_ONLY")
        store.appendChat("reply", "MAIN_REPLY_ONLY")
        store.appendChat("state", "MAIN_STATE_ONLY")
        val settings = ModelSettings(isolated).apply { save(ENDPOINT, model, TOKEN, false) }
        val case = Case(isolated, key, model, store, settings, LocalRuntime(isolated, store, settings),
            documents(store), mainTurns(store.snapshot()))
        var passed = false
        try {
            assertEquals("start the synthetic task fixture on host port 9919", true, get("/health")["ok"]?.jsonPrimitive?.boolean)
            action(case)
            passed = true
        } finally {
            case.runtime.close()
            try {
                release(case)
                awaitReport(case) { rows -> rows.sumOf { it.pending } == 0 }
            } catch (error: Throwable) {
                passed = false
                throw error
            } finally {
                isolated.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
                // Aggregate-only output: never log bodies, keys, paths or exception text.
                Log.i("PA_TASK_WIRE", buildJsonObject {
                    put("test", name ?: "TaskContinuationTest")
                    put("model", model)
                    put("synthetic_only", true)
                    put("status", if (passed) "passed" else "failed")
                }.toString())
            }
        }
    }

    private fun create(case: Case, owner: String): String = case.store.createTask(
        owner, "${owner}_ONLY CASE_KEY=${case.key}", "general", if (owner == "ALPHA") "learning" else "life").also {
        // Only supplemental user events belong in taskOwnHistory; state/tool streams do not.
        case.store.appendTaskEvent(it, "state", "TASK_EVENT_ONLY")
    }

    private suspend fun awaitTask(case: Case, id: String, status: String): JsonObject = withTimeout(30_000) {
        var current = task(case, id)
        while (text(current, "status") in setOf("running", "queued") || case.runtime.isTaskBusy(id)) {
            delay(25)
            current = task(case, id)
        }
        // isTaskBusy shares the runtime mutation monitor; re-read after that barrier.
        current = task(case, id)
        assertEquals("task reaches expected terminal status", status, text(current, "status"))
        current
    }

    private data class Row(
        val task: String, val phase: String, val received: Int, val finished: Int,
        val success: Int, val failures: Int, val violations: Int, val pending: Int,
        val gateWaiting: Int, val timeouts: Int,
    )

    private suspend fun awaitReport(case: Case, predicate: (List<Row>) -> Boolean): List<Row> = withTimeout(30_000) {
        var rows = report(case)
        while (!predicate(rows)) {
            delay(25) // Poll a bounded observable condition, never a guessed completion sleep.
            rows = report(case)
        }
        rows
    }

    private suspend fun awaitGate(case: Case, received: Int, waiting: Int = 1) {
        val rows = awaitReport(case) { it.sumOf { row -> row.received } >= received }
        assertEquals("one POST per explicit action", received, rows.sumOf { it.received })
        assertEquals("slow requests remain blocked until explicitly released", waiting, rows.sumOf { it.gateWaiting })
        assertEquals("gated requests satisfy wire isolation contract", 0, rows.sumOf { it.violations })
    }

    private suspend fun assertReport(case: Case, initial: Int, follow: Int, successes: Int, failures: Int = 0) {
        val rows = awaitReport(case) { it.sumOf { row -> row.pending } == 0 }
        assertEquals("exact aggregate POST count", initial + follow, rows.sumOf { it.received })
        assertEquals("all requests finish", initial + follow, rows.sumOf { it.finished })
        assertEquals("initial phase count", initial, rows.filter { it.phase == "initial" }.sumOf { it.received })
        assertEquals("continuation/retry phase count", follow, rows.filter { it.phase == "follow" }.sumOf { it.received })
        assertEquals("expected successful HTTP outcomes", successes, rows.sumOf { it.success })
        assertEquals("only the deliberately failed HTTP outcome", failures, rows.sumOf { it.failures })
        assertEquals("wire context/previous-result contract has no violations", 0, rows.sumOf { it.violations })
        assertEquals("no slow gate times out", 0, rows.sumOf { it.timeouts })
        assertEquals("all gates released", 0, rows.sumOf { it.gateWaiting })
    }

    private fun report(case: Case): List<Row> {
        val result = get("/report?model=${case.model}&key=${case.key}")
        assertEquals("report has only aggregate request rows", setOf("requests"), result.keys)
        val fields = setOf("model", "key", "task", "phase", "received", "finished", "success", "failures",
            "violations", "pending", "gate_waiting", "released", "timeouts", "disconnects")
        return objects(result, "requests").map { row ->
            assertEquals("report excludes bodies, headers and secrets", fields, row.keys)
            assertEquals("report is scoped to synthetic case key", case.key, text(row, "key"))
            assertEquals("report is scoped to synthetic model", case.model, text(row, "model"))
            assertTrue("task labels are fixed aggregate labels", text(row, "task") in setOf("ALPHA", "BETA"))
            assertTrue("phase labels are fixed aggregate labels", text(row, "phase") in setOf("initial", "follow"))
            fun count(field: String) = row[field]!!.jsonPrimitive.int
            Row(text(row, "task"), text(row, "phase"), count("received"), count("finished"),
                count("success"), count("failures"), count("violations"), count("pending"),
                count("gate_waiting"), count("timeouts"))
        }
    }

    private fun release(case: Case, owner: String = "", request: Int? = null): Int {
        val suffix = (if (owner.isEmpty()) "" else "&task=$owner") + (request?.let { "&request=$it" } ?: "")
        return get("/release?key=${case.key}$suffix")["released"]!!.jsonPrimitive.int
    }

    private fun get(path: String): JsonObject {
        val connection = URL("$HOST$path").openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        try {
            assertEquals("synthetic fixture control endpoint succeeds", 200, connection.responseCode)
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()).jsonObject }
        } finally {
            connection.disconnect()
        }
    }

    private fun assertUnchangedMainAndDocuments(case: Case) {
        val state = case.store.snapshot()
        assertEquals("tasks never append main user/reply turns", case.mainTurns, mainTurns(state))
        assertEquals("task continuation never rewrites personal documents", case.documents, documents(case.store))
        for (key in listOf("todos", "proposals", "chatPlans")) assertTrue("no unrelated $key writes", objects(state, key).isEmpty())
        assertFalse("synthetic credential is never copied into state", state.toString().contains(TOKEN))
        assertEquals("main chat status remains untouched", "idle", text(state, "chatStatus"))
        assertTrue("all task ids remain unique", objects(state, "tasks").map { text(it, "id") }.let { it.size == it.toSet().size })
    }

    private fun documents(store: LocalStore): Map<String, String> = store.listFiles().associate {
        val path = text(it, "path")
        path to text(store.readFile(path), "content")
    }
    private fun expectedResult(owner: String, ordinal: Int) = "TASK_${owner}_RESULT_V$ordinal\n" +
        "Synthetic ${owner.lowercase()} result paragraph; independent task data.\n".repeat(65) + "FULL_RESULT_TAIL_$owner"
    private fun text(value: JsonObject, key: String) = value[key]?.jsonPrimitive?.content.orEmpty()
    private fun objects(value: JsonObject, key: String) = value[key]!!.jsonArray.map { it.jsonObject }
    private fun task(state: JsonObject, id: String) = objects(state, "tasks").single { text(it, "id") == id }
    private fun task(case: Case, id: String) = task(case.store.snapshot(), id)
    private fun taskEvents(task: JsonObject, type: String) = objects(task, "events").filter { text(it, "type") == type }
    private fun taskContents(task: JsonObject, type: String) = taskEvents(task, type).map { text(it, "content") }
    private fun mainTurns(state: JsonObject) = objects(state, "events").filter { text(it, "type") in setOf("user", "reply") }

    companion object {
        private const val HOST = "http://10.0.2.2:9919"
        private const val ENDPOINT = "$HOST/v1"
        private const val TOKEN = "synthetic-task-key"
    }
}
