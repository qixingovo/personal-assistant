package ai.pa.android.local

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Pure display-layer formatting for user-facing Library & Memory views.
 * Never mutates stored Markdown or Agent retrieval payloads; machine metadata
 * (evidence comments, source quotes, raw UUIDs) stays intact on disk for Agent/DOCX/audit.
 */
internal object LibraryPresentation {
    private val htmlCommentPattern = Regex("<!--\\s*.*?\\s*-->")
    private val attachmentWikiPattern = Regex("\\[\\[attachment:[^\\]]+\\]\\]")
    private val uuidPattern = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val boldPattern = Regex("\\*\\*(.+?)\\*\\*|__(.+?)__")
    private val compactDateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** Returns true for auto-generated trace/metadata lines that should not clutter concise user views. */
    fun isAuxiliaryMetadataLine(rawLine: String): Boolean {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("<!--") && trimmed.endsWith("-->")) return true
        val bulletStripped = trimmed
            .removePrefix("- ").removePrefix("* ").removePrefix("+ ")
            .trim()
        val unbolded = boldPattern.replace(bulletStripped) { it.groupValues[1].ifEmpty { it.groupValues[2] } }.trim()
        if (unbolded.startsWith("来源摘录：") || unbolded.startsWith("来源摘录:")) return true
        if (unbolded.startsWith("佐证附件：") || unbolded.startsWith("佐证附件:")) {
            val rest = unbolded.substringAfter('：', unbolded.substringAfter(':', "")).trim()
            if (rest.isEmpty() || attachmentWikiPattern.replace(rest, "").replace(Regex("[\\s,，、;；]+"), "").isEmpty()) {
                return true
            }
        }
        if (attachmentWikiPattern.replace(bulletStripped, "").trim().isEmpty()) return true
        return false
    }

    /** Strips inline machine comments and attachment IDs while preserving Markdown bold/prose structure. */
    fun stripMachineInline(text: String): String = text
        .replace(htmlCommentPattern, "")
        .replace(attachmentWikiPattern, "")
        .replace(Regex("[ \\t]{2,}"), " ")
        .trim()

    /** Plain-text display for Memory Hub cards and dialogs (removes HTML comments and raw ** markers). */
    fun cleanMemoryText(text: String): String {
        val cleaned = stripMachineInline(text)
            .lines()
            .filterNot { isAuxiliaryMetadataLine(it) }
            .joinToString("\n") { line ->
                boldPattern.replace(line) { it.groupValues[1].ifEmpty { it.groupValues[2] } }.trim()
            }
            .trim()
        return cleaned.ifBlank { stripMachineInline(text) }
    }

    /** Formats ISO-8601 timestamps into concise local time (yyyy-MM-dd HH:mm). */
    fun formatCompactTime(raw: String, zone: ZoneId = ZoneId.systemDefault()): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        runCatching { Instant.parse(text).atZone(zone).format(compactDateTime) }.getOrNull()?.let { return it }
        runCatching { OffsetDateTime.parse(text).atZoneSameInstant(zone).format(compactDateTime) }.getOrNull()?.let { return it }
        runCatching { ZonedDateTime.parse(text).withZoneSameInstant(zone).format(compactDateTime) }.getOrNull()?.let { return it }
        runCatching { LocalDateTime.parse(text).format(compactDateTime) }.getOrNull()?.let { return it }
        return text.take(16)
    }

    /** Converts internal source tokens (e.g. personal-draft:<uuid>) into short user-friendly labels. */
    fun formatFriendlySource(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        return when {
            text.startsWith("personal-draft:", ignoreCase = true) -> "资料确认入库"
            text.startsWith("文档原文") -> "文档编辑"
            text.startsWith("user:", ignoreCase = true) -> {
                val body = stripMachineInline(text.removePrefix("user:").removePrefix("USER:").trim())
                    .replace(uuidPattern, "").trim()
                if (body.isEmpty()) "对话记录" else if (body.length > 26) body.take(26) + "…" else body
            }
            text.startsWith("chat:", ignoreCase = true) || text.startsWith("assistant:", ignoreCase = true) -> "对话保存"
            else -> {
                val clean = stripMachineInline(text).replace(uuidPattern, "").trim(' ', ':', '：', '-', '·')
                if (clean.isEmpty()) "本地记录" else if (clean.length > 26) clean.take(26) + "…" else clean
            }
        }
    }

    /** Short Chinese display name for a stored Markdown path. */
    fun formatFriendlyPath(path: String): String {
        val clean = path.trim()
        return when {
            clean == "profile.md" -> "个人资料"
            clean.startsWith("awards/") -> "获奖记录"
            clean.startsWith("life/diary/") -> "日记"
            clean.startsWith("life/") -> "生活资料"
            clean.startsWith("learning/") -> "学习资料"
            clean.startsWith("projects/") -> "项目资料"
            clean.startsWith("todo/") -> "待办"
            else -> clean.substringAfterLast('/').removeSuffix(".md").ifBlank { clean }
        }
    }

    /**
     * Produces concise user-facing Markdown for document reading while leaving the stored file
     * completely intact for Agent retrieval, evidence links, DOCX filling, and raw editing.
     */
    fun condenseMarkdownForUser(rawMarkdown: String): String {
        if (rawMarkdown.isBlank()) return ""
        val lines = rawMarkdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = mutableListOf<String>()
        var inFrontMatter = lines.firstOrNull()?.trim() == "---"
        var fence: String? = null
        var skippingMetaSection = false

        for ((index, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()
            if (index == 0 && inFrontMatter) continue
            if (inFrontMatter) {
                if (trimmed == "---" || trimmed == "...") inFrontMatter = false
                continue
            }
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                val marker = trimmed.take(3)
                fence = if (fence == null) marker else if (fence == marker) null else fence
                if (!skippingMetaSection) out += rawLine
                continue
            }
            if (fence != null) {
                if (!skippingMetaSection) out += rawLine
                continue
            }

            if (trimmed.startsWith("## ")) {
                val heading = trimmed.removePrefix("## ").trim()
                skippingMetaSection = heading in setOf("来源摘录", "佐证附件")
                if (skippingMetaSection) continue
            } else if (skippingMetaSection) {
                if (trimmed.startsWith("# ")) {
                    skippingMetaSection = false
                } else {
                    continue
                }
            }

            if (isAuxiliaryMetadataLine(rawLine)) continue

            val cleaned = rawLine
                .replace(htmlCommentPattern, "")
                .replace(attachmentWikiPattern, "")
                .trimEnd()
            if (trimmed.isNotEmpty() && cleaned.trim().isEmpty()) continue
            if (cleaned.isBlank()) {
                if (out.isNotEmpty() && out.last().isNotBlank()) out += ""
            } else {
                out += cleaned
            }
        }
        while (out.isNotEmpty() && out.last().isBlank()) out.removeAt(out.lastIndex)
        return out.joinToString("\n")
    }
}
