package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Synthetic local fixtures only: verifies XLSX/DOCX/CSV generation, Excel form fill, 0-token bubble export and routing. */
@Suppress("DEPRECATION")
class DocumentExportAndFillTest : InstrumentationTestCase() {

    fun testWriteXlsxRoundTripsThroughAttachmentStoreAndPreservesLongIdsAsText() {
        isolated { context, root ->
            val out = File(root, "awards.xlsx")
            DocumentExportSupport.writeXlsx(
                out,
                listOf(
                    ExportSheetSpec(
                        name = "成绩汇总",
                        headers = listOf("学号", "姓名", "得分"),
                        rows = listOf(listOf("2500303325", "张三", "95.5")),
                    ),
                    ExportSheetSpec(
                        name = "第二页",
                        headers = listOf("项目", "结果"),
                        rows = listOf(listOf("MathorCup", "二等奖")),
                    ),
                ),
            )
            val asset = AttachmentStore(context).importFile(out, "awards.xlsx", ExportDocFormat.XLSX.mime)
            assertEquals(AttachmentKind.SHEET, asset.kind)
            assertTrue(asset.usable)
            val preview = AttachmentStore(context).previewText(asset)
            assertTrue(preview.contains("工作表 成绩汇总"))
            assertTrue(preview.contains("2500303325"))
            assertFalse(preview.contains("E+"))
            assertTrue(preview.contains("工作表 第二页"))
            assertTrue(preview.contains("MathorCup"))
        }
    }

    fun testWriteDocxWithHeadingsBoldListsAndTablesRoundTrips() {
        isolated { context, root ->
            val out = File(root, "summary.docx")
            val md = """
                # 个人学习总结

                本学期重点完成了 **算法训练** 与项目实战。

                - 第一项：数据结构复习
                - 第二项：竞赛获奖整理

                | 赛事 | 等级 | 日期 |
                | --- | --- | --- |
                | MathorCup | 二等奖 | 2026-11 |
            """.trimIndent()
            DocumentExportSupport.writeDocx(out, "个人学习总结", md)
            val asset = AttachmentStore(context).importFile(out, "summary.docx", ExportDocFormat.DOCX.mime)
            assertEquals(AttachmentKind.WORD, asset.kind)
            assertTrue(asset.usable)
            val text = AttachmentStore(context).previewText(asset)
            assertTrue(text.contains("个人学习总结"))
            assertTrue(text.contains("算法训练"))
            assertTrue(text.contains("数据结构复习"))
            assertTrue(text.contains("MathorCup"))
            assertTrue(text.contains("二等奖"))
        }
    }

    fun testCsvBomAndBubbleZeroTokenExport() {
        isolated { context, root ->
            val csv = File(root, "table.csv")
            DocumentExportSupport.writeCsv(
                csv,
                ExportSheetSpec("名单", listOf("姓名", "备注"), listOf(listOf("李四", "含,逗号\"与引号\""))),
            )
            val raw = csv.readBytes()
            assertEquals(0xEF.toByte(), raw[0])
            assertEquals(0xBB.toByte(), raw[1])
            assertEquals(0xBF.toByte(), raw[2])
            val store = AttachmentStore(context)
            val csvAsset = store.importFile(csv, "table.csv", "text/csv")
            assertTrue(store.sections(csvAsset).single().text.contains("李四"))

            val replyMarkdown = """
                ### 获奖名单
                | 姓名 | 奖项 |
                | --- | --- |
                | 王五 | 一等奖 |

                ### 课程安排
                | 课程 | 教室 |
                | --- | --- |
                | 高等数学 | A101 |
            """.trimIndent()
            val publishedXlsx = DocumentExportSupport.exportReplyBubbleToFile(
                context, store, replyMarkdown, ExportDocFormat.XLSX, customTitle = "气泡汇总",
            )
            assertEquals(AttachmentKind.SHEET, publishedXlsx.asset.kind)
            val preview = store.previewText(publishedXlsx.asset)
            assertTrue(preview.contains("工作表 获奖名单"))
            assertTrue(preview.contains("工作表 课程安排"))
            assertTrue(AssistantFilesManager.listFiles(context).any { it.name == publishedXlsx.record.name })

            val publishedDocx = DocumentExportSupport.exportReplyBubbleToFile(
                context, store, replyMarkdown, ExportDocFormat.DOCX, customTitle = "气泡汇总文档",
            )
            assertEquals(AttachmentKind.WORD, publishedDocx.asset.kind)
            assertTrue(store.previewText(publishedDocx.asset).contains("高等数学"))
        }
    }

    fun testXlsxTemplateFillKeyValueAndAwardTableModesWithoutMutatingOriginal() {
        isolated { context, root ->
            val template = File(root, "template.xlsx")
            ZipOutputStream(template.outputStream()).use { zip ->
                zipEntry(zip, "[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/customXml/sentinel.xml" ContentType="application/xml"/></Types>""")
                zipEntry(zip, "_rels/.rels", """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
                zipEntry(zip, "xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="申请登记表" sheetId="1" r:id="rId1"/></sheets></workbook>""")
                zipEntry(zip, "xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
                zipEntry(zip, "customXml/sentinel.xml", "<sentinel/>")
                zipEntry(zip, "xl/worksheets/sheet1.xml", """<?xml version="1.0" encoding="UTF-8"?>
                    <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
                        <row r="1"><c r="A1" t="inlineStr"><is><t>姓名</t></is></c><c r="B1" t="inlineStr"><is><t>待填写</t></is></c></row>
                        <row r="2"><c r="A2" t="inlineStr"><is><t>学号</t></is></c><c r="B2" t="inlineStr"><is><t></t></is></c></row>
                        <row r="4"><c r="A4" t="inlineStr"><is><t>序号</t></is></c><c r="B4" t="inlineStr"><is><t>奖项名称</t></is></c><c r="C4" t="inlineStr"><is><t>获奖级别</t></is></c><c r="D4" t="inlineStr"><is><t>颁发单位</t></is></c></row>
                    </sheetData></worksheet>""")
            }
            val originalHash = sha256(template)
            val filled = File(root, "template-已填写.xlsx")
            val awards = listOf(
                AwardRecord(
                    id = "a1", path = "awards/a1.md", title = "全国数学建模竞赛",
                    level = "二等奖", issuer = "中国工业与应用数学学会", date = "2026-11",
                    recipient = "合成姓名", evidenceIds = emptyList(), content = "- 补充说明：本科生组", revision = "1",
                ),
            )
            val outcome = DocumentExportSupport.inspectAndFillXlsx(
                input = template,
                output = filled,
                facts = mapOf("姓名" to "合成姓名", "学号" to "20260001"),
                awards = awards,
                resolveFactKey = { label, keys -> keys.firstOrNull { it == label } },
                isAwardLabel = { it.contains("获奖") },
                isEvidenceLabel = { it.contains("佐证") },
                evidenceNamesFor = { "" },
            )
            assertEquals(originalHash, sha256(template))
            assertTrue(outcome.filled.isNotEmpty())
            ZipFile(filled).use { z -> assertNotNull(z.getEntry("customXml/sentinel.xml")) }
            val asset = AttachmentStore(context).importFile(filled, "template-已填写.xlsx", ExportDocFormat.XLSX.mime)
            val preview = AttachmentStore(context).previewText(asset)
            assertTrue(preview.contains("合成姓名"))
            assertTrue(preview.contains("20260001"))
            assertTrue(preview.contains("全国数学建模竞赛"))
            assertTrue(preview.contains("二等奖"))
        }
    }

    fun testExportIntentDetectionDoesNotHijackNormalReadOrFillQueries() {
        assertNull(DocumentExportSupport.detectExportFormat("总结这份 Excel"))
        assertNull(DocumentExportSupport.detectExportFormat("分析这六张图片"))
        assertNull(DocumentExportSupport.detectExportFormat("请按我的已确认个人资料填写这份 Word 申请表"))
        assertEquals(ExportDocFormat.XLSX, DocumentExportSupport.detectExportFormat("把这张图里的名单转成 Excel 发我"))
        assertEquals(ExportDocFormat.DOCX, DocumentExportSupport.detectExportFormat("帮我写一份总结导出成 Word 文档"))
        assertEquals(ExportDocFormat.CSV, DocumentExportSupport.detectExportFormat("把获奖经历做成 csv 文件"))
    }

    private fun zipEntry(zip: ZipOutputStream, name: String, xml: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(xml.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun isolated(action: (Context, File) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "doc-export-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        action(context, root)
    }
}
