package ai.pa.android.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
                pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = TodayPalette.CodeInlineSurface,
                        color = TodayPalette.Ink,
                    ),
                )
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

internal sealed interface ReadableRenderItem {
    data class Block(val block: ReadableMarkdownBlock) : ReadableRenderItem
    data class OrderedItem(val marker: String, val text: String) : ReadableRenderItem
    data object Rule : ReadableRenderItem
    data class Table(
        val headers: List<String>,
        val alignments: List<TextAlign>,
        val rows: List<List<String>>,
    ) : ReadableRenderItem
}

private fun parseGfmTableCells(line: String): List<String> {
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (ch == '\\' && i + 1 < line.length && line[i + 1] == '|') {
            current.append('|')
            i += 2
            continue
        }
        if (ch == '|') {
            cells += current.toString().trim()
            current.clear()
        } else {
            current.append(ch)
        }
        i++
    }
    cells += current.toString().trim()
    val trimmed = cells.toMutableList()
    if (trimmed.isNotEmpty() && line.trimStart().startsWith('|') && trimmed.first().isEmpty()) {
        trimmed.removeAt(0)
    }
    if (trimmed.isNotEmpty() && line.trimEnd().endsWith('|') && trimmed.last().isEmpty()) {
        trimmed.removeAt(trimmed.lastIndex)
    }
    return trimmed
}

private val TABLE_ALIGN_CELL_RE = Regex("^:?-{2,}:?$")
private val ORDERED_ITEM_RE = Regex("^(\\d{1,3}[.)、])\\s+(.+)$")

private fun parseGfmTableAlignments(line: String, expectedCols: Int): List<TextAlign>? {
    if ('|' !in line || '-' !in line) return null
    val cells = parseGfmTableCells(line)
    if (cells.size != expectedCols || cells.size < 2) return null
    if (!cells.all { TABLE_ALIGN_CELL_RE.matches(it) }) return null
    return cells.map { cell ->
        when {
            cell.startsWith(':') && cell.endsWith(':') -> TextAlign.Center
            cell.endsWith(':') -> TextAlign.End
            else -> TextAlign.Start
        }
    }
}

private fun visualCellUnits(rawCell: String): Int {
    val plain = parseReadableInline(rawCell).text
    var units = 0
    for (ch in plain) {
        units += if (ch.code > 0xFF) 2 else 1
    }
    return units
}

internal fun groupReadableBlocks(blocks: List<ReadableMarkdownBlock>): List<ReadableRenderItem> {
    val items = mutableListOf<ReadableRenderItem>()
    var index = 0
    while (index < blocks.size) {
        val block = blocks[index]
        if (block.kind == ReadableMarkdownKind.Paragraph && '|' in block.text) {
            val headers = parseGfmTableCells(block.text)
            val sep = blocks.getOrNull(index + 1)
            val alignments = if (headers.size >= 2 && sep?.kind == ReadableMarkdownKind.Paragraph) {
                parseGfmTableAlignments(sep.text, headers.size)
            } else null
            if (alignments != null) {
                val rows = mutableListOf<List<String>>()
                var cursor = index + 2
                while (cursor < blocks.size && blocks[cursor].kind == ReadableMarkdownKind.Paragraph && '|' in blocks[cursor].text) {
                    val rawCells = parseGfmTableCells(blocks[cursor].text)
                    val normalized = List(headers.size) { col -> rawCells.getOrElse(col) { "" } }
                    rows += normalized
                    cursor++
                }
                items += ReadableRenderItem.Table(headers, alignments, rows)
                index = cursor
                continue
            }
        }
        if (block.kind == ReadableMarkdownKind.Literal &&
            block.text.takeWhile { it == ' ' }.length <= 3 &&
            isReadableRule(block.text.trim())
        ) {
            items += ReadableRenderItem.Rule
            index++
            continue
        }
        if (block.kind == ReadableMarkdownKind.Paragraph) {
            val ordered = ORDERED_ITEM_RE.matchEntire(block.text.trimStart())
            if (ordered != null) {
                items += ReadableRenderItem.OrderedItem(ordered.groupValues[1], ordered.groupValues[2])
                index++
                continue
            }
        }
        items += ReadableRenderItem.Block(block)
        index++
    }
    return items
}

@Composable
internal fun ReadableMarkdown(content: String, modifier: Modifier = Modifier) {
    val renderItems = remember(content) { groupReadableBlocks(parseReadableMarkdown(content)) }
    SelectionContainer(modifier = modifier) {
        // Deliberately no vertical scroll: the page's existing LazyColumn owns scrolling.
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            renderItems.forEach { item ->
                when (item) {
                    is ReadableRenderItem.Table -> ReadableTable(item)
                    is ReadableRenderItem.Rule -> HorizontalDivider(
                        modifier = Modifier.padding(vertical = 6.dp),
                        color = TodayPalette.BorderSubtle,
                    )
                    is ReadableRenderItem.OrderedItem -> Row(Modifier.fillMaxWidth()) {
                        Text(
                            text = item.marker,
                            color = TodayPalette.Primary,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.width(26.dp),
                        )
                        ReadableProse(item.text, Modifier.weight(1f))
                    }
                    is ReadableRenderItem.Block -> {
                        val block = item.block
                        when (block.kind) {
                            ReadableMarkdownKind.Blank -> Spacer(Modifier.height(6.dp))
                            ReadableMarkdownKind.Code -> Surface(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                color = TodayPalette.CodeSurface,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderCode),
                            ) {
                                Column(Modifier.fillMaxWidth()) {
                                    if (block.info.isNotBlank()) {
                                        Text(
                                            text = block.info,
                                            color = TodayPalette.Muted,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 7.dp, bottom = 5.dp),
                                        )
                                        HorizontalDivider(color = TodayPalette.BorderCode)
                                    }
                                    Column(
                                        modifier = Modifier.fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        block.text.split('\n').forEach { line ->
                                            Text(
                                                text = line,
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontFamily = FontFamily.Monospace,
                                                    lineHeight = 20.sp,
                                                    color = TodayPalette.Ink,
                                                ),
                                                softWrap = false,
                                            )
                                        }
                                    }
                                }
                            }
                            ReadableMarkdownKind.Bullet -> Row(Modifier.fillMaxWidth()) {
                                Text(
                                    text = "•",
                                    color = TodayPalette.Primary,
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.width(18.dp),
                                )
                                ReadableProse(block.text, Modifier.weight(1f))
                            }
                            ReadableMarkdownKind.Quote -> Surface(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                color = Color(0xFFF3F7FB),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                                    Box(Modifier.width(3.dp).fillMaxHeight().background(TodayPalette.Primary))
                                    ReadableProse(
                                        source = block.text,
                                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp),
                                        style = MaterialTheme.typography.bodyLarge.copy(color = TodayPalette.InkSecondary),
                                    )
                                }
                            }
                            ReadableMarkdownKind.Heading -> {
                                val headingStyle = when {
                                    block.level == 1 -> MaterialTheme.typography.bodyLarge.copy(
                                        fontSize = 20.sp,
                                        lineHeight = 28.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = TodayPalette.Ink,
                                    )
                                    block.level == 2 -> MaterialTheme.typography.bodyLarge.copy(
                                        fontSize = 17.sp,
                                        lineHeight = 25.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = TodayPalette.Ink,
                                    )
                                    else -> MaterialTheme.typography.bodyLarge.copy(
                                        fontSize = 16.sp,
                                        lineHeight = 24.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = TodayPalette.Primary,
                                    )
                                }
                                ReadableProse(
                                    source = block.text,
                                    modifier = Modifier.padding(
                                        top = if (block.level <= 2) 10.dp else 6.dp,
                                        bottom = if (block.level == 1) 4.dp else 2.dp,
                                    ),
                                    style = headingStyle,
                                )
                            }
                            ReadableMarkdownKind.Literal -> ReadableProse(block.text, literal = true)
                            ReadableMarkdownKind.Paragraph -> ReadableProse(block.text)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadableTable(table: ReadableRenderItem.Table) {
    val colWidths = remember(table) {
        List(table.headers.size) { col ->
            val maxUnits = maxOf(
                visualCellUnits(table.headers[col]),
                table.rows.maxOfOrNull { row -> visualCellUnits(row.getOrElse(col) { "" }) } ?: 0,
            )
            (maxUnits * 7.5f + 26f).coerceIn(68f, 220f).dp
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        shape = RoundedCornerShape(12.dp),
        color = TodayPalette.CardPure,
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
    ) {
        Column(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Row(modifier = Modifier.background(Color(0xFFF1F5F9))) {
                table.headers.forEachIndexed { col, header ->
                    val inline = remember(header) { parseReadableInline(header) }
                    Text(
                        text = inline,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = TodayPalette.Ink,
                            textAlign = table.alignments.getOrElse(col) { TextAlign.Start },
                        ),
                        modifier = Modifier.width(colWidths[col]).padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
            table.rows.forEachIndexed { rowIdx, row ->
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Row(
                    modifier = Modifier.background(
                        if (rowIdx % 2 == 1) Color(0xFFFAFBFD) else TodayPalette.CardPure,
                    ),
                ) {
                    table.headers.indices.forEach { col ->
                        val cell = row.getOrElse(col) { "" }
                        val inline = remember(cell) { parseReadableInline(cell) }
                        Text(
                            text = inline,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = TodayPalette.Ink,
                                textAlign = table.alignments.getOrElse(col) { TextAlign.Start },
                            ),
                            modifier = Modifier.width(colWidths[col]).padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadableProse(
    source: String,
    modifier: Modifier = Modifier,
    style: TextStyle? = null,
    literal: Boolean = false,
) {
    val resolvedStyle = style ?: MaterialTheme.typography.bodyLarge.copy(color = TodayPalette.Ink)
    val chunks = remember(source, literal) {
        splitReadableText(if (literal) AnnotatedString(source) else parseReadableInline(source))
    }
    Column(modifier) {
        chunks.forEach { chunk ->
            Text(
                text = chunk,
                style = resolvedStyle,
            )
        }
    }
}
