package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

@Suppress("DEPRECATION")
class TodoTimeResolverTest : InstrumentationTestCase() {
    private val fixedNow = ZonedDateTime.of(2026, 11, 21, 10, 0, 0, 0, ZoneId.of("Asia/Shanghai"))

    fun testClearRelativeAndExplicitTimesResolveDeterministically() {
        assertEquals("2026-11-22 09:00", TodoTimeResolver.resolve("明天上午 9 点", fixedNow))
        assertEquals("2026-11-22 09:00", TodoTimeResolver.resolve("明天9点", fixedNow))
        assertEquals("2026-11-23 14:30", TodoTimeResolver.resolve("后天14:30", fixedNow))
        assertEquals("2026-11-21 20:30", TodoTimeResolver.resolve("今晚8点半", fixedNow))
        assertEquals("2026-11-24 14:15", TodoTimeResolver.resolve("大后天下午两点一刻", fixedNow))
        assertEquals("2026-11-22", TodoTimeResolver.resolve("明天", fixedNow))
        assertEquals("2026-11-27 10:00", TodoTimeResolver.resolve("下周五 10:00", fixedNow))
        assertEquals("2026-12-01 08:00", TodoTimeResolver.resolve("12月1日早上8点", fixedNow))
        assertEquals("2027-01-05", TodoTimeResolver.resolve("1月5日", fixedNow))
        assertEquals("2030-01-01", TodoTimeResolver.resolve("2030-01-01", fixedNow))
        assertEquals("2026-11-25 18:45", TodoTimeResolver.resolve("2026/11/25 18:45", fixedNow))
        assertEquals("2026-11-22 09:30", TodoTimeResolver.resolve("tomorrow 9:30am", fixedNow))
    }

    fun testVagueAndInvalidTimesNeverGuess() {
        for (vague in listOf("", "  ", "改天", "有空再说", "下周找时间", "回头看看", "待定", "2月30日", "someday")) {
            assertEquals("vague input '$vague' must not guess", "", TodoTimeResolver.resolve(vague, fixedNow))
        }
    }

    fun testStorePreservesOriginalDueAlongsideResolvedDueAtAndAllowsManualEdit() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "todo-time-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
        }
        try {
            val store = LocalStore(isolated)
            val id = store.addTodo("上Python课", "明天上午 9 点", "user", "op-1", "pending_time", "", "2026-11-22 09:00")
            val saved = store.snapshot()["todos"]!!.jsonArray.single().jsonObject
            assertEquals("明天上午 9 点", saved.str("due"))
            assertEquals("2026-11-22 09:00", saved.str("due_at"))

            store.updateTodoDue(id, "下周一上午 10 点", "2026-11-23 10:00")
            val updated = LocalStore(isolated).snapshot()["todos"]!!.jsonArray.single().jsonObject
            assertEquals("下周一上午 10 点", updated.str("due"))
            assertEquals("2026-11-23 10:00", updated.str("due_at"))
            val index = store.readFile("todo/index.md").str("content")
            assertTrue(index.contains("下周一上午 10 点"))
            assertTrue(index, index.contains("推算：2026"))

            // Legacy todo file without due_at continues to parse cleanly.
            val legacy = "---\nid: \"legacy-1\"\ntitle: \"旧待办\"\nstatus: pending\ndue: \"改天\"\n---\n\n# 旧待办\n"
            val parsed = TodoDocumentParser.parse(listOf("todo/active/legacy-1.md" to legacy)).single()
            assertEquals("改天", parsed.str("due"))
            assertEquals("", parsed.str("due_at"))
        } finally {
            root.deleteRecursively()
        }
    }
}
