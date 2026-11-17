package ai.pa.android.local

import android.test.InstrumentationTestCase
import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import java.io.File

/** Synthetic fixture only: never reads or uses an existing real model credential. */
@Suppress("DEPRECATION")
class OfflineAssistantTest : InstrumentationTestCase() {
    fun testLocalStoreSelfTest() {
        val result = LocalStore.selfTest(instrumentation.targetContext)
        android.util.Log.i("PA_TEST", "LOCAL_STORE_REPORT=" + result.toString())
        assertTrue("Self test report: $result", result.toString().contains("true"))
        assertFalse("Unexpected false check: $result", result.toString().contains(":false"))
    }
    fun testOrchestrationAndOfflinePersistence() = runBlocking {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "runtime-fixture-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("fixture-$name-${root.name}", mode)
        }
        val store = LocalStore(isolated)
        val settings = ModelSettings(isolated)
        settings.save("http://10.0.2.2:9915/v1", "synthetic-test", "fixture-key-no-real-credentials", false)
        assertTrue(settings.view().configured)
        assertFalse(settings.view().toString().contains("fixture-key"))
        val runtime = LocalRuntime(isolated, store, settings)
        store.saveFile("learning/background.md", "SYNTHETIC_LEARNING_CONTEXT", null)
        runtime.send("帮我记住我学习Kotlin，并添加待办：整理笔记。请并行完成两项任务：LEARN_A 和 LIFE_B；另建一个编程任务。")
        var snapshot = store.snapshot()
        for (attempt in 1..120) {
            delay(200)
            snapshot = store.snapshot()
            val tasks = (snapshot["tasks"] as JsonArray).map { it.jsonObject }
            val summariesReady = snapshot["events"]!!.jsonArray.count { it.jsonObject["content"]?.jsonPrimitive?.content?.contains("完整结果可在工作页继续查看") == true } == 2
            if(snapshot["chatStatus"]?.jsonPrimitive?.content == "idle" && tasks.size == 3 && tasks.none { it["status"]?.jsonPrimitive?.content in setOf("running", "queued") } && summariesReady) break
        }
        assertEquals("idle", snapshot["chatStatus"]?.jsonPrimitive?.content)
        val tasks = (snapshot["tasks"] as JsonArray).map { it.jsonObject }
        android.util.Log.i("PA_TEST", "TASK_DIAGNOSTIC=" + tasks.toString())
        assertEquals(3, tasks.size)
        assertEquals(2, tasks.count { it["status"]?.jsonPrimitive?.content == "completed" })
        assertEquals(1, tasks.count { it["status"]?.jsonPrimitive?.content == "waiting_computer" })
        val proposals = (snapshot["proposals"] as JsonArray).map { it.jsonObject }
        assertEquals(1, proposals.size)
        assertEquals("applied", proposals.single()["status"]?.jsonPrimitive?.content)
        assertTrue((snapshot["todos"] as JsonArray).isNotEmpty())
        assertTrue(store.listFiles().any { it["path"]?.jsonPrimitive?.content == "learning/model-memory.md" })
        assertTrue(store.readFile("learning/model-memory.md").toString().contains("Kotlin"))
        val summaries = (snapshot["events"] as JsonArray).map { it.jsonObject["content"]?.jsonPrimitive?.content.orEmpty() }
        assertTrue(summaries.any { it.contains("任务「LEARN_A」已完成：") && it.contains("独立结果") })
        assertEquals(snapshot["events"], LocalStore(isolated).snapshot()["events"])
        // No automatic retry after process restart. No-key turn remains local and is saved once.
        settings.save("http://10.0.2.2:9915/v1", "synthetic-test", "", true)
        runtime.send("OFFLINE_SAVED_ONCE")
        delay(100)
        val saved = store.snapshot()
        assertEquals("failed", saved["chatStatus"]?.jsonPrimitive?.content)
        val count = (saved["events"] as JsonArray).count { it.jsonObject["content"]?.jsonPrimitive?.content == "OFFLINE_SAVED_ONCE" }
        assertEquals(1, count)
        runtime.retryChat()
        assertEquals(1, (store.snapshot()["events"] as JsonArray).count { it.jsonObject["content"]?.jsonPrimitive?.content == "OFFLINE_SAVED_ONCE" })
        android.util.Log.i("PA_TEST", "RUNTIME_REPORT=main+2-isolated-workers+coding-waiting+memory-confirm+todo+offline+retry-dedup:PASS")
        runtime.close()
    }
    fun testOptionalComputerConnection() = runBlocking {
        val context = instrumentation.targetContext
        val bridge = ComputerBridge(context)
        bridge.save("http://10.0.2.2:9900", "", true)
        val local = buildJsonObject { put("id", "fixture-computer-${System.nanoTime()}"); put("title", "手机可选电脑连接合成测试"); put("prompt", "合成连通测试：不要读取文件、不要修改文件、不要使用工具。仅回复 COMPUTER_OPTIONAL_OK。"); put("kind", "general"); put("domain", "projects") }
        val remote = bridge.dispatch(local)
        assertTrue(remote.startsWith("task-"))
        var detail = bridge.read(local["id"]!!.jsonPrimitive.content)
        for (attempt in 1..120) {
            val status = detail["task"]!!.jsonObject["status"]!!.jsonPrimitive.content
            if(status in setOf("completed", "failed", "needs_review")) break
            delay(300); detail = bridge.read(local["id"]!!.jsonPrimitive.content)
        }
        assertEquals("completed", detail["task"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertTrue(detail["task"]!!.jsonObject["final"]!!.jsonPrimitive.content.contains("COMPUTER_OPTIONAL_OK"))
        android.util.Log.i("PA_TEST", "OPTIONAL_COMPUTER_REPORT=dispatch+read-real-model:PASS")
        Unit
    }
}
