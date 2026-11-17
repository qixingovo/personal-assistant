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

/** Synthetic loopback fixture only; every case owns its files, preferences and runtime. */
@Suppress("DEPRECATION")
class MemoryCorrectionTest : InstrumentationTestCase() {
    fun testProfileEditRebuildUsesLatestDocumentOnNextRequest() = runBlocking(Dispatchers.IO) {
        isolatedCase("profile") { case ->
            sendAndAssert(case, "blue")
            val before = case.store.readFile(case.path)
            val edited = case.store.saveFile(case.path, GREEN, text(before, "revision"))
            expectConflict { case.store.saveFile(case.path, BLUE, text(before, "revision")) }
            assertEquals("stale edit preserves the latest exact bytes", edited, case.store.readFile(case.path))
            rebuild(case)
            sendAndAssert(case, "green")
            assertEquals("reopened store keeps the correction", GREEN, text(LocalStore(case.context).readFile(case.path), "content"))
            assertReport(case, mapOf("blue" to 1, "green" to 1))
        }
    }

    fun testLifeEditRebuildUsesLatestAndExcludesDiaryAndOtherDomains() = runBlocking(Dispatchers.IO) {
        isolatedCase("life") { case ->
            sendAndAssert(case, "blue")
            edit(case, GREEN)
            rebuild(case)
            sendAndAssert(case, "green")
            // The fixture checks only the current life document, not diary/learning/projects.
            assertEquals("domain view contains the corrected life fact", "## life/preferences.md\n$GREEN\n", case.store.contextFor("life"))
            assertEquals("diary remains local and unchanged", "DIARY_ONLY", text(case.store.readFile("life/diary/synthetic.md"), "content"))
            assertReport(case, mapOf("blue" to 1, "green" to 1))
        }
    }

    fun testArchiveRemovesCurrentFactButKeepsOldChatAndArchivedBytes() = runBlocking(Dispatchers.IO) {
        for (domain in listOf("profile", "life")) isolatedCase(domain) { case ->
            sendAndAssert(case, "blue")
            val document = case.store.readFile(case.path)
            case.store.deleteFile(case.path, text(document, "revision"))
            assertFalse("archived document leaves the current file list", case.store.listFiles().any { text(it, "path") == case.path })
            assertTrue("archive retains the original synthetic bytes", archivedFiles(case).any { it.readText(Charsets.UTF_8) == BLUE })
            rebuild(case)
            sendAndAssert(case, "absent")
            assertHistoryPrefix(case)
            assertReport(case, mapOf("blue" to 1, "absent" to 1))
        }
    }

    fun testUndoRestoresBeforeImageAndConflictProtectsLaterEdit() = runBlocking(Dispatchers.IO) {
        for (domain in listOf("profile", "life")) isolatedCase(domain) { case ->
            val original = case.store.readFile(case.path)
            val replace = case.store.addProposal(case.path, GREEN, text(original, "revision"), "synthetic", "replace")
            case.store.resolveProposal(replace, true)
            sendAndAssert(case, "green")
            case.store.undoMemory(replace)
            assertEquals("undo restores the exact original document", original, case.store.readFile(case.path))
            assertEquals("undo status survives reopening", "undone", text(proposal(case, replace), "status"))
            rebuild(case)
            sendAndAssert(case, "blue") // The undone green proposal remains in state, not current system.

            val appended = case.store.applyExplicitMemory(case.path, "APPENDED_ONLY", text(original, "revision"), "synthetic", "append")
            edit(case, GREEN)
            val corrected = case.store.readFile(case.path)
            expectConflict { case.store.undoMemory(appended) }
            assertEquals("undo conflict preserves the newer user's edit", corrected, case.store.readFile(case.path))
            assertEquals("conflicted memory keeps its applied record", "applied", text(proposal(case, appended), "status"))
            assertEquals("conflict is visible in snapshot", "conflict", text(proposal(case, appended), "undo_status"))
            rebuild(case)
            sendAndAssert(case, "green")

            // Undo of a newly created fact archives it rather than adding it to current context.
            case.store.deleteFile(case.path, text(case.store.readFile(case.path), "revision"))
            val created = case.store.applyExplicitMemory(case.path, BLUE, null, "synthetic", "create")
            case.store.undoMemory(created)
            assertEquals("new-document undo is persisted", "undone", text(proposal(case, created), "status"))
            assertFalse("undone new document is absent from current listing", case.store.listFiles().any { text(it, "path") == case.path })
            assertTrue("new-document undo preserves an archive", archivedFiles(case).any { it.readText(Charsets.UTF_8) == "$BLUE\n" })
            rebuild(case)
            sendAndAssert(case, "absent")
            assertReport(case, mapOf("blue" to 1, "green" to 2, "absent" to 1))
        }
    }

    fun testStalePendingProposalNeverOverwritesEditedDocument() = runBlocking(Dispatchers.IO) {
        for (domain in listOf("profile", "life")) isolatedCase(domain) { case ->
            val original = case.store.readFile(case.path)
            val pending = case.store.addProposal(case.path, "$BLUE\nPENDING_ONLY", text(original, "revision"), "synthetic", "stale")
            edit(case, GREEN)
            val corrected = case.store.readFile(case.path)
            rebuild(case)
            expectConflict { case.store.resolveProposal(pending, true) }
            assertEquals("stale approval leaves corrected bytes unchanged", corrected, case.store.readFile(case.path))
            assertEquals("stale proposal remains pending", "pending", text(proposal(case, pending), "status"))
            sendAndAssert(case, "green")
            assertReport(case, mapOf("green" to 1))
        }
    }

    fun testOldChatSurvivesWhileFinalWireContractPrioritizesCurrentDocuments() = runBlocking(Dispatchers.IO) {
        isolatedCase("profile") { case ->
            val history = case.store.snapshot().objects("events")
            edit(case, GREEN)
            rebuild(case)
            assertEquals("rebuilding never deletes or rewrites historical events", history, case.store.snapshot().objects("events"))
            // HISTORY=blue asks the fixture to require both old turns, preserve assistant
            // reply bytes inside four-field JSON, and check semantic precedence in the
            // trailing system contract. No production Chinese sentence is hard-coded.
            sendAndAssert(case, "green")
            assertHistoryPrefix(case)
            val replies = case.store.snapshot().objects("events").filter { text(it, "type") == "reply" }
            assertEquals("old reply survives byte-for-byte", "OLD_REPLY_ONLY $BLUE", text(replies.first(), "content"))
            assertReport(case, mapOf("green" to 1))
        }
    }

    private data class Case(
        val context: Context,
        val root: File,
        val key: String,
        val domain: String,
        val path: String,
        var store: LocalStore,
        var settings: ModelSettings,
        var runtime: LocalRuntime,
        val history: List<JsonObject>,
    )

    private suspend fun isolatedCase(domain: String, action: suspend (Case) -> Unit) {
        val real = instrumentation.targetContext
        val key = "memory-${System.nanoTime().toString(36)}"
        val parent = real.cacheDir.canonicalFile
        val root = File(parent, key).apply { check(mkdirs()) }.canonicalFile
        val prefsName = "$key-local_model"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("$key-$name", mode)
        }
        var case: Case? = null
        var passed = false
        try {
            assertEquals("start synthetic memory fixture on host port 9920", true, get("/health")["ok"]?.jsonPrimitive?.boolean)
            val store = LocalStore(isolated)
            val path = if (domain == "profile") "profile.md" else "life/preferences.md"
            store.saveFile(path, BLUE, null)
            if (domain == "life") store.saveFile("profile.md", "PROFILE_NEUTRAL", null)
            store.saveFile("${if (domain == "life") "learning" else "life"}/other.md", "OTHER_DOMAIN_ONLY", null)
            store.saveFile("projects/other.md", "OTHER_DOMAIN_ONLY", null)
            store.saveFile("life/diary/synthetic.md", "DIARY_ONLY", null)
            store.appendChat("user", "OLD_USER_ONLY $BLUE")
            store.appendChat("reply", "OLD_REPLY_ONLY $BLUE")
            store.appendChat("state", "STATE_ONLY $BLUE")
            val settings = ModelSettings(isolated).apply { save(ENDPOINT, MODEL, TOKEN, false) }
            val active = Case(isolated, root, key, domain, path, store, settings, LocalRuntime(isolated, store, settings), store.snapshot().objects("events"))
            case = active
            action(active)
            passed = true
        } finally {
            case?.runtime?.close()
            // Never inspect or mutate real model preferences. Only the namespaced case prefs.
            isolated.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
            real.deleteSharedPreferences(prefsName)
            // Verify the exact owned absolute directory before recursive test cleanup.
            check(root.parentFile.canonicalFile == parent && root.name == key && root.canonicalFile == root)
            check(root.deleteRecursively())
            Log.i("PA_MEMORY_WIRE", buildJsonObject {
                put("test", name ?: "MemoryCorrectionTest")
                put("synthetic_only", true)
                put("status", if (passed) "passed" else "failed")
            }.toString())
        }
    }

    private fun rebuild(case: Case) {
        assertFalse("rebuild happens after the runtime completion barrier", case.runtime.isChatBusy())
        case.runtime.close()
        case.store = LocalStore(case.context)
        case.settings = ModelSettings(case.context)
        case.runtime = LocalRuntime(case.context, case.store, case.settings)
    }

    private fun edit(case: Case, content: String) {
        case.store.saveFile(case.path, content, text(case.store.readFile(case.path), "revision"))
    }

    private fun expectConflict(action: () -> Unit) {
        try {
            action()
            fail("stale CAS must produce a conflict")
        } catch (error: LocalStore.StoreException) {
            assertEquals("CAS conflict uses the existing store contract", "REVISION_CONFLICT", error.code)
        }
    }

    private suspend fun sendAndAssert(case: Case, expect: String) {
        val before = case.store.snapshot()
        val beforeReceived = report(case).sumOf { count(it, "received") }
        val message = "${if (case.domain == "life") "life" else "study"} CASE_KEY=${case.key} EXPECT=$expect DOMAIN=${case.domain} HISTORY=blue"
        // LocalRuntime's public chat entry point is send(String), not a test-only API.
        case.runtime.send(message)
        withTimeout(30_000) {
            while (case.runtime.isChatBusy() || text(case.store.snapshot(), "chatStatus") == "running") delay(25)
        }
        // isChatBusy shares the runtime gate; terminal state alone can precede finally.
        assertFalse("chat coroutine has fully released the mutation gate", case.runtime.isChatBusy())
        val state = case.store.snapshot()
        assertEquals("real runtime request succeeds", "idle", text(state, "chatStatus"))
        assertEquals("successful request has no public error", "", text(state, "error"))
        val afterTurns = state.objects("events").filter { text(it, "type") in setOf("user", "reply") }
        val beforeTurns = before.objects("events").filter { text(it, "type") in setOf("user", "reply") }
        assertEquals("one explicit request appends exactly one user and one reply", beforeTurns.size + 2, afterTurns.size)
        assertEquals("the fixed fixture reply has no actions", "MEMORY_CONTRACT_OK", text(afterTurns.last(), "content"))
        assertEquals("user message persists once", message, text(afterTurns[afterTurns.lastIndex - 1], "content"))
        for (field in listOf("tasks", "todos", "proposals")) assertEquals("fixture response creates no $field actions", before[field], state[field])
        assertFalse("synthetic auth stays outside persisted state", state.toString().contains(TOKEN))
        assertHistoryPrefix(case)
        val rows = awaitReport(case) { it.sumOf { row -> count(row, "pending") } == 0 }
        assertEquals("one explicit request causes one POST", beforeReceived + 1, rows.sumOf { count(it, "received") })
        assertEquals("latest document and final system precedence pass the wire contract", 0, rows.sumOf { count(it, "violations") })
    }

    private fun assertHistoryPrefix(case: Case) {
        assertEquals("all original history events remain unchanged", case.history,
            case.store.snapshot().objects("events").take(case.history.size))
    }

    private fun archivedFiles(case: Case): List<File> = File(case.context.filesDir, "assistant-archive")
        .walkTopDown().filter { it.isFile && it.name.endsWith(".md") }.toList()

    private suspend fun assertReport(case: Case, expected: Map<String, Int>) {
        val rows = awaitReport(case) { it.sumOf { row -> count(row, "pending") } == 0 }
        assertEquals("only expected fixed labels occur", expected.keys, rows.map { text(it, "expect") }.toSet())
        for (row in rows) {
            val requests = expected.getValue(text(row, "expect"))
            for (field in listOf("received", "finished", "success")) assertEquals("exact aggregate $field count", requests, count(row, field))
            assertEquals("no current-system violations", 0, count(row, "violations"))
            assertEquals("all responses have completed", 0, count(row, "pending"))
        }
    }

    private suspend fun awaitReport(case: Case, predicate: (List<JsonObject>) -> Boolean): List<JsonObject> = withTimeout(30_000) {
        var rows = report(case)
        while (!predicate(rows)) {
            delay(25)
            rows = report(case)
        }
        rows
    }

    private fun report(case: Case): List<JsonObject> {
        val response = get("/report?key=${case.key}")
        assertEquals("report has aggregate rows only", setOf("requests"), response.keys)
        return response.objects("requests").onEach { row ->
            assertEquals("report excludes content and auth", setOf("key", "expect", "received", "finished", "success", "violations", "pending"), row.keys)
            assertEquals("report key is the synthetic case id", case.key, text(row, "key"))
            assertTrue("report expect label is fixed", text(row, "expect") in setOf("blue", "green", "absent"))
        }
    }

    private fun get(path: String): JsonObject {
        val connection = URL("$HOST$path").openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        try {
            assertEquals("local synthetic control endpoint succeeds", 200, connection.responseCode)
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()).jsonObject }
        } finally {
            connection.disconnect()
        }
    }

    private fun proposal(case: Case, id: String) = case.store.snapshot().objects("proposals").single { text(it, "id") == id }
    private fun text(value: JsonObject, key: String) = value[key]?.jsonPrimitive?.content.orEmpty()
    private fun count(value: JsonObject, key: String) = value[key]!!.jsonPrimitive.int
    private fun JsonObject.objects(key: String) = this[key]!!.jsonArray.map { it.jsonObject }

    companion object {
        private const val HOST = "http://10.0.2.2:9920"
        private const val ENDPOINT = "$HOST/v1"
        private const val MODEL = "memory-contract"
        private const val TOKEN = "synthetic-memory-key"
        private const val BLUE = "CURRENT_BLUE_FACT"
        private const val GREEN = "CURRENT_GREEN_FACT"
    }
}
