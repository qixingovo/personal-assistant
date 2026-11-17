package ai.pa.android.local

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.net.URI

/** A deliberately small, offline Markdown reader, not a CommonMark parser. */
internal enum class ReadableMarkdownKind { Paragraph, Heading, Bullet, Quote, Code, Literal, Blank }

internal data class ReadableMarkdownBlock(
    val kind: ReadableMarkdownKind,
    val text: String,
    val level: Int = 0,
    val info: String = "",
)

private data class ReadableFence(val marker: Char, val length: Int, val info: String)

private fun readableFence(line: String): ReadableFence? {
    val indent = line.takeWhile { it == ' ' }.length
    if (indent > 3 || indent == line.length) return null
    val marker = line[indent]
    if (marker != '`' && marker != '~') return null
    val end = line.indexOfFirstFrom(indent) { it != marker }
    val length = end - indent
    if (length < 3) return null
    val info = line.substring(end).trim()
    if (marker == '`' && '`' in info) return null
    return ReadableFence(marker, length, info)
}

private inline fun String.indexOfFirstFrom(start: Int, predicate: (Char) -> Boolean): Int {
    for (index in start until length) if (predicate(this[index])) return index
    return length
}

private fun closesReadableFence(line: String, fence: ReadableFence): Boolean {
    val indent = line.takeWhile { it == ' ' }.length
    if (indent > 3) return false
    val end = line.indexOfFirstFrom(indent) { it != fence.marker }
    return end - indent >= fence.length && line.substring(end).all { it == ' ' || it == '\t' }
}

private fun isReadableRule(body: String): Boolean {
    val compact = body.filterNot { it == ' ' || it == '\t' }
    return compact.length >= 3 && compact[0] in "-*_" && compact.all { it == compact[0] }
}

/** One prose block per source line; only newline spelling is normalized. */
internal fun parseReadableMarkdown(content: String): List<ReadableMarkdownBlock> {
    if (content.isEmpty()) return emptyList()
    val lines = content.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val result = mutableListOf<ReadableMarkdownBlock>()
    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        val fence = readableFence(line)
        if (fence != null) {
            var close = index + 1
            while (close < lines.size && !closesReadableFence(lines[close], fence)) close++
            if (close == lines.size) {
                // An incomplete fence is literal, including every marker and protected line.
                for (remaining in index until lines.size) {
                    result += ReadableMarkdownBlock(ReadableMarkdownKind.Literal, lines[remaining])
                }
                break
            }
            result += ReadableMarkdownBlock(
                ReadableMarkdownKind.Code,
                lines.subList(index + 1, close).joinToString("\n"),
                info = fence.info,
            )
            index = close + 1
            continue
        }
        val indent = line.takeWhile { it == ' ' }.length
        val body = line.substring(indent)
        val headingEnd = body.takeWhile { it == '#' }.length
        val block = when {
            line.isEmpty() -> ReadableMarkdownBlock(ReadableMarkdownKind.Blank, "")
            // Indented code, tables, images, rules and other structures remain ordinary text.
            indent > 3 || isReadableRule(body) -> ReadableMarkdownBlock(ReadableMarkdownKind.Literal, line)
            headingEnd in 1..6 && body.getOrNull(headingEnd)?.isWhitespace() == true &&
                body.substring(headingEnd).isNotBlank() -> ReadableMarkdownBlock(
                ReadableMarkdownKind.Heading,
                body.substring(headingEnd).trimStart(' ', '\t'),
                level = headingEnd,
            )
            body.length > 2 && body[0] in "-+*" && body[1] in " \t" &&
                body.substring(1).isNotBlank() -> ReadableMarkdownBlock(
                ReadableMarkdownKind.Bullet,
                body.substring(1).trimStart(' ', '\t'),
            )
            body == ">" || (body.startsWith(">") && body.getOrNull(1) in listOf(' ', '\t')) ->
                ReadableMarkdownBlock(ReadableMarkdownKind.Quote, body.drop(if (body.length > 1) 2 else 1))
            else -> ReadableMarkdownBlock(ReadableMarkdownKind.Paragraph, line)
        }
        result += block
        index++
    }
    return result
}

private data class ReadableLink(val label: String, val target: String, val end: Int)

private fun readableLinkAt(source: String, start: Int): ReadableLink? {
    val labelEnd = source.indexOf(']', start + 1)
    if (labelEnd <= start + 1 || source.getOrNull(labelEnd + 1) != '(') return null
    val label = source.substring(start + 1, labelEnd)
    if ('[' in label || '\\' in label) return null
    var depth = 1
    var index = labelEnd + 2
    val targetStart = index
    while (index < source.length) {
        when (source[index]) {
            '(' -> depth++
            ')' -> {
                depth--
                if (depth == 0) return ReadableLink(label, source.substring(targetStart, index), index + 1)
            }
            '\\', '\n', '\r' -> return null
        }
        index++
    }
    return null
}

/** A check only: neither URI construction nor this renderer opens a URL or fetches content. */
internal fun isReadableHttpUrl(target: String): Boolean {
    if (target.any { it.isWhitespace() || it.code < 32 }) return false
    return try {
        val uri = URI(target)
        (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
            !uri.host.isNullOrEmpty()
    } catch (_: Exception) {
        false
    }
}

private fun exactDelimiterEnd(source: String, start: Int, marker: Char, count: Int): Int {
    var index = start
    while (index < source.length) {
        if (source[index] != marker) {
            index++
            continue
        }
        val end = source.indexOfFirstFrom(index) { it != marker }
        if (end - index == count) return index
        index = end
    }
    return -1
}

private fun readableBoldEnd(source: String, start: Int, marker: Char): Int {
    var index = start
    while (index < source.length) {
        when (source[index]) {
            '\\' -> index += 2
            '`' -> {
                val runEnd = source.indexOfFirstFrom(index) { it != '`' }
                val close = exactDelimiterEnd(source, runEnd, '`', runEnd - index)
                if (close <= runEnd) return -1
                index = close + runEnd - index
            }
            marker -> {
                val end = source.indexOfFirstFrom(index) { it != marker }
                if (end - index == 2) return index
                index = end
            }
            else -> index++
        }
    }
    return -1
}

/** Bold, code and simple HTTP(S) links only. Unrecognized/unbalanced syntax stays visible. */
internal fun parseReadableInline(source: String): AnnotatedString = buildAnnotatedString {
    appendReadableInline(source, allowBold = true)
}

private fun AnnotatedString.Builder.appendReadableInline(source: String, allowBold: Boolean) {
    var index = 0
    while (index < source.length) {
        val marker = source[index]
        if (marker == '\\' && index + 1 < source.length) {
            // Escapes are intentionally literal, but protect the escaped syntax from recognition.
            append(source.substring(index, index + 2))
            index += 2
            continue
        }
        if (marker == '`') {
            val runEnd = source.indexOfFirstFrom(index) { it != '`' }
            val close = exactDelimiterEnd(source, runEnd, '`', runEnd - index)
            if (close > runEnd) {
                pushStyle(SpanStyle(fontFamily = FontFamily.Monospace))
                append(source.substring(runEnd, close))
                pop()
                index = close + runEnd - index
                continue
            }
            // Do not reinterpret content inside an unfinished code span.
            append(source.substring(index))
            break
        }
        if (allowBold && (marker == '*' || marker == '_')) {
            val runEnd = source.indexOfFirstFrom(index) { it != marker }
            if (runEnd - index == 2) {
                val close = readableBoldEnd(source, runEnd, marker)
                if (close > runEnd && !source[runEnd].isWhitespace() && !source[close - 1].isWhitespace()) {
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                    appendReadableInline(source.substring(runEnd, close), allowBold = false)
                    pop()
                    index = close + 2
                    continue
                }
                append(source.substring(index))
                break
            }
            // Preserve unsupported single/triple emphasis as a complete delimiter run.
            append(source.substring(index, runEnd))
            index = runEnd
            continue
        }
        val image = marker == '!' && source.getOrNull(index + 1) == '['
        if (marker == '[' || image) {
            val link = readableLinkAt(source, index + if (image) 1 else 0)
            if (link != null) {
                if (!image && isReadableHttpUrl(link.target)) {
                    // Plain label + URL is accessible, selectable and never auto-navigates.
                    append(link.label)
                    append(" (")
                    append(link.target)
                    append(")")
                } else {
                    append(source.substring(index, link.end))
                }
                index = link.end
                continue
            }
            // Keep malformed link/image syntax intact, including any embedded delimiters.
            append(source.substring(index))
            break
        }
        append(marker)
        index++
    }
}

/** Bound each prose Text layout while retaining spans, whitespace and surrogate pairs. */
internal fun splitReadableText(text: AnnotatedString, maxChars: Int = 1000): List<AnnotatedString> {
    require(maxChars >= 2)
    if (text.isEmpty()) return listOf(text)
    val result = mutableListOf<AnnotatedString>()
    var start = 0
    while (start < text.length) {
        var end = (start + maxChars).coerceAtMost(text.length)
        if (end < text.length && text.text[end - 1].isHighSurrogate() && text.text[end].isLowSurrogate()) end--
        result += text.subSequence(start, end)
        start = end
    }
    return result
}

@Composable
internal fun ReadableMarkdown(content: String, modifier: Modifier = Modifier) {
    val blocks = remember(content) { parseReadableMarkdown(content) }
    SelectionContainer(modifier = modifier) {
        // Deliberately no vertical scroll: the page's existing LazyColumn owns scrolling.
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            blocks.forEach { block ->
                when (block.kind) {
                    ReadableMarkdownKind.Blank -> Spacer(Modifier.height(8.dp))
                    ReadableMarkdownKind.Code -> Column(
                        modifier = Modifier.fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        block.text.split('\n').forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                                softWrap = false,
                            )
                        }
                    }
                    ReadableMarkdownKind.Bullet -> Row {
                        Text("•", style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.width(8.dp))
                        ReadableProse(block.text, Modifier.weight(1f))
                    }
                    ReadableMarkdownKind.Quote -> ReadableProse(
                        block.text,
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp),
                    )
                    ReadableMarkdownKind.Heading -> ReadableProse(
                        block.text,
                        Modifier.padding(top = if (block.level <= 2) 12.dp else 6.dp),
                        bold = true,
                    )
                    ReadableMarkdownKind.Literal -> ReadableProse(block.text, literal = true)
                    ReadableMarkdownKind.Paragraph -> ReadableProse(block.text)
                }
            }
        }
    }
}

@Composable
private fun ReadableProse(
    source: String,
    modifier: Modifier = Modifier,
    bold: Boolean = false,
    literal: Boolean = false,
) {
    val chunks = remember(source, literal) {
        splitReadableText(if (literal) AnnotatedString(source) else parseReadableInline(source))
    }
    Column(modifier) {
        chunks.forEach { chunk ->
            Text(
                text = chunk,
                style = if (bold) MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold)
                    else MaterialTheme.typography.bodyLarge,
            )
        }
    }
}
