package ai.pa.android.local

/** Bounded references use only recent USER text, never assistant claims or task output. */
internal object MemoryIntent {
    private val request = Regex("记住|记下|记一下|记录|保存|写入|写进|写进去|存进去|记进去|存下来|记下来|(?:计入|记入|记到|存入|存到|写入|写进).{0,6}(?:记忆|资料)|remember", RegexOption.IGNORE_CASE)
    private val shortAffirmation = Regex("^(?:好|好的|好吧|嗯|嗯嗯|行|可以|要|需要|确认|是的|对|写|写吧|存|存吧|记|记吧|直接写|直接写入|直接保存|直接存|写入吧|写进去吧|保存吧)[。！!~～]*$")
    private val assistantMemoryOffer = Regex("(?:写入|写进|记入|记到|存入|存到|保存|记录).{0,16}(?:记忆|资料|列表|内容|信息|进去).{0,6}(?:吗|？|\\?)|需要.*(?:写入|写进|保存|记入|记录)")
    private val veto = Regex("不要|别记|先别|不必|不用|别保存|别记录|猜测|假设|例如|举例|测试数据|他说|她说|小说|故事|台词|引用|如果")
    private val questionOrComplaint = Regex("[？?]$|(?:^|[，,。！!\\s])(?:为什么|为何|怎么没|咋没|凭什么|哪里|在哪|有没有|是否|能不能|可以吗).*(?:记住|记下|记录|保存|写入|入库|存入|记入)|(?:记住|记下|记录|保存|写入|记入).*(?:了吗|没有|没[？?]?$|在哪|到哪)")
    private val reference = Regex("^(?:(?:请|帮我|麻烦|你|把|将|再|也)*)?(?:(?:这(?:个|条|些)?|刚才(?:的)?|上面(?:的)?)?(?:记住|记下|记一下|记录(?:下|一下)?|保存(?:下|一下)?)(?:(?:这(?:个|条|些)?|刚才(?:的)?|上面(?:的)?)|(?:到|进|入|在)?(?:个人)?资料)?|(?:计入|记入|存入)(?:个人)?资料)$")
    private val todoReminderSignal = Regex("提醒|待办|todo|remind", RegexOption.IGNORE_CASE)
    private val personalFactSignal = Regex("个人资料|资料库|长期记忆|喜欢|爱吃|爱喝|偏好|习惯|戒糖|不吃|不喝|讨厌|口味|名字|住在|居住|工作")
    data class Authority(val evidence: String, val antecedent: String? = null)

    fun requested(message: String): Boolean =
        request.containsMatchIn(message) &&
            !veto.containsMatchIn(message) &&
            !questionOrComplaint.containsMatchIn(message.trim()) &&
            !ExecutionPolicy.isAssistantComplaintOrNegation(message)

    fun isBareMemoryReference(message: String): Boolean {
        val clean = message.replace(Regex("[\\s，。！？!?,；;：:]"), "")
        return reference.matches(clean) && requested(message)
    }

    /** True when user explicitly asks to write/save, OR sends a short affirmative ("写入"/"好的"/"可以") right after the assistant offered to write to memory. */
    fun requestedWithContext(message: String, priorReply: String?): Boolean {
        if (veto.containsMatchIn(message)) return false
        if (requested(message)) return true
        val clean = message.trim()
        return clean.length <= 12 &&
            shortAffirmation.matches(clean) &&
            !priorReply.isNullOrBlank() &&
            assistantMemoryOffer.containsMatchIn(priorReply)
    }

    /** True when words like "记住/记录" are clearly requesting a reminder/todo (e.g. "记住等一下提醒我"), not a personal fact memory. */
    fun isPureTodoOrReminderRequest(message: String): Boolean =
        todoReminderSignal.containsMatchIn(message) && !personalFactSignal.containsMatchIn(message)
    fun resolve(message: String, priorUsers: List<String>): Authority {
        if (!requested(message)) return Authority(message)
        val clean = message.replace(Regex("[\\s，。！？!?,；;：:]"), "")
        if (!reference.matches(clean)) return Authority(message)
        for (prior in priorUsers.asReversed().take(3)) {
            val previous = prior.replace(Regex("[\\s，。！？!?,；;：:]"), "")
            if (reference.matches(previous) && requested(prior)) continue
            val fact = simpleFact(prior) ?: return Authority(message)
            return Authority("请记住：$fact", prior)
        }
        return Authority(message)
    }

    /** Deterministic fallback only for an unambiguous, short self-declared personal fact. */
    fun simpleFact(source: String): String? {
        if (veto.containsMatchIn(source) || source.length > 180 || Regex("[？?\n]|提醒|待办|明天|后天|上课|安排|任务").containsMatchIn(source)) return null
        val stripped = source.trim().replace(Regex("^(?:请|帮我|你|麻烦|把|将|再|也)*(?:记住|记下|记一下|记录(?:下|一下)?|保存(?:下|一下)?|计入(?:个人)?资料|记入(?:个人)?资料)[：:，,\\s]*"), "").trim().trimEnd('。', '！', '!')
        if (!Regex("^(?:我|本人)(?:现在|目前|已经|最近)?(?:喜欢|不喜欢|爱吃|爱喝|不爱|不吃|不喝|不再|戒|讨厌|偏好|习惯|常用|不用|不使用|叫|的名字是|是|住在|居住在|搬到|搬去了|在.{1,12}工作|正在学习|学习)").containsMatchIn(stripped)) return null
        if (Regex("(?:吗|呢|是否|好像|可能|也许|猜|听说)|[；;]|(?:但是|不过|他说|她说|也喜欢|也爱|而且|以及)").containsMatchIn(stripped)) return null
        return stripped.takeIf { it.length in 4..120 }
    }

    /** Strip only existing short fact lines; retain complex Markdown for confirmation. */
    fun delta(before: String, content: String): String {
        return appendMemoryFacts(before, content).removePrefix(before).trim()
    }

    private val groundingVeto = Regex("不要|别记|先别|不必|不用|别保存|别记录|猜测|假设|例如|举例|测试数据|他说|她说|台词|引用|如果")
    private val topicSwitch = Regex("^(?:帮我写|写个|写一|讲个|讲一|创建.*任务|新建.*任务|帮我.*任务|每天|每周|定时|明天|后天|提醒我)")

    fun grounded(evidence: String, content: String): Boolean {
        if (groundingVeto.containsMatchIn(evidence)) return false
        val authorizedClauses = mutableListOf<String>()
        for (sentence in evidence.split(Regex("[；;。！!？?\\n]"))) {
            var active = false
            for (clause in sentence.split(Regex("[，,]"))) {
                val trimmed = clause.trim()
                if (trimmed.isEmpty()) continue
                when {
                    veto.containsMatchIn(trimmed) -> active = false
                    requested(trimmed) -> {
                        active = true
                        authorizedClauses += trimmed
                    }
                    active && !topicSwitch.containsMatchIn(trimmed) -> authorizedClauses += trimmed
                    else -> active = false
                }
            }
        }
        val authorized = authorizedClauses.joinToString("\n")
        if (authorized.isBlank()) return false
        fun key(text: String) = text.replace(Regex("用户|本人|我|你"), "").replace(Regex("[\\s\\p{P}]"), "")
        val facts = content.lines().filter { it.isNotBlank() && !it.trim().startsWith("#") }.map(::key).filter { it.isNotEmpty() }
        val proof = key(authorized)
        return facts.isNotEmpty() && facts.all { it.length >= 2 && proof.contains(it) }
    }

    /** Explicit user request to save completed task results into memory: verify content is grounded in real task output. */
    fun groundedInTaskResult(userMessage: String, taskEvidence: String, content: String, priorReply: String? = null): Boolean {
        if (!requestedWithContext(userMessage, priorReply) || groundingVeto.containsMatchIn(userMessage) || taskEvidence.isBlank()) return false
        val corpus = (userMessage + "\n" + taskEvidence).lowercase()
        val corpusCompact = corpus.replace(Regex("[\\s\\p{P}]"), "")
        val lines = content.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("#") }
        if (lines.isEmpty()) return false
        val tokenRegex = Regex("[a-z0-9_.-]{2,}|[\\u4e00-\\u9fff]{2,}")
        val tokens = lines.flatMap { line ->
            tokenRegex.findAll(line.lowercase()).map { it.value }.toList()
        }.distinct()
        if (tokens.isEmpty()) return false
        val matched = tokens.count { tok -> tok in corpus || tok.replace(Regex("[\\s\\p{P}]"), "") in corpusCompact }
        return matched >= 2 && matched * 100 / tokens.size >= 50
    }
}
