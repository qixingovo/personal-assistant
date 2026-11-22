package ai.pa.android.local

/**
 * R3.1 / R3.2: Deterministic taxonomy, provenance, scope and deletion boundary descriptions
 * for personal memory items. Task execution state is never classified as long-term memory.
 */
internal enum class MemoryCategory(val code: String, val label: String) {
    FACT("fact", "个人事实"),
    PREFERENCE("preference", "偏好"),
    GOAL("goal", "目标"),
    TEMPORARY("temporary", "临时上下文"),
    ;

    companion object {
        fun fromCode(code: String): MemoryCategory? = entries.firstOrNull { it.code.equals(code.trim(), ignoreCase = true) }
    }
}

internal object MemoryTaxonomy {
    private val temporaryPattern = Regex(
        "最近|这周|本周|这几天|这阵子|目前暂时|暂时|临时|出差|考试期间|这学期|这个月|本月|这周末|近期",
    )
    private val goalPattern = Regex(
        "目标|计划|打算|准备|正在学习|想学|要学|想要达成|冲刺|考证|打卡|坚持|减脂|备考|学习路线",
    )
    private val preferencePattern = Regex(
        "喜欢|不喜欢|爱吃|不爱吃|爱喝|不爱喝|讨厌|偏好|习惯|常用|不用|不使用|不吃|不喝|戒糖|戒酒|忌口|过敏|更倾向|prefer|like|dislike",
        RegexOption.IGNORE_CASE,
    )

    fun classify(content: String, path: String = "", hint: String = ""): MemoryCategory {
        MemoryCategory.fromCode(hint)?.let { return it }
        val text = content.trim()
        return when {
            temporaryPattern.containsMatchIn(text) -> MemoryCategory.TEMPORARY
            goalPattern.containsMatchIn(text) || path.startsWith("learning/") || path.startsWith("projects/") -> MemoryCategory.GOAL
            preferencePattern.containsMatchIn(text) -> MemoryCategory.PREFERENCE
            else -> MemoryCategory.FACT
        }
    }

    fun scopeLabel(path: String): String = when {
        path == "profile.md" -> "全局个人资料"
        path.startsWith("life/") -> "生活领域"
        path.startsWith("learning/") -> "学习领域"
        path.startsWith("projects/") -> "项目领域"
        else -> "个人资料"
    }

    fun confidenceNote(memoryMode: String, status: String, source: String): String = when {
        source.contains("手工纠正") -> "用户手工纠正，优先级高于旧记录"
        source.contains("标记过期") -> "用户标记已过期，不再作为当前事实召回"
        source.contains("整理重复行") -> "用户确认整理重复短句"
        memoryMode == "append" -> "用户明确要求记录（高确定性）"
        memoryMode == "proposal" && status == "applied" -> "助理整理并经你确认保存"
        memoryMode == "proposal" && status == "pending" -> "助理从对话推测，待你确认后才生效"
        memoryMode == "proposal" && status == "rejected" -> "助理推测，已由你忽略（未写入资料）"
        else -> "本地资料记录"
    }

    fun deletionScopeNotice(): String =
        "• 纠正 / 标记过期：旧条目移入文档「已更新 / 历史记录」，立即不再作为当前事实注入模型。\n" +
            "• 撤销保存 / 归档文档：移出当前资料与模型召回，原文保留在手机应用归档区。\n" +
            "• 历史聊天记录：仅作对话流水留存，不会反向覆盖已更新或已归档的当前资料。\n" +
            "• 已导出的备份文件：历史 ZIP 快照不会自动改写，重新导出后才反映最新状态。"
}
