package ai.pa.android.local

/** Conservative local authority checks; a model plan is a proposal, never an execution receipt. */
internal object ExecutionPolicy {
    fun normalizePath(raw: String) = raw.trim().split('/').joinToString("/") { it.trim() }
    private fun compact(value: String) = value.replace(Regex("[\\s\\p{P}]"), "")
    fun explicitMemory(source: String, content: String): Boolean {
        return MemoryIntent.grounded(source, content)
    }
    fun todoAllowed(source: String): Boolean =
        !Regex("不要(?:记录|提醒|添加)|别(?:记录|提醒|添加)|只是举例|测试数据").containsMatchIn(source) &&
            Regex("待办|提醒|记得|记一下|记下|记录|安排|todo|remind me|add .*task", RegexOption.IGNORE_CASE).containsMatchIn(source)
    fun todoGrounded(title: String, source: String): Boolean {
        val target = compact(title.replace(Regex("我|要"), ""))
        return target.isNotBlank() && compact(source.replace(Regex("我|要"), "")).contains(target) &&
            !Regex("喜欢|口味|偏好|爱吃").containsMatchIn(title)
    }
    fun timeEvidence(due: String, source: String): String {
        if(due.isBlank()) return ""
        val normalized = due.filterNot { it.isWhitespace() }
        // Retain exact source spelling, never invent an absolute date or a timezone.
        for(start in source.indices) for(end in start + 1..source.length) {
            val part = source.substring(start,end)
            if(part.filterNot { it.isWhitespace() } == normalized) return part.trim()
            if(part.filterNot { it.isWhitespace() }.length > normalized.length) break
        }
        return ""
    }
    fun reminderText(source: String): String = Regex("提前\\s*\\d+\\s*(?:分钟|分|小时|天)|(?:当天|当时|到时|准时)提醒").find(source)?.value.orEmpty()
    fun scheduleAllowed(source: String): Boolean =
        !Regex("不要(?:创建|设置|安排|定时)|别(?:创建|设置|安排|定时)|只是举例|测试数据").containsMatchIn(source) &&
            Regex("定时|每天|每日|每周|每晚|每早|每月|定期|周期|循环|every\\s+day|daily|weekly|monthly|schedule", RegexOption.IGNORE_CASE).containsMatchIn(source)
    fun scheduleTimeEvidence(schedule: String, source: String): String =
        timeEvidence(schedule, source).ifBlank { schedule.trim().replace('\n', ' ').replace('\r', ' ').take(160) }
    fun shortOnly(source: String): Boolean = Regex("短故事|小故事|笑话|两句话").containsMatchIn(source) &&
        !Regex("复杂|详细|长篇|调研|研究|代码|编程|并行|独立任务|项目|分析报告").containsMatchIn(source)
    fun replyContent(reply: String): String {
        // Legacy model replies often pre-announce writes. Keep narrative before the first claim.
        val marker = Regex("(?:另外[，,]?\\s*)?(?:我已|已帮你|已为你|已经帮你|已记下|已记录|已保存|已列入|已设置|已整理)|(?:^|[。！!\\n])\\s*(?:(?:好(?:的)?|行|嗯|明白|收到)[，,。！!：:\\s]*)?(?:(?:我)?(?:已经|已)?(?:记下(?:了)?|记录(?:好|了)|保存(?:好|了)|记住(?:了)|计入|记入)(?:[：:，,。！!\\s]|个人资料|资料|$)|把[\\s\\S]{0,160}(?:计入|记入|保存到)(?:个人)?资料)").find(reply)
        return (if(marker == null) reply else reply.substring(0,marker.range.first)).trim().trimEnd('—','-','；',';','，',',')
    }

    /** Local text fallback only; acknowledgement is not persistence or an inferred fact. */
    fun conversationalFallback(source: String): String {
        val fact = MemoryIntent.simpleFact(source)
        val subject = fact?.replaceFirst(Regex("^(?:本人|我)"), "你")
        return when {
            fact != null && Regex("^(?:我|本人)(?:喜欢吃|爱吃).+").matches(fact) -> "${subject}呀，平时更喜欢哪种做法？"
            fact != null && Regex("^(?:我|本人)(?:喜欢喝|爱喝).+").matches(fact) -> "${subject}呀，平时更喜欢哪种口味？"
            subject != null -> "原来$subject。你愿意再多说一点吗？"
            else -> "我在听，你可以接着说。"
        }
    }

    fun memoryReply(receipts: List<String>): String = when {
        receipts.any { it.startsWith("记忆已更新：") } -> "已更新你的资料，旧记录已移入「已更新 / 历史记录」，不再作为当前事实。"
        receipts.any { it.startsWith("记忆已保存：") } -> "这条内容已写入资料，可在资料 → 记忆管理查看或撤销。"
        receipts.any { it.startsWith("记忆待确认：") } -> "这条内容先放在待确认中，确认后才会写入资料。"
        receipts.any { it.startsWith("资料已包含") } -> "资料里已有这条内容，这次没有重复追加。"
        else -> "你想让我记住哪条具体信息？"
    }
}
