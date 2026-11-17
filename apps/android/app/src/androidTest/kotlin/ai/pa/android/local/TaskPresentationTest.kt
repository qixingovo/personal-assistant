package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class TaskPresentationTest : InstrumentationTestCase() {
    private fun event(type: String, content: String) = buildJsonObject { put("type", type); put("content", content) }
    private fun task(kind: String, result: String, vararg events: JsonObject) = buildJsonObject {
        put("kind", kind); put("status", "failed"); put("result", result); put("events", JsonArray(events.toList()))
    }
    fun testResultSurvivesNonCompletedStatusAndLegacyHistoryIsRecovered() {
        assertEquals("answer", taskContinuationResult(task("general", "answer")))
        assertEquals("latest", taskContinuationResult(task("research", "", event("tool_end", "old"), event("user", "follow"), event("tool_end", "latest"), event("error", "failed"))))
        assertEquals("", taskContinuationResult(task("general", "", event("state", "not an answer"))))
        assertEquals("", taskContinuationResult(task("coding", "waiting for computer", event("tool_end", "not a local answer"))))
    }
    fun testDisplayOmitsOnlyLatestDuplicateResultAndPreservesHistory() {
        val source = task("general", "answer", event("tool_end", "old"), event("user", "follow"), event("tool_end", "answer"), event("error", "failed"))
        val before = source.toString()
        assertEquals(listOf("old", "follow", "failed"), taskDisplayEvents(source).map { it.str("content") })
        assertEquals(4, source.rows("events").size)
        assertEquals(before, source.toString())
    }
}
