package ai.pa.android.local

import android.content.Context
import android.util.Xml
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.math.BigDecimal
import java.math.MathContext
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.floor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.xmlpull.v1.XmlPullParser

internal data class ExtractedDocument(
    val sections: List<AttachmentSection>,
    val detail: String,
    val pageCount: Int = 0,
)

/**
 * Dependency-free readers for common study/office/dev formats: XLSX, CSV/TSV, PPTX, HTML, JSON/XML/YAML/code,
 * EPUB, RTF and ZIP. Every parser is bounded (entry sizes, rows, characters) and never executes document content.
 */
internal object DocumentFormatSupport {
    const val MAX_TOTAL_CHARS = 600_000
    const val MAX_PREVIEW_BYTES = 20L * 1024 * 1024
    const val UNSUPPORTED_MESSAGE =
        "不支持该文件格式。可读取：图片（JPG/PNG/WebP/GIF/BMP/HEIC）、PDF、Word（DOCX）、Excel（XLSX/CSV/TSV）、PPT（PPTX）、" +
            "网页（HTML）、JSON/XML/YAML/日志/代码、EPUB、RTF、ZIP、TXT、Markdown"

    private const val SHEET_ROW_CAP = 5000
    private const val SHEET_COL_CAP = 60
    private const val SHEET_COUNT_CAP = 20
    private const val SHEET_CHUNK_ROWS = 40
    private const val MAX_ENTRY_BYTES = 30L * 1024 * 1024
    private const val ZIP_MAX_FILES = 20
    private const val ZIP_TOTAL_BYTES = 15L * 1024 * 1024
    private const val ZIP_ENTRY_BYTES = 8L * 1024 * 1024
    private const val EPUB_CHAPTER_CAP = 150

    val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    val IMAGE_MIMES = setOf(
        "image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp", "image/x-ms-bmp", "image/heic", "image/heif",
    )

    private val webExt = setOf("html", "htm", "xhtml")
    private val codeExt = setOf(
        "json", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg", "properties", "env", "ics", "log", "sql",
        "py", "kt", "kts", "java", "js", "mjs", "ts", "tsx", "jsx", "c", "cpp", "cc", "h", "hpp", "cs", "go", "rs",
        "sh", "bat", "ps1", "css", "scss", "vue", "swift", "dart", "php", "rb", "lua", "gradle", "tex", "srt", "vtt",
    )
    private val officeExt = setOf("docx", "xlsx", "pptx", "epub", "rtf", "zip")
    private val zipReadable = setOf("docx", "xlsx", "pptx", "epub", "rtf", "txt", "md", "markdown", "csv", "tsv") + webExt + codeExt
    private val basicExt = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "pdf", "txt", "text", "md", "markdown", "docx")

    private const val XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    private const val PPTX_MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    fun kindForExtension(ext: String): AttachmentKind? = when {
        ext in setOf("xlsx", "csv", "tsv") -> AttachmentKind.SHEET
        ext == "pptx" -> AttachmentKind.SLIDES
        ext in webExt -> AttachmentKind.WEB
        ext == "epub" -> AttachmentKind.BOOK
        ext == "rtf" -> AttachmentKind.RTF
        ext == "zip" -> AttachmentKind.ARCHIVE
        ext in codeExt -> AttachmentKind.CODE
        else -> null
    }

    fun kindForMime(mime: String): AttachmentKind? = when {
        mime == XLSX_MIME || mime == "text/csv" || mime == "text/tab-separated-values" -> AttachmentKind.SHEET
        mime == PPTX_MIME -> AttachmentKind.SLIDES
        mime == "text/html" || mime == "application/xhtml+xml" -> AttachmentKind.WEB
        mime == "application/epub+zip" -> AttachmentKind.BOOK
        mime == "application/rtf" || mime == "text/rtf" -> AttachmentKind.RTF
        mime == "application/zip" || mime == "application/x-zip-compressed" -> AttachmentKind.ARCHIVE
        mime in setOf("application/json", "application/xml", "text/xml", "application/x-yaml", "text/yaml", "text/calendar") -> AttachmentKind.CODE
        mime.startsWith("text/") -> AttachmentKind.CODE
        else -> null
    }

    fun canonicalMime(kind: AttachmentKind, ext: String, reported: String): String = when(kind) {
        AttachmentKind.SHEET -> when(ext) { "csv" -> "text/csv"; "tsv" -> "text/tab-separated-values"; else -> XLSX_MIME }
        AttachmentKind.SLIDES -> PPTX_MIME
        AttachmentKind.WEB -> "text/html"
        AttachmentKind.BOOK -> "application/epub+zip"
        AttachmentKind.RTF -> "application/rtf"
        AttachmentKind.ARCHIVE -> "application/zip"
        AttachmentKind.CODE -> reported.lowercase().takeIf { it.startsWith("text/") || it.startsWith("application/") && it != "application/octet-stream" } ?: "text/plain"
        else -> reported.ifBlank { "application/octet-stream" }
    }

    /** True when the picker/share flow should offer this file for attachment import. */
    fun isSupportedName(name: String, mime: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        if(ext in basicExt || kindForExtension(ext) != null) return true
        val lower = mime.lowercase()
        return lower in IMAGE_MIMES || lower == "application/pdf" || kindForMime(lower) != null ||
            lower == "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    }

    /** Short badge for picker rows. */
    fun badge(name: String): String = when(val ext = name.substringAfterLast('.', "").lowercase()) {
        "pdf" -> "PDF"; "docx" -> "Word"; "md", "markdown" -> "MD"
        "xlsx" -> "Excel"; "csv", "tsv" -> "CSV"; "pptx" -> "PPT"
        "epub" -> "EPUB"; "rtf" -> "RTF"; "zip" -> "ZIP"
        in webExt -> "网页"
        in codeExt -> if(ext in setOf("json", "xml", "yaml", "yml", "toml", "ini", "log", "ics")) "数据" else "代码"
        else -> "TXT"
    }

    /** Readable by [previewExcerpt] without a model (everything except plain images). */
    fun isReadableName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("txt", "text", "md", "markdown", "docx", "csv", "tsv") || ext in officeExt ||
            ext in webExt || ext in codeExt
    }

    // ---------------------------------------------------------------- text decoding

    fun decodeText(bytes: ByteArray, label: String): String = decodeTextWithCharset(bytes, label).first

    /** UTF-8 first, then UTF-16 (BOM) and GB18030/GBK. Anything undecodable is rejected instead of guessed. */
    fun decodeTextWithCharset(bytes: ByteArray, label: String): Pair<String, String> {
        if(bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            strict(Charsets.UTF_8, bytes, 3)?.let { return it to "UTF-8" }
        }
        if(bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            strict(Charsets.UTF_16LE, bytes, 2)?.let { return it to "UTF-16" }
        }
        if(bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            strict(Charsets.UTF_16BE, bytes, 2)?.let { return it to "UTF-16" }
        }
        strict(Charsets.UTF_8, bytes, 0)?.let { return it to "UTF-8" }
        val gb = runCatching { Charset.forName("GB18030") }.getOrNull()
        if(gb != null) strict(gb, bytes, 0)?.takeIf { !looksBinary(it) }?.let { return it to "GBK/GB18030" }
        throw AttachmentException("$label 必须是有效的 UTF-8 文本（也兼容 GBK/GB18030、带 BOM 的 UTF-16）；当前文件编码无法识别")
    }

    fun decodeLenient(bytes: ByteArray): String = runCatching { decodeText(bytes, "文本") }.getOrElse { String(bytes, Charsets.UTF_8) }

    private fun strict(charset: Charset, bytes: ByteArray, offset: Int): String? = try {
        charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
    } catch(_: Exception) { null }

    private fun looksBinary(text: String): Boolean {
        if(text.isEmpty()) return false
        val sample = text.take(4000)
        val control = sample.count { it.code < 32 && it != '\n' && it != '\r' && it != '\t' }
        return control > sample.length / 50
    }

    // ---------------------------------------------------------------- dispatch

    fun extract(kind: AttachmentKind, file: File, tempDir: File): ExtractedDocument {
        val raw = when(kind) {
            AttachmentKind.SHEET -> if(isZipFile(file)) extractXlsx(file) else extractCsv(file, if(file.name.endsWith(".tsv", true)) '\t' else null)
            AttachmentKind.SLIDES -> extractPptx(file)
            AttachmentKind.WEB -> extractWeb(file)
            AttachmentKind.CODE -> extractCode(file)
            AttachmentKind.BOOK -> extractEpub(file)
            AttachmentKind.RTF -> extractRtf(file)
            AttachmentKind.ARCHIVE -> extractZip(file, tempDir)
            else -> throw AttachmentException("内部错误：该类型不走多格式解析")
        }
        return capSections(raw)
    }

    /** Extension-driven extraction used by ZIP entries and previews; null when the extension is not readable. */
    fun extractByExtension(ext: String, file: File, tempDir: File, allowZip: Boolean = false): ExtractedDocument? = when {
        ext == "docx" -> ExtractedDocument(DocxSupport.extractSections(file), "DOCX")
        ext == "xlsx" -> extractXlsx(file)
        ext == "csv" -> extractCsv(file, null)
        ext == "tsv" -> extractCsv(file, '\t')
        ext == "pptx" -> extractPptx(file)
        ext == "epub" -> extractEpub(file)
        ext == "rtf" -> extractRtf(file)
        ext in webExt -> extractWeb(file)
        ext in codeExt -> extractCode(file)
        ext in setOf("txt", "text", "md", "markdown") -> {
            val (text, enc) = decodeTextWithCharset(file.readBytes(), "文本")
            ExtractedDocument(lineSections(text), "$enc 文本")
        }
        ext == "zip" && allowZip -> extractZip(file, tempDir)
        else -> null
    }?.let { capSections(it) }

    private fun capSections(doc: ExtractedDocument): ExtractedDocument {
        var total = 0
        val kept = ArrayList<AttachmentSection>()
        for(section in doc.sections) {
            if(total >= MAX_TOTAL_CHARS) break
            kept += section
            total += section.text.length
        }
        if(kept.size == doc.sections.size) return doc
        return doc.copy(sections = kept, detail = doc.detail + "；内容过长，仅保留前 ${kept.size} 个区段")
    }

    private fun isZipFile(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(2)
            input.read(head) == 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        }
    }.getOrDefault(false)

    // ---------------------------------------------------------------- line sections

    fun lineSections(text: String, label: String = "", unit: String = ""): List<AttachmentSection> {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val result = mutableListOf<AttachmentSection>()
        var start = 1
        var endLine = 1
        var count = 0
        val current = StringBuilder()
        fun flush() {
            if(current.isNotBlank()) result += AttachmentSection(current.toString().trim(), firstLine = start, lastLine = endLine, unit = unit, label = label)
            current.clear()
        }
        lines.forEachIndexed { index, rawLine ->
            val pieces = if(rawLine.length > 3000) rawLine.chunked(3000) else listOf(rawLine)
            pieces.forEach { line ->
                if(current.isNotEmpty() && (count >= 80 || current.length + line.length + 1 > 6000)) {
                    flush(); start = index + 1; count = 0
                }
                current.append(line).append('\n'); count++; endLine = index + 1
            }
        }
        flush()
        return result
    }

    // ---------------------------------------------------------------- code / data / web

    private val prettyJson = Json { prettyPrint = true }

    private fun extractCode(file: File): ExtractedDocument {
        val (raw, encoding) = decodeTextWithCharset(file.readBytes(), "文本")
        val ext = file.name.substringAfterLast('.', "").lowercase()
        var text = raw
        var note = ""
        if(ext == "json" && raw.length <= 1_500_000) {
            runCatching {
                prettyJson.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(raw))
            }.getOrNull()?.let { text = it; note = "，JSON 已缩进格式化" }
        }
        val sections = lineSections(text)
        return ExtractedDocument(sections, "$encoding 文本/数据/代码$note；按行号定位，共 ${sections.size} 个区段")
    }

    private fun extractWeb(file: File): ExtractedDocument {
        val html = decodeText(file.readBytes(), "网页")
        val text = htmlToText(html)
        val sections = lineSections(text)
        return ExtractedDocument(sections, "网页正文（已去除脚本与样式）；按行号定位，共 ${sections.size} 个区段")
    }

    fun htmlToText(html: String): String {
        val title = Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)?.let { decodeEntities(it).trim() }.orEmpty()
        var s = html
        s = Regex("(?is)<!--.*?-->").replace(s, " ")
        s = Regex("(?is)<(script|style|noscript|svg|head)\\b.*?</\\1\\s*>").replace(s, " ")
        s = Regex("(?i)<br\\s*/?>").replace(s, "\n")
        s = Regex("(?i)</(p|div|li|tr|h[1-6]|section|article|table|ul|ol|blockquote|pre|header|footer|dd|dt|figcaption)\\s*>").replace(s, "\n")
        s = Regex("(?i)<(p|div|h[1-6]|ul|ol|table|blockquote|pre|section|article|li|tr)(\\s[^>]*)?>").replace(s, "\n")
        s = Regex("(?i)</t[dh]\\s*>").replace(s, " | ")
        s = Regex("(?s)<[^>]+>").replace(s, "")
        s = decodeEntities(s)
        val lines = ArrayList<String>()
        if(title.isNotBlank()) lines += "标题：$title"
        var blank = false
        s.lines().forEach { raw ->
            val line = raw.replace(Regex("[ \\t\\u00A0\\u3000]+"), " ").trim().replace(Regex("\\s*\\|$"), "").trim()
            if(line.isEmpty()) { blank = true }
            else { if(blank && lines.isNotEmpty()) lines += ""; blank = false; lines += line }
        }
        return lines.joinToString("\n")
    }

    private fun decodeEntities(s: String): String {
        if(!s.contains('&')) return s
        return Regex("&(#[xX][0-9a-fA-F]+|#\\d+|[a-zA-Z]+);").replace(s) { m ->
            val g = m.groupValues[1]
            val converted: String? = when {
                g.startsWith("#x") || g.startsWith("#X") -> g.substring(2).toIntOrNull(16)?.let { codePointString(it) }
                g.startsWith("#") -> g.substring(1).toIntOrNull()?.let { codePointString(it) }
                else -> when(g.lowercase()) {
                    "nbsp" -> " "; "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"
                    "ldquo" -> "\u201C"; "rdquo" -> "\u201D"; "lsquo" -> "\u2018"; "rsquo" -> "\u2019"
                    "hellip" -> "\u2026"; "mdash" -> "\u2014"; "ndash" -> "\u2013"; "middot" -> "\u00B7"
                    "copy" -> "\u00A9"; "times" -> "\u00D7"
                    else -> null
                }
            }
            converted ?: m.value
        }
    }

    private fun codePointString(cp: Int): String? =
        if(cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null

    // ---------------------------------------------------------------- tables (CSV / XLSX)

    private fun extractCsv(file: File, forcedDelimiter: Char?): ExtractedDocument {
        val text = decodeText(file.readBytes(), "CSV")
        val delimiter = forcedDelimiter ?: detectDelimiter(text)
        val (records, truncated) = parseCsv(text, delimiter, SHEET_ROW_CAP)
        val rows = records.mapIndexedNotNull { index, cells ->
            val trimmed = trimRow(cells)
            if(trimmed.isEmpty()) null else (index + 1) to trimmed.take(SHEET_COL_CAP)
        }
        if(rows.isEmpty()) return ExtractedDocument(emptyList(), "表格中没有可读取的内容")
        val columns = rows.maxOf { it.second.size }
        val sections = tableSections("", rows)
        return ExtractedDocument(sections, "表格（分隔符「${if(delimiter == '\t') "制表符" else delimiter.toString()}」）：${rows.size} 行 × $columns 列；" +
            "按「记录号」定位${if(truncated) "；仅读取前 $SHEET_ROW_CAP 行" else ""}")
    }

    private fun detectDelimiter(text: String): Char {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val counts = listOf(',', ';', '\t').associateWith { d -> first.count { it == d } }
        return counts.maxByOrNull { it.value }?.takeIf { it.value > 0 }?.key ?: ','
    }

    private fun parseCsv(text: String, delimiter: Char, rowCap: Int): Pair<List<List<String>>, Boolean> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while(i < text.length) {
            val ch = text[i]
            if(inQuotes) {
                if(ch == '"') {
                    if(i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ } else inQuotes = false
                } else cell.append(ch)
            } else if(ch == '"' && cell.isEmpty()) {
                inQuotes = true
            } else if(ch == delimiter) {
                row.add(cell.toString()); cell.setLength(0)
            } else if(ch == '\n') {
                row.add(cell.toString()); cell.setLength(0)
                rows.add(row); row = ArrayList()
                if(rows.size >= rowCap) return rows to true
            } else if(ch != '\r') {
                cell.append(ch)
            }
            i++
        }
        if(cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows to false
    }

    private fun trimRow(cells: List<String>): List<String> {
        var end = cells.size
        while(end > 0 && cells[end - 1].isBlank()) end--
        return cells.subList(0, end).map { it.trim() }
    }

    private fun tableSections(label: String, rows: List<Pair<Int, List<String>>>): List<AttachmentSection> {
        if(rows.isEmpty()) return emptyList()
        val width = rows.maxOf { it.second.size }.coerceAtLeast(1)
        fun cell(value: String) = value.replace("|", "\\|").replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim()
        fun line(cells: List<String>) = "| " + (0 until width).joinToString(" | ") { cell(cells.getOrElse(it) { "" }) } + " |"
        val headerCells = (0 until width).map { index -> rows.first().second.getOrElse(index) { "" }.ifBlank { "列${index + 1}" } }
        val head = line(headerCells) + "\n| " + List(width) { "---" }.joinToString(" | ") + " |"
        val body = rows.drop(1)
        if(body.isEmpty()) return listOf(AttachmentSection(head, firstLine = rows.first().first, lastLine = rows.first().first, unit = "行", label = label))
        val sections = ArrayList<AttachmentSection>()
        var index = 0
        var first = true
        while(index < body.size) {
            val builder = StringBuilder(head)
            var count = 0
            val startRow = if(first) rows.first().first else body[index].first
            var lastRow = startRow
            while(index < body.size && count < SHEET_CHUNK_ROWS && (count == 0 || builder.length < 5000)) {
                builder.append('\n').append(line(body[index].second))
                lastRow = body[index].first
                index++; count++
            }
            sections += AttachmentSection(builder.toString(), firstLine = startRow, lastLine = lastRow, unit = "行", label = label)
            first = false
        }
        return sections
    }

    private class SheetRef(val name: String, val path: String)

    private fun extractXlsx(file: File): ExtractedDocument = openOffice(file).use { zip ->
        val workbook = zip.getEntry("xl/workbook.xml") ?: throw AttachmentException("XLSX 结构无效：缺少 workbook.xml")
        val sheetNames = ArrayList<Pair<String, String>>()
        parse(zip.limited(workbook)) { p ->
            if(p.eventType == XmlPullParser.START_TAG && p.local() == "sheet") {
                val name = p.getAttributeValue(null, "name").orEmpty()
                var rid = ""
                for(i in 0 until p.attributeCount) if(p.getAttributeName(i).substringAfter(':') == "id") rid = p.getAttributeValue(i)
                sheetNames += name to rid
            }
        }
        val relations = HashMap<String, String>()
        zip.getEntry("xl/_rels/workbook.xml.rels")?.let { entry ->
            parse(zip.limited(entry)) { p ->
                if(p.eventType == XmlPullParser.START_TAG && p.local() == "Relationship") {
                    relations[p.getAttributeValue(null, "Id").orEmpty()] = p.getAttributeValue(null, "Target").orEmpty()
                }
            }
        }
        val refs = sheetNames.mapIndexed { index, (name, rid) ->
            val target = relations[rid]
            val path = when {
                target == null -> "xl/worksheets/sheet${index + 1}.xml"
                target.startsWith("/") -> normalizePath(target.trimStart('/'))
                else -> normalizePath("xl/$target")
            }
            SheetRef(name.ifBlank { "Sheet${index + 1}" }, path)
        }
        if(refs.isEmpty()) throw AttachmentException("XLSX 中没有工作表")
        val shared = readSharedStrings(zip)
        val dateStyles = readDateStyles(zip)
        val sections = ArrayList<AttachmentSection>()
        var withContent = 0
        var truncatedSheets = 0
        refs.take(SHEET_COUNT_CAP).forEach { ref ->
            val entry = zip.getEntry(ref.path) ?: return@forEach
            val (rows, truncated) = readSheet(zip.limited(entry), shared, dateStyles)
            if(rows.isNotEmpty()) {
                withContent++
                if(truncated) truncatedSheets++
                sections += tableSections("工作表 ${ref.name}", rows)
            }
        }
        val extraSheets = if(refs.size > SHEET_COUNT_CAP) "；仅读取前 $SHEET_COUNT_CAP 个工作表" else ""
        val truncatedNote = if(truncatedSheets > 0) "；$truncatedSheets 个工作表仅读取前 $SHEET_ROW_CAP 行" else ""
        ExtractedDocument(sections, "XLSX 共 ${refs.size} 个工作表，$withContent 个有内容；已转为 Markdown 表格，按「工作表 + 行号」定位（公式取缓存结果）$extraSheets$truncatedNote")
    }

    private fun readSharedStrings(zip: ZipFile): List<String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var inSi = false
        var inT = false
        var phonetic = 0
        parse(zip.limited(entry)) { p ->
            when(p.eventType) {
                XmlPullParser.START_TAG -> when(p.local()) {
                    "si" -> { inSi = true; sb.setLength(0) }
                    "rPh" -> phonetic++
                    "t" -> inT = true
                }
                XmlPullParser.TEXT -> if(inSi && inT && phonetic == 0) sb.append(p.text)
                XmlPullParser.END_TAG -> when(p.local()) {
                    "t" -> inT = false
                    "rPh" -> phonetic--
                    "si" -> { out += sb.toString(); inSi = false }
                }
            }
        }
        return out
    }

    private fun readDateStyles(zip: ZipFile): Set<Int> {
        val entry = zip.getEntry("xl/styles.xml") ?: return emptySet()
        val custom = HashMap<Int, String>()
        val dates = HashSet<Int>()
        var inXfs = false
        var xfIndex = 0
        runCatching {
            parse(zip.limited(entry)) { p ->
                when(p.eventType) {
                    XmlPullParser.START_TAG -> when(p.local()) {
                        "numFmt" -> p.getAttributeValue(null, "numFmtId")?.toIntOrNull()?.let { id ->
                            custom[id] = p.getAttributeValue(null, "formatCode").orEmpty()
                        }
                        "cellXfs" -> { inXfs = true; xfIndex = 0 }
                        "xf" -> if(inXfs) {
                            val id = p.getAttributeValue(null, "numFmtId")?.toIntOrNull() ?: 0
                            if(isDateFormat(id, custom[id])) dates += xfIndex
                            xfIndex++
                        }
                    }
                    XmlPullParser.END_TAG -> if(p.local() == "cellXfs") inXfs = false
                }
            }
        }
        return dates
    }

    private fun isDateFormat(id: Int, code: String?): Boolean {
        if(id in 14..22 || id in 27..36 || id in 45..47 || id in 50..58) return true
        if(code == null) return false
        val stripped = code.replace(Regex("\"[^\"]*\""), "").replace(Regex("\\[[^\\]]*]"), "").replace(Regex("\\\\."), "")
        return Regex("[ydhmsYDHMS]").containsMatchIn(stripped)
    }

    private fun readSheet(input: InputStream, shared: List<String>, dateStyles: Set<Int>): Pair<List<Pair<Int, List<String>>>, Boolean> {
        val rows = ArrayList<Pair<Int, List<String>>>()
        var truncated = false
        var rowNumber = 0
        var current: ArrayList<String>? = null
        var column = 0
        var type = ""
        var style = -1
        val value = StringBuilder()
        val inline = StringBuilder()
        var inV = false
        var inIs = false
        var inT = false
        try {
            parse(input) { p ->
                when(p.eventType) {
                    XmlPullParser.START_TAG -> when(p.local()) {
                        "row" -> {
                            rowNumber = p.getAttributeValue(null, "r")?.toIntOrNull() ?: (rowNumber + 1)
                            current = ArrayList()
                        }
                        "c" -> {
                            val ref = p.getAttributeValue(null, "r").orEmpty()
                            column = columnIndex(ref) ?: (current?.size ?: 0)
                            type = p.getAttributeValue(null, "t").orEmpty()
                            style = p.getAttributeValue(null, "s")?.toIntOrNull() ?: -1
                            value.setLength(0); inline.setLength(0)
                        }
                        "v" -> inV = true
                        "is" -> inIs = true
                        "t" -> if(inIs) inT = true
                    }
                    XmlPullParser.TEXT -> {
                        if(inV) value.append(p.text)
                        if(inIs && inT) inline.append(p.text)
                    }
                    XmlPullParser.END_TAG -> when(p.local()) {
                        "v" -> inV = false
                        "t" -> inT = false
                        "is" -> inIs = false
                        "c" -> {
                            val row = current
                            if(row != null && column < SHEET_COL_CAP) {
                                val text = cellText(type, value.toString().trim(), inline.toString(), style, shared, dateStyles)
                                while(row.size <= column) row.add("")
                                row[column] = text
                            }
                        }
                        "row" -> {
                            val row = current
                            if(row != null) {
                                val trimmed = trimRow(row)
                                if(trimmed.any { it.isNotBlank() }) rows += rowNumber to trimmed
                            }
                            current = null
                            if(rows.size >= SHEET_ROW_CAP) { truncated = true; throw StopParsing() }
                        }
                    }
                }
            }
        } catch(_: StopParsing) { /* row cap reached */ }
        return rows to truncated
    }

    private class StopParsing : RuntimeException()

    private fun cellText(type: String, v: String, inline: String, style: Int, shared: List<String>, dateStyles: Set<Int>): String = when(type) {
        "s" -> shared.getOrNull(v.toIntOrNull() ?: -1).orEmpty()
        "inlineStr" -> inline
        "str", "e" -> v
        "b" -> if(v == "1") "TRUE" else "FALSE"
        else -> when {
            v.isEmpty() -> inline
            style in dateStyles -> v.toDoubleOrNull()?.let { excelDate(it) } ?: v
            else -> cleanNumber(v)
        }
    }

    private fun cleanNumber(v: String): String {
        if(v.length > 15 && v.contains('.')) {
            return runCatching { BigDecimal(v).round(MathContext(12)).stripTrailingZeros().toPlainString() }.getOrDefault(v)
        }
        return v
    }

    private fun excelDate(serial: Double): String = runCatching {
        val days = floor(serial).toLong()
        val seconds = Math.round((serial - days) * 86400.0).toInt().coerceIn(0, 86399)
        val time = if(seconds == 0) null else LocalTime.ofSecondOfDay(seconds.toLong())
        when {
            days <= 0L -> (time ?: LocalTime.MIDNIGHT).toString()
            time == null -> LocalDate.of(1899, 12, 30).plusDays(days).toString()
            else -> "${LocalDate.of(1899, 12, 30).plusDays(days)} $time"
        }
    }.getOrDefault(serial.toString())

    private fun columnIndex(ref: String): Int? {
        var result = 0
        var any = false
        for(ch in ref) {
            if(ch in 'A'..'Z') { result = result * 26 + (ch - 'A' + 1); any = true }
            else if(ch in 'a'..'z') { result = result * 26 + (ch - 'a' + 1); any = true }
            else break
        }
        return if(any) result - 1 else null
    }

    // ---------------------------------------------------------------- PPTX

    private fun extractPptx(file: File): ExtractedDocument = openOffice(file).use { zip ->
        val entries = zip.entryList()
        val slideRegex = Regex("^ppt/slides/slide(\\d+)\\.xml$")
        val slides = entries.mapNotNull { e -> slideRegex.find(e.name)?.let { it.groupValues[1].toInt() to e } }.sortedBy { it.first }
        if(slides.isEmpty()) throw AttachmentException("PPTX 结构无效或没有幻灯片")
        val notesRegex = Regex("^ppt/notesSlides/notesSlide(\\d+)\\.xml$")
        val notes = HashMap<Int, String>()
        entries.filter { notesRegex.matches(it.name) }.forEach { entry ->
            val text = drawingText(zip.limited(entry))
            if(text.isBlank()) return@forEach
            val relName = "ppt/notesSlides/_rels/" + entry.name.substringAfterLast('/') + ".rels"
            val slideNumber = zip.getEntry(relName)?.let { rel ->
                val xml = zip.limited(rel).use { it.readBytes() }.toString(Charsets.UTF_8)
                Regex("slides/slide(\\d+)\\.xml").find(xml)?.groupValues?.get(1)?.toIntOrNull()
            }
            if(slideNumber != null) notes[slideNumber] = text
        }
        val sections = ArrayList<AttachmentSection>()
        var withText = 0
        slides.forEachIndexed { index, (number, entry) ->
            val body = drawingText(zip.limited(entry))
            val note = notes[number].orEmpty()
            if(body.isBlank() && note.isBlank()) return@forEachIndexed
            withText++
            val text = buildString {
                append(body)
                if(note.isNotBlank()) { if(isNotEmpty()) append("\n\n"); append("【演讲者备注】\n").append(note) }
            }
            sections += AttachmentSection(text, page = index + 1)
        }
        ExtractedDocument(sections, "PPTX 共 ${slides.size} 张幻灯片，$withText 张含文字（含表格与演讲者备注）；按页码定位", pageCount = slides.size)
    }

    private fun drawingText(input: InputStream): String {
        val lines = ArrayList<String>()
        val para = StringBuilder()
        val cells = ArrayList<String>()
        val cellBuffer = StringBuilder()
        var inP = false
        var inT = false
        var inCell = false
        var skipField = 0
        parse(input) { p ->
            when(p.eventType) {
                XmlPullParser.START_TAG -> when(p.local()) {
                    "p" -> { inP = true; para.setLength(0) }
                    "t" -> inT = true
                    "br" -> if(inP) para.append('\n')
                    "fld" -> if(p.getAttributeValue(null, "type").orEmpty().startsWith("slidenum")) skipField++
                    "tr" -> cells.clear()
                    "tc" -> { inCell = true; cellBuffer.setLength(0) }
                }
                XmlPullParser.TEXT -> if(inT && inP && skipField == 0) para.append(p.text)
                XmlPullParser.END_TAG -> when(p.local()) {
                    "t" -> inT = false
                    "fld" -> if(skipField > 0) skipField--
                    "p" -> {
                        inP = false
                        val text = para.toString().trim()
                        if(text.isNotEmpty()) {
                            if(inCell) {
                                if(cellBuffer.isNotEmpty()) cellBuffer.append(' ')
                                cellBuffer.append(text.replace('\n', ' '))
                            } else lines += text
                        }
                    }
                    "tc" -> { cells += cellBuffer.toString(); inCell = false }
                    "tr" -> if(cells.any { it.isNotBlank() }) lines += cells.joinToString(" | ")
                }
            }
        }
        return lines.joinToString("\n")
    }

    // ---------------------------------------------------------------- EPUB

    private fun extractEpub(file: File): ExtractedDocument = openOffice(file).use { zip ->
        val container = zip.getEntry("META-INF/container.xml") ?: throw AttachmentException("EPUB 结构无效：缺少 container.xml")
        var opfPath = ""
        parse(zip.limited(container)) { p ->
            if(opfPath.isEmpty() && p.eventType == XmlPullParser.START_TAG && p.local() == "rootfile") {
                opfPath = p.getAttributeValue(null, "full-path").orEmpty()
            }
        }
        val opf = zip.getEntry(opfPath) ?: throw AttachmentException("EPUB 结构无效：找不到 OPF 清单")
        val manifest = HashMap<String, String>()
        val spine = ArrayList<String>()
        parse(zip.limited(opf)) { p ->
            if(p.eventType == XmlPullParser.START_TAG) when(p.local()) {
                "item" -> manifest[p.getAttributeValue(null, "id").orEmpty()] = p.getAttributeValue(null, "href").orEmpty()
                "itemref" -> p.getAttributeValue(null, "idref")?.let { spine += it }
            }
        }
        val base = opfPath.substringBeforeLast('/', "")
        val sections = ArrayList<AttachmentSection>()
        var chapters = 0
        var chars = 0
        for(idref in spine.take(EPUB_CHAPTER_CAP)) {
            if(chars >= MAX_TOTAL_CHARS) break
            val href = manifest[idref]?.substringBefore('#')?.takeIf { it.isNotBlank() } ?: continue
            val decoded = runCatching { URLDecoder.decode(href.replace("+", "%2B"), "UTF-8") }.getOrDefault(href)
            val path = normalizePath(if(base.isEmpty()) decoded else "$base/$decoded")
            val entry = zip.getEntry(path) ?: continue
            val text = htmlToText(decodeLenient(zip.limited(entry).use { it.readBytes() }))
            if(text.isBlank()) continue
            chapters++
            val title = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().removePrefix("标题：").take(40)
            val label = "章节 $chapters" + if(title.isNotBlank()) " $title" else ""
            lineSections(text, label = label).forEach { sections += it; chars += it.text.length }
        }
        ExtractedDocument(sections, "EPUB 共读取 $chapters 个章节；按「章节 + 行号」定位")
    }

    // ---------------------------------------------------------------- RTF

    private val rtfSkipWords = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "headerl", "headerr", "footerl", "footerr",
        "listtable", "listoverridetable", "generator", "rsidtbl", "themedata", "datastore", "latentstyles", "xmlnstbl",
        "fldinst", "object", "filetbl", "revtbl", "colorschememapping", "private",
    )

    private fun extractRtf(file: File): ExtractedDocument {
        val bytes = file.readBytes()
        val text = rtfToText(bytes)
        val sections = lineSections(text)
        return ExtractedDocument(sections, "RTF 正文；按行号定位，共 ${sections.size} 个区段")
    }

    internal fun rtfToText(raw: ByteArray): String {
        val s = String(raw, Charsets.ISO_8859_1)
        if(!s.trimStart().startsWith("{\\rtf")) throw AttachmentException("RTF 文件格式无效")
        var charset: Charset = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
        Regex("\\\\ansicpg(\\d+)").find(s)?.groupValues?.get(1)?.let { cp ->
            val name = when(cp) { "936" -> "GBK"; "950" -> "Big5"; "932" -> "Shift_JIS"; else -> "windows-$cp" }
            runCatching { Charset.forName(name) }.getOrNull()?.let { charset = it }
        }
        val out = StringBuilder()
        val pending = ByteArrayOutputStream()
        var depth = 0
        var skipDepth = -1
        var ucSkip = 1
        fun flushBytes() {
            if(pending.size() > 0) {
                if(skipDepth < 0) out.append(String(pending.toByteArray(), charset))
                pending.reset()
            }
        }
        fun emit(text: String) { if(skipDepth < 0) out.append(text) }
        var i = 0
        while(i < s.length) {
            val c = s[i]
            when {
                c == '{' -> {
                    flushBytes(); depth++; i++
                    if(skipDepth < 0 && i < s.length && s[i] == '\\') {
                        if(i + 1 < s.length && s[i + 1] == '*') skipDepth = depth
                        else {
                            val word = Regex("^\\\\([a-zA-Z]+)").find(s.substring(i, minOf(s.length, i + 24)))?.groupValues?.get(1)
                            if(word != null && word in rtfSkipWords) skipDepth = depth
                        }
                    }
                }
                c == '}' -> { flushBytes(); if(skipDepth == depth) skipDepth = -1; depth--; i++ }
                c == '\r' || c == '\n' -> i++
                c == '\\' -> {
                    val next = s.getOrNull(i + 1)
                    when {
                        next == null -> i++
                        next == '\\' || next == '{' || next == '}' -> { flushBytes(); emit(next.toString()); i += 2 }
                        next == '\'' -> {
                            val value = s.substring(minOf(s.length, i + 2), minOf(s.length, i + 4)).toIntOrNull(16)
                            if(value != null) { if(skipDepth < 0) pending.write(value); i += 4 } else i += 2
                        }
                        next == '~' -> { flushBytes(); emit(" "); i += 2 }
                        next.isLetter() -> {
                            flushBytes()
                            var j = i + 1
                            while(j < s.length && s[j].isLetter()) j++
                            val word = s.substring(i + 1, j)
                            var k = j
                            if(k < s.length && s[k] == '-') k++
                            while(k < s.length && s[k].isDigit()) k++
                            val param = s.substring(j, k).toIntOrNull()
                            if(k < s.length && s[k] == ' ') k++
                            i = k
                            when(word) {
                                "par", "line", "sect", "page" -> emit("\n")
                                "tab" -> emit("\t")
                                "cell" -> emit(" | ")
                                "row" -> emit("\n")
                                "uc" -> ucSkip = param ?: 1
                                "u" -> if(param != null) {
                                    emit((if(param < 0) param + 65536 else param).toChar().toString())
                                    repeat(ucSkip) {
                                        if(i < s.length) { if(s[i] == '\\' && s.getOrNull(i + 1) == '\'') i += 4 else i++ }
                                    }
                                }
                            }
                        }
                        else -> i += 2
                    }
                }
                else -> { flushBytes(); emit(c.toString()); i++ }
            }
        }
        flushBytes()
        return out.toString().lines().joinToString("\n") { it.trimEnd() }.replace(Regex("\n{3,}"), "\n\n").trim()
    }

    // ---------------------------------------------------------------- ZIP

    private fun extractZip(file: File, tempDir: File): ExtractedDocument {
        val zip = openArchive(file)
        return zip.use {
            val entries = zip.entryList(3000)
            val files = entries.filter { !it.isDirectory }
            val sections = ArrayList<AttachmentSection>()
            val skipped = ArrayList<String>()
            var parsed = 0
            var total = 0L
            tempDir.mkdirs()
            for(entry in files) {
                val name = entry.name
                val ext = name.substringAfterLast('.', "").lowercase()
                if(ext !in zipReadable) continue
                if(name.startsWith("/") || name.split('/').any { it == ".." }) { skipped += "$name（路径不安全，已跳过）"; continue }
                if(name.startsWith("__MACOSX/") || name.substringAfterLast('/').startsWith("._")) continue
                if(parsed >= ZIP_MAX_FILES) { skipped += "$name（超过 $ZIP_MAX_FILES 个文件上限）"; continue }
                if(entry.size > ZIP_ENTRY_BYTES) { skipped += "$name（单文件超过 ${ZIP_ENTRY_BYTES / (1024 * 1024)} MB）"; continue }
                if(total >= ZIP_TOTAL_BYTES) { skipped += "$name（累计解压已达 ${ZIP_TOTAL_BYTES / (1024 * 1024)} MB 上限）"; continue }
                val temp = File(tempDir, "zip-${UUID.randomUUID()}.$ext")
                try {
                    val written = try {
                        copyLimited(zip.getInputStream(entry), temp, minOf(ZIP_ENTRY_BYTES, ZIP_TOTAL_BYTES - total))
                    } catch(e: AttachmentException) { skipped += "$name（${e.message}）"; continue }
                    total += written
                    val document = runCatching { extractByExtension(ext, temp, tempDir) }.getOrNull()
                    if(document == null || document.sections.isEmpty()) { skipped += "$name（无可读文本或解析失败）"; continue }
                    parsed++
                    document.sections.forEach { section ->
                        val label = "包内 $name" + if(section.label.isNotBlank()) "·${section.label}" else ""
                        sections += section.copy(label = label)
                    }
                } finally { temp.delete() }
            }
            val listing = StringBuilder()
            listing.append("压缩包共 ${files.size} 个文件、${entries.size - files.size} 个目录；已读取 $parsed 个文档/文本。\n文件清单：\n")
            files.take(300).forEach { listing.append("- ").append(it.name).append("（").append(formatBytes(it.size)).append("）\n") }
            if(files.size > 300) listing.append("…另有 ${files.size - 300} 个文件未列出\n")
            if(skipped.isNotEmpty()) {
                listing.append("\n未读取的条目：\n")
                skipped.take(40).forEach { listing.append("- ").append(it).append('\n') }
            }
            val all = ArrayList<AttachmentSection>()
            all += lineSections(listing.toString(), label = "目录清单")
            all += sections
            ExtractedDocument(all, "ZIP 共 ${files.size} 个文件，已安全读取 $parsed 个文档/文本（限 $ZIP_MAX_FILES 个、累计 ${ZIP_TOTAL_BYTES / (1024 * 1024)} MB）；其余仅列目录")
        }
    }

    private fun formatBytes(size: Long): String = when {
        size < 0 -> "大小未知"
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "${size / 1024} KB"
        else -> String.format(java.util.Locale.CHINA, "%.1f MB", size / 1024.0 / 1024.0)
    }

    private fun copyLimited(input: InputStream, target: File, limit: Long): Long {
        var written = 0L
        input.use { source ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(32 * 1024)
                while(true) {
                    val count = source.read(buffer)
                    if(count < 0) break
                    written += count
                    if(written > limit) throw AttachmentException("解压后超过大小上限")
                    output.write(buffer, 0, count)
                }
            }
        }
        return written
    }

    // ---------------------------------------------------------------- zip / xml helpers

    private fun openOffice(file: File): ZipFile = try { ZipFile(file) } catch(_: Exception) {
        throw AttachmentException("文件已损坏，或不是有效的 Office/EPUB 文档")
    }

    /** ZIP archives from Chinese Windows often store GBK names; reopen with GBK when UTF-8 names look garbled. */
    private fun openArchive(file: File): ZipFile {
        val gbk = runCatching { Charset.forName("GBK") }.getOrNull()
        val utf = try { ZipFile(file) } catch(_: Exception) {
            if(gbk != null) return try { ZipFile(file, gbk) } catch(_: Exception) { throw AttachmentException("ZIP 文件已损坏或无法打开") }
            throw AttachmentException("ZIP 文件已损坏或无法打开")
        }
        val garbled = runCatching { utf.entryList(300).any { it.name.contains('\uFFFD') } }.getOrDefault(false)
        if(!garbled || gbk == null) return utf
        utf.close()
        return runCatching { ZipFile(file, gbk) }.getOrElse { ZipFile(file) }
    }

    private fun ZipFile.entryList(max: Int = 5000): List<ZipEntry> {
        val out = ArrayList<ZipEntry>()
        val enumeration = entries()
        while(enumeration.hasMoreElements() && out.size < max) out.add(enumeration.nextElement())
        return out
    }

    private fun ZipFile.limited(entry: ZipEntry, max: Long = MAX_ENTRY_BYTES): InputStream = LimitedInputStream(getInputStream(entry), max)

    private class LimitedInputStream(private val delegate: InputStream, private val limit: Long) : InputStream() {
        private var count = 0L
        override fun read(): Int {
            val b = delegate.read()
            if(b >= 0) bump(1)
            return b
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = delegate.read(buffer, offset, length)
            if(n > 0) bump(n.toLong())
            return n
        }
        private fun bump(n: Long) {
            count += n
            if(count > limit) throw AttachmentException("文档内部数据异常庞大，已拒绝解析（疑似压缩炸弹）")
        }
        override fun close() { delegate.close() }
    }

    private fun normalizePath(path: String): String {
        val out = ArrayList<String>()
        path.split('/').forEach { part ->
            when(part) {
                "", "." -> {}
                ".." -> if(out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out += part
            }
        }
        return out.joinToString("/")
    }

    private fun XmlPullParser.local(): String = (name ?: "").substringAfter(':')

    /** Streaming pull-parse: [handle] runs for every event; the parser never resolves external entities. */
    private fun parse(input: InputStream, handle: (XmlPullParser) -> Unit) {
        input.use { stream ->
            val parser = Xml.newPullParser()
            try {
                parser.setInput(stream, null)
                var event = parser.eventType
                while(event != XmlPullParser.END_DOCUMENT) {
                    handle(parser)
                    event = parser.next()
                }
            } catch(e: org.xmlpull.v1.XmlPullParserException) {
                throw AttachmentException("文档 XML 结构损坏，无法解析")
            }
        }
    }

    // ---------------------------------------------------------------- previews for phone files / assistant folder

    /** Reads a bounded, human-readable excerpt of any supported file; PDFs need a [Context]. Returns null if unreadable. */
    fun previewExcerpt(context: Context?, file: File, name: String, maxChars: Int): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        val tempDir = File((context?.cacheDir ?: file.parentFile ?: File(".")), "doc-extract")
        val sections: List<AttachmentSection> = when {
            ext == "pdf" -> {
                if(context == null) return null
                pdfSections(context, file, 6)
            }
            ext in officeExt || ext == "csv" || ext == "tsv" || ext in webExt -> {
                val kind = kindForExtension(ext)
                if(ext == "docx") DocxSupport.extractSections(file)
                else if(kind != null) extract(kind, file, tempDir).sections else emptyList()
            }
            else -> {
                val head = readHead(file, 256 * 1024)
                lineSections(decodeLenient(head)).take(6)
            }
        }
        if(sections.isEmpty()) return null
        val out = StringBuilder()
        for(section in sections) {
            if(out.length >= maxChars) break
            out.append("【").append(section.locator).append("】\n").append(section.text).append("\n\n")
        }
        val text = out.toString().trim()
        return if(text.length > maxChars) text.take(maxChars) + "\n…（节选）" else text
    }

    private fun pdfSections(context: Context, file: File, maxPages: Int): List<AttachmentSection> {
        PDFBoxResourceLoader.init(context.applicationContext)
        val sections = ArrayList<AttachmentSection>()
        PDDocument.load(file).use { document ->
            val stripper = PDFTextStripper()
            for(page in 1..minOf(document.numberOfPages, maxPages)) {
                stripper.startPage = page; stripper.endPage = page
                val text = stripper.getText(document).trim()
                if(text.isNotBlank()) sections += AttachmentSection(text, page = page)
            }
        }
        return sections
    }

    private fun readHead(file: File, limit: Int): ByteArray {
        val buffer = ByteArray(limit)
        var total = 0
        file.inputStream().use { input ->
            while(total < limit) {
                val count = input.read(buffer, total, limit - total)
                if(count < 0) break
                total += count
            }
        }
        return buffer.copyOf(total)
    }
}
