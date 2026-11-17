package ai.pa.android.local

/** Append-only matching; neither this function nor the preview writes a document. */
internal fun appendMemoryFacts(before: String, content: String): String {
    val oldBlocks = memoryBlocks(before)
    val knownBlocks = oldBlocks.map { it.text.replace("\r\n", "\n").trim() }.toMutableSet()
    val knownFacts = oldBlocks.flatMap { factLines(it, allowBullets = true) ?: emptyList() }
        .mapNotNull { shortFactKey(it.body, allowBullets = true) }.toMutableSet()
    val incomingBlocks = memoryBlocks(content)
    val removals = mutableListOf<IntRange>()
    for (block in incomingBlocks) {
        val exact = block.text.replace("\r\n", "\n").trim()
        // Retain the old exact-block contract, but treat fenced/structured blocks atomically.
        val duplicates = if (exact.isEmpty() || !knownBlocks.add(exact)) block.lines else {
            factLines(block, allowBullets = true)?.filter {
                !knownFacts.add(checkNotNull(shortFactKey(it.body, allowBullets = true)))
            } ?: emptyList()
        }
        for (line in duplicates) removals.add(line.start until line.start + line.raw.length)
    }
    val remaining = omitMemoryRanges(content, removals)
    val keptBlocks = memoryBlocks(remaining)
    if (keptBlocks.isEmpty()) return before
    // Trim only outer empty lines; all internal layout and structured bytes stay original.
    val first = keptBlocks.first().lines.first()
    val last = keptBlocks.last().lines.last()
    val addition = remaining.substring(first.start, last.start + last.raw.length)
    val newline = if (before.contains("\r\n") || (before.isEmpty() && content.contains("\r\n"))) "\r\n" else "\n"
    val separator = when {
        before.isEmpty() || Regex("(?:\r?\n)[ \\t]*(?:\r?\n)$").containsMatchIn(before) -> ""
        before.endsWith("\n") -> newline
        else -> newline + newline
    }
    return before + separator + addition + if (addition.endsWith("\n")) "" else newline
}

/**
 * A conservative, opt-in before/after candidate for a caller's CAS save + undo workflow.
 * Delete only repeated independent plain facts, retaining every other original character.
 * Markdown lists, structural blocks, code and prose paragraphs never enter the match set.
 */
internal fun deduplicateMemoryPreview(content: String): String? {
    val known = mutableSetOf<String>()
    val removals = mutableListOf<IntRange>()
    val blocks = memoryBlocks(content)
    val repeatedParagraphs = blocks.filter { it.lines.size > 1 }
        .groupingBy { it.text.replace("\r\n", "\n").trimEnd() }.eachCount().filterValues { it > 1 }.keys
    for (block in blocks) {
        if (block.lines.size > 1 && block.text.replace("\r\n", "\n").trimEnd() in repeatedParagraphs) continue
        val facts = factLines(block, allowBullets = false) ?: continue
        for (line in facts) {
            val key = checkNotNull(shortFactKey(line.body, allowBullets = false))
            if (!hasFactLead(key)) continue
            if (!known.add(key)) removals.add(line.start until line.start + line.raw.length)
        }
    }
    if (removals.isEmpty()) return null
    return omitMemoryRanges(content, removals)
}

private fun omitMemoryRanges(content: String, removals: List<IntRange>): String {
    val result = StringBuilder(content.length)
    var start = 0
    for (range in removals) {
        result.append(content, start, range.first)
        start = range.last + 1
    }
    result.append(content, start, content.length)
    return result.toString()
}

private data class MemoryLine(val start: Int, val body: String, val raw: String)
private data class MemoryBlock(val lines: List<MemoryLine>, val fenced: Boolean) {
    val text: String get() = lines.joinToString("") { it.raw }
}

/** Blank lines inside backtick/tilde fences are code, not block separators. */
private fun memoryBlocks(content: String): List<MemoryBlock> {
    val result = mutableListOf<MemoryBlock>()
    val lines = mutableListOf<MemoryLine>()
    var fenceChar: Char? = null
    var fenceLength = 0
    var fenced = false
    var indentedCode = false
    var htmlBlock = false
    var frontMatter = false
    var offset = 0
    fun flush() {
        if (lines.isNotEmpty()) result.add(MemoryBlock(lines.toList(), fenced))
        lines.clear()
        fenced = false
    }
    while (offset < content.length) {
        val end = content.indexOf('\n', offset).let { if (it < 0) content.length else it + 1 }
        val raw = content.substring(offset, end)
        val body = raw.removeSuffix("\n").removeSuffix("\r")
        val marker = Regex("^ {0,3}(`{3,}|~{3,})(.*)$").matchEntire(body)
        if (offset == 0 && body == "---") frontMatter = true
        if (frontMatter) {
            fenced = true
            lines.add(MemoryLine(offset, body, raw))
            if (offset > 0 && body in listOf("---", "...")) frontMatter = false
        } else if (fenceChar == null && (htmlBlock || body.trimStart().startsWith("<"))) {
            // HTML contents may contain plain-looking lines and blank lines.
            htmlBlock = true
            fenced = true
            lines.add(MemoryLine(offset, body, raw))
        } else if (fenceChar != null) {
            fenced = true
            lines.add(MemoryLine(offset, body, raw))
            if (marker != null && marker.groupValues[1].first() == fenceChar &&
                marker.groupValues[1].length >= fenceLength && marker.groupValues[2].isBlank()) {
                fenceChar = null
            }
        } else if (marker != null) {
            fenced = true
            fenceChar = marker.groupValues[1].first()
            fenceLength = marker.groupValues[1].length
            lines.add(MemoryLine(offset, body, raw))
        } else if (body.startsWith("    ") || body.startsWith('\t')) {
            indentedCode = true
            fenced = true
            lines.add(MemoryLine(offset, body, raw))
        } else if (body.isBlank()) {
            if (indentedCode) lines.add(MemoryLine(offset, body, raw)) else flush()
        } else {
            if (indentedCode) {
                flush()
                indentedCode = false
            }
            lines.add(MemoryLine(offset, body, raw))
        }
        offset = end
    }
    flush()
    return result
}

private fun factLines(block: MemoryBlock, allowBullets: Boolean): List<MemoryLine>? {
    if (block.fenced || block.lines.any { shortFactKey(it.body, allowBullets) == null }) return null
    val bullets = block.lines.map { Regex("^[-+*] +").containsMatchIn(it.body) }
    if (bullets.any { it } && bullets.any { !it }) return null // Could be list continuation.
    // Adjacent generic prose lines might be a wrapped paragraph. Require explicit fact leads.
    if (block.lines.size > 1 && block.lines.any {
        !hasFactLead(checkNotNull(shortFactKey(it.body, allowBullets)))
    }) return null
    return block.lines
}

private fun shortFactKey(body: String, allowBullets: Boolean): String? {
    if (body.isEmpty() || body.first().isWhitespace() || body.endsWith("  ") || body.endsWith('\t')) return null
    var text = body.trimEnd()
    val bullet = Regex("^[-+*] +").find(text)
    if (bullet != null) {
        if (!allowBullets) return null
        text = text.substring(bullet.value.length)
    }
    // No labels, headings, links, tables, checkboxes, ordered lists, HTML or inline code.
    if (text.length !in 2..80 || text.any { it in "#*_`~|>[]{}()\\=:：，,；;?？" } ||
        Regex("^[0-9]+[.)、]\\s*").containsMatchIn(text) || Regex("^[-+]").containsMatchIn(text)) return null
    text = text.trimEnd('.', '。', '!', '！')
    if (text.length < 2 || text.any { it in ".。!！?？" } || text.none { it.isLetterOrDigit() }) return null
    val prefix = Regex("^(用户|本人|我)[ \\t]*").find(text)
    if (prefix != null) {
        val withoutSubject = text.substring(prefix.value.length)
        if (hasFactLead(withoutSubject)) text = withoutSubject
    }
    return text
}

private fun hasFactLead(text: String): Boolean =
    Regex("^(?:不喜欢|喜欢|更喜欢|最喜欢|不爱吃|不爱喝|爱吃|爱喝|讨厌|不偏好|偏好|不习惯|习惯|常用|不使用|使用|不用|不希望|希望|不想要|想要|居住在|不住在|住在|来自|不是|是|从不|不会|会|工作于|就读于|每天|每周|年龄|生日|职业).+").matches(text)
