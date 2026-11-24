package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.test.InstrumentationTestCase
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Synthetic local files only; no real attachments, personal data or provider calls. */
@Suppress("DEPRECATION")
class AttachmentCapabilityTest : InstrumentationTestCase() {

    fun testTextMarkdownExtractionAndEventRoundTrip() {
        isolated { context, root ->
            val store = AttachmentStore(context)
            val source = File(root, "source.txt").writeLines(
                buildList {
                    add("Python attachment synthetic marker")
                    repeat(89) { add("filler line ${it + 2}") }
                    add("cooking should not be selected for this query")
                }
            )
            val text = store.importFile(source, "notes.txt", "text/plain")
            assertEquals(AttachmentKind.TEXT, text.kind)
            assertTrue(text.usable)
            assertTrue(store.sections(text).size >= 2)
            assertTrue(store.previewText(text).contains("第 1–80 行"))

            val markdownSource = File(root, "source.md")
            markdownSource.writeText("# Synthetic title\n\n- first\n- second", Charsets.UTF_8)
            val markdown = store.importFile(markdownSource, "notes.md", "text/markdown")
            assertEquals(AttachmentKind.MARKDOWN, markdown.kind)
            assertTrue(store.sections(markdown).single().text.contains("Synthetic title"))

            val local = LocalStore(context)
            local.appendChat("user", "分析附件", attachments = AttachmentAsset.toJsonArray(listOf(text, markdown)))
            val event = local.snapshot().rows("events").single()
            assertEquals(listOf(text, markdown), AttachmentAsset.fromEvent(event))
            assertEquals(listOf(text, markdown), AttachmentAsset.fromEvent(LocalStore(context).snapshot().rows("events").single()))

            val prompt = AttachmentPrompt.build(listOf(text), mapOf(text.id to store.sections(text)), "Python")
            assertTrue(prompt.contains("Python attachment synthetic marker"))
            assertTrue(prompt.contains("第 1–80 行"))
            assertFalse(prompt.contains("cooking should not be selected"))

            val shortSource = File(root, "short.txt").apply { writeText("Synthetic short body") }
            val short = store.importFile(shortSource, "short.txt", "text/plain")
            val shortPrompt = AttachmentPrompt.build(listOf(short), mapOf(short.id to store.sections(short)), "总结")
            assertTrue(shortPrompt.contains("Synthetic short body"))
            assertTrue(shortPrompt.contains("第 1 行"))
        }
    }

    fun testPdfTextPageAndBlankPdfState() {
        isolated { context, root ->
            val store = AttachmentStore(context)
            com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
            val pdfSource = File(root, "text.pdf")
            writePdf(pdfSource, "Synthetic PDF page marker")
            val pdf = store.importFile(pdfSource, "document.pdf", "application/pdf")
            assertTrue(pdf.usable)
            assertEquals(1, pdf.pageCount)
            val section = store.sections(pdf).single()
            assertEquals(1, section.page)
            assertEquals("第 1 页", section.locator)
            assertTrue(section.text.contains("Synthetic PDF page marker"))
            assertTrue(store.previewText(pdf).contains("第 1 页"))

            val blankSource = File(root, "blank.pdf")
            PDDocument().use { document ->
                document.addPage(PDPage())
                document.save(blankSource)
            }
            val blank = store.importFile(blankSource, "scan.pdf", "application/pdf")
            assertFalse(blank.usable)
            assertEquals("needs_ocr", blank.status)
            assertEquals(1, blank.pageCount)
            assertTrue(blank.detail.contains("OCR"))
            assertTrue(store.sections(blank).isEmpty())
        }
    }

    fun testInvalidUtf8IsRejectedWithoutPretendingToParse() {
        isolated { context, root ->
            val source = File(root, "invalid.txt")
            source.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
            try {
                AttachmentStore(context).importFile(source, "invalid.txt", "text/plain")
                fail("invalid UTF-8 must be rejected")
            } catch(e: AttachmentException) {
                assertTrue(e.message.orEmpty().contains("UTF-8"))
            }
        }
    }

    fun testImageEncoderAndMultimodalWireShape() {
        isolated { context, root ->
            val source = File(root, "tiny.png")
            val bitmap = Bitmap.createBitmap(40, 24, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.rgb(20, 120, 200))
            source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val store = AttachmentStore(context)
            val image = store.importFile(source, "tiny.png", "image/png")
            assertEquals(40, image.width)
            assertEquals(24, image.height)
            val encoded = AttachmentImageEncoder.encode(store.originalFile(image))
            assertTrue(encoded.dataUrl.startsWith("data:image/jpeg;base64,"))
            assertTrue(encoded.bytes > 100)

            val config = ModelConfig(endpoint = "https://gateway.example.test/v1", model = "text-model", visionModel = "vision-model")
            val payload = cloudRequestPayload(config.copy(model = config.visionModel), listOf(
                CloudModel.Message("system", "synthetic system"),
                CloudModel.Message("user", "describe", listOf(CloudModel.Image(encoded.dataUrl))),
            ), jsonObject = false)
            assertEquals("vision-model", payload["model"]!!.jsonPrimitive.content)
            assertFalse("vision request is not forced into main JSON mode", payload.containsKey("response_format"))
            val messages = payload["messages"]!!.jsonArray
            val content = messages[1].jsonObject["content"]!!.jsonArray
            assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("image_url", content[1].jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals(encoded.dataUrl, content[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)

            val plain = cloudRequestPayload(config, listOf(CloudModel.Message("user", "plain")), false)
            assertTrue(plain["messages"]!!.jsonArray.single().jsonObject["content"] is JsonPrimitive)
        }
    }

    fun testMultipleDocumentsAllHaveBoundedRepresentation() {
        val assets = (1..6).map { index ->
            AttachmentAsset(id = "asset-$index", name = "file$index.txt", kind = AttachmentKind.TEXT,
                mime = "text/plain", size = 6000, sha256 = "synthetic-$index", relativePath = "unused",
                charCount = 6000)
        }
        val sections = assets.associate { asset ->
            val index = asset.id.removePrefix("asset-")
            asset.id to listOf(AttachmentSection("marker$index " + "x".repeat(6000), firstLine = 1, lastLine = 1))
        }
        val prompt = AttachmentPrompt.build(assets, sections, "summary", maxChars = 12_000)
        assets.forEachIndexed { index, asset ->
            assertTrue("every document name is present", prompt.contains(asset.name))
            assertTrue("every document has a represented section", prompt.contains("marker${index + 1}"))
        }
        assertTrue(prompt.length < 16_000)
    }

    fun testImageWithoutVisionModelFailsBeforeStartingRequest() {
        isolated { context, root ->
            val source = File(root, "tiny.png")
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val image = AttachmentStore(context).importFile(source, "tiny.png", "image/png")
            val store = LocalStore(context)
            val settings = ModelSettings(context).apply { save("http://10.0.2.2:9918/v1", "text-only", "synthetic-r1-key", false) }
            val runtime = LocalRuntime(context, store, settings)
            try {
                runtime.send("", listOf(image))
                val state = store.snapshot()
                assertEquals("failed", state.str("chatStatus"))
                assertTrue(state.str("error").contains("视觉模型"))
                assertTrue(state.str("error").contains("尚未上传"))
                assertFalse(runtime.isChatBusy())
                assertTrue(state.rows("chatPlans").isEmpty())
                assertTrue(state.rows("tasks").isEmpty())
                assertTrue(state.rows("todos").isEmpty())
                assertTrue(state.rows("proposals").isEmpty())
                assertEquals(1, state.rows("events").count { it.str("type") == "user" })
                assertEquals("", state.rows("events").single { it.str("type") == "user" }.str("content"))
            } finally {
                runtime.close()
            }
        }
    }

    private fun isolated(action: (Context, File) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "attachment-capability-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        try {
            action(context, root)
        } finally {
            context.getSharedPreferences("local_model", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private fun File.writeLines(lines: List<String>): File = apply { writeText(lines.joinToString("\n"), Charsets.UTF_8) }

    private fun writePdf(file: File, text: String) {
        PDDocument().use { document ->
            val page = PDPage()
            document.addPage(page)
            PDPageContentStream(document, page).use { stream ->
                stream.beginText()
                stream.setFont(PDType1Font.HELVETICA, 12f)
                stream.newLineAtOffset(72f, 720f)
                stream.showText(text)
                stream.endText()
            }
            document.save(file)
        }
    }
}
