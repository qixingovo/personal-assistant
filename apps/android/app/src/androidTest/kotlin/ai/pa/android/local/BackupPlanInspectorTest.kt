package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class BackupPlanInspectorTest : InstrumentationTestCase() {
    private val response = """{"reply":"fixture","tasks":[],"memory":[],"todos":[]}"""
    private fun state(responseText: String = response, documents: JsonElement = buildJsonObject {}, user: Boolean = true, latest: Boolean = true, pending: Boolean = true) = buildJsonObject {
        put("events", JsonArray(buildList {
            if(user) add(buildJsonObject { put("id", "op"); put("type", "user"); put("content", "fixture") })
            if(!latest) add(buildJsonObject { put("id", "newer"); put("type", "user"); put("content", "newer fixture") })
        }))
        put("chatPlans", JsonArray(listOf(buildJsonObject {
            put("operation_id", "op"); put("status", if(pending) "pending" else "completed")
            put("payload", buildJsonObject { put("response", responseText); put("documents", documents) })
        })))
    }
    private fun issues(s: JsonObject) = BackupPlanInspector.inspect(s).issues.flatMap { it.problems }.joinToString("\n")
    fun testValidPlanHasNoIssues() { val r = BackupPlanInspector.inspect(state()); assertEquals(1, r.inspected); assertEquals(0, r.blockedPending) }
    fun testMissingUserReferenceDiagnosed() { assertTrue(issues(state(user = false)).contains("用户消息引用缺失")) }
    fun testStalePendingNotRetryableFromCurrentEntry() { assertTrue(issues(state(latest = false)).contains("最新用户消息")) }
    fun testCompletedHistoryDoesNotBlockPending() { assertEquals(0, BackupPlanInspector.inspect(state(user = false, pending = false)).blockedPending) }
    fun testMissingDocumentsDiagnosed() { assertTrue(issues(state(documents = JsonNull)).contains("快照对象")) }
    fun testMalformedResponseDiagnosed() { assertTrue(issues(state(responseText = "not json")).contains("格式解析")) }
    fun testFencedResponseUsesRuntimeDecoder() { assertEquals(0, BackupPlanInspector.inspect(state(responseText = "```json\n$response\n```")).blockedPending) }
    fun testInvalidOperationMatchesRuntimeSkip() {
        assertTrue(issues(state(responseText = """{"reply":"","tasks":[{"title":"x","prompt":"x","kind":"invalid","domain":"life"}],"memory":[],"todos":[]}""")).contains("跳过"))
    }
    fun testSnapshotHashMismatchDiagnosed() {
        assertTrue(issues(state(documents = buildJsonObject { put("life/a.md", buildJsonObject { put("path", "life/a.md"); put("content", "fixture"); put("revision", "wrong") }) })).contains("修订哈希"))
    }
    fun testValidHistoricalSnapshotIsIndependentOfCurrentFile() {
        val content = "old fixture"
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(0, BackupPlanInspector.inspect(state(documents = buildJsonObject {
            put("life/a.md", buildJsonObject { put("path", "life/a.md"); put("content", content); put("revision", "sha256-$hash") })
        })).blockedPending)
    }
    fun testPathMismatchDiagnosed() { assertTrue(issues(state(documents = buildJsonObject { put("../bad.md", buildJsonObject {}) })).contains("路径")) }
    fun testNestedResponseBudgetIsBounded() {
        val valid = response.dropLast(1) + ",\"extra\":" + "[".repeat(65) + "0" + "]".repeat(65) + "}"
        assertEquals("fixture", ChatPlanCodec.decode(valid).reply)
        val problem = issues(state(responseText = valid))
        assertTrue(problem.contains("超出预检预算")); assertFalse(problem.contains("格式解析"))
    }
    fun testCancellationDuringDocumentInspectionPropagates() {
        var checkpoints = 0
        try {
            BackupPlanInspector.inspect(state(documents = buildJsonObject { put("life/a.md", buildJsonObject {}) })) {
                if(++checkpoints == 2) throw java.util.concurrent.CancellationException()
            }
            fail()
        } catch(_: java.util.concurrent.CancellationException) { assertEquals(2, checkpoints) }
    }
    fun testCancellationPropagatesWithoutWork() {
        try { BackupPlanInspector.inspect(state()) { throw java.util.concurrent.CancellationException() }; fail() }
        catch(_: java.util.concurrent.CancellationException) {}
    }
}
