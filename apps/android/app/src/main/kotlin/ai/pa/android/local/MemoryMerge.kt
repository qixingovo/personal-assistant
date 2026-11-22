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
    Regex("^(?:不喜欢|喜欢|更喜欢|最喜欢|不爱吃|不爱喝|爱吃|爱喝|讨厌|不偏好|偏好|不习惯|习惯|常用|不使用|使用|不用|不希望|希望|不想要|想要|居住在|不住在|住在|来自|不是|是|从不|不会|会|工作于|就读于|每天|每周|年龄|生日|职业|戒|不吃|不喝|不再).+").matches(text)

internal const val MEMORY_HISTORY_HEADING = "## 已更新 / 历史记录"

internal data class MemorySupersedeResult(
    val mergedContent: String,
    val supersededLines: List<String> = emptyList(),
)

/**
 * R3.3 / CR-017 (2A): Strip the "## 已更新 / 历史记录" section from Markdown before context
 * injection or active-fact deduplication, so superseded/expired records never act as current truth.
 */
internal fun stripMemoryHistory(content: String): String {
    val split = splitMemorySections(content)
    return split.active.trimEnd()
}

/**
 * R3.3 / CR-017 (2A): Conservative contradiction detection for short personal fact/preference lines.
 * When incoming facts contradict an active short fact (e.g., "喜欢吃抹茶蛋糕" -> "不喜欢吃抹茶蛋糕" / "戒糖不吃抹茶蛋糕",
 * or single-valued profile attribute updates like "住在上海" -> "住在北京"), moves the superseded active
 * line into "## 已更新 / 历史记录" and appends the new fact into the active section.
 * When no contradiction exists, delegates byte-for-byte to [appendMemoryFacts].
 */
internal fun supersedeConflictingMemory(
    before: String,
    incoming: String,
    date: String,
    reason: String = "偏好或事实更新",
): MemorySupersedeResult {
    if (before.isBlank() || incoming.isBlank()) {
        return MemorySupersedeResult(appendMemoryFacts(before, incoming), emptyList())
    }
    val sections = splitMemorySections(before)
    val incomingSignatures = extractIncomingFactSignatures(incoming)
    if (incomingSignatures.isEmpty()) {
        val mergedActive = appendMemoryFacts(sections.active, incoming)
        return MemorySupersedeResult(rejoinMemorySections(mergedActive, sections.history, sections.newline), emptyList())
    }
    val activeBlocks = memoryBlocks(sections.active)
    val removals = mutableListOf<IntRange>()
    val superseded = mutableListOf<String>()
    for (block in activeBlocks) {
        if (block.fenced) continue
        for (line in block.lines) {
            val trimmed = line.body.trim()
            if (trimmed.length !in 2..120 || trimmed.startsWith("#")) continue
            val activeSigs = extractIncomingFactSignatures(trimmed)
            if (activeSigs.isEmpty()) continue
            if (activeSigs.any { activeSig -> incomingSignatures.any { incomingSig -> factsConflict(activeSig, incomingSig) } }) {
                removals += (line.start until line.start + line.raw.length)
                superseded += trimmed.removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim()
            }
        }
    }
    if (superseded.isEmpty()) {
        val mergedActive = appendMemoryFacts(sections.active, incoming)
        return MemorySupersedeResult(rejoinMemorySections(mergedActive, sections.history, sections.newline), emptyList())
    }
    val cleanedActive = omitMemoryRanges(sections.active, removals).replace(Regex("(?:\r?\n){3,}"), "${sections.newline}${sections.newline}").trimEnd()
    val updatedActive = appendMemoryFacts(cleanedActive, incoming)
    val historyAddition = superseded.joinToString(sections.newline) { old ->
        "- [已更新 $date] $old（原因：$reason）"
    }
    val updatedHistory = appendHistoryEntries(sections.history, historyAddition, sections.newline)
    return MemorySupersedeResult(rejoinMemorySections(updatedActive, updatedHistory, sections.newline), superseded)
}

/**
 * R3.6 / CR-017 (2A): Manual correction from the Memory Management card.
 * Moves the matching active line(s) into "## 已更新 / 历史记录" and writes [newFact] into the active section.
 */
internal fun correctMemoryFact(
    before: String,
    oldText: String,
    newFact: String,
    date: String,
    reason: String = "用户手工纠正",
): String {
    val cleanNew = newFact.trim()
    require(cleanNew.isNotEmpty()) { "纠正后的新内容不能为空" }
    val sections = splitMemorySections(before)
    val (remainingActive, moved) = removeMatchingActiveLines(sections.active, oldText, sections.newline)
    val updatedActive = appendMemoryFacts(remainingActive, cleanNew)
    val movedText = if (moved.isNotEmpty()) moved else listOf(oldText.trim().lines().firstOrNull { it.isNotBlank() }.orEmpty()).filter { it.isNotBlank() }
    val historyAddition = movedText.joinToString(sections.newline) { old ->
        "- [已更新 $date] $old（原因：$reason）"
    }
    val updatedHistory = if (historyAddition.isNotBlank()) appendHistoryEntries(sections.history, historyAddition, sections.newline) else sections.history
    return rejoinMemorySections(updatedActive, updatedHistory, sections.newline)
}

/**
 * R3.6 / CR-017 (2A): Mark an active fact as expired/superseded without deleting its history trail.
 */
internal fun archiveMemoryFact(
    before: String,
    oldText: String,
    date: String,
    reason: String = "用户标记已过期",
): String {
    val sections = splitMemorySections(before)
    val (remainingActive, moved) = removeMatchingActiveLines(sections.active, oldText, sections.newline)
    val movedText = if (moved.isNotEmpty()) moved else listOf(oldText.trim().lines().firstOrNull { it.isNotBlank() }.orEmpty()).filter { it.isNotBlank() }
    val historyAddition = movedText.joinToString(sections.newline) { old ->
        "- [已过期 $date] $old（原因：$reason）"
    }
    val updatedHistory = if (historyAddition.isNotBlank()) appendHistoryEntries(sections.history, historyAddition, sections.newline) else sections.history
    return rejoinMemorySections(remainingActive, updatedHistory, sections.newline)
}

private data class MemorySections(val active: String, val history: String, val newline: String)

private fun splitMemorySections(content: String): MemorySections {
    val newline = if (content.contains("\r\n")) "\r\n" else "\n"
    val headingRegex = Regex("(?m)^##\\s*已更新\\s*/\\s*历史记录[ \\t]*\\r?$")
    val match = headingRegex.find(content) ?: return MemorySections(content, "", newline)
    val start = match.range.first
    val afterHeading = content.substring(match.range.last + 1)
    val nextHeading = Regex("(?m)^#{1,2}\\s+").find(afterHeading)
    return if (nextHeading == null) {
        MemorySections(content.substring(0, start), content.substring(start), newline)
    } else {
        val histEnd = match.range.last + 1 + nextHeading.range.first
        val activeCombined = content.substring(0, start).trimEnd() + newline + newline + content.substring(histEnd).trimStart()
        MemorySections(activeCombined, content.substring(start, histEnd), newline)
    }
}

private fun appendHistoryEntries(existingHistory: String, entries: String, newline: String): String {
    if (entries.isBlank()) return existingHistory
    val trimmed = existingHistory.trimEnd()
    return if (trimmed.isEmpty()) {
        "$MEMORY_HISTORY_HEADING$newline$newline$entries$newline"
    } else {
        "$trimmed$newline$entries$newline"
    }
}

private fun rejoinMemorySections(active: String, history: String, newline: String): String {
    val h = history.trim()
    if (h.isEmpty()) return active
    val a = active.trimEnd()
    return if (a.isEmpty()) "$h$newline" else "$a$newline$newline$h$newline"
}

private fun removeMatchingActiveLines(active: String, target: String, newline: String): Pair<String, List<String>> {
    val targetKeys = target.lines()
        .map { it.trim() }
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { normalizeComparableFact(it) }
        .filter { it.isNotBlank() }
        .toSet()
    if (targetKeys.isEmpty()) return active to emptyList()
    val kept = mutableListOf<String>()
    val moved = mutableListOf<String>()
    active.replace("\r\n", "\n").lines().forEach { line ->
        val trimmed = line.trim()
        val key = normalizeComparableFact(trimmed)
        if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && key in targetKeys) {
            moved += trimmed.removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim()
        } else {
            kept += line
        }
    }
    val rebuilt = kept.joinToString(newline).replace(Regex("(?:\r?\n){3,}"), "$newline$newline").trimEnd()
    return (if (rebuilt.isEmpty()) "" else rebuilt + newline) to moved
}

private fun normalizeComparableFact(raw: String): String =
    raw.trim()
        .removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim()
        .replace(Regex("^(用户|本人|我)[ \\t]*"), "")
        .trimEnd('.', '。', '!', '！')

private data class FactSignature(
    val polarity: Int, // +1 positive, -1 negative, 0 attribute-value
    val group: String, // "pref", "consume", "use", "live", "work", "job", "name", "birthday"
    val target: String,
)

private fun extractIncomingFactSignatures(incoming: String): List<FactSignature> =
    incoming.replace("\r\n", "\n").lines()
        .flatMap { it.split(Regex("[，,；;]")) }
        .mapNotNull { parseFactSignature(it) }

private fun parseFactSignature(rawLine: String): FactSignature? {
    val base = rawLine.trim()
        .removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim()
        .replace(Regex("^(?:用户|本人|我)[ \\t]*"), "")
        .replace(Regex("^(?:现在|目前|已经|以后|最近|重新|又|改回|其实|本来)[ \\t]*"), "")
        .trimEnd('.', '。', '!', '！', '了')
    if (base.length < 2 || base.length > 80) return null
    val withoutReason = base.replace(Regex("^(?:戒糖|戒酒|戒咖啡|减脂|减肥|过敏)了?[，,\\s]*"), "").trim()
    val clean = if (withoutReason.length >= 3) withoutReason else base
    val negPref = Regex("^(?:不喜欢吃|不喜欢喝|不喜欢|不爱吃|不爱喝|不爱|讨厌|不偏好|不再喜欢吃|不再喜欢喝|不再喜欢|不再吃|不再喝|已经不吃|已经不喝|不吃|不喝|戒掉|戒了|戒)(.+)$").matchEntire(clean)
    if (negPref != null) {
        val target = normalizeTarget(negPref.groupValues[1])
        if (target.length >= 2) return FactSignature(-1, "pref", target)
    }
    val posPref = Regex("^(?:最喜欢吃|最喜欢喝|更喜欢吃|更喜欢喝|喜欢吃|喜欢喝|爱吃|爱喝|恢复吃|恢复喝|开始吃|开始喝|最喜欢|更喜欢|喜欢|偏好|爱)(.+)$").matchEntire(clean)
    if (posPref != null) {
        val target = normalizeTarget(posPref.groupValues[1])
        if (target.length >= 2) return FactSignature(1, "pref", target)
    }
    val negUse = Regex("^(?:不使用|不用|不再使用|不再用|不习惯用|不习惯)(.+)$").matchEntire(clean)
    if (negUse != null) {
        val target = normalizeTarget(negUse.groupValues[1])
        if (target.length >= 2) return FactSignature(-1, "use", target)
    }
    val posUse = Regex("^(?:习惯用|习惯使用|习惯|常用|使用)(.+)$").matchEntire(clean)
    if (posUse != null) {
        val target = normalizeTarget(posUse.groupValues[1])
        if (target.length >= 2) return FactSignature(1, "use", target)
    }
    val live = Regex("^(?:居住在|住在|定居在|搬到|搬去了)(.+)$").matchEntire(clean)
    if (live != null) {
        val target = normalizeTarget(live.groupValues[1])
        if (target.length >= 2) return FactSignature(0, "live", target)
    }
    val work = Regex("^(?:工作于|就职于|在(.{2,20})工作)(.*)$").matchEntire(clean)
    if (work != null) {
        val target = normalizeTarget(work.groupValues[1].ifBlank { work.groupValues[2] })
        if (target.length >= 2) return FactSignature(0, "work", target)
    }
    val job = Regex("^(?:职业是|是一名|是一位)(.+)$").matchEntire(clean)
    if (job != null) {
        val target = normalizeTarget(job.groupValues[1])
        if (target.length >= 2) return FactSignature(0, "job", target)
    }
    return null
}

private fun normalizeTarget(raw: String): String =
    raw.trim()
        .removePrefix("吃").removePrefix("喝").removePrefix("用")
        .trimEnd('了', '的', '呢', '吧', '呀', '。', '！', '!', '.')
        .trim()

private fun factsConflict(active: FactSignature, incoming: FactSignature): Boolean {
    if (active.group != incoming.group) return false
    return when (active.group) {
        "pref", "use" -> active.polarity != 0 && incoming.polarity != 0 &&
            active.polarity != incoming.polarity &&
            (active.target == incoming.target ||
                (minOf(active.target.length, incoming.target.length) >= 2 &&
                    (active.target.contains(incoming.target) || incoming.target.contains(active.target))))
        "live", "work", "job" -> active.target != incoming.target
        else -> false
    }
}

