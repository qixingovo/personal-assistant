package ai.pa.android.local

/** Conservative local authority checks; a model plan is a proposal, never an execution receipt. */
internal object ExecutionPolicy {
    fun normalizePath(raw: String) = raw.trim().split('/').joinToString("/") { it.trim() }
    private fun compact(value: String) = value.replace(Regex("[\\s\\p{P}]"), "")
    fun explicitMemory(source: String, content: String): Boolean {
        return MemoryIntent.grounded(source, content)
    }
    fun isAssistantComplaintOrNegation(source: String): Boolean {
        val clean = source.trim()
        if (clean.isEmpty()) return false
        return Regex("(?:^|[，,。！!？?\\s])(?:你)?(?:没有|没|未|并未|并没有|怎么没|为什么没|咋没|还没|忘了|忘记)(?:帮我|给我)?(?:真正)?(?:设置|设|定|建|添加|保存|安排|创建|开启|记|提醒)").containsMatchIn(clean) ||
            Regex("^(?:你)?(?:没有|没)(?:设置|设|定|建|提醒|记)(?:好|上|过)?").containsMatchIn(clean)
    }

    fun todoAllowed(source: String): Boolean =
        !isAssistantComplaintOrNegation(source) &&
            detectDirectTodoMutation(source) == null &&
            !Regex("不要(?:记录|提醒|添加|定|设)|别(?:记录|提醒|添加|定|设)|只是举例|测试数据").containsMatchIn(source) &&
            Regex("待办|提醒|记得|记一下|记下|记录|安排|闹钟|定个|定一个|设个|设一个|叫我|喊我|叫醒|倒计时|备忘|todo|remind|alarm|timer|add .*task", RegexOption.IGNORE_CASE).containsMatchIn(source)

    fun hasDeicticReference(source: String): Boolean =
        Regex("这场|这个|这条|这件事|那场|那个|那条|那件事|刚才|刚刚|上面|前面").containsMatchIn(source)

    /** True when the user's message is a short follow-up referring to a just-mentioned event (e.g. "记录这场等会提醒我", "提醒我"). */
    fun isTodoFollowupReference(source: String): Boolean =
        todoAllowed(source) &&
            (Regex("这场|这个|这条|这件事|那场|那个|那条|那件事|刚才|刚刚|上面|前面|等会|等一下|最近|官方|比赛|赛程|时间表").containsMatchIn(source) ||
                isBareTodoConfirmation(source))

    fun isBareTodoConfirmation(source: String): Boolean =
        source.trim().trimEnd('。', '！', '!', ' ', '\t') in setOf(
            "记下", "记一下", "记下来", "记录下", "记录", "记录一下", "记录下来", "记为待办", "记成待办",
            "提醒我", "记得提醒我", "帮我提醒", "提醒一下",
        )

    /** Full-turn, colloquial answer to "how early should I remind?"; never used on arbitrary prose. */
    fun normalizeReminderFollowup(source: String): String? {
        val text = source.trim()
        if (Regex("^(?:(?:当天|当时|到时|准时)(?:提醒)?|准时提醒)(?:吧)?[。！!]?$").matches(text)) return "准时提醒"
        val match = Regex("^(?:提前\\s*)?(\\d+|[零一二三四五六七八九十两]+|半)\\s*个?\\s*(分钟|分|小时|钟头|天|日)(?:\\s*(?:吧|就行|就可以|即可))?[。！!]?$").matchEntire(text)
            ?: return null
        val rawNumber = match.groupValues[1]
        val unit = match.groupValues[2]
        val normalized = if (rawNumber == "半" && unit in setOf("小时", "钟头")) {
            "提前30分钟"
        } else {
            val number = parseReminderNumber(rawNumber) ?: return null
            val normalizedUnit = when(unit) {
                "分" -> "分钟"
                "钟头" -> "小时"
                "日" -> "天"
                else -> unit
            }
            "提前$number$normalizedUnit"
        }
        return normalized.takeIf { ReminderEngine.parseLeadMinutes(it) != null }
    }

    private fun parseReminderNumber(raw: String): Int? {
        raw.toIntOrNull()?.let { return it }
        val digits = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (raw.length == 1) return digits[raw[0]]
        if (raw == "十") return 10
        if ('十' in raw && raw.length <= 3) {
            val before = raw.substringBefore('十')
            val after = raw.substringAfter('十')
            val tens = if (before.isEmpty()) 1 else digits[before.singleOrNull()] ?: return null
            val ones = if (after.isEmpty()) 0 else digits[after.singleOrNull()] ?: return null
            return tens * 10 + ones
        }
        return null
    }

    /**
     * Deterministic safety net when the user gives an explicit, unambiguous one-off reminder/todo
     * command (e.g. "一分钟后提醒我回寝室", "明天上午9点提醒我开会") and the cloud model omits `todos`
     * in its JSON plan. Never triggers on questions, negations, schedules, or vague pronouns.
     */
    fun extractDirectTodo(source: String): ChatPlanCodec.TodoSpec? {
        val trimmed = source.trim()
        if (trimmed.isEmpty() || isAssistantComplaintOrNegation(trimmed) || !todoAllowed(trimmed) || scheduleAllowed(trimmed) || shortOnly(trimmed)) return null
        if (Regex("喜欢|口味|偏好|爱吃").containsMatchIn(trimmed)) return null
        if (Regex("取消|删除|去掉|不用(?:再)?提醒|有什么|有哪些|几个|几条|看看|查看|列出|帮我查|怎么|如何|能不能|可以吗|吗[？?]?$|呢[？?]?$|[？?]$").containsMatchIn(trimmed)) return null
        val hasExplicitVerb = Regex("提醒我|记得提醒|记(?:个|一条|一下|下|为|成)?待办|添加待办|加个待办|叫醒我|到点叫我|remind\\s+me", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        if (!hasExplicitVerb) return null

        val due = TodoTimeResolver.extractTimeSpan(trimmed)
        var rest = trimmed
        if (due.isNotEmpty()) {
            val idx = rest.indexOf(due)
            if (idx >= 0) rest = rest.removeRange(idx, idx + due.length)
        }
        val leadReminder = reminderText(rest)
        if (leadReminder.isNotEmpty()) {
            rest = rest.replace(leadReminder, " ")
        }
        rest = rest
            .replace(
                Regex("(?:请|麻烦|可以|帮我|帮忙|记得|别忘了|一定要|一定|准时|到时|到时候|等会|等一下|等下|一会|一会儿|再|就)*(?:提醒一下我|提醒我|提醒|记(?:个|一条|一下|下|为|成)?待办|添加待办|加个待办|记下来|记录一下|记录下|记录|记一下|记下|记住)"),
                " ",
            )
            .replace(Regex("[，,。！!：:;；、\\s]+"), " ")
            .trim()
            .replace(Regex("^(?:去|要|一下|的)+"), "")
            .replace(Regex("(?:一下|吧|啊|呀|哦|呢)$"), "")
            .trim()

        if (rest.length < 2 || rest.length > 80) return null
        if (Regex("^(?:没有|没|未|不要|别)").containsMatchIn(rest)) return null
        if (rest in setOf("设置闹钟", "定闹钟", "设闹钟", "闹钟")) return null
        if (Regex("^(?:这个|那个|这条|那条|这场|那场|这件事|那件事|事|事情|任务|待办|提醒|它|一下|我|你)$").matches(rest)) return null
        if (!todoGrounded(rest, trimmed)) return null
        return ChatPlanCodec.TodoSpec(title = rest, due = due)
    }

    /**
     * Parses explicit multi-item numbered todo commands such as
     * `记为待办：1.游戏引擎学习2.数电实验3和实验4` without misinterpreting digits
     * embedded inside an item title (like `实验3和实验4`) as extra list markers.
     */
    fun extractDirectNumberedTodos(source: String): List<ChatPlanCodec.TodoSpec> {
        val trimmed = source.trim()
        if (trimmed.isEmpty() || isAssistantComplaintOrNegation(trimmed) || !todoAllowed(trimmed) || scheduleAllowed(trimmed) || shortOnly(trimmed)) {
            return emptyList()
        }
        if (Regex("喜欢|口味|偏好|爱吃").containsMatchIn(trimmed)) return emptyList()
        if (Regex("取消|删除|去掉|不用(?:再)?提醒|有什么|有哪些|几个|几条|看看|查看|列出|帮我查|怎么|如何|能不能|可以吗|吗[？?]?$|呢[？?]?$|[？?]$").containsMatchIn(trimmed)) {
            return emptyList()
        }
        val hasExplicitVerb = Regex("提醒我|记得提醒|记(?:个|一条|一下|下|为|成)?待办|添加待办|加个待办|待办[：:]", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        if (!hasExplicitVerb) return emptyList()

        val body = trimmed.replaceFirst(
            Regex("^(?:请|麻烦|可以|帮我|帮忙)?(?:(?:记(?:个|一条|一下|下|为|成)?待办|添加待办|加个待办|待办)[：:\\s]*)"),
            "",
        ).trim()

        data class MarkerMatch(val start: Int, val end: Int)
        fun findMarkers(parenthesized: Boolean): List<MarkerMatch> {
            val found = mutableListOf<MarkerMatch>()
            var cursor = 0
            for (n in 1..5) {
                val pattern = if (parenthesized) {
                    Regex("[（(]$n[)）]\\s*")
                } else {
                    Regex("(?<![0-9A-Za-z第])$n(?:[、．)）]|\\.(?!\\d))\\s*")
                }
                val m = pattern.find(body, cursor) ?: break
                found += MarkerMatch(m.range.first, m.range.last + 1)
                cursor = m.range.last + 1
            }
            return found
        }

        val markers = findMarkers(parenthesized = false).let { primary ->
            if (primary.size >= 2) primary else findMarkers(parenthesized = true)
        }
        if (markers.size < 2) return emptyList()

        val prefixBeforeFirst = body.substring(0, markers.first().start).trim()
        val sharedDue = TodoTimeResolver.extractTimeSpan(prefixBeforeFirst)

        val specs = mutableListOf<ChatPlanCodec.TodoSpec>()
        for (i in markers.indices) {
            val start = markers[i].end
            val end = if (i + 1 < markers.size) markers[i + 1].start else body.length
            if (start >= end) continue
            val rawItem = body.substring(start, end)
                .trim()
                .trim('，', ',', '。', '；', ';', '、', ' ')
            if (rawItem.isEmpty()) continue
            val itemDue = TodoTimeResolver.extractTimeSpan(rawItem)
            var title = rawItem
            if (itemDue.isNotEmpty()) {
                val candidate = rawItem.replace(itemDue, " ")
                    .replace(Regex("\\s+"), " ")
                    .trim('，', ',', '。', '；', ';', '、', ' ')
                if (candidate.length >= 2) {
                    title = candidate
                }
            }
            title = title
                .trim('，', ',', '。', '；', ';', '、', ' ')
                .take(120)
            if (title.length < 2 || !todoGrounded(title, trimmed)) continue
            specs += ChatPlanCodec.TodoSpec(title = title, due = itemDue.ifBlank { sharedDue })
        }
        return if (specs.size >= 2) specs else emptyList()
    }

    /**
     * Guards against LLM hallucinating extra splits, dropping embedded digits (like `3`/`4`),
     * or emitting duplicate placeholder titles when the user wrote an explicit numbered list.
     */
    fun shouldPreferDirectNumberedTodos(
        planned: List<ChatPlanCodec.TodoSpec>,
        direct: List<ChatPlanCodec.TodoSpec>,
    ): Boolean {
        if (direct.size < 2) return false
        if (planned.isEmpty() || planned.size != direct.size) return true
        val distinctTitles = planned.map { it.title.trim().lowercase() }.distinct()
        if (distinctTitles.size < planned.size) return true
        return planned.zip(direct).any { (p, d) ->
            Regex("\\d+").findAll(d.title).any { m -> !p.title.contains(m.value) }
        }
    }

    /**
     * Parses unnumbered colloquial multi-item todo commands such as
     * `记为待办：明天交高数、买牛奶` or `提醒我交数电实验3和实验4、买牛奶` without splitting
     * embedded item digits or short `A和B` compounds.
     */
    fun extractDirectUnnumberedTodos(source: String): List<ChatPlanCodec.TodoSpec> {
        val trimmed = source.trim()
        if (trimmed.isEmpty() || isAssistantComplaintOrNegation(trimmed) || detectDirectTodoMutation(trimmed) != null ||
            scheduleAllowed(trimmed) || shortOnly(trimmed) || !todoAllowed(trimmed)
        ) {
            return emptyList()
        }
        if (Regex("喜欢|口味|偏好|爱吃").containsMatchIn(trimmed)) return emptyList()
        if (Regex("取消|删除|去掉|不用(?:再)?提醒|有什么|有哪些|几个|几条|看看|查看|列出|帮我查|怎么|如何|能不能|可以吗|吗[？?]?$|呢[？?]?$|[？?]$").containsMatchIn(trimmed)) {
            return emptyList()
        }
        if (extractDirectNumberedTodos(trimmed).size >= 2) return emptyList()
        val hasExplicitVerb = Regex("提醒我|记得提醒|记(?:个|一条|一下|下|为|成)?待办|添加待办|加个待办|待办[：:]", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        if (!hasExplicitVerb) return emptyList()

        val lead = reminderText(trimmed)
        var body = trimmed
        if (lead.isNotEmpty()) body = body.replace(lead, " ")
        body = body.replaceFirst(
            Regex("^(?:请|麻烦|可以|帮我|帮忙)?(?:(?:记(?:个|一条|一下|下|为|成)?待办|添加待办|加个待办|待办)[：:\\s]*|(?:记得|别忘了)?提醒(?:一下)?我[：:，,\\s]*)"),
            "",
        ).trim()

        // Require explicit multi-item separators rather than arbitrary prose commas.
        if (!Regex("[、；;\\n]|，(?:顺便|还有|以及|再|并且|另外)").containsMatchIn(body)) return emptyList()
        val rawParts = body.split(Regex("(?:[、；;\\n]|，(?:顺便|还有|以及|再|并且|另外))+"))
            .map { it.trim().trim('，', ',', '。', '；', ';', '、', ' ') }
            .filter { it.isNotEmpty() }
        if (rawParts.size < 2) return emptyList()

        val firstDueAtStart = rawParts.firstOrNull()?.let { first ->
            val span = TodoTimeResolver.extractTimeSpan(first)
            if (span.isNotEmpty() && first.startsWith(span)) span else ""
        }.orEmpty()

        val specs = mutableListOf<ChatPlanCodec.TodoSpec>()
        for (part in rawParts.take(5)) {
            val cleanPart = part
                .replace(Regex("(?:顺便|还有|以及|再)?(?:提醒一下我|提醒我|提醒)$"), "")
                .trim('，', ',', '。', '；', ';', '、', ' ')
            if (cleanPart.length < 2) continue
            val itemDue = TodoTimeResolver.extractTimeSpan(cleanPart)
            var title = cleanPart
            if (itemDue.isNotEmpty()) {
                val stripped = cleanPart.replace(itemDue, " ").replace(Regex("\\s+"), " ").trim('，', ',', '。', '；', ';', '、', ' ')
                if (stripped.length >= 2) title = stripped
            }
            title = title.take(120)
            if (title.length < 2 || !todoGrounded(title, trimmed)) continue
            specs += ChatPlanCodec.TodoSpec(title = title, due = itemDue.ifBlank { firstDueAtStart })
        }
        return if (specs.size >= 2) specs else emptyList()
    }

    /**
     * Detects natural-language requests in chat to delete, complete, reopen, reschedule,
     * or rename an existing todo item.
     */
    fun detectDirectTodoMutation(source: String): ChatPlanCodec.TodoActionSpec? {
        val trimmed = source.trim().trimEnd('。', '！', '!', ' ', '\t')
        if (trimmed.isEmpty() || Regex("[？?]$|有什么|有哪些|几个|几条").containsMatchIn(trimmed)) return null

        fun cleanTarget(raw: String): String {
            val cleaned = raw.trim()
                .removePrefix("把").removePrefix("将")
                .replace(Regex("(?:这条|这个|那条|那个|刚才(?:那条|那个)?|刚才的|上面(?:那条|的)?|最后一条|最后的)?待办(?:事项)?(?:的标题|的时间|标题|时间)?$"), "")
                .trim('「', '」', '"', '“', '”', '的', ' ', '，', ',')
            return if (cleaned.isBlank() || Regex("^(?:刚刚|刚才|上面|前面|这|那|最近|上一条|最后一条|它)$").matches(cleaned)) "recent" else cleaned
        }

        // 1. Delete / remove existing todo (strictly require explicit verb + todo target or deictic todo).
        val deleteRecent = Regex("^(?:把|将)?(?:刚才|刚刚|上面|前面|最后|这|那)(?:那条|一条|那个|的)?待办(?:事项)?(?:给)?(?:删掉|删除|移除|取消掉?|去掉)$")
        if (deleteRecent.matches(trimmed)) {
            return ChatPlanCodec.TodoActionSpec(action = "delete", target = "recent")
        }
        val deletePrefix = Regex("^(?:请|帮我|麻烦)?(?:删掉|删除|移除|取消)(?:刚才|刚刚|那条|这条)?(?:的)?(.{1,60}?)$").find(trimmed)
        if (deletePrefix != null && Regex("待办|刚才|刚刚").containsMatchIn(trimmed)) {
            val t = cleanTarget(deletePrefix.groupValues[1])
            return ChatPlanCodec.TodoActionSpec(action = "delete", target = t)
        }
        val deleteBa = Regex("^(?:请|帮我|麻烦)?(?:把|将)(.{1,60}?)(?:给)?(?:删掉|删除|移除)(?:了|吧)?$").find(trimmed)
        if (deleteBa != null && !Regex("记忆|资料|文件|日程|闹钟|历史").containsMatchIn(trimmed)) {
            val rawT = deleteBa.groupValues[1]
            if (Regex("待办|刚才|刚刚|那条|这条").containsMatchIn(rawT)) {
                return ChatPlanCodec.TodoActionSpec(action = "delete", target = cleanTarget(rawT))
            }
        }

        // 2. Complete / mark done existing todo.
        val completeRecent = Regex("^(?:把|将)?(?:刚才|刚刚|上面|最后|这|那)(?:那条|一条|那个|的)?待办(?:事项)?(?:标为?|标记为?|标成|设为)?(?:已完成|完成)(?:了|吧)?$")
        if (completeRecent.matches(trimmed)) {
            return ChatPlanCodec.TodoActionSpec(action = "complete", target = "recent")
        }
        val completeNamed = Regex("^(?:请|帮我|麻烦)?(?:把|将)(.{1,60}?)(?:的?待办)?(?:标为?|标记为?|标成|设为)(?:已)?完成(?:了|吧)?$").find(trimmed)
        if (completeNamed != null) {
            return ChatPlanCodec.TodoActionSpec(action = "complete", target = cleanTarget(completeNamed.groupValues[1]))
        }

        // 3. Reopen completed todo.
        val reopenMatch = Regex("^(?:请|帮我|麻烦)?(?:把|将)(.{1,60}?)(?:的?待办)?(?:恢复为?未完成|重新打开|标为?未完成)(?:吧)?$").find(trimmed)
        if (reopenMatch != null) {
            return ChatPlanCodec.TodoActionSpec(action = "reopen", target = cleanTarget(reopenMatch.groupValues[1]))
        }

        // 4. Reschedule todo due time.
        val rescheduleMatch = Regex("^(?:请|帮我|麻烦)?(?:把|将)(.{1,60}?)(?:的?待办)?(?:的时间|截止时间)?(?:改到|调整到|推迟到|延后到|挪到|改为|改成)(.{1,60})$").find(trimmed)
        if (rescheduleMatch != null && !Regex("记忆|资料|文件|标题").containsMatchIn(trimmed)) {
            val rawTarget = rescheduleMatch.groupValues[1]
            val rhs = rescheduleMatch.groupValues[2].trim('「', '」', '"', ' ', '吧')
            val timeSpan = TodoTimeResolver.extractTimeSpan(rhs)
            val resolved = if (timeSpan.isNotEmpty() || TodoTimeResolver.resolve(rhs).isNotBlank()) timeSpan.ifBlank { rhs } else ""
            if (resolved.isNotEmpty() && !Regex("记忆|资料").containsMatchIn(rawTarget)) {
                return ChatPlanCodec.TodoActionSpec(action = "reschedule", target = cleanTarget(rawTarget), due = resolved)
            }
        }

        // 5. Rename todo title.
        val renameMatch = Regex("^(?:请|帮我|麻烦)?(?:把|将)(.{1,60}?)(?:的?待办)?(?:的?标题)?(?:改名为?|重命名为?|改成)(.{1,80})$").find(trimmed)
        if (renameMatch != null && !Regex("记忆|资料|文件").containsMatchIn(trimmed)) {
            val rawTarget = renameMatch.groupValues[1]
            val newTitle = renameMatch.groupValues[2].trim('「', '」', '"', '“', '”', ' ', '吧')
            if (newTitle.length >= 2 && Regex("待办|标题|刚才|刚刚").containsMatchIn(rawTarget)) {
                return ChatPlanCodec.TodoActionSpec(action = "rename", target = cleanTarget(rawTarget), newTitle = newTitle)
            }
        }
        return null
    }
    fun todoGrounded(title: String, source: String): Boolean {
        if (Regex("喜欢|口味|偏好|爱吃").containsMatchIn(title)) return false
        val target = compact(title.replace(Regex("我|要"), "")).lowercase()
        val src = compact(source.replace(Regex("我|要"), "")).lowercase()
        if (target.isBlank()) return false
        if (src.contains(target)) return true

        // Allow minor voice-dictation / spelling / light rephrasing corrections (e.g. "cold forces" -> "Codeforces",
        // "开周会" -> "参加周会") while still rejecting unrelated or fabricated todo titles.
        val asciiTokens = Regex("[a-z0-9]{2,}").findAll(target).map { it.value }.toList()
        val srcAsciiCompact = Regex("[a-z0-9]+").findAll(src).joinToString("") { it.value }
        val srcAsciiRuns = Regex("[a-z0-9]+").findAll(source.lowercase()).map { it.value }.toList()
        val asciiMatched = asciiTokens.count { token ->
            srcAsciiCompact.contains(token) ||
                srcAsciiRuns.any { run -> asciiFuzzyMatch(token, run) } ||
                asciiWindowFuzzyMatch(token, srcAsciiCompact)
        }

        val filler = setOf('我', '要', '去', '的', '了', '一', '个', '下', '记', '得', '提', '醒', '待', '办', '帮')
        val cjkChars = target.filter { it in '\u4e00'..'\u9fff' && it !in filler }.toSet()
        val cjkMatched = cjkChars.count { it in src }

        val hasAscii = asciiTokens.isNotEmpty()
        val hasCjk = cjkChars.isNotEmpty()
        return when {
            hasAscii && hasCjk -> asciiMatched == asciiTokens.size && cjkMatched * 2 >= cjkChars.size
            hasAscii -> asciiMatched == asciiTokens.size
            hasCjk -> (cjkChars.size >= 2 && cjkMatched >= 2 && cjkMatched * 2 >= cjkChars.size) || (cjkChars.size == 1 && cjkMatched == 1)
            else -> false
        }
    }

    private fun asciiFuzzyMatch(a: String, b: String): Boolean {
        if (a == b) return true
        val maxLen = maxOf(a.length, b.length)
        if (maxLen < 4) return false
        val dist = levenshtein(a, b)
        return dist <= maxOf(2, maxLen / 3) && (maxLen - dist) * 100 / maxLen >= 65
    }

    private fun asciiWindowFuzzyMatch(token: String, haystack: String): Boolean {
        if (token.length < 4 || haystack.length < 4) return false
        if (haystack.contains(token)) return true
        val minW = (token.length - 2).coerceAtLeast(3)
        val maxW = (token.length + 2).coerceAtMost(haystack.length)
        for (len in minW..maxW) {
            for (start in 0..haystack.length - len) {
                if (asciiFuzzyMatch(token, haystack.substring(start, start + len))) return true
            }
        }
        return false
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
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
    fun reminderText(source: String): String {
        Regex("(?:当天|当时|到时|准时)提醒").find(source)?.let { return it.value }
        val match = Regex("提前\\s*(\\d+|[零一二三四五六七八九十两]+|半)\\s*个?\\s*(分钟|分|小时|钟头|天|日)").find(source)
        if (match != null) {
            val rawNumber = match.groupValues[1]
            val unit = match.groupValues[2]
            return if (rawNumber == "半" && unit in setOf("小时", "钟头")) {
                "提前30分钟"
            } else {
                val number = parseReminderNumber(rawNumber) ?: return ""
                val normalizedUnit = when (unit) {
                    "分" -> "分钟"
                    "钟头" -> "小时"
                    "日" -> "天"
                    else -> unit
                }
                "提前$number$normalizedUnit"
            }
        }
        if (Regex("提前(?:一点|一些时间|一些|点|一下|些|会儿|一会儿)|早点提醒|早一点提醒|提前提醒|早点叫我").containsMatchIn(source)) {
            return "提前30分钟"
        }
        // Alarms / wake-ups / countdowns naturally fire on time unless user gave an explicit lead time.
        if (Regex("闹钟|叫醒|倒计时|alarm|timer", RegexOption.IGNORE_CASE).containsMatchIn(source)) {
            return "准时提醒"
        }
        // Explicit "at the time" phrasing or sub-day countdowns ("半小时后提醒我喝水") schedule on time.
        if (Regex("到点提醒|按时提醒|到时候提醒").containsMatchIn(source)) {
            return "准时提醒"
        }
        val subDayOffset = Regex("(?:(?<!\\d)(?:\\d{1,3}|[一二三四五六七八九十两]+)\\s*个?(?:分钟|分|小时|钟头)|半个?(?:小时|钟头)|一刻钟)(?:以?后|之后|后)")
        if (Regex("提醒|remind", RegexOption.IGNORE_CASE).containsMatchIn(source) && subDayOffset.containsMatchIn(source)) {
            return "准时提醒"
        }
        return ""
    }
    fun scheduleAllowed(source: String): Boolean =
        !Regex("不要(?:创建|设置|安排|定时)|别(?:创建|设置|安排|定时)|只是举例|测试数据").containsMatchIn(source) &&
            Regex("定时|每天|每日|每周|每晚|每早|每月|定期|周期|循环|every\\s+day|daily|weekly|monthly|schedule", RegexOption.IGNORE_CASE).containsMatchIn(source)
    fun scheduleTimeEvidence(schedule: String, source: String): String =
        timeEvidence(schedule, source).ifBlank { schedule.trim().replace('\n', ' ').replace('\r', ' ').take(160) }
    fun shortOnly(source: String): Boolean = Regex("短故事|小故事|笑话|两句话").containsMatchIn(source) &&
        !Regex("复杂|详细|长篇|调研|研究|代码|编程|并行|独立任务|项目|分析报告").containsMatchIn(source)
    fun replyContent(reply: String): String {
        // Legacy model replies often pre-announce writes. Keep narrative before the first claim,
        // without stripping ordinary non-write answers like "已为你整理重点如下：...".
        val marker = Regex("(?:另外[，,]?\\s*)?(?:(?:我)?(?:已经|已)(?:帮你|为你)?(?:记下|记为|记录|保存|加入|添加|创建|建好|列入|设置|写入|计入|记入|更新(?:了)?(?:你的)?(?:资料|记忆|待办|定时)|整理(?:并)?(?:保存|写入|存入|加入)(?:到)?(?:资料|记忆))|(?:我已|已帮你|已为你|已经帮你)(?:将|把)[\\s\\S]{0,60}(?:记下|记为|记录|保存|加入|添加|创建|列入|设置|写入|计入|记入|存(?:入|到)))|(?:^|[。！!\\n])\\s*(?:(?:好(?:的)?|行|嗯|明白|收到)[，,。！!：:\\s]*)?(?:(?:我)?(?:已经|已)?(?:记下(?:了)?|记为|记录(?:好|了)|保存(?:好|了)|记住(?:了)|计入|记入)(?:[：:，,。！!\\s]|个人资料|资料|待办|$)|把[\\s\\S]{0,160}(?:计入|记入|保存到)(?:个人)?资料)").find(reply)
        if (marker == null) return reply.trim()
        val rawBefore = reply.substring(0, marker.range.first).trim().trimEnd('—', '-', '；', ';', '，', ',', '：', ':').trim()
        if (rawBefore.isEmpty()) return ""
        val sentenceEnders = setOf('。', '！', '!', '？', '?', '…', '"', '”', '」', '）', ')')
        if (rawBefore.last() in sentenceEnders) return rawBefore
        val lastBoundary = rawBefore.lastIndexOfAny(charArrayOf('。', '！', '!', '？', '?', '\n'))
        return if (lastBoundary >= 0) rawBefore.substring(0, lastBoundary + 1).trim() else ""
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

    private val ALARM_CLAIM_PATTERN = Regex("(?:已安排|已设置|已设好|已设成|已定好|已定|已经设成|已经设置|已经设好|现在补上|为你补设)[\\s\\S]{0,60}(?:闹钟|倒计时)")

    fun hasUnbackedAlarmClaim(reply: String): Boolean = ALARM_CLAIM_PATTERN.containsMatchIn(reply)

    fun sanitizeAlarmClaim(reply: String, alarmOutcome: SystemAlarmConnector.ExecutionOutcome): String {
        val trimmed = reply.trim()
        if (!alarmOutcome.handled) {
            return if (trimmed.isNotEmpty() && hasUnbackedAlarmClaim(trimmed)) {
                "$trimmed\n\n（注：本次未触发系统时钟写入，如需真正设置系统闹钟，请直接回复具体时间如「定明天10:15体测闹钟」，或确认已开启「设置 → 连接应用 → 闹钟和计时器」。）"
            } else trimmed
        }
        if (alarmOutcome.succeeded) return trimmed

        val action = alarmOutcome.action
        val targetDesc = when {
            action == null -> "系统闹钟/倒计时"
            action.isTimer -> "${SystemAlarmConnector.formatDuration(action.seconds)} 倒计时（${action.label}）"
            else -> "%02d:%02d 系统闹钟（%s）".format(action.hour, action.minute, action.label)
        }
        return if (alarmOutcome.needsEnableConnector) {
            "尚未开启「闹钟和计时器」连接，所以还没真正写入系统时钟（待设置：$targetDesc）。点击下方按钮即可一键开启并写入系统时钟。"
        } else {
            "未能成功唤起系统时钟（待设置：$targetDesc）。请确认手机系统时钟可用或允许后台弹出界面，也可以点击下方按钮重试。"
        }
    }

    fun todoReply(receipts: List<String>): String {
        val batchCount = receipts.firstNotNullOfOrNull { receipt ->
            Regex("^待办已保存\\s+(\\d+)\\s*项：").find(receipt)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
        return when {
            receipts.any { it.contains("已安排本地提醒") || it.contains("已按截止时间安排本地提醒") } ->
                "已记下待办并安排本地提醒，详情可点右下角查看。"
            receipts.any { it.contains("系统通知权限未开启") } ->
                "已记下待办，但系统通知权限未开启，可在今日页或设置中开启。"
            batchCount != null ->
                "已记下这 ${batchCount} 项待办，可在今日页查看或补充提醒时间。"
            receipts.any { it.startsWith("待办已保存：") } ->
                "已记下待办，可在今日页查看或补充提醒时间。"
            receipts.any { it.startsWith("已删除待办：") } ->
                "已为你删除对应待办（已归档，点回执可撤销）。"
            receipts.any { it.startsWith("已完成待办：") } ->
                "已将对应待办标记为完成。"
            receipts.any { it.startsWith("已修改待办") } ->
                "已更新对应待办信息。"
            receipts.any { it.startsWith("找到多条相关待办") } ->
                receipts.first { it.startsWith("找到多条相关待办") }
            receipts.any { it.startsWith("未找到匹配的待办") } ->
                receipts.first { it.startsWith("未找到匹配的待办") }
            receipts.any { it.startsWith("待办未保存：缺少明确记录请求") } ->
                "如需记为待办并开启提醒，直接回复「提醒我」或「记为待办」即可。"
            receipts.any { it.startsWith("待办未保存：") } ->
                "这条待办尚未保存，详情可点右下角查看。"
            else -> "本次处理结果已更新，详情见下方。"
        }
    }
}
