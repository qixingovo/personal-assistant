package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.serialization.json.*
import java.io.File

@Suppress("DEPRECATION")
class TodoIndexTest : InstrumentationTestCase() {
    fun testIndexLifecycleAndMigration() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "index-fixture-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
        }
        val personal = File(root, "personal/todo").apply { mkdirs() }
        File(personal, "index.md").writeText("# todo\n\nThis directory stores your own Markdown documents.\n")
        val store = LocalStore(isolated)
        fun index() = store.readFile("todo/index.md")["content"]!!.jsonPrimitive.content
        assertTrue(index().contains("## 按添加日期"))
        assertFalse(index().contains("This directory stores"))
        val original = store.readFile("todo/index.md")
        val notes = "\r\n## 我的笔记\r\n保留这段个人说明。\r\n"
        val saved = store.saveFile("todo/index.md", original["content"]!!.jsonPrimitive.content + notes, original["revision"]!!.jsonPrimitive.content)
        val id = store.addTodo("上课", "明天9点", "index test", "one", "pending_time")
        val todo = store.snapshot()["todos"]!!.jsonArray.single().jsonObject
        val path = todo["path"]!!.jsonPrimitive.content
        assertTrue(index().contains("|上课]]"))
        assertTrue(index().contains("明天9点"))
        assertTrue(index().contains(notes))
        assertEquals(index(), LocalStore(isolated).readFile("todo/index.md")["content"]!!.jsonPrimitive.content)
        assertEquals(false, store.rebuildTodoIndex()["changed"]!!.jsonPrimitive.boolean)
        try { store.saveFile("todo/index.md", "stale", saved["revision"]!!.jsonPrimitive.content); fail("stale CAS") } catch (_: LocalStore.StoreException) { }
        store.setTodoDone(id, true)
        val completedDate = TodoDates.dateKey(store.snapshot().rows("todos").single(), TodoDates.Kind.COMPLETED)
        assertTrue(index().substringAfter("## 按完成日期").contains("### $completedDate"))
        assertTrue(index().substringAfter("## 按完成日期").contains("|上课]]"))
        store.setTodoDone(id, false)
        assertTrue(index().substringAfter("## 当前待办").substringBefore("## 按添加日期").contains("|上课]]"))
        val document = store.readFile(path)
        store.saveFile(path, document["content"]!!.jsonPrimitive.content.replace("title: \"上课\"", "title: \"复习笔记\""), document["revision"]!!.jsonPrimitive.content)
        assertTrue(index().contains("|复习笔记]]"))
        store.updateTodoReminder(id, "提前30分钟")
        assertTrue(index().contains("提前30分钟"))
        val current = store.readFile(path)
        store.deleteFile(path, current["revision"]!!.jsonPrimitive.content)
        assertFalse(index().contains("|复习笔记]]"))
        assertTrue(index().contains(notes))
        assertTrue(store.exportFiles().any { it.first == "personal/todo/index.md" || it.first == "todo/index.md" })
        android.util.Log.i("PA_INDEX", "INDEX_LIFECYCLE=PASS")
    }
    fun testDateWikiGroupsAndTodayCompletionFilter() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "date-index-fixture-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
        }
        val store = LocalStore(isolated)
        val now = java.time.ZonedDateTime.now()
        val pendingId = store.addTodo("稍后处理", "", dueAt = "")
        val todayId = store.addTodo("今日完成", "2099-01-02 09:00", dueAt = "2099-01-02 09:00")
        val oldId = store.addTodo("昨日完成", "2099-01-03 09:00", dueAt = "2099-01-03 09:00")
        store.setTodoDone(todayId, true)
        store.setTodoDone(oldId, true)
        fun edit(id: String, key: String, value: String) {
            val todo = store.snapshot().rows("todos").single { it.str("id") == id }
            val document = store.readFile(todo.str("path"))
            val content = document.str("content").replace(Regex("(?m)^$key:.*$"), "$key: ${JsonPrimitive(value)}")
            store.saveFile(todo.str("path"), content, document.str("revision"))
        }
        edit(pendingId, "created_at", now.minusDays(2).toInstant().toString())
        edit(todayId, "created_at", now.minusDays(1).toInstant().toString())
        edit(oldId, "created_at", now.minusDays(3).toInstant().toString())
        edit(oldId, "completed_at", now.minusDays(1).toInstant().toString())

        val todos = store.snapshot().rows("todos")
        val currentIds = TodoDates.currentTodos(todos).map { it.str("id") }
        assertEquals(setOf(pendingId, todayId), currentIds.toSet())
        val tomorrowIds = TodoDates.currentTodos(todos, now.plusDays(1)).map { it.str("id") }
        assertEquals(setOf(pendingId), tomorrowIds.toSet())
        assertEquals("", TodoDates.dateKey(todos.single { it.str("id") == pendingId }, TodoDates.Kind.DUE))

        val index = store.readFile("todo/index.md").str("content")
        val currentBlock = index.substringAfter("## 当前待办").substringBefore("## 按添加日期")
        assertTrue(currentBlock.contains("稍后处理"))
        assertTrue(currentBlock.contains("今日完成"))
        assertFalse(currentBlock.contains("昨日完成"))
        for (heading in listOf("## 按添加日期", "## 按截止日期", "## 按完成日期")) assertTrue(index.contains(heading))
        assertTrue(index.substringAfter("## 按截止日期").contains(TodoDates.MISSING_DUE))
        val completedBlock = index.substringAfter("## 按完成日期")
        assertTrue(completedBlock.contains("昨日完成"))
        assertTrue(completedBlock.contains("今日完成"))
        assertFalse(completedBlock.contains("稍后处理"))
        val old = todos.single { it.str("id") == oldId }
        val wiki = "[[${old.str("path").removePrefix("todo/")}|昨日完成]]"
        assertTrue(index.contains(wiki))
        assertTrue(index.contains(now.minusDays(1).toLocalDate().toString()))

        val largeIndex = index + (1..200).joinToString("\n") { "- [[active/filler-$it.md|无关填充$it]]；状态：未完成" }
        val excerpt = TodoDates.retrievalExcerpt(largeIndex, "昨日完成", maxChars = 600)
        assertTrue(excerpt.length <= 600)
        assertTrue(excerpt.contains("昨日完成"))
        assertFalse(excerpt.contains("无关填充199"))
    }

    fun testStoreRecoveryRegression() {
        val report = LocalStore.selfTest(instrumentation.targetContext)
        android.util.Log.i("PA_INDEX", "STORE_REPORT=$report")
        assertTrue(report.toString(), report["ok"]!!.jsonPrimitive.boolean)
    }
}
