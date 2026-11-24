package ai.pa.android.local

import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.serialization.json.*
import java.io.*
import java.util.zip.*

@Suppress("DEPRECATION")
class BackupArchiveTest : InstrumentationTestCase() {
    private val state = """{"schemaVersion":1,"events":[],"tasks":[],"proposals":[],"chatPlans":[],"chatStatus":"idle","error":""}""".toByteArray()
    private fun files() = listOf("personal/profile.md" to "# 合成测试\n".toByteArray(), BackupArchive.STATE to state)
    private fun archive(files: List<Pair<String, ByteArray>> = files()) = ByteArrayOutputStream().also { BackupArchive.write(it, files, "test-0.5.15") }.toByteArray()
    private fun unpack(raw: ByteArray): List<Pair<String, ByteArray>> = ZipInputStream(ByteArrayInputStream(raw)).use { zip ->
        buildList { while(true) { val e = zip.nextEntry ?: break; add(e.name to zip.readBytes()) } }
    }
    private fun zip(files: List<Pair<String, ByteArray>>) = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { z ->
        files.forEach { (name, bytes) -> z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
    } }.toByteArray()
    private fun rejected(bytes: ByteArray) { try { BackupArchive.preview(ByteArrayInputStream(bytes)); fail("bad archive accepted") } catch(_: BackupArchive.Invalid) {} }
    private fun mutateState(change: (JsonObject) -> JsonObject): ByteArray {
        val raw = archive()
        val modified = change(Json.parseToJsonElement(String(state)).jsonObject).toString().toByteArray()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(modified).joinToString("") { "%02x".format(it) }
        return zip(unpack(raw).map { (name, bytes) -> name to when(name) {
            BackupArchive.STATE -> modified
            BackupArchive.MANIFEST -> {
                val m = Json.parseToJsonElement(String(bytes)).jsonObject
                JsonObject(m + ("files" to JsonArray(m["files"]!!.jsonArray.map { element ->
                    val row = element.jsonObject
                    if(row["path"] == JsonPrimitive(BackupArchive.STATE)) JsonObject(row + mapOf("bytes" to JsonPrimitive(modified.size), "sha256" to JsonPrimitive(digest))) else row
                }))).toString().toByteArray()
            }
            else -> bytes
        } })
    }
    fun testInvalidTaskFieldsWithValidHashRejected() { rejected(mutateState { JsonObject(it + ("tasks" to JsonArray(listOf(buildJsonObject { put("id", "x") })))) }) }
    fun testDuplicateEventIdsWithValidHashRejected() {
        val e = buildJsonObject { put("id", "same"); put("type", "user"); put("content", "fixture"); put("created_at", "date") }
        rejected(mutateState { JsonObject(it + ("events" to JsonArray(listOf(e, e)))) })
    }
    fun testBadPlanResponsePreservesArchivePreviewWithDiagnostics() {
        val raw = mutateState { JsonObject(it + ("chatPlans" to JsonArray(listOf(buildJsonObject {
            put("operation_id", "missing-user"); put("status", "pending"); put("created_at", "date")
            put("payload", buildJsonObject { put("response", "bad format"); put("documents", buildJsonObject {}) })
        })))) }
        val p = BackupArchive.preview(ByteArrayInputStream(raw))
        assertEquals(1, p.documents)
        assertEquals(1, p.planInspection!!.blockedPending)
        assertTrue(p.planInspection!!.issues.single().problems.any { it.contains("格式解析") })
    }
    fun testMalformedPlanPayloadRejected() { rejected(mutateState { JsonObject(it + ("chatPlans" to JsonArray(listOf(buildJsonObject {
        put("operation_id", "op"); put("status", "pending"); put("created_at", "date"); put("payload", "wrong type")
    })))) }) }
    fun testHistoricalMissingMemoryTargetWarnsNotRejects() {
        val raw = mutateState { JsonObject(it + ("proposals" to JsonArray(listOf(buildJsonObject {
            put("id", "historical"); put("path", "life/deleted.md"); put("content", "fixture"); put("source", "test"); put("status", "rejected"); put("revision", JsonNull)
        })))) }
        val p = BackupArchive.preview(ByteArrayInputStream(raw))
        assertEquals(1, p.proposals); assertTrue(p.warnings.any { it.contains("历史目标") })
    }
    fun testUnsafeMemoryTargetWithValidHashRejected() {
        rejected(mutateState { JsonObject(it + ("proposals" to JsonArray(listOf(buildJsonObject {
            put("id", "bad"); put("path", "../bad.md"); put("content", "fixture"); put("source", "test"); put("status", "pending"); put("revision", JsonNull)
        })))) })
    }
    fun testOldSchemaWithoutPlansNormalizes() { assertEquals(0, BackupArchive.preview(ByteArrayInputStream(mutateState { JsonObject(it - "chatPlans") })).tasks) }
    fun testInvalidTodoFrontMatterRejected() { rejected(archive(files() + ("personal/todo/active/bad.md" to "---\nid: x\ntitle: bad\nstatus: invalid\n---\n".toByteArray()))) }
    fun testAllComparisonCategoriesAndNoDeletes() {
        val p = BackupArchive.preview(ByteArrayInputStream(archive()), mapOf("personal/profile.md" to "different", "personal/life/local.md" to "local"))
        val rows = p.comparisons!!.associate { it.path to it.difference }
        assertEquals(BackupDifference.CONFLICT, rows["personal/profile.md"])
        assertEquals(BackupDifference.LOCAL_ONLY, rows["personal/life/local.md"])
        assertEquals(BackupDifference.NEW, rows[BackupArchive.STATE])
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(files().first().second).joinToString("") { "%02x".format(it) }
        assertEquals(BackupDifference.SAME, BackupArchive.preview(ByteArrayInputStream(archive()), mapOf("personal/profile.md" to digest)).comparisons!!.single { it.path == "personal/profile.md" }.difference)
    }
    fun testStoreComparisonIsReadOnly() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "backup-compare-${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = LocalStore(object : ContextWrapper(real) { override fun getFilesDir() = root })
            val raw = archive(store.exportFiles())
            // Simulate AtomicFile recovery images. Read-only comparison must not rename/delete them.
            val profile = File(root, "personal/profile.md").apply { writeText("committed fixture") }
            File(profile.path + ".bak").writeText("old committed fixture")
            val stateFile = File(root, "assistant-state/state.json")
            File(stateFile.path + ".bak").writeBytes(stateFile.readBytes())
            val before = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() }
            val p = BackupArchive.preview(ByteArrayInputStream(raw), store.backupFingerprints())
            assertTrue(p.comparisons!!.filter { it.path != "personal/profile.md" }.all { it.difference == BackupDifference.SAME })
            assertEquals(BackupDifference.LOCAL_ONLY, p.comparisons!!.single { it.path == "personal/profile.md" }.difference)
            assertEquals(before, root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() })
        } finally { check(root.parentFile == real.cacheDir && root.name.startsWith("backup-compare-")); root.deleteRecursively() }
    }
    fun testRoundTrip() {
        val p = BackupArchive.preview(ByteArrayInputStream(archive()))
        assertEquals(1, p.documents); assertEquals(0, p.tasks); assertEquals("test-0.5.15", p.appVersion)
    }
    fun testStoreExportIncludesDiaryAndStateButExcludesPreferencesAndArchive() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "backup-fixture-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) { override fun getFilesDir() = root }
        try {
            val store = LocalStore(context)
            store.saveFile("life/diary/2026-11-17/fixture.md", "# diary\nSynthetic diary", null)
            store.saveFile("awards/fixture.md", "# award\nSynthetic award", null)
            store.addTodo("synthetic todo", "", "backup", "one", "pending_time")
            store.appendChat("user", "synthetic chat")
            File(root, "private-key.txt").writeText("credential sentinel")
            File(root, "assistant-archive/omitted.txt").writeText("archived sentinel")
            val before = store.exportFiles().associate { it.first to it.second.toList() }
            val raw = archive(store.exportFiles())
            val p = BackupArchive.preview(ByteArrayInputStream(raw))
            assertEquals(1, p.diaryDocuments); assertEquals(1, p.events)
            assertTrue(unpack(raw).any { it.first == "personal/awards/fixture.md" })
            assertFalse(unpack(raw).any { it.first.contains("private-key") || it.first.contains("assistant-archive") })
            assertEquals(before, store.exportFiles().associate { it.first to it.second.toList() })
        } finally {
            check(root.parentFile == real.cacheDir && root.name.startsWith("backup-fixture-")); root.deleteRecursively()
        }
    }
    fun testHashMismatchRejected() { rejected(zip(unpack(archive()).map { if(it.first == "personal/profile.md") it.first to "changed".toByteArray() else it })) }
    fun testTraversalRejected() { rejected(zip(files() + ("personal/life/../escape.md" to byteArrayOf(1)))) }
    fun testBackslashRejected() { rejected(zip(files() + ("personal/life\\escape.md" to byteArrayOf(1)))) }
    fun testUnexpectedCredentialPathRejected() { rejected(zip(files() + ("shared_prefs/local_model.xml" to byteArrayOf(1)))) }
    fun testLegacyArchiveClearlyMarked() {
        try { BackupArchive.preview(ByteArrayInputStream(zip(files()))); fail() }
        catch(e: BackupArchive.Invalid) { assertEquals("legacy", e.reason) }
    }
    fun testTruncatedArchiveRejected() { val raw = archive(); rejected(raw.copyOf(raw.size - 10)) }
    fun testBrokenCentralDirectoryRejected() {
        val raw = archive(); val index = raw.indices.first { i -> i+4 < raw.size && raw[i] == 0x50.toByte() && raw[i+1] == 0x4b.toByte() && raw[i+2] == 1.toByte() && raw[i+3] == 2.toByte() }
        raw[index] = 0; rejected(raw)
    }
    fun testUnknownVersionRejected() {
        rejected(zip(unpack(archive()).map { (name, bytes) -> name to if(name == BackupArchive.MANIFEST) String(bytes).replace("\"version\":1", "\"version\":99").toByteArray() else bytes }))
    }
    fun testDuplicateNameRejected() {
        val raw = zip(files() + ("personal/life/a.md" to byteArrayOf(1)) + ("personal/life/b.md" to byteArrayOf(2)))
        val a = "personal/life/b.md".toByteArray(); val b = "personal/life/a.md".toByteArray()
        for(i in 0..raw.size-a.size) if(a.indices.all { raw[i+it] == a[it] }) b.copyInto(raw, i)
        rejected(raw)
    }
    fun testOversizedInflatedMarkdownRejected() { rejected(zip(files() + ("personal/life/large.md" to ByteArray(256*1024+1)))) }
    fun testEntryCountLimitRejected() { rejected(zip(files() + (1..2048).map { "personal/life/f$it.md" to byteArrayOf(1) })) }
    fun testManifestListsMissingFileRejected() { rejected(zip(unpack(archive()).filterNot { it.first == "personal/profile.md" })) }
    fun testMalformedUtf8Rejected() {
        val raw = archive(files().map { if(it.first == "personal/profile.md") it.first to byteArrayOf(0xc3.toByte(), 0x28) else it })
        rejected(raw)
    }
    fun testCentralCompressedSizeMismatchRejected() {
        val raw = archive()
        val index = raw.indices.first { i -> i+4 < raw.size && raw[i] == 0x50.toByte() && raw[i+1] == 0x4b.toByte() && raw[i+2] == 1.toByte() && raw[i+3] == 2.toByte() }
        for(j in 20..23) raw[index+j] = 0
        rejected(raw)
    }
    fun testDeepJsonBudgetRejectedBeforeParsing() {
        val deep = "[".repeat(70) + "0" + "]".repeat(70)
        val content = deep.toByteArray()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
        val rows = unpack(archive()).map { (name, bytes) -> name to when(name) {
            BackupArchive.STATE -> content
            BackupArchive.MANIFEST -> {
                val m = Json.parseToJsonElement(String(bytes)).jsonObject
                JsonObject(m + ("files" to JsonArray(m["files"]!!.jsonArray.map { value ->
                    val row = value.jsonObject
                    if(row["path"] == JsonPrimitive(BackupArchive.STATE)) JsonObject(row + mapOf("bytes" to JsonPrimitive(content.size), "sha256" to JsonPrimitive(digest))) else row
                }))).toString().toByteArray()
            }
            else -> bytes
        } }
        try { BackupArchive.preview(ByteArrayInputStream(zip(rows))); fail() }
        catch(e: BackupArchive.Invalid) { assertEquals("limit", e.reason) }
    }
    fun testCancellationPropagates() {
        try { BackupArchive.preview(ByteArrayInputStream(archive())) { throw java.util.concurrent.CancellationException() }; fail() }
        catch(_: java.util.concurrent.CancellationException) {}
    }
    fun testInvalidStateSchemaRejected() { rejected(archive(files().map { if(it.first == BackupArchive.STATE) it.first to "{}".toByteArray() else it })) }
}
