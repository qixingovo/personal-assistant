package ai.pa.android.local

import android.content.Context
import android.util.Xml
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xmlpull.v1.XmlPullParser

internal enum class ExportDocFormat(
    val wire: String,
    val ext: String,
    val mime: String,
    val label: String,
) {
    XLSX("xlsx", "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Excel 表格 (.xlsx)"),
    DOCX("docx", "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "Word 文档 (.docx)"),
    CSV("csv", "csv", "text/csv", "CSV 表格 (.csv)"),
    MARKDOWN("md", "md", "text/markdown", "Markdown (.md)"),
    TEXT("txt", "txt", "text/plain", "纯文本 (.txt)");

    companion object {
        fun fromWire(value: String): ExportDocFormat? = when (value.trim().lowercase()) {
            "xlsx", "excel" -> XLSX
            "docx", "word" -> DOCX
            "csv" -> CSV
            "md", "markdown" -> MARKDOWN
            "txt", "text" -> TEXT
            else -> null
        }
    }
}

internal data class ExportSheetSpec(
    val name: String,
    val headers: List<String>,
    val rows: List<List<String>>,
)

internal data class DocumentGenerationSpec(
    val reply: String,
    val fileName: String,
    val format: ExportDocFormat,
    val title: String = "",
    val markdown: String = "",
    val sheets: List<ExportSheetSpec> = emptyList(),
)

internal data class PublishedExportFile(
    val asset: AttachmentAsset,
    val record: AssistantFileRecord,
)

internal data class FormFillOutcome(
    val filled: List<String>,
    val missing: List<String>,
)

/**
 * Pure-Kotlin document generation (.xlsx / .docx / .csv / .md / .txt), 0-token bubble/table export,
 * style-preserving Excel template filling, and dual archiving to AssistantFilesManager + AttachmentStore.
 */
internal object DocumentExportSupport {
    private const val NS_SS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val NS_W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val NS_XML = "http://www.w3.org/XML/1998/namespace"
    private const val NS_REL_PKG = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val NS_REL_DOC = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val REL_SHEET = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet"
    private const val REL_STYLES = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles"
    private const val REL_OFFICE_DOC = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"

    private val EXPORT_VERB_REGEX = Regex("生成|导出|做成|转成|转为|整理成|输出为|保存为|另存为|制作一份|做一份|建一个|建一份|发我一份|汇成")
    private val FILL_ONLY_REGEX = Regex("^(?:请|帮我|给我)?(?:自动)?填写(?:这份|这张|这个|当前|该)?(?:Word|Excel|DOCX|XLSX)?(?:申请表|登记表|汇总表|表格)")

    /** Detects explicit chat requests asking to generate or export a downloadable file in a specific format. */
    fun detectExportFormat(message: String): ExportDocFormat? {
        val clean = message.trim()
        if (clean.isEmpty() || !EXPORT_VERB_REGEX.containsMatchIn(clean)) return null
        if (FILL_ONLY_REGEX.containsMatchIn(clean) && !Regex("做成|转成|转为|导出为|保存为").containsMatchIn(clean)) return null
        val lower = clean.lowercase()
        return when {
            Regex("excel|\\.xlsx|xlsx格式|xlsx文件|电子表格").containsMatchIn(lower) -> ExportDocFormat.XLSX
            Regex("word|\\.docx|docx格式|docx文件").containsMatchIn(lower) -> ExportDocFormat.DOCX
            Regex("\\.csv|csv格式|csv表|csv文件").containsMatchIn(lower) -> ExportDocFormat.CSV
            Regex("\\.md\\b|markdown文件|markdown格式|md文件|md文档").containsMatchIn(lower) -> ExportDocFormat.MARKDOWN
            Regex("\\.txt\\b|txt文件|txt格式|纯文本文件").containsMatchIn(lower) -> ExportDocFormat.TEXT
            else -> null
        }
    }

    // ---------------------------------------------------------------- XLSX Writer

    fun writeXlsx(output: File, sheets: List<ExportSheetSpec>) {
        val normalized = normalizeSheets(sheets)
        val parent = output.canonicalFile.parentFile ?: throw AttachmentException("无法确定 Excel 输出目录")
        if (!parent.mkdirs() && !parent.isDirectory) throw AttachmentException("无法创建 Excel 输出目录")
        val tmp = File(parent, ".${output.name}.${UUID.randomUUID().toString().take(6)}.tmp")
        try {
            ZipOutputStream(FileOutputStream(tmp)).use { zip ->
                writeZipEntry(zip, "[Content_Types].xml", xlsxContentTypes(normalized.size))
                writeZipEntry(zip, "_rels/.rels", packageRels("xl/workbook.xml"))
                writeZipEntry(zip, "xl/workbook.xml", xlsxWorkbookXml(normalized.map { it.name }))
                writeZipEntry(zip, "xl/_rels/workbook.xml.rels", xlsxWorkbookRels(normalized.size))
                writeZipEntry(zip, "xl/styles.xml", xlsxStylesXml())
                normalized.forEachIndexed { idx, sheet ->
                    writeZipEntry(zip, "xl/worksheets/sheet${idx + 1}.xml", xlsxSheetXml(sheet))
                }
            }
            if (output.exists()) output.delete()
            if (!tmp.renameTo(output)) throw AttachmentException("Excel 文件写入失败")
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun normalizeSheets(raw: List<ExportSheetSpec>): List<ExportSheetSpec> {
        val src = raw.filter { it.headers.isNotEmpty() || it.rows.isNotEmpty() }
            .ifEmpty { listOf(ExportSheetSpec("Sheet1", listOf("内容"), listOf(listOf("（暂无数据）")))) }
        val usedNames = HashSet<String>()
        return src.mapIndexed { idx, sheet ->
            val sanitized = sanitizeSheetName(sheet.name.ifBlank { "Sheet${idx + 1}" }, usedNames)
            val width = maxOf(sheet.headers.size, sheet.rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
            val headers = sheet.headers.ifEmpty { (1..width).map { "列$it" } }
            sheet.copy(name = sanitized, headers = headers)
        }
    }

    private fun sanitizeSheetName(raw: String, used: MutableSet<String>): String {
        val cleaned = raw.replace(Regex("[:\\\\/?*\\[\\]\\p{Cntrl}]"), "_").trim().ifBlank { "Sheet" }
        var candidate = cleaned.take(31)
        var n = 2
        while (candidate.lowercase() in used) {
            val suffix = "_$n"
            candidate = cleaned.take(31 - suffix.length) + suffix
            n++
        }
        used += candidate.lowercase()
        return candidate
    }

    private fun xlsxContentTypes(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
        append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
        append("""<Default Extension="xml" ContentType="application/xml"/>""")
        append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
        append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
        for (i in 1..sheetCount) {
            append("""<Override PartName="/xl/worksheets/sheet$i.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
        }
        append("</Types>")
    }

    private fun packageRels(target: String): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Relationships xmlns="$NS_REL_PKG">""" +
            """<Relationship Id="rId1" Type="$REL_OFFICE_DOC" Target="$target"/>""" +
            """</Relationships>"""

    private fun xlsxWorkbookXml(names: List<String>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<workbook xmlns="$NS_SS" xmlns:r="$NS_REL_DOC"><sheets>""")
        names.forEachIndexed { idx, name ->
            append("""<sheet name="${xmlEscape(name)}" sheetId="${idx + 1}" r:id="rId${idx + 1}"/>""")
        }
        append("</sheets></workbook>")
    }

    private fun xlsxWorkbookRels(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="$NS_REL_PKG">""")
        for (i in 1..sheetCount) {
            append("""<Relationship Id="rId$i" Type="$REL_SHEET" Target="worksheets/sheet$i.xml"/>""")
        }
        append("""<Relationship Id="rId${sheetCount + 1}" Type="$REL_STYLES" Target="styles.xml"/>""")
        append("</Relationships>")
    }

    /** Mandatory OOXML fill slots 0 (none) and 1 (gray125) are preserved so Excel opens without repair warnings. */
    private fun xlsxStylesXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="$NS_SS">
<fonts count="2">
  <font><sz val="11"/><color rgb="FF1E293B"/><name val="微软雅黑"/></font>
  <font><b/><sz val="11"/><color rgb="FF0F172A"/><name val="微软雅黑"/></font>
</fonts>
<fills count="3">
  <fill><patternFill patternType="none"/></fill>
  <fill><patternFill patternType="gray125"/></fill>
  <fill><patternFill patternType="solid"><fgColor rgb="FFE8EEF7"/><bgColor indexed="64"/></patternFill></fill>
</fills>
<borders count="2">
  <border><left/><right/><top/><bottom/><diagonal/></border>
  <border><left style="thin"><color rgb="FFCBD5E1"/></left><right style="thin"><color rgb="FFCBD5E1"/></right><top style="thin"><color rgb="FFCBD5E1"/></top><bottom style="thin"><color rgb="FFCBD5E1"/></bottom><diagonal/></border>
</borders>
<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
<cellXfs count="4">
  <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
  <xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment vertical="center" wrapText="1"/></xf>
  <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment vertical="center" wrapText="1"/></xf>
  <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment horizontal="right" vertical="center"/></xf>
</cellXfs>
<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>
</styleSheet>"""

    private fun xlsxSheetXml(sheet: ExportSheetSpec): String = buildString {
        val colCount = maxOf(sheet.headers.size, sheet.rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
        val widths = DoubleArray(colCount) { 10.0 }
        fun updateWidth(col: Int, text: String) {
            val longestLine = text.lineSequence().maxOfOrNull { lineWidth(it) } ?: 0.0
            widths[col] = maxOf(widths[col], (longestLine + 3.0).coerceIn(10.0, 48.0))
        }
        sheet.headers.forEachIndexed { idx, h -> if (idx < colCount) updateWidth(idx, h) }
        sheet.rows.take(500).forEach { r -> r.forEachIndexed { idx, v -> if (idx < colCount) updateWidth(idx, v) } }

        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<worksheet xmlns="$NS_SS">""")
        if (sheet.rows.isNotEmpty()) {
            append("""<sheetViews><sheetView workbookViewId="0"><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews>""")
        } else {
            append("""<sheetViews><sheetView workbookViewId="0"/></sheetViews>""")
        }
        append("""<sheetFormatPr defaultRowHeight="20"/>""")
        append("<cols>")
        for (c in 0 until colCount) {
            val w = String.format(java.util.Locale.US, "%.1f", widths[c])
            append("""<col min="${c + 1}" max="${c + 1}" width="$w" customWidth="1"/>""")
        }
        append("</cols><sheetData>")
        // Header row
        append("""<row r="1" ht="24" customHeight="1">""")
        for (c in 0 until colCount) {
            val ref = "${columnLetters(c)}1"
            val text = cleanXmlText(sheet.headers.getOrElse(c) { "" })
            append("""<c r="$ref" s="1" t="inlineStr"><is><t xml:space="preserve">${xmlEscape(text)}</t></is></c>""")
        }
        append("</row>")
        // Data rows
        sheet.rows.forEachIndexed { rIdx, row ->
            val rNum = rIdx + 2
            append("""<row r="$rNum">""")
            for (c in 0 until colCount) {
                val ref = "${columnLetters(c)}$rNum"
                val header = sheet.headers.getOrElse(c) { "" }
                val valStr = cleanXmlText(row.getOrElse(c) { "" })
                if (shouldWriteAsNumber(valStr, header)) {
                    append("""<c r="$ref" s="3"><v>$valStr</v></c>""")
                } else {
                    append("""<c r="$ref" s="2" t="inlineStr"><is><t xml:space="preserve">${xmlEscape(valStr)}</t></is></c>""")
                }
            }
            append("</row>")
        }
        append("</sheetData></worksheet>")
    }

    private fun lineWidth(line: String): Double {
        var total = 0.0
        for (ch in line) {
            total += if (ch.code > 127) 2.05 else 1.05
        }
        return total
    }

    /** Keep student IDs, phones, years/codes, and long numbers as text so Excel never shows scientific notation. */
    private fun shouldWriteAsNumber(value: String, header: String): Boolean {
        val clean = value.trim()
        if (clean.isEmpty() || clean.length > 9) return false
        if (Regex("学号|编号|工号|电话|手机|身份证|邮编|qq|微信|账号|日期|时间|年份").containsMatchIn(header.lowercase())) return false
        return Regex("^-?(?:0|[1-9]\\d*)(?:\\.\\d{1,4})?$").matches(clean)
    }

    private fun columnLetters(zeroBasedIndex: Int): String {
        var idx = zeroBasedIndex + 1
        val sb = StringBuilder()
        while (idx > 0) {
            val rem = (idx - 1) % 26
            sb.append(('A'.code + rem).toChar())
            idx = (idx - 1) / 26
        }
        return sb.reverse().toString()
    }

    // ---------------------------------------------------------------- DOCX Writer

    fun writeDocx(
        output: File,
        title: String,
        markdown: String,
        extraSheets: List<ExportSheetSpec> = emptyList(),
    ) {
        val parent = output.canonicalFile.parentFile ?: throw AttachmentException("无法确定 Word 输出目录")
        if (!parent.mkdirs() && !parent.isDirectory) throw AttachmentException("无法创建 Word 输出目录")
        val tmp = File(parent, ".${output.name}.${UUID.randomUUID().toString().take(6)}.tmp")
        val bodyXml = buildDocxDocumentXml(title, markdown, extraSheets)
        try {
            ZipOutputStream(FileOutputStream(tmp)).use { zip ->
                writeZipEntry(zip, "[Content_Types].xml", docxContentTypes())
                writeZipEntry(zip, "_rels/.rels", packageRels("word/document.xml"))
                writeZipEntry(zip, "word/document.xml", bodyXml)
            }
            if (output.exists()) output.delete()
            if (!tmp.renameTo(output)) throw AttachmentException("Word 文件写入失败")
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun docxContentTypes(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

    private fun buildDocxDocumentXml(
        title: String,
        markdown: String,
        extraSheets: List<ExportSheetSpec>,
    ): String {
        val blocks = parseMarkdownBlocks(markdown)
        val hasTitleHeading = blocks.firstOrNull()?.let { it is MdBlock.Heading && it.level == 1 } == true
        val hasTableBlock = blocks.any { it is MdBlock.Table }
        val body = StringBuilder()
        if (title.isNotBlank() && !hasTitleHeading) {
            body.append(docxParagraphXml(title.trim(), bold = true, fontSizeHalfPt = 36, spaceAfter = 200))
        }
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> {
                    val size = when (block.level) { 1 -> 34; 2 -> 28; 3 -> 24; else -> 22 }
                    body.append(docxParagraphXml(block.text, bold = true, fontSizeHalfPt = size, spaceBefore = 180, spaceAfter = 100))
                }
                is MdBlock.Paragraph -> body.append(docxRichParagraphXml(block.text, spaceAfter = 120))
                is MdBlock.Bullet -> body.append(docxRichParagraphXml("${block.prefix}${block.text}", indentLeft = 420, spaceAfter = 80))
                is MdBlock.Rule -> body.append("""<w:p><w:pPr><w:pBdr><w:bottom w:val="single" w:sz="6" w:space="4" w:color="CBD5E1"/></w:pBdr></w:pPr></w:p>""")
                is MdBlock.Table -> body.append(docxTableXml(block.headers, block.rows))
            }
        }
        if (!hasTableBlock && extraSheets.isNotEmpty()) {
            extraSheets.forEach { sheet ->
                if (sheet.name.isNotBlank()) {
                    body.append(docxParagraphXml(sheet.name, bold = true, fontSizeHalfPt = 26, spaceBefore = 200, spaceAfter = 100))
                }
                body.append(docxTableXml(sheet.headers, sheet.rows))
            }
        }
        if (body.isEmpty()) {
            body.append(docxParagraphXml(title.ifBlank { "文档" }))
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<w:document xmlns:w="$NS_W"><w:body>$body""" +
            """<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>""" +
            """</w:body></w:document>"""
    }

    private fun docxParagraphXml(
        text: String,
        bold: Boolean = false,
        fontSizeHalfPt: Int = 22,
        spaceBefore: Int = 0,
        spaceAfter: Int = 100,
    ): String {
        val clean = cleanXmlText(text)
        return """<w:p><w:pPr><w:spacing w:before="$spaceBefore" w:after="$spaceAfter" w:line="300" w:lineRule="auto"/></w:pPr>""" +
            docxRunXml(clean, bold = bold, fontSizeHalfPt = fontSizeHalfPt) +
            "</w:p>"
    }

    private fun docxRichParagraphXml(
        raw: String,
        indentLeft: Int = 0,
        spaceAfter: Int = 100,
    ): String = buildString {
        append("<w:p><w:pPr><w:spacing w:after=\"").append(spaceAfter).append("\" w:line=\"300\" w:lineRule=\"auto\"/>")
        if (indentLeft > 0) append("<w:ind w:left=\"").append(indentLeft).append("\"/>")
        append("</w:pPr>")
        val segments = splitBoldSegments(raw.replace('`', ' ').replace(Regex("\\s{2,}"), " "))
        segments.forEach { (seg, isBold) ->
            append(docxRunXml(cleanXmlText(seg), bold = isBold, fontSizeHalfPt = 22))
        }
        append("</w:p>")
    }

    private fun docxRunXml(text: String, bold: Boolean = false, fontSizeHalfPt: Int = 22): String = buildString {
        append("<w:r><w:rPr>")
        append("""<w:rFonts w:ascii="Calibri" w:eastAsia="微软雅黑" w:hAnsi="Calibri"/>""")
        if (bold) append("<w:b/>")
        append("""<w:sz w:val="$fontSizeHalfPt"/><w:szCs w:val="$fontSizeHalfPt"/>""")
        append("</w:rPr><w:t xml:space=\"preserve\">").append(xmlEscape(text)).append("</w:t></w:r>")
    }

    private fun docxTableXml(headers: List<String>, rows: List<List<String>>): String = buildString {
        val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
        append("""<w:tbl><w:tblPr><w:tblW w:w="5000" w:type="pct"/>""")
        append("""<w:tblBorders>""")
        listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { side ->
            append("""<w:$side w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>""")
        }
        append("""</w:tblBorders>""")
        append("""<w:tblCellMar><w:top w:w="80" w:type="dxa"/><w:left w:w="110" w:type="dxa"/><w:bottom w:w="80" w:type="dxa"/><w:right w:w="110" w:type="dxa"/></w:tblCellMar>""")
        append("</w:tblPr>")
        fun appendRow(cells: List<String>, isHeader: Boolean) {
            append("<w:tr>")
            for (c in 0 until colCount) {
                val cellText = cleanXmlText(cells.getOrElse(c) { "" })
                append("<w:tc>")
                if (isHeader) append("""<w:tcPr><w:shd w:val="clear" w:color="auto" w:fill="E8EEF7"/></w:tcPr>""")
                append("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\" w:line=\"260\" w:lineRule=\"auto\"/></w:pPr>")
                append(docxRunXml(cellText, bold = isHeader, fontSizeHalfPt = 20))
                append("</w:p></w:tc>")
            }
            append("</w:tr>")
        }
        if (headers.isNotEmpty()) appendRow(headers, isHeader = true)
        rows.forEach { appendRow(it, isHeader = false) }
        append("</w:tbl><w:p/>")
    }

    private fun splitBoldSegments(text: String): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        val regex = Regex("\\*\\*(.+?)\\*\\*")
        var pos = 0
        regex.findAll(text).forEach { m ->
            if (m.range.first > pos) out += text.substring(pos, m.range.first) to false
            out += m.groupValues[1] to true
            pos = m.range.last + 1
        }
        if (pos < text.length) out += text.substring(pos) to false
        if (out.isEmpty()) out += text to false
        return out
    }

    private sealed interface MdBlock {
        data class Heading(val level: Int, val text: String) : MdBlock
        data class Paragraph(val text: String) : MdBlock
        data class Bullet(val prefix: String, val text: String) : MdBlock
        data object Rule : MdBlock
        data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock
    }

    private val GFM_SEP_REGEX = Regex("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)+\\|?\\s*$")

    private fun parseMarkdownBlocks(markdown: String): List<MdBlock> {
        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<MdBlock>()
        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) { i++; continue }
            if (trimmed.startsWith("```")) {
                i++
                val codeLines = ArrayList<String>()
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines += lines[i]; i++
                }
                if (i < lines.size) i++
                if (codeLines.isNotEmpty()) out += MdBlock.Paragraph(codeLines.joinToString("\n"))
                continue
            }
            if (i + 1 < lines.size && raw.contains('|') && GFM_SEP_REGEX.matches(lines[i + 1])) {
                val headers = splitTableRow(raw)
                val bodyRows = ArrayList<List<String>>()
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                    if (!GFM_SEP_REGEX.matches(lines[i])) bodyRows += splitTableRow(lines[i])
                    i++
                }
                out += MdBlock.Table(headers, bodyRows)
                continue
            }
            val heading = Regex("^(#{1,4})\\s+(.+)$").matchEntire(trimmed)
            if (heading != null) {
                out += MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2].trim())
                i++; continue
            }
            if (Regex("^[-*_]{3,}$").matches(trimmed)) {
                out += MdBlock.Rule
                i++; continue
            }
            val bullet = Regex("^[-*•]\\s+(.+)$").matchEntire(trimmed)
            if (bullet != null) {
                out += MdBlock.Bullet("• ", bullet.groupValues[1].trim())
                i++; continue
            }
            val ordered = Regex("^(\\d+\\.)\\s+(.+)$").matchEntire(trimmed)
            if (ordered != null) {
                out += MdBlock.Bullet("${ordered.groupValues[1]} ", ordered.groupValues[2].trim())
                i++; continue
            }
            out += MdBlock.Paragraph(trimmed.removePrefix("> "))
            i++
        }
        return out
    }

    private fun splitTableRow(line: String): List<String> {
        val trimmed = line.trim().removePrefix("|").removeSuffix("|")
        return trimmed.split('|').map { it.replace("\\|", "|").trim() }
    }

    // ---------------------------------------------------------------- CSV / MD / TXT Writers

    fun writeCsv(output: File, sheet: ExportSheetSpec) {
        val parent = output.canonicalFile.parentFile ?: throw AttachmentException("无法确定 CSV 输出目录")
        if (!parent.mkdirs() && !parent.isDirectory) throw AttachmentException("无法创建 CSV 输出目录")
        val sb = StringBuilder()
        fun appendCsvRow(cells: List<String>) {
            sb.append(cells.joinToString(",") { cell ->
                val needsQuotes = cell.any { it == ',' || it == '"' || it == '\n' || it == '\r' } ||
                    (cell.isNotEmpty() && (cell.first().isWhitespace() || cell.last().isWhitespace()))
                if (needsQuotes) "\"" + cell.replace("\"", "\"\"") + "\"" else cell
            }).append("\r\n")
        }
        if (sheet.headers.isNotEmpty()) appendCsvRow(sheet.headers)
        sheet.rows.forEach { appendCsvRow(it) }
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val payload = sb.toString().toByteArray(Charsets.UTF_8)
        output.writeBytes(bom + payload)
    }

    fun writeMarkdown(output: File, markdown: String) {
        val body = markdown.trim().ifBlank { "# 文档\n" }
        output.writeText(body + "\n", Charsets.UTF_8)
    }

    fun writePlainText(output: File, markdown: String) {
        val clean = markdown
            .replace(Regex("^#{1,6}\\s+", RegexOption.MULTILINE), "")
            .replace("**", "")
            .replace("`", "")
            .trim()
            .ifBlank { "文档" }
        output.writeText(clean + "\n", Charsets.UTF_8)
    }

    // ---------------------------------------------------------------- 0-Token Bubble Export

    fun extractMarkdownTables(markdown: String): List<ExportSheetSpec> {
        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val tables = ArrayList<ExportSheetSpec>()
        var lastHeading = ""
        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            val trimmed = raw.trim()
            val hMatch = Regex("^#{1,6}\\s+(.+)$").matchEntire(trimmed)
            if (hMatch != null) {
                lastHeading = hMatch.groupValues[1].trim()
                i++; continue
            }
            val boldHeading = Regex("^\\*\\*([^*]{2,30})\\*\\*$").matchEntire(trimmed)
            if (boldHeading != null) {
                lastHeading = boldHeading.groupValues[1].trim()
                i++; continue
            }
            if (i + 1 < lines.size && raw.contains('|') && GFM_SEP_REGEX.matches(lines[i + 1])) {
                val headers = splitTableRow(raw)
                val rows = ArrayList<List<String>>()
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                    if (!GFM_SEP_REGEX.matches(lines[i])) rows += splitTableRow(lines[i])
                    i++
                }
                val sheetName = lastHeading.ifBlank { "表格${tables.size + 1}" }
                tables += ExportSheetSpec(sheetName, headers, rows)
                lastHeading = ""
                continue
            }
            i++
        }
        return tables
    }

    fun exportReplyBubbleToFile(
        context: Context,
        attachmentStore: AttachmentStore,
        replyContent: String,
        format: ExportDocFormat,
        customTitle: String = "",
    ): PublishedExportFile {
        val body = DeepSeekWebTools.splitSourcesFooter(replyContent).body.trim()
        require(body.isNotBlank()) { "当前气泡没有可导出的正文内容" }
        val tables = extractMarkdownTables(body)
        val firstTitle = customTitle.trim().ifBlank {
            Regex("^#{1,4}\\s+(.+)$", RegexOption.MULTILINE).find(body)?.groupValues?.get(1)?.trim()
                ?: tables.firstOrNull()?.name?.takeIf { it.isNotBlank() && !it.startsWith("表格") }
                ?: "助理导出_${LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMdd_HHmm"))}"
        }
        val safeBase = sanitizeBaseName(firstTitle)
        val dir = File(context.cacheDir, "doc-exports").apply { mkdirs() }
        val tmp = File(dir, "${UUID.randomUUID()}.${format.ext}")
        try {
            when (format) {
                ExportDocFormat.XLSX -> {
                    val sheets = tables.ifEmpty { listOf(fallbackSheetFromText(firstTitle, body)) }
                    writeXlsx(tmp, sheets)
                }
                ExportDocFormat.CSV -> {
                    val sheet = tables.firstOrNull() ?: fallbackSheetFromText(firstTitle, body)
                    writeCsv(tmp, sheet)
                }
                ExportDocFormat.DOCX -> writeDocx(tmp, firstTitle, body, tables)
                ExportDocFormat.MARKDOWN -> writeMarkdown(tmp, body)
                ExportDocFormat.TEXT -> writePlainText(tmp, body)
            }
            return publishGeneratedFile(
                context = context,
                attachmentStore = attachmentStore,
                tempFile = tmp,
                rawFileName = "$safeBase.${format.ext}",
                format = format,
                note = "从对话气泡本地导出",
            )
        } finally {
            tmp.delete()
        }
    }

    private fun fallbackSheetFromText(title: String, body: String): ExportSheetSpec {
        val lines = body.lines().map { it.trim() }.filter { it.isNotBlank() }
        val kvPairs = lines.mapNotNull { line ->
            val clean = line.removePrefix("- ").removePrefix("* ").removePrefix("• ").replace("**", "").trim()
            val idx = clean.indexOfFirst { it == '：' || it == ':' }
            if (idx in 1..24) clean.substring(0, idx).trim() to clean.substring(idx + 1).trim() else null
        }
        return if (kvPairs.size >= 3 && kvPairs.size * 2 >= lines.size) {
            ExportSheetSpec(title.ifBlank { "内容整理" }, listOf("项目", "内容"), kvPairs.map { listOf(it.first, it.second) })
        } else {
            ExportSheetSpec(title.ifBlank { "正文内容" }, listOf("序号", "内容"), lines.mapIndexed { i, l -> listOf("${i + 1}", l.replace("**", "")) })
        }
    }

    // ---------------------------------------------------------------- Quick Exporters (Awards & Timetable)

    fun exportAwardsWorkbook(
        context: Context,
        attachmentStore: AttachmentStore,
        personalStore: PersonalStore,
    ): PublishedExportFile {
        val awards = personalStore.listAwards().sortedByDescending { it.date }
        val facts = personalStore.confirmedFacts()
        require(awards.isNotEmpty() || facts.isNotEmpty()) { "暂无已确认的获奖或个人资料可导出" }
        val sheets = ArrayList<ExportSheetSpec>()
        if (awards.isNotEmpty()) {
            val rows = awards.mapIndexed { idx, a ->
                val evidence = a.evidenceIds.mapNotNull { id -> runCatching { attachmentStore.get(id).name }.getOrNull() }.joinToString("、")
                val desc = Regex("^- 补充说明：(.+)$", RegexOption.MULTILINE).find(a.content)?.groupValues?.get(1)?.trim().orEmpty()
                listOf("${idx + 1}", a.title, a.level, a.date, a.issuer, a.recipient.ifBlank { facts["姓名"].orEmpty() }, desc, evidence)
            }
            sheets += ExportSheetSpec(
                name = "获奖与荣誉汇总",
                headers = listOf("序号", "奖项名称", "获奖级别", "获奖日期", "颁发单位", "获奖人", "补充说明", "佐证文件"),
                rows = rows,
            )
        }
        if (facts.isNotEmpty()) {
            sheets += ExportSheetSpec(
                name = "个人基本信息",
                headers = listOf("字段", "已确认内容"),
                rows = facts.entries.map { listOf(it.key, it.value) },
            )
        }
        val dir = File(context.cacheDir, "doc-exports").apply { mkdirs() }
        val tmp = File(dir, "${UUID.randomUUID()}.xlsx")
        try {
            writeXlsx(tmp, sheets)
            return publishGeneratedFile(
                context = context,
                attachmentStore = attachmentStore,
                tempFile = tmp,
                rawFileName = "获奖与个人资料汇总.xlsx",
                format = ExportDocFormat.XLSX,
                note = "已确认获奖 ${awards.size} 项",
            )
        } finally { tmp.delete() }
    }

    fun exportTimetableWorkbook(
        context: Context,
        attachmentStore: AttachmentStore,
        config: TimetableConfig,
        selectedWeek: Int,
    ): PublishedExportFile {
        require(config.courses.isNotEmpty()) { "课表为空，暂无法导出" }
        val slots = config.timeSlots.ifEmpty { defaultTimetableTimeSlots() }.associateBy { it.node }
        val week = selectedWeek.coerceIn(1, config.maxWeek.coerceAtLeast(1))
        val gridHeaders = listOf("节次 / 时间", "周一", "周二", "周三", "周四", "周五", "周六", "周日")
        val gridRows = (1..maxOf(config.maxNodes.coerceIn(8, 16), config.courses.maxOfOrNull { it.endNode } ?: 8)).map { node ->
            val slot = slots[node]
            val slotLabel = if (slot != null) "第${node}节\n${slot.startTime}-${slot.endTime}" else "第${node}节"
            val dayCells = (1..7).map { dow ->
                config.courses
                    .filter { it.dayOfWeek == dow && node in it.startNode..it.endNode && it.matchesWeek(week) }
                    .joinToString("\n") { c ->
                        buildString {
                            append(c.name)
                            if (c.room.isNotBlank()) append(" @").append(c.room)
                            if (c.teacher.isNotBlank()) append(" (").append(c.teacher).append(")")
                        }
                    }
            }
            listOf(slotLabel) + dayCells
        }
        val hm = DateTimeFormatter.ofPattern("HH:mm")
        val detailRows = config.courses
            .sortedWith(compareBy<TimetableCourseEntry>({ it.dayOfWeek }, { it.startNode }, { it.name }))
            .map { c ->
                val (st, et) = TimetableCalculator.resolveTimes(config, c.startNode, c.step)
                val weekRange = if (c.customWeeks.isNotEmpty()) c.customWeeks.joinToString(",") + "周" else "${c.startWeek}-${c.endWeek}周"
                listOf(
                    c.name,
                    weekdayLabelCn(c.dayOfWeek),
                    "第${c.startNode}-${c.endNode}节",
                    "${st.format(hm)}-${et.format(hm)}",
                    weekRange,
                    c.weekTypeLabel(),
                    c.room,
                    c.teacher,
                    c.note,
                )
            }
        val sheets = listOf(
            ExportSheetSpec("第${week}周课表网格", gridHeaders, gridRows),
            ExportSheetSpec("全部课程明细", listOf("课程名称", "星期", "节次", "上课时间", "周次", "单双周", "教室", "任课教师", "备注"), detailRows),
        )
        val dir = File(context.cacheDir, "doc-exports").apply { mkdirs() }
        val tmp = File(dir, "${UUID.randomUUID()}.xlsx")
        val safeTerm = sanitizeBaseName(config.termName.ifBlank { "我的课程表" })
        try {
            writeXlsx(tmp, sheets)
            return publishGeneratedFile(
                context = context,
                attachmentStore = attachmentStore,
                tempFile = tmp,
                rawFileName = "${safeTerm}_课程表.xlsx",
                format = ExportDocFormat.XLSX,
                note = "共 ${config.courses.size} 条课程安排",
            )
        } finally { tmp.delete() }
    }

    // ---------------------------------------------------------------- Dual Publisher

    fun publishGeneratedFile(
        context: Context,
        attachmentStore: AttachmentStore,
        tempFile: File,
        rawFileName: String,
        format: ExportDocFormat,
        note: String = "助理生成",
        source: String = "助理生成",
    ): PublishedExportFile {
        val base = AssistantFilesManager.sanitizeName(rawFileName).let { name ->
            if (name.endsWith(".${format.ext}", ignoreCase = true)) name else "$name.${format.ext}"
        }
        val bytes = tempFile.readBytes()
        val record = AssistantFilesManager.saveFile(
            context = context,
            rawName = base,
            bytes = bytes,
            mimeType = format.mime,
            source = source,
            note = note,
            mirrorToPublicDownloads = true,
        )
        val asset = attachmentStore.importFile(record.file, record.name, format.mime)
        return PublishedExportFile(asset = asset, record = record)
    }

    // ---------------------------------------------------------------- Model JSON Spec Decoder & Builder

    fun decodeAndWriteGeneration(
        context: Context,
        attachmentStore: AttachmentStore,
        rawJson: String,
        requestedFormat: ExportDocFormat,
    ): Pair<String, PublishedExportFile> {
        val cleaned = rawJson.trim()
            .let { text ->
                Regex("\\A```(?:json)?[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n```\\z", RegexOption.IGNORE_CASE)
                    .matchEntire(text)?.groupValues?.get(1) ?: text
            }
        val root = runCatching { Json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()
        val format = root?.str("format")?.let { ExportDocFormat.fromWire(it) } ?: requestedFormat
        val rawName = root?.str("file_name").orEmpty().ifBlank {
            "助理文档_${LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMdd_HHmm"))}"
        }
        val baseName = sanitizeBaseName(rawName.substringBeforeLast('.'))
        val title = root?.str("title").orEmpty().ifBlank { baseName }
        val markdown = root?.str("markdown").orEmpty()
        val sheets = (root?.get("sheets") as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name").ifBlank { "Sheet1" }
            val headers = (obj["headers"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
            val rows = (obj["rows"] as? JsonArray).orEmpty().mapNotNull { rowEl ->
                (rowEl as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
            }
            if (headers.isEmpty() && rows.isEmpty()) null else ExportSheetSpec(name, headers, rows)
        }
        val fallbackMarkdown = if (markdown.isNotBlank()) markdown else if (root == null) rawJson else buildString {
            append("# ").append(title).append("\n\n")
            sheets.forEach { s ->
                append("## ").append(s.name).append("\n\n")
                if (s.headers.isNotEmpty()) {
                    append("| ").append(s.headers.joinToString(" | ")).append(" |\n")
                    append("| ").append(List(s.headers.size) { "---" }.joinToString(" | ")).append(" |\n")
                }
                s.rows.forEach { r -> append("| ").append(r.joinToString(" | ")).append(" |\n") }
                append('\n')
            }
        }

        val dir = File(context.cacheDir, "doc-exports").apply { mkdirs() }
        val tmp = File(dir, "${UUID.randomUUID()}.${format.ext}")
        try {
            when (format) {
                ExportDocFormat.XLSX -> {
                    val effective = sheets.ifEmpty { extractMarkdownTables(fallbackMarkdown) }
                        .ifEmpty { listOf(fallbackSheetFromText(title, fallbackMarkdown)) }
                    writeXlsx(tmp, effective)
                }
                ExportDocFormat.CSV -> {
                    val effective = sheets.firstOrNull()
                        ?: extractMarkdownTables(fallbackMarkdown).firstOrNull()
                        ?: fallbackSheetFromText(title, fallbackMarkdown)
                    writeCsv(tmp, effective)
                }
                ExportDocFormat.DOCX -> writeDocx(tmp, title, fallbackMarkdown, sheets)
                ExportDocFormat.MARKDOWN -> writeMarkdown(tmp, fallbackMarkdown)
                ExportDocFormat.TEXT -> writePlainText(tmp, fallbackMarkdown)
            }
            val published = publishGeneratedFile(
                context = context,
                attachmentStore = attachmentStore,
                tempFile = tmp,
                rawFileName = "$baseName.${format.ext}",
                format = format,
                note = title,
            )
            val reply = root?.str("reply").orEmpty().trim().ifBlank {
                "已为你生成「${published.asset.name}」，并已保存至助理文件夹与手机「Download/PersonalAssistant」目录；点击下方文件卡片即可预览、直接转发微信/QQ 或用 WPS 打开。"
            }
            return reply to published
        } finally {
            tmp.delete()
        }
    }

    // ---------------------------------------------------------------- Style-Preserving XLSX Template Filler

    fun inspectAndFillXlsx(
        input: File,
        output: File,
        facts: Map<String, String>,
        awards: List<AwardRecord>,
        resolveFactKey: (String, Set<String>) -> String?,
        isAwardLabel: (String) -> Boolean,
        isEvidenceLabel: (String) -> Boolean,
        evidenceNamesFor: (AwardRecord) -> String,
        modelAssignments: (suspend (List<DocxFormField>) -> Map<String, String>)? = null,
    ): FormFillOutcome {
        require(input.isFile) { "Excel 原文件不存在" }
        require(input.canonicalFile != output.canonicalFile) { "填写结果必须保存为新副本" }
        val sharedStrings = ZipFile(input).use { zip ->
            val paths = readWorkbookSheetPaths(zip)
            val shared = readSharedStrings(zip)
            paths to shared
        }
        val sheetPaths = sharedStrings.first
        val shared = sharedStrings.second
        if (sheetPaths.isEmpty()) throw AttachmentException("Excel 中没有可填写的工作表")

        val filledLabels = LinkedHashSet<String>()
        val missingLabels = LinkedHashSet<String>()
        val updatedSheets = LinkedHashMap<String, ByteArray>()
        val unresolvedKvFields = ArrayList<DocxFormField>()
        val kvTargetMap = HashMap<String, KvTarget>()
        val sheetDocs = LinkedHashMap<String, Document>()

        ZipFile(input).use { zip ->
            sheetPaths.forEachIndexed { sIdx, (sheetName, entryPath) ->
                val entry = zip.getEntry(entryPath) ?: return@forEachIndexed
                val doc = parseDom(zip.getInputStream(entry))
                sheetDocs[entryPath] = doc
                val grid = readDomGrid(doc, shared)

                var touched = false
                // Mode A: multi-column header table
                val headerCandidate = detectHeaderTableRow(grid, facts.keys, resolveFactKey)
                if (headerCandidate != null) {
                    val (headerRowNum, colRoles) = headerCandidate
                    val nextRowValues = grid[headerRowNum + 1].orEmpty()
                    val rowBelowEmpty = nextRowValues.all { (col, text) ->
                        val role = colRoles[col]
                        isBlankXlsxTarget(text) || role == TableColRole.INDEX
                    }
                    if (rowBelowEmpty && colRoles.isNotEmpty()) {
                        val hasAwardCols = colRoles.values.any { it.isAwardRole }
                        val rowsToWrite = if (hasAwardCols && awards.isNotEmpty()) awards.sortedByDescending { it.date }.size else 1
                        val startTargetRow = headerRowNum + 1
                        val templateStyles = readRowCellStyles(doc, startTargetRow)
                        for (offset in 0 until rowsToWrite) {
                            val rowNum = startTargetRow + offset
                            val existingRowValues = grid[rowNum].orEmpty()
                            val canWriteRow = offset == 0 || existingRowValues.values.all { isBlankXlsxTarget(it) || it.matches(Regex("\\d+")) }
                            if (!canWriteRow) break
                            val award = if (hasAwardCols) awards.sortedByDescending { it.date }.getOrNull(offset) else null
                            colRoles.forEach { (col, role) ->
                                val rawHeader = grid[headerRowNum]?.get(col).orEmpty().trim()
                                val value = resolveTableCellValue(role, rawHeader, offset + 1, award, facts, resolveFactKey, evidenceNamesFor)
                                if (!value.isNullOrBlank()) {
                                    writeCellInDom(doc, rowNum, col, value, templateStyles[col])
                                    filledLabels += "$sheetName·$rawHeader"
                                    touched = true
                                } else {
                                    missingLabels += "$sheetName·$rawHeader"
                                }
                            }
                        }
                    }
                }

                // Mode B: adjacent Key-Value grid pairs
                val skipHeaderRow = headerCandidate?.first
                grid.forEach { (rowNum, colsMap) ->
                    if (skipHeaderRow != null && rowNum >= skipHeaderRow && touched) return@forEach
                    val sortedCols = colsMap.keys.sorted()
                    for (c in sortedCols) {
                        val labelRaw = colsMap[c].orEmpty()
                        val label = cleanFieldLabel(labelRaw)
                        if (label.length !in 1..32 || label.matches(Regex("\\d+"))) continue
                        val targetCol = c + 1
                        val existingRight = colsMap[targetCol].orEmpty()
                        if (!isBlankXlsxTarget(existingRight)) continue
                        // Do not treat adjacent headers as key-value if there's another label header pattern
                        val factKey = resolveFactKey(label, facts.keys)
                        val directValue = when {
                            factKey != null -> facts[factKey]
                            isEvidenceLabel(label) -> if (awards.isNotEmpty()) awards.mapNotNull { evidenceNamesFor(it).takeIf(String::isNotBlank) }.distinct().joinToString("；") else ""
                            isAwardLabel(label) -> if (awards.isNotEmpty()) awards.sortedByDescending { it.date }.joinToString("\n") {
                                listOf(it.date, it.level, it.title, it.issuer).filter { p -> p.isNotBlank() }.joinToString("｜")
                            } else ""
                            else -> null
                        }
                        if (!directValue.isNullOrBlank()) {
                            writeCellInDom(doc, rowNum, targetCol, directValue, null)
                            filledLabels += label
                            touched = true
                        } else if (factKey == null && !isAwardLabel(label) && !isEvidenceLabel(label)) {
                            val fid = "xlsx:$sIdx:$rowNum:$targetCol"
                            unresolvedKvFields += DocxFormField(fid, label, "$sheetName 第${rowNum}行")
                            kvTargetMap[fid] = KvTarget(entryPath, rowNum, targetCol, label)
                        } else {
                            missingLabels += label
                        }
                    }
                }
                if (touched) updatedSheets[entryPath] = serializeDom(doc)
            }
        }

        if (unresolvedKvFields.isNotEmpty() && modelAssignments != null) {
            val mapped = kotlinx.coroutines.runBlocking { modelAssignments(unresolvedKvFields) }
            mapped.forEach { (fid, value) ->
                val target = kvTargetMap[fid] ?: return@forEach
                val doc = sheetDocs[target.entryPath] ?: return@forEach
                if (value.isNotBlank()) {
                    writeCellInDom(doc, target.rowNum, target.col, value, null)
                    filledLabels += target.label
                    missingLabels.remove(target.label)
                    updatedSheets[target.entryPath] = serializeDom(doc)
                } else {
                    missingLabels += target.label
                }
            }
        } else {
            kvTargetMap.values.forEach { missingLabels += it.label }
        }

        if (updatedSheets.isEmpty()) {
            throw AttachmentException("未在 Excel 中识别到可填写的空白表头行或「字段名 + 右侧空白格」；原文件未修改。")
        }

        val parent = output.canonicalFile.parentFile ?: throw AttachmentException("无法确定 Excel 输出目录")
        if (!parent.mkdirs() && !parent.isDirectory) throw AttachmentException("无法创建 Excel 输出目录")
        val tmp = File(parent, ".${output.name}.tmp")
        try {
            ZipFile(input).use { source ->
                ZipOutputStream(FileOutputStream(tmp)).use { target ->
                    val entries = source.entries()
                    while (entries.hasMoreElements()) {
                        val old = entries.nextElement()
                        val entry = ZipEntry(old.name)
                        if (old.time >= 0) entry.time = old.time
                        target.putNextEntry(entry)
                        if (!old.isDirectory) {
                            val replacement = updatedSheets[old.name]
                            if (replacement != null) target.write(replacement)
                            else source.getInputStream(old).use { it.copyTo(target) }
                        }
                        target.closeEntry()
                    }
                }
            }
            if (output.exists()) output.delete()
            if (!tmp.renameTo(output)) throw AttachmentException("Excel 副本发布失败")
            DocumentFormatSupport.extract(AttachmentKind.SHEET, output, output.parentFile ?: input.parentFile!!)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return FormFillOutcome(filled = filledLabels.toList(), missing = missingLabels.filterNot { it in filledLabels }.distinct())
    }

    private data class KvTarget(val entryPath: String, val rowNum: Int, val col: Int, val label: String)

    private enum class TableColRole(val isAwardRole: Boolean = false) {
        INDEX(false),
        FACT(false),
        AWARD_TITLE(true),
        AWARD_LEVEL(true),
        AWARD_DATE(true),
        AWARD_ISSUER(true),
        AWARD_RECIPIENT(true),
        AWARD_DESC(true),
        EVIDENCE(true),
    }

    private fun detectHeaderTableRow(
        grid: Map<Int, Map<Int, String>>,
        factKeys: Set<String>,
        resolveFactKey: (String, Set<String>) -> String?,
    ): Pair<Int, Map<Int, TableColRole>>? {
        for (rowNum in 1..12) {
            val cols = grid[rowNum] ?: continue
            val nonBlankCount = cols.values.count { it.isNotBlank() }
            if (nonBlankCount < 3) continue
            val roles = LinkedHashMap<Int, TableColRole>()
            cols.forEach { (col, text) ->
                val clean = cleanFieldLabel(text)
                if (clean.isBlank() || clean.length > 24) return@forEach
                classifyTableCol(clean, factKeys, resolveFactKey)?.let { roles[col] = it }
            }
            val matchedMeaningful = roles.values.count { it != TableColRole.INDEX }
            if (matchedMeaningful >= 2) return rowNum to roles
        }
        return null
    }

    private fun classifyTableCol(
        label: String,
        factKeys: Set<String>,
        resolveFactKey: (String, Set<String>) -> String?,
    ): TableColRole? {
        val lower = label.lowercase()
        return when {
            lower in setOf("序号", "编号", "no", "id") -> TableColRole.INDEX
            Regex("佐证|证明材料|附件").containsMatchIn(lower) -> TableColRole.EVIDENCE
            Regex("奖项|获奖名称|竞赛名称|赛事名称|荣誉名称|成果名称|项目名称").containsMatchIn(lower) -> TableColRole.AWARD_TITLE
            Regex("获奖等级|奖项级别|等级|级别|名次|奖项等次").containsMatchIn(lower) -> TableColRole.AWARD_LEVEL
            Regex("获奖时间|获奖日期|获批时间|时间|日期|年度|年份").containsMatchIn(lower) -> TableColRole.AWARD_DATE
            Regex("颁发单位|主办单位|授奖单位|授予单位|主办方").containsMatchIn(lower) -> TableColRole.AWARD_ISSUER
            Regex("获奖人|参赛人员|队员|负责人").containsMatchIn(lower) -> TableColRole.AWARD_RECIPIENT
            Regex("备注|说明|补充|作品名称|赛道").containsMatchIn(lower) -> TableColRole.AWARD_DESC
            resolveFactKey(label, factKeys) != null -> TableColRole.FACT
            else -> null
        }
    }

    private fun resolveTableCellValue(
        role: TableColRole,
        rawHeader: String,
        indexOneBased: Int,
        award: AwardRecord?,
        facts: Map<String, String>,
        resolveFactKey: (String, Set<String>) -> String?,
        evidenceNamesFor: (AwardRecord) -> String,
    ): String? = when (role) {
        TableColRole.INDEX -> indexOneBased.toString()
        TableColRole.FACT -> resolveFactKey(cleanFieldLabel(rawHeader), facts.keys)?.let { facts[it] }
        TableColRole.AWARD_TITLE -> award?.title
        TableColRole.AWARD_LEVEL -> award?.level
        TableColRole.AWARD_DATE -> award?.date
        TableColRole.AWARD_ISSUER -> award?.issuer
        TableColRole.AWARD_RECIPIENT -> award?.recipient?.ifBlank { facts["姓名"].orEmpty() }
        TableColRole.AWARD_DESC -> award?.let { a ->
            Regex("^- 补充说明：(.+)$", RegexOption.MULTILINE).find(a.content)?.groupValues?.get(1)?.trim().orEmpty()
        }
        TableColRole.EVIDENCE -> award?.let { evidenceNamesFor(it) }
    }

    private fun readWorkbookSheetPaths(zip: ZipFile): List<Pair<String, String>> {
        val workbook = zip.getEntry("xl/workbook.xml") ?: return emptyList()
        val sheetNames = ArrayList<Pair<String, String>>()
        pullParse(zip.getInputStream(workbook)) { p ->
            if (p.eventType == XmlPullParser.START_TAG && (p.name ?: "").substringAfter(':') == "sheet") {
                val name = p.getAttributeValue(null, "name").orEmpty()
                var rid = ""
                for (i in 0 until p.attributeCount) if (p.getAttributeName(i).substringAfter(':') == "id") rid = p.getAttributeValue(i)
                sheetNames += name to rid
            }
        }
        val rels = HashMap<String, String>()
        zip.getEntry("xl/_rels/workbook.xml.rels")?.let { entry ->
            pullParse(zip.getInputStream(entry)) { p ->
                if (p.eventType == XmlPullParser.START_TAG && (p.name ?: "").substringAfter(':') == "Relationship") {
                    rels[p.getAttributeValue(null, "Id").orEmpty()] = p.getAttributeValue(null, "Target").orEmpty()
                }
            }
        }
        return sheetNames.mapIndexed { idx, (name, rid) ->
            val target = rels[rid]
            val path = when {
                target == null -> "xl/worksheets/sheet${idx + 1}.xml"
                target.startsWith("/") -> target.trimStart('/')
                else -> "xl/$target"
            }
            name.ifBlank { "Sheet${idx + 1}" } to path
        }
    }

    private fun readSharedStrings(zip: ZipFile): List<String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var inSi = false
        var inT = false
        var phonetic = 0
        pullParse(zip.getInputStream(entry)) { p ->
            when (p.eventType) {
                XmlPullParser.START_TAG -> when ((p.name ?: "").substringAfter(':')) {
                    "si" -> { inSi = true; sb.setLength(0) }
                    "rPh" -> phonetic++
                    "t" -> inT = true
                }
                XmlPullParser.TEXT -> if (inSi && inT && phonetic == 0) sb.append(p.text)
                XmlPullParser.END_TAG -> when ((p.name ?: "").substringAfter(':')) {
                    "t" -> inT = false
                    "rPh" -> phonetic--
                    "si" -> { out += sb.toString(); inSi = false }
                }
            }
        }
        return out
    }

    private fun readDomGrid(doc: Document, shared: List<String>): Map<Int, Map<Int, String>> {
        val out = LinkedHashMap<Int, MutableMap<Int, String>>()
        val rows = doc.getElementsByTagNameNS(NS_SS, "row")
        for (i in 0 until rows.length) {
            val rowEl = rows.item(i) as? Element ?: continue
            val rowNum = rowEl.getAttribute("r").toIntOrNull() ?: (i + 1)
            val cols = LinkedHashMap<Int, String>()
            val cells = rowEl.childElements(NS_SS, "c")
            cells.forEachIndexed { idx, cellEl ->
                val ref = cellEl.getAttribute("r")
                val colIdx = parseColumnIndex(ref) ?: idx
                val type = cellEl.getAttribute("t")
                val v = cellEl.childElements(NS_SS, "v").firstOrNull()?.textContent.orEmpty().trim()
                val inline = cellEl.childElements(NS_SS, "is").firstOrNull()?.let { collectNsText(it, NS_SS, "t") }.orEmpty()
                val value = when (type) {
                    "s" -> shared.getOrNull(v.toIntOrNull() ?: -1).orEmpty()
                    "inlineStr" -> inline
                    else -> v.ifEmpty { inline }
                }
                cols[colIdx] = value.trim()
            }
            out[rowNum] = cols
        }
        return out
    }

    private fun readRowCellStyles(doc: Document, rowNum: Int): Map<Int, String> {
        val rowEl = findRowElement(doc, rowNum) ?: return emptyMap()
        val map = HashMap<Int, String>()
        rowEl.childElements(NS_SS, "c").forEachIndexed { idx, cellEl ->
            val col = parseColumnIndex(cellEl.getAttribute("r")) ?: idx
            val style = cellEl.getAttribute("s")
            if (style.isNotBlank()) map[col] = style
        }
        return map
    }

    private fun writeCellInDom(doc: Document, rowNum: Int, colIndex: Int, value: String, fallbackStyle: String?) {
        val sheetData = doc.getElementsByTagNameNS(NS_SS, "sheetData").item(0) as? Element
            ?: throw AttachmentException("Excel 工作表缺少 sheetData")
        val rowEl = findOrCreateRowElement(doc, sheetData, rowNum)
        val ref = "${columnLetters(colIndex)}$rowNum"
        val cells = rowEl.childElements(NS_SS, "c")
        val existing = cells.firstOrNull { (parseColumnIndex(it.getAttribute("r")) ?: -1) == colIndex }
        val cellEl = if (existing != null) {
            existing
        } else {
            val created = doc.createElementNS(NS_SS, "c").apply { setAttribute("r", ref) }
            val next = cells.firstOrNull { (parseColumnIndex(it.getAttribute("r")) ?: Int.MAX_VALUE) > colIndex }
            if (next != null) rowEl.insertBefore(created, next) else rowEl.appendChild(created)
            created
        }
        if (cellEl.getAttribute("s").isBlank() && !fallbackStyle.isNullOrBlank()) {
            cellEl.setAttribute("s", fallbackStyle)
        }
        while (cellEl.firstChild != null) cellEl.removeChild(cellEl.firstChild)
        cellEl.setAttribute("t", "inlineStr")
        val isEl = doc.createElementNS(NS_SS, "is")
        val tEl = doc.createElementNS(NS_SS, "t")
        tEl.setAttributeNS(NS_XML, "xml:space", "preserve")
        tEl.appendChild(doc.createTextNode(cleanXmlText(value)))
        isEl.appendChild(tEl)
        cellEl.appendChild(isEl)
    }

    private fun findRowElement(doc: Document, rowNum: Int): Element? {
        val sheetData = doc.getElementsByTagNameNS(NS_SS, "sheetData").item(0) as? Element ?: return null
        return sheetData.childElements(NS_SS, "row").firstOrNull { it.getAttribute("r").toIntOrNull() == rowNum }
    }

    private fun findOrCreateRowElement(doc: Document, sheetData: Element, rowNum: Int): Element {
        val rows = sheetData.childElements(NS_SS, "row")
        rows.firstOrNull { it.getAttribute("r").toIntOrNull() == rowNum }?.let { return it }
        val created = doc.createElementNS(NS_SS, "row").apply { setAttribute("r", rowNum.toString()) }
        val next = rows.firstOrNull { (it.getAttribute("r").toIntOrNull() ?: Int.MAX_VALUE) > rowNum }
        if (next != null) sheetData.insertBefore(created, next) else sheetData.appendChild(created)
        return created
    }

    private fun parseColumnIndex(ref: String): Int? {
        var result = 0
        var any = false
        for (ch in ref) {
            if (ch in 'A'..'Z') { result = result * 26 + (ch - 'A' + 1); any = true }
            else if (ch in 'a'..'z') { result = result * 26 + (ch - 'a' + 1); any = true }
            else break
        }
        return if (any) result - 1 else null
    }

    private fun Element.childElements(namespace: String, localName: String): List<Element> {
        val out = ArrayList<Element>()
        for (i in 0 until childNodes.length) {
            val child = childNodes.item(i) as? Element ?: continue
            if (child.namespaceURI == namespace && child.localName == localName) out += child
        }
        return out
    }

    private fun collectNsText(element: Element, namespace: String, localName: String): String {
        val list = element.getElementsByTagNameNS(namespace, localName)
        return buildString { for (i in 0 until list.length) append(list.item(i).textContent) }
    }

    private fun parseDom(input: InputStream): Document = input.use { stream ->
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setExpandEntityReferences(false) }
        }
        factory.newDocumentBuilder().parse(stream)
    }

    private fun serializeDom(doc: Document): ByteArray {
        val out = ByteArrayOutputStream()
        val transformer = TransformerFactory.newInstance().newTransformer()
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
        transformer.setOutputProperty(OutputKeys.STANDALONE, "yes")
        transformer.transform(DOMSource(doc), StreamResult(out))
        return out.toByteArray()
    }

    private fun pullParse(input: InputStream, handle: (XmlPullParser) -> Unit) {
        input.use { stream ->
            val parser = Xml.newPullParser()
            parser.setInput(stream, null)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                handle(parser)
                event = parser.next()
            }
        }
    }

    private fun cleanFieldLabel(value: String): String = value.replace(Regex("[\\s_　]+"), "")
        .removeSuffix("：").removeSuffix(":").trim()

    private fun isBlankXlsxTarget(value: String): Boolean {
        val clean = value.trim()
        return clean.isEmpty() || clean.matches(Regex("[_\\s　…]+")) ||
            clean.removeSurrounding("（", "）").removeSurrounding("(", ")").trim() in setOf("填写", "请填写", "待填写", "填")
    }

    // ---------------------------------------------------------------- generic helpers

    private fun writeZipEntry(zip: ZipOutputStream, path: String, content: String) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun sanitizeBaseName(raw: String): String =
        raw.replace(Regex("[<>:\"/\\\\|?*\\p{Cntrl}]+"), "_").trim().trim('.').take(60).ifBlank { "助理文档" }

    private fun cleanXmlText(value: String): String = buildString(value.length) {
        for (ch in value) {
            val code = ch.code
            if (code == 0x9 || code == 0xA || code == 0xD || (code in 0x20..0xD7FF) || (code in 0xE000..0xFFFD)) {
                append(ch)
            }
        }
    }

    private fun xmlEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
}
