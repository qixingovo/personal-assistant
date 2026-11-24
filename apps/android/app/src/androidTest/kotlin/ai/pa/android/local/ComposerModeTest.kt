package ai.pa.android.local

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class ComposerModeTest : InstrumentationTestCase() {
    fun testTodoStateAffectsOnlyTheNextSendAndThenResets() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "composer-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val runtime = LocalRuntime(context, store, ModelSettings(context))
        lateinit var model: LocalViewModel
        instrumentation.runOnMainSync {
            model = LocalViewModel(real.applicationContext as Application, runtime)
            model.input = "明天下午三点提交合成作业"
            model.changeComposerMode(ComposerMode.TODO)
            model.send()
        }
        waitUntil {
            !model.busy && store.snapshot().rows("events").any {
                it.str("type") == "user" && it.str("content") == "记为待办：明天下午三点提交合成作业"
            }
        }
        assertEquals(ComposerMode.CHAT, model.composerMode)
        assertEquals("", model.input)

        instrumentation.runOnMainSync {
            model.input = "普通聊天消息"
            model.send()
        }
        waitUntil {
            !model.busy && store.snapshot().rows("events").any {
                it.str("type") == "user" && it.str("content") == "普通聊天消息"
            }
        }
        assertEquals(ComposerMode.CHAT, model.composerMode)
        assertEquals(1, store.snapshot().rows("events").count { it.str("type") == "user" && it.str("content").startsWith("记为待办：") })
        runtime.close()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end = android.os.SystemClock.uptimeMillis() + 8_000
        while(android.os.SystemClock.uptimeMillis() < end) {
            if(condition()) return
            instrumentation.waitForIdleSync()
            Thread.sleep(60)
        }
        fail("Composer state did not settle")
    }
}
