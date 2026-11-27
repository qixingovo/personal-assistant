package ai.pa.android.local

/** Narrow correction for educational text deliverables; other coding work stays on PC. */
internal object TaskRouting {
    fun kind(proposed: String, request: String): String {
        if(proposed != "coding") return proposed
        val text = request.lowercase()
        val educational = Regex("学习计划|学习路线|课程大纲|复习计划|教学大纲|study plan|learning plan|learning roadmap|course outline").containsMatchIn(text)
        if(!educational) return proposed
        val affirmative = text.replace(Regex("(?:不需要|不用|不要|不会|不涉及|无需)[^。；;\\n]{0,50}(?:执行|运行|操作|修改|部署)[^。；;\\n]*"), "")
        val needsExecution = Regex("(?:在|到|连接|使用|操作|打开|on|connect to).{0,20}(?:电脑|计算机|本地项目|服务器|computer|my pc)|(?:执行|运行|部署|安装依赖|修改文件|修改项目|run|execute|deploy).{0,30}(?:代码|脚本|命令|测试|项目|code|script|command|tests)|(?:读取|扫描|修改).{0,15}(?:本地|电脑|目录|文件)|[a-z]:\\\\|/(?:home|users|workspace)/").containsMatchIn(affirmative)
        return if(needsExecution) proposed else "general"
    }

    private val longDeliverableHints = Regex(
        "四周|多周|学习计划|完整计划|详细计划|课程大纲|大纲|长篇|完整报告|分析报告|深度报告|调研报告|综述|指南|手册|自查清单|每天|每日|每周|分阶段|逐周|逐天|comprehensive|detailed plan|roadmap|syllabus|report",
        RegexOption.IGNORE_CASE,
    )

    /** Pure budget-tier classifier for independent cloud text tasks; main chat stays lightweight. */
    fun needsExtendedBudget(title: String, prompt: String): Boolean {
        val combined = "$title\n$prompt"
        return prompt.length >= 160 || longDeliverableHints.containsMatchIn(combined)
    }

    /** Phase 2: Infer default execution role & 3-phase pipeline mode for coding tasks. */
    fun inferRoleAndPipeline(title: String, prompt: String): Pair<String, Boolean> {
        val combined = "$title\n$prompt".lowercase()
        val hasPipelineCue = Regex("三阶段|先调研再|先分析再修改并验证|严格验收|流水线").containsMatchIn(combined)
        if (hasPipelineCue) return "implement" to true
        val hasWriteCue = Regex("修改|编写|新建|创建|重构|修复|实现|补充|删除|加上|优化|写一个|写入|edit|write|fix|implement|refactor|create").containsMatchIn(combined)
        val hasExploreCue = Regex("调研|只读|查看|检查|梳理|分析代码|看看结构|阅读源码|explore|inspect|read only|audit").containsMatchIn(combined)
        val hasPlanCue = Regex("规划|方案设计|架构设计|拆解步骤|plan only").containsMatchIn(combined)
        val hasVerifyCue = Regex("只跑测试|验收测试|运行验证|verify only|run tests").containsMatchIn(combined)
        return when {
            hasVerifyCue && !hasWriteCue -> "verification" to false
            hasPlanCue && !hasWriteCue -> "plan" to false
            hasExploreCue && !hasWriteCue -> "explore" to false
            else -> "implement" to false
        }
    }
}
