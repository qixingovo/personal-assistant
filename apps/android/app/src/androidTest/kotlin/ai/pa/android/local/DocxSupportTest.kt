package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Suppress("DEPRECATION")
class DocxSupportTest : InstrumentationTestCase() {
    fun testBlankTableAndParagraphFieldsFillCopyWithoutTouchingSource() {
        val root = File(instrumentation.targetContext.cacheDir, "docx-${UUID.randomUUID()}").apply { mkdirs() }
        val source = File(root, "application.docx")
        source.writeBytes(fixture())
        val originalHash = source.sha256()
        assertTrue(DocxSupport.extractSections(source).any { it.text.contains("奖学金申请表") })
        val fields = DocxSupport.inspect(source)
        assertEquals(setOf("姓名", "申请理由", "联系电话"), fields.map { it.label }.toSet())
        assertFalse(fields.any { it.label == "固定内容" })
        val output = File(root, "application-filled.docx")
        val values = fields.associate { field ->
            field.id to when(field.label) {
                "姓名" -> "合成姓名"
                "申请理由" -> "合成申请理由"
                else -> "13800000000"
            }
        }
        val missing = DocxSupport.fill(source, output, values)
        assertTrue(missing.isEmpty())
        assertEquals(originalHash, source.sha256())
        val text = DocxSupport.extractSections(output).map { it.text }
        assertTrue(text.any { it == "姓名" })
        assertTrue(text.any { it == "合成姓名" })
        assertTrue(text.any { it == "申请理由" })
        assertTrue(text.any { it == "合成申请理由" })
        assertTrue(text.any { it.contains("联系电话：13800000000") })
        assertTrue(text.any { it == "原有值" })
        assertTrue(zipNames(output).contains("customXml/sentinel.xml"))
        assertTrue(DocxSupport.inspect(output).none { it.label in setOf("姓名", "申请理由", "联系电话") })
    }

    fun testNonEmptyCellIsNeverOverwrittenAndInvalidPackageFails() {
        val root = File(instrumentation.targetContext.cacheDir, "docx-${UUID.randomUUID()}").apply { mkdirs() }
        val source = File(root, "application.docx").apply { writeBytes(fixture()) }
        val fields = DocxSupport.inspect(source)
        assertFalse(fields.any { it.label == "固定内容" })
        val bad = File(root, "bad.docx").apply { writeText("not a zip") }
        try { DocxSupport.inspect(bad); fail("bad DOCX accepted") }
        catch(error: AttachmentException) { assertTrue(error.message.orEmpty().contains("Word")) }
    }

    fun testAttachmentImportUsesParagraphLocatorsAndVerifiesOriginal() = isolated { context, root ->
        val source = File(root, "source.docx").apply { writeBytes(fixture()) }
        val store = AttachmentStore(context)
        val asset = store.importFile(source, "form.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        assertEquals(AttachmentKind.WORD, asset.kind)
        assertTrue(asset.usable)
        val sections = store.sections(asset)
        assertTrue(sections.isNotEmpty())
        assertTrue(sections.all { it.unit == "段" && it.locator.contains("段") })
        assertTrue(store.sections(asset).any { it.text.contains("奖学金申请表") })
        assertEquals(asset.id, store.get(asset.id).id)
        store.verifyOriginal(asset)
        store.originalFile(asset).appendText("changed")
        try { store.verifyOriginal(asset); fail("changed evidence accepted") }
        catch(error: AttachmentException) { assertTrue(error.message.orEmpty().contains("变化")) }
    }

    fun testLocalFactsFillOfflineAndUnknownFieldStaysMissing() = isolated { context, root ->
        val local = LocalStore(context)
        local.saveFile("profile.md", "- **姓名**：合成姓名\n- **联系电话**：13800000000\n", null)
        val attachments = AttachmentStore(context)
        val source = File(root, "offline.docx").apply { writeBytes(fixture()) }
        val asset = attachments.importFile(source, "offline.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        val before = storeHash(attachments.originalFile(asset))
        val settings = ModelSettings(context)
        val service = PersonalAgentService(context, settings, CloudModel(settings), PersonalStore(context, local, attachments), attachments)
        val result = kotlinx.coroutines.runBlocking { service.fillWordForm(asset, "不得编造") }
        assertEquals(setOf("姓名", "联系电话"), result.filled.toSet())
        assertEquals(listOf("申请理由"), result.missing)
        assertEquals(before, storeHash(attachments.originalFile(asset)))
        val generatedText = DocxSupport.extractSections(attachments.originalFile(result.asset)).map { it.text }
        assertTrue(generatedText.any { it == "合成姓名" })
        assertFalse(generatedText.any { it.contains("不得编造") })
        assertTrue(DocxSupport.inspect(attachments.originalFile(result.asset)).any { it.label == "申请理由" })
    }

    private fun storeHash(file: File) = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun isolated(action: (Context, File) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "docx-store-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        action(context, root)
    }

    private fun File.sha256() = java.security.MessageDigest.getInstance("SHA-256").digest(readBytes()).joinToString("") { "%02x".format(it) }
    private fun zipNames(file: File) = java.util.zip.ZipFile(file).use { zip -> zip.entries().toList().map { it.name } }

    private fun fixture(): ByteArray {
        val xml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
<w:p><w:r><w:t>奖学金申请表</w:t></w:r></w:p>
<w:tbl>
<w:tr><w:tc><w:p><w:r><w:t>姓名</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t></w:t></w:r></w:p></w:tc></w:tr>
<w:tr><w:tc><w:p><w:r><w:t>申请理由</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>待填写</w:t></w:r></w:p></w:tc></w:tr>
<w:tr><w:tc><w:p><w:r><w:t>固定内容</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>原有值</w:t></w:r></w:p></w:tc></w:tr>
<w:tr><w:tc><w:p><w:r><w:t>已填字段</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>不可当字段名</w:t></w:r></w:p></w:tc><w:tc><w:p/></w:tc></w:tr>
</w:tbl>
<w:p><w:r><w:t>联系电话：________</w:t></w:r></w:p>
</w:body></w:document>"""
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                listOf("word/document.xml" to xml, "customXml/sentinel.xml" to "<sentinel/>").forEach { (name, text) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray()
    }
}
