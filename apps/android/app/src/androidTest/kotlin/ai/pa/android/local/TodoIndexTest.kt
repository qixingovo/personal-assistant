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
        assertTrue(index().contains("active"))
        assertFalse(index().contains("This directory stores"))
        val original = store.readFile("todo/index.md")
        val notes = "\r\n## 我的笔记\r\n保留这段个人说明。\r\n"
        val saved = store.saveFile("todo/index.md", original["content"]!!.jsonPrimitive.content + notes, original["revision"]!!.jsonPrimitive.content)
        val id = store.addTodo("上课", "明天9点", "index test", "one", "pending_time")
        val todo = store.snapshot()["todos"]!!.jsonArray.single().jsonObject
        val path = todo["path"]!!.jsonPrimitive.content
        assertTrue(index().contains("[上课]"))
        assertTrue(index().contains("明天9点"))
        assertTrue(index().contains(notes))
        assertEquals(index(), LocalStore(isolated).readFile("todo/index.md")["content"]!!.jsonPrimitive.content)
        assertEquals(false, store.rebuildTodoIndex()["changed"]!!.jsonPrimitive.boolean)
        try { store.saveFile("todo/index.md", "stale", saved["revision"]!!.jsonPrimitive.content); fail("stale CAS") } catch (_: LocalStore.StoreException) { }
        store.setTodoDone(id, true)
        assertTrue(index().substringAfter("## 已完成").contains("[上课]"))
        store.setTodoDone(id, false)
        assertTrue(index().substringAfter("## 未完成").substringBefore("## 已完成").contains("[上课]"))
        val document = store.readFile(path)
        store.saveFile(path, document["content"]!!.jsonPrimitive.content.replace("title: \"上课\"", "title: \"复习笔记\""), document["revision"]!!.jsonPrimitive.content)
        assertTrue(index().contains("[复习笔记]"))
        store.updateTodoReminder(id, "提前30分钟")
        assertTrue(index().contains("提前30分钟"))
        val current = store.readFile(path)
        store.deleteFile(path, current["revision"]!!.jsonPrimitive.content)
        assertFalse(index().contains("[复习笔记]"))
        assertTrue(index().contains(notes))
        assertTrue(store.exportFiles().any { it.first == "personal/todo/index.md" || it.first == "todo/index.md" })
        android.util.Log.i("PA_INDEX", "INDEX_LIFECYCLE=PASS")
    }
    fun testStoreRecoveryRegression() {
        val report = LocalStore.selfTest(instrumentation.targetContext)
        android.util.Log.i("PA_INDEX", "STORE_REPORT=$report")
        assertTrue(report.toString(), report["ok"]!!.jsonPrimitive.boolean)
    }
}
