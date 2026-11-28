package ai.pa.android.local

import android.test.InstrumentationTestCase

@Suppress("DEPRECATION")
class ExecutionPolicyTest : InstrumentationTestCase() {
    fun testLocalStoreRecoveryAndUndo() {
        val report = LocalStore.selfTest(instrumentation.targetContext)
        android.util.Log.i("PA_R1", "LOCAL_STORE_REPORT=$report")
        assertFalse(report.toString(), report.toString().contains(":false"))
    }
    fun testAuthorityAndFormatting() {
        assertEquals("life/饮食偏好.md", ExecutionPolicy.normalizePath(" life / 饮食偏好.md "))
        assertTrue(ExecutionPolicy.explicitMemory("帮我记录我喜欢吃抹茶蛋糕", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("我最近看了蛋糕照片，你猜我喜欢什么", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("不要记住我喜欢吃抹茶蛋糕", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("记住我的口味", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("他说记住我喜欢蛋糕", "喜欢蛋糕"))
        assertTrue(ExecutionPolicy.todoAllowed("帮我记录明天9点上课"))
        assertTrue(ExecutionPolicy.todoGrounded("明天 9 点上课", "帮我记录我明天9点要上课"))
        assertTrue(ExecutionPolicy.todoGrounded("打 Codeforces", "32分钟之后要打cold forces，记得提醒我。"))
        assertTrue(ExecutionPolicy.todoGrounded("Codeforces 比赛", "记录这场等会提醒我。\n10分钟之后cold forces有比赛。"))
        assertTrue(ExecutionPolicy.isTodoFollowupReference("记录这场等会提醒我。"))
        assertTrue(ExecutionPolicy.todoGrounded("参加周会", "明天上午10点开周会，提醒我"))
        assertFalse(ExecutionPolicy.todoGrounded("打篮球", "32分钟之后要打cold forces，记得提醒我。"))
        assertFalse(ExecutionPolicy.todoGrounded("给老师打电话", "帮我记录我明天9点要上课"))
        assertFalse(ExecutionPolicy.todoGrounded("喜欢抹茶蛋糕", "帮我记录我喜欢抹茶蛋糕"))
        assertFalse(ExecutionPolicy.todoAllowed("不要记录明天9点上课"))
        assertEquals("明天9点", ExecutionPolicy.timeEvidence("明天 9 点", "帮我记录明天9点上课"))
        assertEquals("", ExecutionPolicy.timeEvidence("2026-11-18 09:00:00", "明天9点上课"))
        assertEquals("提前30分钟", ExecutionPolicy.reminderText("上课提前30分钟提醒"))
        assertTrue(ExecutionPolicy.shortOnly("讲一个小故事，记住我爱蛋糕"))
        assertFalse(ExecutionPolicy.shortOnly("并行处理一个项目以及一个小故事"))
        assertEquals("故事结尾。", ExecutionPolicy.replyContent("故事结尾。—— 已帮你记下：口味。"))
        assertEquals("", ExecutionPolicy.replyContent("好，这条待办已帮你记下，两分钟后提醒你喝水。"))
        assertEquals("", ExecutionPolicy.replyContent("好，32 分钟后打 Codeforces，已记为待办，提醒是否生效以本地执行回执为准。"))
        assertEquals("明天记得多喝水。", ExecutionPolicy.replyContent("明天记得多喝水。这条待办已帮你记下。"))

        // 0.5.35: Deterministic direct-todo fallback when model omits `todos` on explicit reminder requests.
        assertEquals(ChatPlanCodec.TodoSpec("回寝室", "一分钟后"), ExecutionPolicy.extractDirectTodo("一分钟后提醒我回寝室"))
        assertEquals(ChatPlanCodec.TodoSpec("买牙杯牙刷毛巾", "一个小时之后"), ExecutionPolicy.extractDirectTodo("一个小时之后记得提醒我买牙杯牙刷毛巾"))
        assertEquals(ChatPlanCodec.TodoSpec("开会", "明天上午9点"), ExecutionPolicy.extractDirectTodo("明天上午9点提醒我开会"))
        assertEquals(ChatPlanCodec.TodoSpec("回寝室", "一分钟后"), ExecutionPolicy.extractDirectTodo("提醒我一分钟后回寝室"))
        assertEquals(ChatPlanCodec.TodoSpec("开组会", "明天下午3点"), ExecutionPolicy.extractDirectTodo("明天下午3点开组会，提前15分钟提醒我"))
        assertEquals(ChatPlanCodec.TodoSpec("给老师发邮件", ""), ExecutionPolicy.extractDirectTodo("提醒我给老师发邮件"))
        assertEquals(ChatPlanCodec.TodoSpec("交周报", "明天9点"), ExecutionPolicy.extractDirectTodo("帮我记个待办：明天9点交周报"))

        // Negative guards: never create todos for negations, schedules, questions, memory facts, or bare pronouns.
        assertNull(ExecutionPolicy.extractDirectTodo("不要提醒我回寝室"))
        assertNull(ExecutionPolicy.extractDirectTodo("每天早上9点提醒我喝水"))
        assertNull(ExecutionPolicy.extractDirectTodo("我有哪些待办？"))
        assertNull(ExecutionPolicy.extractDirectTodo("取消回寝室提醒"))
        assertNull(ExecutionPolicy.extractDirectTodo("记录这场等会提醒我。"))
        assertNull(ExecutionPolicy.extractDirectTodo("帮我记住我喜欢吃抹茶蛋糕"))
        assertNull(ExecutionPolicy.extractDirectTodo("记得提醒我"))

        assertEquals("提前1天", ExecutionPolicy.normalizeReminderFollowup("一天吧"))
        assertEquals("提前1天", ExecutionPolicy.normalizeReminderFollowup("提前一天"))
        assertEquals("提前15分钟", ExecutionPolicy.normalizeReminderFollowup("十五分钟吧"))
        assertEquals("提前30分钟", ExecutionPolicy.normalizeReminderFollowup("半小时"))
        assertEquals("准时提醒", ExecutionPolicy.normalizeReminderFollowup("准时吧"))
        assertNull(ExecutionPolicy.normalizeReminderFollowup("两天后提醒我做级联选择器"))
        assertNull(ExecutionPolicy.normalizeReminderFollowup("一天后再做"))
        assertTrue(ExecutionPolicy.isBareTodoConfirmation("记下"))
        assertTrue(ExecutionPolicy.isTodoFollowupReference("记下"))
        assertFalse(ExecutionPolicy.isBareTodoConfirmation("记下我喜欢吃蛋糕"))

        // 0.11.2: Natural alarm / wake-up phrasing & BoundaryAuditor gray-zone guard
        assertTrue(ExecutionPolicy.todoAllowed("给我定一个今天中午12点的闹钟"))
        assertEquals("准时提醒", ExecutionPolicy.reminderText("给我定一个今天中午12点的闹钟"))
        assertEquals("提前10分钟", ExecutionPolicy.reminderText("给我定一个今天中午12点的闹钟，提前10分钟提醒"))
        assertFalse(ExecutionPolicy.todoAllowed("不要定今天中午12点的闹钟"))
        assertTrue(BoundaryAuditor.hasHardVeto("不要记住我喜欢吃蛋糕"))
        val parsedVerdict = BoundaryAuditor.parseVerdict("""{"allow_memory":false,"allow_todo":true,"todo_default_on_time":true,"allow_schedule":false,"reason":"用户明确要求定12点闹钟"}""")
        assertTrue(parsedVerdict.allowTodo)
        assertTrue(parsedVerdict.todoDefaultOnTime)
        assertFalse(parsedVerdict.allowMemory)

        // 0.14.2: Assistant complaints must not create bogus todos; vague advance lead time; structured alarms codec & claim guard.
        assertTrue(ExecutionPolicy.isAssistantComplaintOrNegation("你没有设置闹钟"))
        assertFalse(ExecutionPolicy.todoAllowed("你没有设置闹钟"))
        assertNull(ExecutionPolicy.extractDirectTodo("你没有设置闹钟"))
        assertNull(ExecutionPolicy.extractDirectTodo("你怎么没帮我设闹钟"))
        assertEquals("提前30分钟", ExecutionPolicy.reminderText("明天早上10点45体测你帮我安排一个闹钟，提前一些时间。"))

        val alarmPlan = ChatPlanCodec.decode(
            """{"reply":"正在为你设置闹钟。","tasks":[],"memory":[],"todos":[],"alarms":[{"hour":10,"minute":15,"label":"体测"}],"timers":[{"seconds":300,"label":"泡茶"}]}""",
        )
        assertEquals(1, alarmPlan.alarms.size)
        assertEquals(10, alarmPlan.alarms.single().hour)
        assertEquals(15, alarmPlan.alarms.single().minute)
        assertEquals("体测", alarmPlan.alarms.single().label)
        assertEquals(1, alarmPlan.timers.size)
        assertEquals(300, alarmPlan.timers.single().seconds)

        val disabledOutcome = SystemAlarmConnector.ExecutionOutcome(
            handled = true,
            succeeded = false,
            isTimer = false,
            receipt = "系统闹钟未设置（10:15 · 体测）：尚未开启「闹钟和计时器」连接，请点击下方按钮一键开启并写入系统时钟。",
            needsEnableConnector = true,
            action = ChatAlarmAction(hour = 10, minute = 15, label = "体测", isTimer = false, needsEnable = true),
        )
        val sanitizedReply = ExecutionPolicy.sanitizeAlarmClaim("已安排：明天（11/28 周六）10:15 的闹钟，比 10:45 的体测提前 30 分钟。", disabledOutcome)
        assertFalse(sanitizedReply.contains("已安排"))
        assertTrue(sanitizedReply.contains("尚未开启"))
        assertTrue(sanitizedReply.contains("10:15"))

        val chips = FollowUpSuggester.suggest("今晚这场：Codeforces Round 1138 (Div. 3)，北京时间 22:35 开赛。要我给你设个提醒吗？")
        assertTrue(chips.any { it.contains("闹钟") })

        // 0.15.0: pc_action decoding for remote desktop personal connectors & 0.16.0 rag.search
        val pcPlan = ChatPlanCodec.decode(
            """{"reply":"","tasks":[],"memory":[],"todos":[],"pc_action":{"action":"files.find","args":{"query":"合同"}}}""",
        )
        assertNotNull(pcPlan.pcAction)
        assertEquals("files.find", pcPlan.pcAction!!.action)
        assertEquals("{\"query\":\"合同\"}", pcPlan.pcAction!!.args.toString())

        val ragPlan = ChatPlanCodec.decode(
            """{"reply":"","tasks":[],"memory":[],"todos":[],"pc_action":{"action":"rag.search","args":{"query":"差旅报销","top_k":6}}}""",
        )
        assertNotNull(ragPlan.pcAction)
        assertEquals("rag.search", ragPlan.pcAction!!.action)
        assertEquals(6, (ragPlan.pcAction!!.args["top_k"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toInt())

        // 0.17.0: Unified A2UI & HTML interactive card extractor + CSP sandbox renderer
        val extracted = InteractiveCardExtractor.extractCards(
            """
            ```a2ui
            {"type":"checklist","title":"学习打卡","items":[{"id":"x","label":"复习算法"}]}
            ```
            ```html
            <!doctype html><html><head><title>计时</title></head><body><button onclick="window.PA_CARD.toast('ok')">Go</button></body></html>
            ```
            """.trimIndent(),
        )
        assertEquals(2, extracted.size)
        assertEquals("a2ui", extracted[0].kind)
        assertEquals("学习打卡", extracted[0].title)
        assertEquals("html", extracted[1].kind)
        val builtHtml = CardSandboxRenderer.buildHtml(extracted[0])
        assertTrue(builtHtml.contains("default-src 'none'"))
        assertTrue(builtHtml.contains("window.PA_CARD"))

        // 0.17.1: Numbered multi-todo parsing preserves embedded digits ("实验3和实验4") & stops cross-turn due bleed
        val numbered = ExecutionPolicy.extractDirectNumberedTodos("记为待办：1.游戏引擎学习2.数电实验3和实验4")
        assertEquals(
            listOf(
                ChatPlanCodec.TodoSpec("游戏引擎学习", ""),
                ChatPlanCodec.TodoSpec("数电实验3和实验4", ""),
            ),
            numbered,
        )
        val mangledModelPlan = listOf(
            ChatPlanCodec.TodoSpec("游戏引擎学习", "今天"),
            ChatPlanCodec.TodoSpec("数电实验", "今天"),
            ChatPlanCodec.TodoSpec("实验", "今天"),
            ChatPlanCodec.TodoSpec("实验", "今天"),
        )
        assertTrue(ExecutionPolicy.shouldPreferDirectNumberedTodos(mangledModelPlan, numbered))
        assertFalse(ExecutionPolicy.shouldPreferDirectNumberedTodos(numbered, numbered))

        val numberedWithDue = ExecutionPolicy.extractDirectNumberedTodos("记为待办：\n1、明天上午9点开组会\n2、提交数电实验3和实验4报告")
        assertEquals(
            listOf(
                ChatPlanCodec.TodoSpec("开组会", "明天上午9点"),
                ChatPlanCodec.TodoSpec("提交数电实验3和实验4报告", ""),
            ),
            numberedWithDue,
        )

        assertFalse(ExecutionPolicy.isTodoFollowupReference("记为待办：1.游戏引擎学习2.数电实验3和实验4"))
        assertTrue(ExecutionPolicy.isTodoFollowupReference("记录这场等会提醒我。"))
        assertTrue(ExecutionPolicy.isTodoFollowupReference("记为待办：给我做最近cf比赛的提醒"))

        assertEquals(
            "已记下这 2 项待办，可在今日页查看或补充提醒时间。",
            ExecutionPolicy.todoReply(listOf("待办已保存 2 项：游戏引擎学习、数电实验3和实验4。\n时间均尚待核对。")),
        )

        // 0.18.0: Natural-language todo mutations, unnumbered multi-todo split, countdown reminder, & soft-delete undo
        assertEquals(
            ChatPlanCodec.TodoActionSpec("delete", "recent"),
            ExecutionPolicy.detectDirectTodoMutation("把刚才那条待办删掉"),
        )
        assertEquals(
            ChatPlanCodec.TodoActionSpec("complete", "游戏引擎学习"),
            ExecutionPolicy.detectDirectTodoMutation("把游戏引擎学习标记完成"),
        )
        assertEquals(
            ChatPlanCodec.TodoActionSpec("reschedule", "体测", due = "明天下午3点"),
            ExecutionPolicy.detectDirectTodoMutation("把体测待办改到明天下午3点"),
        )
        assertEquals(
            ChatPlanCodec.TodoActionSpec("rename", "游戏引擎学习", newTitle = "Unity引擎学习"),
            ExecutionPolicy.detectDirectTodoMutation("把游戏引擎学习待办改名为Unity引擎学习"),
        )
        assertFalse(ExecutionPolicy.todoAllowed("把刚才那条待办删掉"))

        assertEquals(
            listOf(
                ChatPlanCodec.TodoSpec("交高数", "明天"),
                ChatPlanCodec.TodoSpec("买牛奶", "明天"),
            ),
            ExecutionPolicy.extractDirectUnnumberedTodos("记为待办：明天交高数、买牛奶"),
        )
        assertEquals(
            listOf(
                ChatPlanCodec.TodoSpec("交数电实验3和实验4", ""),
                ChatPlanCodec.TodoSpec("买牛奶", ""),
            ),
            ExecutionPolicy.extractDirectUnnumberedTodos("记为待办：交数电实验3和实验4、买牛奶"),
        )
        assertEquals("准时提醒", ExecutionPolicy.reminderText("半小时后提醒我喝水"))

        val actionPlan = ChatPlanCodec.decode(
            """{"reply":"","tasks":[],"memory":[],"todos":[],"todo_actions":[{"action":"delete","target":"recent"}]}""",
        )
        assertEquals(1, actionPlan.todoActions.size)
        assertEquals("delete", actionPlan.todoActions.single().action)
        assertEquals("recent", actionPlan.todoActions.single().target)
    }
}
