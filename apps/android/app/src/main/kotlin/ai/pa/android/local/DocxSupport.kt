package ai.pa.android.local

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node

internal data class DocxFormField(
    val id: String,
    val label: String,
    val locator: String,
)

/** Minimal, package-preserving DOCX form support. Only explicit blank targets are changed. */
internal object DocxSupport {
    private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val XML = "http://www.w3.org/XML/1998/namespace"

    fun extractSections(file: File): List<AttachmentSection> {
        val document = readDocument(file)
        val paragraphs = document.getElementsByTagNameNS(W, "p")
        val result = mutableListOf<AttachmentSection>()
        var chars = 0
        for(index in 0 until paragraphs.length) {
            val text = nodeText(paragraphs.item(index)).trim()
            if(text.isEmpty()) continue
            result += AttachmentSection(text = text, firstLine = result.size + 1, lastLine = result.size + 1, unit = "段")
            chars += text.length
            if(chars >= 600_000) break
        }
        return result
    }

    fun inspect(file: File): List<DocxFormField> = inspectDocument(readDocument(file))

    /** Returns the labels of requested fields that were not present or were deliberately left blank. */
    fun fill(input: File, output: File, values: Map<String, String>): List<String> {
        require(input.isFile) { "Word 原文件不存在" }
        require(input.canonicalFile != output.canonicalFile) { "填写结果必须保存为新副本" }
        val document = readDocument(input)
        val fields = inspectDocument(document)
        val missing = mutableListOf<String>()
        values.forEach { (id, value) ->
            val field = fields.singleOrNull { it.id == id } ?: return@forEach
            if(value.isBlank()) { missing += field.label; return@forEach }
            val target = locate(document, field)
            when {
                field.id.startsWith("cell:") -> setCellText(target as Element, value.trim())
                else -> setParagraphText(target as Element, value.trim(), field.label)
            }
        }
        val xml = serialize(document)
        val parent = output.canonicalFile.parentFile ?: throw AttachmentException("无法确定 Word 输出目录")
        if(!parent.mkdirs() && !parent.isDirectory) throw AttachmentException("无法创建 Word 输出目录")
        val temporary = File(parent, ".${output.name}.tmp")
        try {
            ZipFile(input).use { source ->
                ZipOutputStream(FileOutputStream(temporary)).use { target ->
                    val entries = source.entries()
                    while(entries.hasMoreElements()) {
                        val old = entries.nextElement()
                        val entry = ZipEntry(old.name)
                        if(old.time >= 0) entry.time = old.time
                        target.putNextEntry(entry)
                        if(!old.isDirectory) {
                            if(old.name == "word/document.xml") target.write(xml)
                            else source.getInputStream(old).use { it.copyTo(target) }
                        }
                        target.closeEntry()
                    }
                }
            }
            // Reparse the generated package before publishing it. The source remains untouched.
            readDocument(temporary)
            if(output.exists() || !temporary.renameTo(output)) throw AttachmentException("Word 副本发布失败，请更换输出位置")
        } catch(e: Exception) {
            temporary.delete()
            throw e
        }
        return fields.filter { field -> values[field.id].isNullOrBlank() }.map { it.label } + missing
    }

    private fun inspectDocument(document: Document): List<DocxFormField> {
        val result = mutableListOf<DocxFormField>()
        val rows = document.getElementsByTagNameNS(W, "tr")
        for(rowIndex in 0 until rows.length) {
            val cells = (rows.item(rowIndex) as Element).directChildren(W, "tc")
            for(cellIndex in 0 until cells.size - 1 step 2) {
                val label = cleanLabel(nodeText(cells[cellIndex]))
                val value = nodeText(cells[cellIndex + 1]).trim()
                if(label.length in 1..40 && isBlankTarget(value)) {
                    result += DocxFormField("cell:$rowIndex:${cellIndex + 1}", label, "表格 ${rowIndex + 1} 行")
                }
            }
        }
        val paragraphs = document.getElementsByTagNameNS(W, "p")
        for(index in 0 until paragraphs.length) {
            val text = nodeText(paragraphs.item(index)).trim()
            val match = Regex("^(.{1,40}?)\\s*[:：]\\s*(.*)$").find(text) ?: continue
            val label = cleanLabel(match.groupValues[1])
            if(label.isEmpty() || !isBlankTarget(match.groupValues[2])) continue
            result += DocxFormField("p:$index", label, "段落 ${index + 1}")
        }
        return result.distinctBy { it.id }
    }

    private fun locate(document: Document, field: DocxFormField): Node = when {
        field.id.startsWith("cell:") -> {
            val parts = field.id.split(':')
            val rows = document.getElementsByTagNameNS(W, "tr")
            (rows.item(parts[1].toInt()) as Element).directChildren(W, "tc")[parts[2].toInt()]
        }
        else -> document.getElementsByTagNameNS(W, "p").item(field.id.removePrefix("p:").toInt())
    }

    private fun setCellText(cell: Element, value: String) {
        var paragraph = cell.directChildren(W, "p").firstOrNull()
        if(paragraph == null) {
            paragraph = cell.ownerDocument.createElementNS(W, "w:p")
            cell.appendChild(paragraph)
        }
        setParagraphContent(paragraph, value)
    }

    private fun setParagraphText(paragraph: Element, value: String, label: String) {
        setParagraphContent(paragraph, "$label：$value")
    }

    private fun setParagraphContent(paragraph: Element, value: String) {
        val document = paragraph.ownerDocument
        val runProperties = paragraph.getElementsByTagNameNS(W, "r").item(0)?.let { run ->
            (run as Element).directChildren(W, "rPr").firstOrNull()?.cloneNode(true)
        }
        val children = mutableListOf<Node>()
        for(index in 0 until paragraph.childNodes.length) children += paragraph.childNodes.item(index)
        children.forEach { child ->
            if(child.nodeType == Node.ELEMENT_NODE && (child as Element).namespaceURI == W && child.localName == "pPr") return@forEach
            paragraph.removeChild(child)
        }
        val run = document.createElementNS(W, "w:r")
        runProperties?.let { run.appendChild(it) }
        value.split('\n').forEachIndexed { index, line ->
            if(index > 0) run.appendChild(document.createElementNS(W, "w:br"))
            val text = document.createElementNS(W, "w:t")
            text.setAttributeNS(XML, "xml:space", "preserve")
            text.appendChild(document.createTextNode(line))
            run.appendChild(text)
        }
        paragraph.appendChild(run)
    }

    private fun readDocument(file: File): Document {
        if(file.length() <= 0 || file.length() > 30 * 1024 * 1024) throw AttachmentException("Word 文件为空或超过 30 MB")
        try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("word/document.xml") ?: throw AttachmentException("DOCX 缺少 word/document.xml，不是有效的 Word 文档")
                zip.getInputStream(entry).use { input ->
                    val factory = DocumentBuilderFactory.newInstance().apply {
                        isNamespaceAware = true
                        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                        runCatching { setExpandEntityReferences(false) }
                    }
                    return factory.newDocumentBuilder().parse(input)
                }
            }
        } catch(e: AttachmentException) { throw e }
        catch(_: Exception) { throw AttachmentException("Word 文件损坏或 OOXML 结构不受支持") }
    }

    private fun serialize(document: Document): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val transformer = TransformerFactory.newInstance().newTransformer()
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8")
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.STANDALONE, "yes")
        transformer.transform(DOMSource(document), StreamResult(output))
        return output.toByteArray()
    }

    private fun nodeText(node: Node): String {
        val texts = (node as Element).getElementsByTagNameNS(W, "t")
        return buildString { for(index in 0 until texts.length) append(texts.item(index).textContent) }
    }

    private fun Element.directChildren(namespace: String, name: String): List<Element> {
        val result = mutableListOf<Element>()
        for(index in 0 until childNodes.length) {
            val child = childNodes.item(index) as? Element ?: continue
            if(child.namespaceURI == namespace && child.localName == name) result += child
        }
        return result
    }

    private fun cleanLabel(value: String): String = value.replace(Regex("[\\s_　]+"), "")
        .removeSuffix("：").removeSuffix(":").trim()

    private fun isBlankTarget(value: String): Boolean {
        val clean = value.trim()
        return clean.isEmpty() || clean.matches(Regex("[_\\s　…]+")) ||
            clean.removeSurrounding("（", "）").removeSurrounding("(", ")").trim() in setOf("填写", "请填写", "待填写", "填")
    }
}
