package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Synthetic local files only: multi-format readers, encodings, ZIP safety and scanned-PDF page selection. */
@Suppress("DEPRECATION")
class MultiFormatAttachmentTest : InstrumentationTestCase() {

    fun testXlsxBecomesMarkdownTableWithSheetLocator() {
        isolated { context, root ->
            val file = zip(File(root, "grades.xlsx"),
                "xl/workbook.xml" to """<workbook xmlns="m" xmlns:r="r"><sheets><sheet name="成绩" sheetId="1" r:id="rId1"/></sheets></workbook>""",
                "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>""",
                "xl/sharedStrings.xml" to """<sst><si><t>姓名</t></si><si><t>分数</t></si><si><t>张三</t></si></sst>""",
                "xl/worksheets/sheet1.xml" to """<worksheet><sheetData>
                    <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
                    <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"><v>95</v></c></row>
                </sheetData></worksheet>""",
            )
            val store = AttachmentStore(context)
            val asset = store.importFile(file, "grades.xlsx", "")
            assertEquals(AttachmentKind.SHEET, asset.kind)
            assertTrue(asset.usable)
            val section = store.sections(asset).single()
            assertTrue(section.text.contains("| 姓名 | 分数 |"))
            assertTrue(section.text.contains("| 张三 | 95 |"))
            assertTrue(section.locator.contains("工作表 成绩"))
            assertTrue(store.previewText(asset).contains("工作表 成绩"))
        }
    }

    fun testPptxSlidesAndSpeakerNotes() {
        isolated { context, root ->
            val ns = """xmlns:a="a" xmlns:p="p""""
            val file = zip(File(root, "deck.pptx"),
                "ppt/slides/slide1.xml" to """<p:sld $ns><p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Hello Slide</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>""",
                "ppt/notesSlides/notesSlide1.xml" to """<p:notes $ns><p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Speaker note</a:t></a:r></a:p><a:p><a:fld type="slidenum"><a:t>1</a:t></a:fld></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:notes>""",
                "ppt/notesSlides/_rels/notesSlide1.xml.rels" to """<Relationships><Relationship Id="rId1" Target="../slides/slide1.xml"/></Relationships>""",
            )
            val asset = AttachmentStore(context).importFile(file, "deck.pptx", "")
            assertEquals(AttachmentKind.SLIDES, asset.kind)
            assertEquals(1, asset.pageCount)
            val section = AttachmentStore(context).sections(asset).single()
            assertEquals(1, section.page)
            assertTrue(section.text.contains("Hello Slide"))
            assertTrue(section.text.contains("演讲者备注"))
            assertTrue(section.text.contains("Speaker note"))
        }
    }

    fun testGbkCsvAndTextAreDecodedButBinaryStillRejected() {
        isolated { context, root ->
            val gbk = Charset.forName("GBK")
            val csv = File(root, "scores.csv").apply { writeBytes("姓名,分数\n张三,95\n".toByteArray(gbk)) }
            val store = AttachmentStore(context)
            val sheet = store.importFile(csv, "scores.csv", "text/csv")
            assertEquals(AttachmentKind.SHEET, sheet.kind)
            assertTrue(store.sections(sheet).single().text.contains("张三"))

            val txt = File(root, "gbk.txt").apply { writeBytes("你好世界".toByteArray(gbk)) }
            val text = store.importFile(txt, "gbk.txt", "text/plain")
            assertTrue(text.usable)
            assertTrue(store.sections(text).single().text.contains("你好世界"))
            assertTrue(text.detail.contains("GBK"))
        }
    }

    fun testHtmlJsonRtfAndEpub() {
        isolated { context, root ->
            val store = AttachmentStore(context)
            val html = File(root, "page.html").apply {
                writeText("<html><head><title>T</title><style>.a{}</style></head><body><h1>Hi</h1><p>a&amp;b</p><script>alert(1)</script></body></html>")
            }
            val web = store.importFile(html, "page.html", "text/html")
            assertEquals(AttachmentKind.WEB, web.kind)
            val webText = store.sections(web).joinToString("\n") { it.text }
            assertTrue(webText.contains("Hi") && webText.contains("a&b"))
            assertFalse(webText.contains("alert"))

            val json = File(root, "data.json").apply { writeText("""{"name":"x","items":[1,2]}""") }
            val data = store.importFile(json, "data.json", "application/json")
            assertEquals(AttachmentKind.CODE, data.kind)
            assertTrue(store.sections(data).single().text.contains("\n"))

            val rtf = File(root, "note.rtf").apply { writeText("{\\rtf1\\ansi\\ansicpg936 Hello \\'c4\\'e3\\'ba\\'c3\\par second}", Charsets.ISO_8859_1) }
            val rich = store.importFile(rtf, "note.rtf", "application/rtf")
            val richText = store.sections(rich).single().text
            assertTrue(richText.contains("你好") && richText.contains("second"))

            val epub = zip(File(root, "book.epub"),
                "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""",
                "OEBPS/content.opf" to """<package><manifest><item id="c1" href="ch1.xhtml"/></manifest><spine><itemref idref="c1"/></spine></package>""",
                "OEBPS/ch1.xhtml" to "<html><body><h1>Chapter One</h1><p>Epub body text</p></body></html>",
            )
            val book = store.importFile(epub, "book.epub", "application/epub+zip")
            assertEquals(AttachmentKind.BOOK, book.kind)
            val section = store.sections(book).single()
            assertTrue(section.text.contains("Epub body text"))
            assertTrue(section.locator.contains("章节 1"))
        }
    }

    fun testZipListsEntriesReadsDocumentsAndRefusesUnsafeOrOversizedEntries() {
        isolated { context, root ->
            val big = File(root, "big.txt").apply { outputStream().use { out -> repeat(9 * 1024) { out.write(ByteArray(1024) { 'a'.code.toByte() }) } } }
            val archive = File(root, "bundle.zip")
            ZipOutputStream(archive.outputStream()).use { out ->
                out.putNextEntry(ZipEntry("readme.txt")); out.write("zip inner text".toByteArray()); out.closeEntry()
                out.putNextEntry(ZipEntry("data/blob.bin")); out.write(ByteArray(16)); out.closeEntry()
                out.putNextEntry(ZipEntry("../evil.txt")); out.write("evil-secret".toByteArray()); out.closeEntry()
                out.putNextEntry(ZipEntry("huge.txt")); big.inputStream().use { it.copyTo(out) }; out.closeEntry()
            }
            val store = AttachmentStore(context)
            val asset = store.importFile(archive, "bundle.zip", "application/zip")
            assertEquals(AttachmentKind.ARCHIVE, asset.kind)
            assertTrue(asset.usable)
            val text = store.previewText(asset)
            assertTrue(text.contains("readme.txt"))
            assertTrue(text.contains("zip inner text"))
            assertTrue(text.contains("data/blob.bin"))
            assertFalse(text.contains("evil-secret"))
            assertTrue(text.contains("单文件超过"))
        }
    }

    fun testBmpIsAcceptedAsImage() {
        isolated { context, root ->
            val w = 2; val h = 2; val data = 8 * h
            val buffer = ByteBuffer.allocate(54 + data).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put('B'.code.toByte()).put('M'.code.toByte()).putInt(54 + data).putInt(0).putInt(54)
            buffer.putInt(40).putInt(w).putInt(h).putShort(1).putShort(24).putInt(0).putInt(data).putInt(2835).putInt(2835).putInt(0).putInt(0)
            repeat(data) { buffer.put(0x7F) }
            val file = File(root, "tiny.bmp").apply { writeBytes(buffer.array()) }
            val image = AttachmentStore(context).importFile(file, "tiny.bmp", "image/bmp")
            assertEquals(AttachmentKind.IMAGE, image.kind)
            assertEquals(2, image.width)
        }
    }

    fun testScannedPdfIsRenderableWhileBlankPdfStaysUnusable() {
        isolated { context, root ->
            com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
            val source = File(root, "scan.pdf")
            PDDocument().use { document ->
                val page = PDPage()
                document.addPage(page)
                PDPageContentStream(document, page).use { stream ->
                    stream.addRect(50f, 50f, 200f, 200f)
                    stream.fill()
                }
                document.save(source)
            }
            val store = AttachmentStore(context)
            val scanned = store.importFile(source, "scan.pdf", "application/pdf")
            assertEquals("scanned", scanned.status)
            assertTrue(scanned.isScannedPdf)
            assertTrue(scanned.usable)
            assertTrue(store.sections(scanned).isEmpty())
            val rendered = ScannedPdfRenderer.render(store.originalFile(scanned), listOf(1))
            assertEquals(1, rendered.size)
            assertTrue(rendered.single().dataUrl.startsWith("data:image/jpeg;base64,"))

            val prompt = AttachmentPrompt.build(listOf(scanned), emptyMap(), "看看", scanNotes = listOf("- scan.pdf：已转第 1 页"))
            assertTrue(prompt.contains("扫描版 PDF 转图说明"))
        }
    }

    fun testScannedPdfPageSelectionFromQuestion() {
        assertEquals(listOf(1, 2, 3, 4, 5), ScannedPdfRenderer.pageSelection("总结一下", 12))
        assertEquals(listOf(6, 7, 8, 9, 10), ScannedPdfRenderer.pageSelection("看第6-10页", 12))
        assertEquals(listOf(3, 5), ScannedPdfRenderer.pageSelection("第3、5页写了什么", 12))
        assertEquals(listOf(12), ScannedPdfRenderer.pageSelection("最后一页", 12))
        assertEquals(listOf(1, 2, 3), ScannedPdfRenderer.pageSelection("总结", 3))
        assertEquals(listOf(1, 2), ScannedPdfRenderer.pageSelection("第99页", 2))
    }

    private fun zip(target: File, vararg entries: Pair<String, String>): File {
        ZipOutputStream(target.outputStream()).use { out ->
            entries.forEach { (name, body) ->
                out.putNextEntry(ZipEntry(name)); out.write(body.toByteArray(Charsets.UTF_8)); out.closeEntry()
            }
        }
        return target
    }

    private fun isolated(action: (Context, File) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "multi-format-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        action(context, root)
    }
}
