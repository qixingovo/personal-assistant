package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.SystemClock
import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Requires trials/cr021-personal-model-fixture.py on host port 9918; synthetic data only. */
@Suppress("DEPRECATION")
class PersonalModelIntegrationTest : InstrumentationTestCase() {
    fun testExtractionCreatesDraftThenModelOnlyMapsWordFieldIds() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "personal-model-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val settings = ModelSettings(context).apply { save("http://10.0.2.2:9918/v1", "synthetic-personal", "synthetic-key", false) }
        val runtime = LocalRuntime(context, store, settings)
        try {
            val material = runtime.attachmentStore.importFile(File(root, "material.txt").apply {
                writeText("材料原文：姓名 模型合成姓名\n材料原文：获模型合成奖学金")
            }, "合成材料.txt", "text/plain")
            runtime.send("这是我的个人信息和获奖信息", listOf(material))
            awaitIdle(store)
            val draft = runtime.personalStore.pending().single()
            assertEquals("模型合成姓名", draft.facts.single().value)
            assertEquals("模型合成奖学金", draft.awards.single().title)
            assertEquals(listOf(material.id), draft.awards.single().evidenceIds)
            assertTrue(runtime.personalStore.confirmedFacts().isEmpty())
            assertTrue(runtime.personalStore.listAwards().isEmpty())
            assertTrue(store.snapshot().rows("events").any { it.str("content").contains("尚未写入正式资料") })

            runtime.personalStore.confirm(draft.id, setOf(0), setOf(0))
            val form = runtime.attachmentStore.importFile(File(root, "mapping.docx").apply { writeBytes(formFixture()) }, "映射表.docx", DOCX_MIME)
            val before = runtime.attachmentStore.originalFile(form).readBytes().toList()
            runtime.send("请填写这份 Word 申请表，未知项留空。", listOf(form))
            awaitIdle(store)
            val reply = store.snapshot().rows("events").last { it.str("type") == "reply" }
            assertTrue(reply.str("content").contains("已填写"))
            assertTrue(reply.str("content").contains("申请理由"))
            val generated = AttachmentAsset.fromEvent(reply).single { it.name.endsWith("-已填写.docx") }
            val text = DocxSupport.extractSections(runtime.attachmentStore.originalFile(generated)).joinToString("\n") { it.text }
            assertTrue(text.contains("模型合成姓名"))
            assertTrue(text.contains("模型合成奖学金"))
            assertFalse(text.contains("申请理由：模型"))
            assertEquals(before, runtime.attachmentStore.originalFile(form).readBytes().toList())
        } finally { runtime.close() }
    }

    fun testOwnershipStatementWithSixImagesCreatesDraft() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "personal-images-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val settings = ModelSettings(context).apply { save("http://10.0.2.2:9918/v1", "synthetic-personal", "synthetic-key", false, "synthetic-personal") }
        val runtime = LocalRuntime(context, store, settings)
        try {
            val materials = (1..AttachmentLimits.IMAGES_PER_TURN).map { index ->
                val source = File(root, "certificate-$index.png")
                val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(android.graphics.Color.rgb(index * 20, 90, 130))
                source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                runtime.attachmentStore.importFile(source, "证书-$index.png", "image/png")
            }
            runtime.send("这是我的获奖信息", materials)
            awaitIdle(store)
            assertEquals(1, runtime.personalStore.pending().size)
            assertTrue(store.snapshot().rows("events").any { it.str("content").contains("尚未写入正式资料") })
            assertTrue(runtime.personalStore.confirmedFacts().isEmpty())
            assertTrue(runtime.personalStore.listAwards().isEmpty())
            val user = store.snapshot().rows("events").single { it.str("type") == "user" }
            assertEquals(AttachmentLimits.IMAGES_PER_TURN, AttachmentAsset.fromEvent(user).size)
        } finally { runtime.close() }
    }

    private fun awaitIdle(store: LocalStore) {
        val end = SystemClock.uptimeMillis() + 20_000
        while(SystemClock.uptimeMillis() < end) {
            val state = store.snapshot()
            if(state.str("chatStatus") == "idle") return
            if(state.str("chatStatus") == "failed") fail("Synthetic request failed: ${state.str("error")}")
            Thread.sleep(80)
        }
        fail("Synthetic request timed out")
    }

    private fun formFixture(): ByteArray {
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:tbl><w:tr><w:tc><w:p><w:r><w:t>名字</w:t></w:r></w:p></w:tc><w:tc><w:p/></w:tc></w:tr><w:tr><w:tc><w:p><w:r><w:t>主要荣誉</w:t></w:r></w:p></w:tc><w:tc><w:p/></w:tc></w:tr><w:tr><w:tc><w:p><w:r><w:t>申请理由</w:t></w:r></w:p></w:tc><w:tc><w:p/></w:tc></w:tr></w:tbl></w:body></w:document>"""
        return ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml")); zip.write(xml.toByteArray()); zip.closeEntry()
        } }.toByteArray()
    }

    private companion object { const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document" }
}
