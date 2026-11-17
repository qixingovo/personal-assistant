package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class RetryPlanTest : InstrumentationTestCase() {
    fun testRestartPartialCommitUsesSavedPlanWithoutCloud() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "retry-plan-${System.nanoTime()}").apply { mkdirs() }
        val ctx = object : ContextWrapper(real) { override fun getFilesDir() = root; override fun getApplicationContext(): Context = this }
        val store = LocalStore(ctx)
        val message = "请完成复杂项目编程任务"
        store.appendChat("user", message)
        val operation = store.snapshot()["events"]!!.jsonArray.last().jsonObject["id"]!!.jsonPrimitive.content
        val raw = """{"reply":"下面是任务要求。","tasks":[{"title":"项目实现","prompt":"实现项目","kind":"coding","domain":"projects"}],"memory":[],"todos":[]}"""
        store.saveChatPlan(operation, buildJsonObject { put("response", raw); put("documents", buildJsonObject {}) })
        val id = store.createTask("项目实现", "实现项目", "coding", "projects", "queued", "user", "$operation:task:0")
        store.appendChat("reply", "下面是任务要求。", "$operation:reply")
        store.setChatStatus("running")
        val reopened = LocalStore(ctx)
        val runtime = LocalRuntime(ctx, reopened, ModelSettings(ctx))
        assertEquals("interrupted", reopened.snapshot()["chatStatus"]!!.jsonPrimitive.content)
        runtime.retryChat()
        val snap = reopened.snapshot()
        assertEquals("idle", snap["chatStatus"]!!.jsonPrimitive.content)
        assertEquals("completed", reopened.getChatPlan(operation)!!["status"]!!.jsonPrimitive.content)
        assertEquals(1, snap["tasks"]!!.jsonArray.size)
        assertEquals(id, snap["tasks"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("interrupted", snap["tasks"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(1, snap["events"]!!.jsonArray.count { it.jsonObject["operation_id"]?.jsonPrimitive?.content == "$operation:reply" })
        runtime.retryChat()
        assertEquals(snap, reopened.snapshot())
        runtime.close()
    }

    fun testDiaryLifecycleAndModelIsolation() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "diary-test-${System.nanoTime()}").apply { mkdirs() }
        val ctx = object : ContextWrapper(real) { override fun getFilesDir() = root; override fun getApplicationContext(): Context = this }
        val store = LocalStore(ctx)
        assertNull(parseDiaryDate("2026-02-30"))
        assertNull(parseDiaryDate("2026-2-01"))
        val path = "life/diary/2026-11-17/fixture.md"
        val saved = store.saveFile(path, "# 日记测试\n\nDIARY_PRIVATE_NOT_MODEL_CONTEXT", null)
        assertEquals("日记测试", diaryEntries(store).single().title)
        assertFalse(store.contextFor("life").contains("DIARY_PRIVATE_NOT_MODEL_CONTEXT"))
        assertTrue(store.exportFiles().any { it.first == "personal/$path" })
        val updated = store.saveFile(path, "# 修改日记\n\n新正文", saved["revision"]!!.jsonPrimitive.content)
        assertEquals("修改日记", diaryEntries(LocalStore(ctx)).single().title)
        try { store.saveFile(path, "stale", saved["revision"]!!.jsonPrimitive.content); fail("Expected stale CAS") } catch(e: LocalStore.StoreException) { assertEquals("REVISION_CONFLICT", e.code) }
        store.deleteFile(path, updated["revision"]!!.jsonPrimitive.content)
        assertTrue(diaryEntries(store).isEmpty())
    }

    fun testLibraryPresentationMetadata() {
        val docs = listOf(
            libraryDocument(LibrarySource("profile.md", 12, "我喜欢抹茶")),
            libraryDocument(LibrarySource("life/index.md", 59, "# life")),
            libraryDocument(LibrarySource("life/food/notes.md", 30, "# 饮食偏好\n\n喜欢蛋糕")),
            libraryDocument(LibrarySource("todo/active/uuid.md", 90, "---\ntitle: \"上课\"\n---", "上课"))
        )
        assertEquals("饮食偏好", docs[2].title)
        assertEquals("上课", docs[3].title)
        assertEquals(1, libraryCategoryCards(docs).first { it.category.id == "life" }.count)
        val listing = libraryFolderContents(docs, "life")
        assertEquals("life/food", listing.folders.single().path)
        assertEquals(1, listing.descriptions.size)
        assertTrue(listing.documents.isEmpty())
    }
}
