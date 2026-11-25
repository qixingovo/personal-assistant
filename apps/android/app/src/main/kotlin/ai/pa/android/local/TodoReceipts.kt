package ai.pa.android.local

/** Presentation-only batching; todo rows and reminder scheduling remain independent. */
internal data class TodoSaveEntry(
    val title: String,
    val timeDesc: String,
    val sharedTimeDesc: String,
)

internal fun formatTodoSaveReceipts(entries: List<TodoSaveEntry>): List<String> {
    if(entries.isEmpty()) return emptyList()
    if(entries.size == 1) {
        val entry = entries.single()
        return listOf("待办已保存：${entry.title}${entry.timeDesc}。")
    }
    val header = "待办已保存 ${entries.size} 项："
    val sharedTime = entries.map { it.sharedTimeDesc }.distinct().singleOrNull()
    val body = if(sharedTime != null) {
        entries.joinToString("、") { it.title } + "。\n$sharedTime。"
    } else {
        "\n" + entries.joinToString("\n") { "· ${it.title}${it.timeDesc}" }
    }
    return listOf(header + body)
}

internal fun mergeTodoReminderReceipts(
    receipts: List<String>,
    batchCount: Int = 1,
    reminder: String = "",
): List<String> {
    val merged = receipts.distinct()
    if(batchCount <= 1 || reminder.isNotEmpty()) return merged
    return merged.map { receipt ->
        when {
            !receipt.contains("你希望提前多久提醒？") -> receipt
            receipt.startsWith("已按截止时间安排本地提醒") ->
                receipt.replace("；你希望提前多久提醒？可在今日页调整。", "；可在今日页调整对应待办的提前量。")
            else -> {
                val suffix = when {
                    receipt.contains("系统通知权限未开启") -> "系统通知权限未开启，当前提醒未生效。"
                    receipt.contains("系统通知尚未接通") -> "系统通知尚未接通，当前提醒未生效。"
                    else -> "当前提醒未生效。"
                }
                "这 $batchCount 项待办的提醒提前量可在今日页逐项补充；$suffix"
            }
        }
    }.distinct()
}
