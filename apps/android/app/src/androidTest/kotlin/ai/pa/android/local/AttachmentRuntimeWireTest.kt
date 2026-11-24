package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Synthetic HTTP only. Requires trials/r1-format-fixture.py on host port 9918. */
@Suppress("DEPRECATION")
class AttachmentRuntimeWireTest : InstrumentationTestCase() {

    fun testDocumentOnlyUsesTextModelOnceAndDoesNotWriteActions() = runBlocking {
        isolatedCase("attachment-text", "") { case, root ->
            val document = document(case.runtime.attachmentStore, root)
            val before = requestCounts("attachment-text")
            case.runtime.send("总结", listOf(document))
            val state = awaitTerminal(case)
            assertSucceeded(state, 1)
            assertEquals("附件合成回复【document.txt，第 1–2 行】", state.rows("events").single { it.str("type") == "reply" }.str("content"))
            assertOneRequest("attachment-text", before)

            val stable = case.store.snapshot()
            val after = requestCounts("attachment-text")
            case.runtime.retryChat()
            delay(250)
            assertEquals("completed attachment turn must not implicitly retry", stable, case.store.snapshot())
            assertEquals(after, requestCounts("attachment-text"))
        }
    }

    fun testMixedDocumentAndImageUseVisionModelOnce() = runBlocking {
        isolatedCase("unused-main-text-model", "attachment-vision") { case, root ->
            val document = document(case.runtime.attachmentStore, root)
            val image = image(case.runtime.attachmentStore, root)
            val before = requestCounts("attachment-vision")
            case.runtime.send("总结图片和文档", listOf(document, image))
            val state = awaitTerminal(case)
            assertSucceeded(state, 2)
            assertOneRequest("attachment-vision", before)
        }
    }

    fun testSixImagesUseOneVisionRequest() = runBlocking {
        isolatedCase("unused-main-text-model", "attachment-vision") { case, root ->
            val images = (1..AttachmentLimits.IMAGES_PER_TURN).map { image(case.runtime.attachmentStore, root, it) }
            val before = requestCounts("attachment-vision")
            case.runtime.send("分析这六张图片", images)
            val state = awaitTerminal(case)
            assertSucceeded(state, AttachmentLimits.IMAGES_PER_TURN)
            assertOneRequest("attachment-vision", before)
        }
    }

    fun testFailedAttachmentTurnRetriesExplicitlyWithoutDuplicateUserEvent() = runBlocking {
        isolatedCase("unsupported", "") { case, root ->
            val document = document(case.runtime.attachmentStore, root)
            val unsupportedBefore = requestCounts("unsupported")
            case.runtime.send("总结", listOf(document))
            val failed = awaitTerminal(case)
            assertEquals("failed", failed.str("chatStatus"))
            assertTrue(failed.str("error").contains("400"))
            assertTrue(failed.rows("events").none { it.str("type") == "reply" })
            assertOneRequest("unsupported", unsupportedBefore)
            val originalUser = failed.rows("events").single { it.str("type") == "user" }

            val recoveredBefore = requestCounts("attachment-text")
            case.runtime.settings.save(ENDPOINT, "attachment-text", TOKEN, false, "")
            case.runtime.retryChat()
            val recovered = awaitTerminal(case)
            assertSucceeded(recovered, 1)
            assertEquals(originalUser, recovered.rows("events").single { it.str("type") == "user" })
            assertOneRequest("attachment-text", recoveredBefore)
        }
    }

    private data class Case(val store: LocalStore, val runtime: LocalRuntime)

    private suspend fun isolatedCase(model: String, visionModel: String, action: suspend (Case, File) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "attachment-wire-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val settings = ModelSettings(context).apply { save(ENDPOINT, model, TOKEN, false, visionModel) }
        val runtime = LocalRuntime(context, store, settings)
        var passed = false
        try {
            action(Case(store, runtime), root)
            passed = true
        } finally {
            runtime.close()
            context.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
            Log.i("PA_ATTACHMENT_WIRE", """{"model":"$model","synthetic_only":true,"status":"${if(passed) "passed" else "failed"}"}""")
        }
    }

    private fun document(store: AttachmentStore, root: File): AttachmentAsset {
        val source = File(root, "document.txt")
        source.writeText("Synthetic document body\nsecond line", Charsets.UTF_8)
        return store.importFile(source, "document.txt", "text/plain")
    }

    private fun image(store: AttachmentStore, root: File, index: Int? = null): AttachmentAsset {
        val name = if(index == null) "tiny.png" else "tiny-$index.png"
        val source = File(root, name)
        val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        if(index != null) bitmap.eraseColor(android.graphics.Color.rgb(index * 20, 80, 120))
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return store.importFile(source, name, "image/png")
    }

    private suspend fun awaitTerminal(case: Case): JsonObject = withTimeout(30_000) {
        var state = case.store.snapshot()
        while(state.str("chatStatus") in setOf("running", "queued") || case.runtime.isChatBusy()) {
            delay(25)
            state = case.store.snapshot()
        }
        state
    }

    private fun assertSucceeded(state: JsonObject, attachmentCount: Int) {
        assertEquals("attachment request error: ${state.str("error")}", "idle", state.str("chatStatus"))
        assertEquals("", state.str("error"))
        val user = state.rows("events").single { it.str("type") == "user" }
        assertEquals(attachmentCount, AttachmentAsset.fromEvent(user).size)
        assertEquals(1, state.rows("events").count { it.str("type") == "reply" })
        for(key in listOf("chatPlans", "tasks", "todos", "proposals")) assertTrue("$key must stay empty", state.rows(key).isEmpty())
        assertFalse(state.toString().contains(TOKEN))
        assertFalse(state.toString().contains(FIXTURE_SECRET))
    }

    private suspend fun assertOneRequest(model: String, before: Map<String, Int>) {
        delay(300)
        val after = requestCounts(model)
        assertEquals("one explicit attachment send must POST once", 1, after.values.sum() - before.values.sum())
        assertEquals("attachment chat is pure text without response_format", 1, (after["missing"] ?: 0) - (before["missing"] ?: 0))
    }

    private fun requestCounts(model: String): Map<String, Int> {
        val connection = URL("$REPORT_URL?model=$model").openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        try {
            assertEquals("start the synthetic HTTP fixture on host port 9918", 200, connection.responseCode)
            val report = Json.parseToJsonElement(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }).jsonObject
            return report["requests"]!!.jsonArray.associate { item ->
                val row = item.jsonObject
                assertEquals(model, row["model"]!!.jsonPrimitive.content)
                row["format"]!!.jsonPrimitive.content to row["count"]!!.jsonPrimitive.int
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val ENDPOINT = "http://10.0.2.2:9918/v1"
        private const val REPORT_URL = "http://10.0.2.2:9918/report"
        private const val TOKEN = "synthetic-r1-key"
        private const val FIXTURE_SECRET = "fixture-secret-must-not-leak"
    }
}
