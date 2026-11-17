package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class TodaySearchTest : InstrumentationTestCase() {
    private fun event(type: String, content: String) = buildJsonObject { put("type", type); put("content", content) }
    private fun doc(path: String, title: String, summary: String) = LibraryDocument(path, title, summary, 0, false, null)

    fun testMessageFiltersRolesAndPreservesOriginalIndex() {
        val events = listOf(event("state", "Python"), event("user", "Learn Python"), event("reply", "PYTHON plan"))
        val hits = todaySearchHits(events, emptyList(), "python", 0).map { it as TodaySearchHit.Message }
        assertEquals(listOf(1, 2), hits.map { it.index })
        assertEquals(listOf("你", "助理"), hits.map { it.role })
        assertEquals("Python", events[0].str("content"))
    }
    fun testFilesSearchTitlePathAndSummaryOnly() {
        val docs = listOf(doc("learning/a.md", "Plan", "four weeks"), doc("life/b.md", "Life", "desk"))
        for (q in listOf("learning", "PLAN", "weeks")) assertEquals(1, todaySearchHits(emptyList(), docs, q, 1).size)
        assertEquals(0, todaySearchHits(emptyList(), docs, "unknown", 1).size)
    }
    fun testLinksExtractDeduplicateAndRejectOtherSchemes() {
        val events = listOf(event("user", "https://example.com/a。 https://example.com/a"),
            event("state", "https://hidden.example.com"), event("reply", "javascript:alert(1) file:///tmp/test"))
        val docs = listOf(doc("life/site.md", "site", "https://example.com/a https://example.org/b"))
        val links = todaySearchLinks(events, docs, "example").map { it as TodaySearchHit.Link }
        assertEquals(listOf("https://example.com/a", "https://example.org/b"), links.map { it.url })
        assertTrue(links[0].source.contains("对话"))
        assertTrue(links[1].source.contains("life/site.md"))
    }
    fun testUriOnlyAllowsWebWithHost() {
        for (value in listOf("javascript:alert(1)", "file:///test", "intent://test", "https:///", "data:text/plain,test")) assertNull(todaySearchWebUri(value))
        assertNotNull(todaySearchWebUri("HTTPS://example.com/a"))
        assertNotNull(todaySearchWebUri("http://example.com"))
    }
    fun testExcerptIncludesMatchAndIsBounded() {
        val text = "x".repeat(1000) + "needle" + "y".repeat(1000)
        val result = todaySearchExcerpt(text, "NEEDLE")
        assertTrue(result.contains("needle"))
        assertTrue(result.length <= 262)
        assertEquals("", todaySearchExcerpt("", "query"))
    }
    fun testEmptyQueriesImagesAndResultLimit() {
        val events = List(800) { event("reply", "match $it") }
        assertEquals(0, todaySearchHits(events, emptyList(), "  ", 0).size)
        assertEquals(0, todaySearchHits(events, emptyList(), "match", 3).size)
        assertEquals(501, todaySearchHits(events, emptyList(), "match", 0).size)
    }
}
