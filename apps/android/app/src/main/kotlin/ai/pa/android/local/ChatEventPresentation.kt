package ai.pa.android.local

import kotlinx.serialization.json.JsonObject

internal enum class ChatNoticeKind { MEMORY, TODO, TASK, SCHEDULE, RESULT, OTHER }

internal enum class ChatBadgeCategory { MEMORY, TODO, TASK, SCHEDULE, RESULT, OTHER }

internal data class ChatNotice(
    val title: String,
    val detail: String,
    val taskId: String? = null,
    val kind: ChatNoticeKind = ChatNoticeKind.OTHER,
    val statusBadge: String? = null,
    val displayTitle: String? = null,
    val alarmAction: ChatAlarmAction? = null,
)

internal data class AttachedChatOperation(
    val id: String,
    val rawIndex: Int,
    val rawContent: String,
    val notice: ChatNotice,
)

internal data class AttachedOperationGroup(
    val id: String,
    val category: ChatBadgeCategory,
    val operations: List<AttachedChatOperation>,
)

internal data class ChatDisplayItem(
    val key: String,
    val event: JsonObject,
    val primaryRawIndex: Int,
    val rawIndices: IntRange,
    val notice: ChatNotice? = null,
    val attachedGroups: List<AttachedOperationGroup> = emptyList(),
)

private val progressEventTypes = setOf("state", "tool_start", "tool_end")
private val taskCompletedPattern = Regex("^任务「([^」]+)」已完成[：:]")
private val taskStatusPattern = Regex("^任务「([^」]+)」(等待电脑|尚未运行|失败|已停止)(?:[：:，,]\\s*(.*))?$", RegexOption.DOT_MATCHES_ALL)

/** Compact, phone-friendly preview of a task result body: no fences, no footers, at most 6 lines / 240 chars. */
internal fun compactTaskResultPreview(raw: String): String {
    val cleaned = raw
        .replace(Regex("(?m)^```[A-Za-z]*\\s*$"), "")
        .replace(Regex("\\n+—\\s*可在电脑[\\s\\S]*$"), "")
        .replace(Regex("\\n+完整结果与代码差异可在工作页查看。?\\s*$"), "")
        .trim()
    val lines = cleaned.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
    val head = lines.take(6).joinToString("\n")
    val clipped = if (head.length > 240) head.take(240).trimEnd() + "…" else head
    return if (lines.size > 6 || head.length > 240) "$clipped\n（共 ${lines.size} 行，完整结果点「查看任务」）" else clipped
}

/** Presentation-only projection: old stored events and result bytes stay intact. */
internal fun chatNotice(content: String, tasks: List<JsonObject>): ChatNotice {
    val completion = taskCompletedPattern.find(content)
    if (completion != null) {
        val title = completion.groupValues[1]
        // Only navigate when identity is unambiguous. A title is not a durable ID.
        val matches = tasks.filter { it.str("title") == title }
        val preview = compactTaskResultPreview(content.substring(completion.range.last + 1))
        return ChatNotice(
            title = "任务完成 · $title",
            detail = preview.ifBlank { "完整结果在任务页阅读" },
            taskId = matches.singleOrNull()?.str("id") ?: matches.lastOrNull()?.str("id"),
            kind = ChatNoticeKind.RESULT,
            statusBadge = "已完成",
            displayTitle = title,
        )
    }
    val statusMatch = taskStatusPattern.find(content)
    if (statusMatch != null) {
        val taskTitle = statusMatch.groupValues[1]
        val statusWord = statusMatch.groupValues[2]
        val reason = statusMatch.groupValues[3].trim()
        val matches = tasks.filter { it.str("title") == taskTitle }
        return ChatNotice(
            title = "任务「$taskTitle」$statusWord",
            detail = reason.ifBlank { content },
            taskId = matches.singleOrNull()?.str("id"),
            kind = ChatNoticeKind.RESULT,
            statusBadge = statusWord,
            displayTitle = taskTitle,
        )
    }
    return when {
        content.startsWith("本地执行回执：") -> {
            val detail = content.removePrefix("本地执行回执：").trim()
            ChatNotice(
                title = detail.lineSequence().firstOrNull().orEmpty().take(140),
                detail = detail,
                kind = classifyReceiptKind(detail),
                alarmAction = parseAlarmActionFromDetail(detail),
            )
        }
        content.startsWith("已在手机创建") -> {
            if (content.contains("定时")) {
                val badge = if (content.contains("尚未接通")) "草稿 · 待接通" else "草稿 · 待开启"
                val structuredSingle = Regex("^已在手机创建定时任务[：:]「([^」]+)」\\s*\\n([\\s\\S]+)$").find(content)
                if (structuredSingle != null) {
                    val scheduleTitle = structuredSingle.groupValues[1].trim()
                    val detailBody = structuredSingle.groupValues[2].trim()
                    ChatNotice(
                        title = "已创建定时任务",
                        detail = detailBody,
                        kind = ChatNoticeKind.SCHEDULE,
                        statusBadge = badge,
                        displayTitle = scheduleTitle,
                    )
                } else {
                    val structuredMulti = Regex("^已在手机创建\\s*(\\d+)\\s*个定时任务[：:]\\s*\\n([\\s\\S]+)$").find(content)
                    if (structuredMulti != null) {
                        ChatNotice(
                            title = "已创建定时任务",
                            detail = structuredMulti.groupValues[2].trim(),
                            kind = ChatNoticeKind.SCHEDULE,
                            statusBadge = badge,
                            displayTitle = "已记录 ${structuredMulti.groupValues[1]} 个定时任务",
                        )
                    } else {
                        ChatNotice(
                            title = "已创建定时任务",
                            detail = content,
                            kind = ChatNoticeKind.SCHEDULE,
                            statusBadge = badge,
                        )
                    }
                }
            } else {
                ChatNotice(
                    title = "已创建独立任务",
                    detail = content,
                    kind = ChatNoticeKind.TASK,
                )
            }
        }
        content.startsWith("记忆已撤销") -> ChatNotice(
            title = "资料记录",
            detail = content,
            kind = ChatNoticeKind.MEMORY,
        )
        else -> ChatNotice(content.lineSequence().firstOrNull().orEmpty().take(70), content)
    }
}

private fun parseAlarmActionFromDetail(detail: String): ChatAlarmAction? {
    Regex("系统闹钟未设置（(\\d{2}):(\\d{2})\\s*·\\s*([^）]+)）").find(detail)?.let { m ->
        return ChatAlarmAction(
            hour = m.groupValues[1].toIntOrNull() ?: 0,
            minute = m.groupValues[2].toIntOrNull() ?: 0,
            label = m.groupValues[3].trim(),
            isTimer = false,
            needsEnable = true,
        )
    }
    Regex("已调用系统时钟：设置系统闹钟\\s*(\\d{2}):(\\d{2})（([^）]+)）").find(detail)?.let { m ->
        return ChatAlarmAction(
            hour = m.groupValues[1].toIntOrNull() ?: 0,
            minute = m.groupValues[2].toIntOrNull() ?: 0,
            label = m.groupValues[3].trim(),
            isTimer = false,
            needsEnable = false,
        )
    }
    Regex("未能唤起系统时钟设置闹钟（(\\d{2}):(\\d{2})\\s*·\\s*([^；）]+)").find(detail)?.let { m ->
        return ChatAlarmAction(
            hour = m.groupValues[1].toIntOrNull() ?: 0,
            minute = m.groupValues[2].toIntOrNull() ?: 0,
            label = m.groupValues[3].trim(),
            isTimer = false,
            needsEnable = false,
        )
    }
    Regex("系统倒计时未启动（([^·）]+)·\\s*([^）]+)）").find(detail)?.let { m ->
        val secs = SystemAlarmConnector.parseDurationSeconds(m.groupValues[1]) ?: 60
        return ChatAlarmAction(
            seconds = secs,
            label = m.groupValues[2].trim(),
            isTimer = true,
            needsEnable = true,
        )
    }
    Regex("已调用系统时钟：开始\\s*(.+?)\\s*倒计时（([^）]+)）").find(detail)?.let { m ->
        val secs = SystemAlarmConnector.parseDurationSeconds(m.groupValues[1]) ?: 60
        return ChatAlarmAction(
            seconds = secs,
            label = m.groupValues[2].trim(),
            isTimer = true,
            needsEnable = false,
        )
    }
    return null
}

private fun isMemoryReceiptLine(line: String): Boolean =
    line.contains("记忆") || line.contains("资料") || line.contains("文档") || line.contains("profile.md")

private fun isTodoReceiptLine(line: String): Boolean =
    (line.contains("待办") || line.contains("事项") || line.contains("提醒")) &&
        !line.contains("系统闹钟") && !line.contains("系统倒计时")

private fun classifyReceiptKind(detail: String): ChatNoticeKind {
    val lines = detail.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
    val hasTodo = lines.any { it.contains("待办") || it.contains("事项") }
    val hasMemory = lines.any(::isMemoryReceiptLine)
    return when {
        hasTodo && !hasMemory -> ChatNoticeKind.TODO
        hasMemory -> ChatNoticeKind.MEMORY
        lines.any(::isTodoReceiptLine) -> ChatNoticeKind.TODO
        else -> ChatNoticeKind.OTHER
    }
}

private fun splitReceiptNotices(content: String): List<ChatNotice> {
    val detail = content.removePrefix("本地执行回执：").trim()
    val lines = detail.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
    if (lines.isEmpty()) return listOf(ChatNotice("处理记录", detail, kind = ChatNoticeKind.OTHER))
    val hasExplicitTodo = lines.any { it.contains("待办") || it.contains("事项") }
    val hasMemory = lines.any(::isMemoryReceiptLine)
    if (!hasExplicitTodo || !hasMemory) {
        val kind = classifyReceiptKind(detail)
        val header = when (kind) {
            ChatNoticeKind.MEMORY -> "资料记录"
            ChatNoticeKind.TODO -> "待办记录"
            else -> "处理记录"
        }
        return listOf(ChatNotice(header, detail, kind = kind, alarmAction = parseAlarmActionFromDetail(detail)))
    }
    val memoryLines = mutableListOf<String>()
    val todoLines = mutableListOf<String>()
    val otherLines = mutableListOf<String>()
    for (line in lines) {
        when {
            isMemoryReceiptLine(line) -> memoryLines += line
            isTodoReceiptLine(line) -> todoLines += line
            else -> otherLines += line
        }
    }
    return buildList {
        if (memoryLines.isNotEmpty()) add(ChatNotice("资料记录", memoryLines.joinToString("\n"), kind = ChatNoticeKind.MEMORY))
        if (todoLines.isNotEmpty()) add(ChatNotice("待办记录", todoLines.joinToString("\n"), kind = ChatNoticeKind.TODO))
        if (otherLines.isNotEmpty()) {
            val otherText = otherLines.joinToString("\n")
            add(ChatNotice("处理记录", otherText, kind = ChatNoticeKind.OTHER, alarmAction = parseAlarmActionFromDetail(otherText)))
        }
    }
}

private fun canAttachToReply(
    replyContent: String,
    alreadyAttached: List<AttachedChatOperation>,
    rawContent: String,
    notice: ChatNotice,
): Boolean {
    if (rawContent.startsWith("本地执行回执：") || rawContent.startsWith("已在手机创建")) return true
    if (notice.kind == ChatNoticeKind.RESULT) {
        val hasDispatchedTask = alreadyAttached.any {
            it.notice.kind == ChatNoticeKind.TASK || it.notice.kind == ChatNoticeKind.SCHEDULE
        }
        if (hasDispatchedTask) return true
        val title = notice.displayTitle
        if (!title.isNullOrBlank() && replyContent.contains(title)) return true
        if (replyContent.contains("独立任务") || replyContent.contains("定时任务") || replyContent.contains("任务页")) return true
    }
    return false
}

private fun groupAttachedOperations(replyKey: String, operations: List<AttachedChatOperation>): List<AttachedOperationGroup> {
    if (operations.isEmpty()) return emptyList()
    val hasTaskCreation = operations.any { it.notice.kind == ChatNoticeKind.TASK }
    val grouped = LinkedHashMap<ChatBadgeCategory, MutableList<AttachedChatOperation>>()
    for (op in operations) {
        val category = when (op.notice.kind) {
            ChatNoticeKind.MEMORY -> ChatBadgeCategory.MEMORY
            ChatNoticeKind.TODO -> ChatBadgeCategory.TODO
            ChatNoticeKind.TASK -> ChatBadgeCategory.TASK
            ChatNoticeKind.SCHEDULE -> ChatBadgeCategory.SCHEDULE
            ChatNoticeKind.RESULT -> if (hasTaskCreation) ChatBadgeCategory.TASK else ChatBadgeCategory.RESULT
            ChatNoticeKind.OTHER -> ChatBadgeCategory.OTHER
        }
        grouped.getOrPut(category) { mutableListOf() }.add(op)
    }
    return grouped.entries.map { (category, list) ->
        AttachedOperationGroup(
            id = "$replyKey:${category.name}",
            category = category,
            operations = list,
        )
    }
}

/**
 * Projects flat stored chat events into display rows where same-turn receipts/dispatches/task
 * updates attach cleanly to their parent assistant reply while preserving raw index ranges.
 */
internal fun projectChatDisplayItems(
    events: List<JsonObject>,
    tasks: List<JsonObject>,
): List<ChatDisplayItem> {
    val result = mutableListOf<ChatDisplayItem>()
    var i = 0
    while (i < events.size) {
        val event = events[i]
        val type = event.str("type")
        val id = event.str("id").ifBlank { "row-$i" }
        val content = event.str("content")
        if (type == "reply") {
            val attached = mutableListOf<AttachedChatOperation>()
            var end = i
            var j = i + 1
            while (j < events.size && events[j].str("type") in progressEventTypes) {
                val child = events[j]
                val childId = child.str("id").ifBlank { "row-$j" }
                val childContent = child.str("content")
                val childNotice = chatNotice(childContent, tasks)
                if (!canAttachToReply(content, attached, childContent, childNotice)) break
                if (childContent.startsWith("本地执行回执：")) {
                    splitReceiptNotices(childContent).forEachIndexed { partIdx, splitNotice ->
                        attached += AttachedChatOperation(
                            id = "$childId:$partIdx",
                            rawIndex = j,
                            rawContent = childContent,
                            notice = splitNotice,
                        )
                    }
                } else {
                    attached += AttachedChatOperation(
                        id = childId,
                        rawIndex = j,
                        rawContent = childContent,
                        notice = childNotice,
                    )
                }
                end = j
                j++
            }
            result += ChatDisplayItem(
                key = id,
                event = event,
                primaryRawIndex = i,
                rawIndices = i..end,
                attachedGroups = groupAttachedOperations(id, attached),
            )
            i = end + 1
        } else {
            val notice = if (type in progressEventTypes) chatNotice(content, tasks) else null
            result += ChatDisplayItem(
                key = id,
                event = event,
                primaryRawIndex = i,
                rawIndices = i..i,
                notice = notice,
            )
            i++
        }
    }
    return result
}

internal fun displayIndexForRawEvent(items: List<ChatDisplayItem>, rawIndex: Int): Int? {
    if (items.isEmpty()) return null
    val exact = items.indexOfFirst { rawIndex in it.rawIndices }
    if (exact >= 0) return exact
    return rawIndex.coerceIn(0, items.lastIndex)
}
