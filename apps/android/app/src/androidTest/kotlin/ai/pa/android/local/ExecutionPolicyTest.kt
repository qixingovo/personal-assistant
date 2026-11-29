package ai.pa.android.local

import android.graphics.Rect
import android.test.InstrumentationTestCase
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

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

        // 0.19.0: Phone Agent scripts, safety policy, fingerprint, and phone_action plan decoding
        val validScriptJson = """
            [
              {"action":"open_app","text":"菜鸟"},
              {"action":"wait_for_text","target_text":"取件","timeout_ms":4000},
              {"action":"if_exists","target_text":"查看详情","then_steps":[{"action":"click_text","target_text":"查看详情"}]},
              {"action":"repeat","repeat_count":2,"then_steps":[{"action":"swipe","direction":"down"},{"action":"read_screen"}]},
              {"action":"tap_xy","x":500,"y":320}
            ]
        """.trimIndent()
        val parsedSteps = PhoneAgentScriptCodec.parseSteps(validScriptJson).getOrThrow()
        assertEquals(5, parsedSteps.size)
        assertEquals("open_app", parsedSteps[0].action)
        assertEquals(2, parsedSteps[3].repeatCount)
        val roundTrip = PhoneAgentScriptCodec.parseSteps(PhoneAgentScriptCodec.encodeSteps(parsedSteps)).getOrThrow()
        assertEquals(parsedSteps.size, roundTrip.size)

        assertTrue(PhoneAgentScriptCodec.parseSteps("""[{"action":"tap_xy","x":1500,"y":300}]""").isFailure)
        assertTrue(PhoneAgentScriptCodec.parseSteps("""[{"action":"repeat","repeat_count":9,"then_steps":[{"action":"back"}]}]""").isFailure)
        assertTrue(PhoneAgentScriptCodec.parseSteps("""[{"action":"open_uri","text":"file:///etc/passwd"}]""").isFailure)

        val scriptPlanner = PhoneAgentScriptCodec.parsePlannerResponse(
            """```json
            {"say":"正在为你打开菜鸟并采集取件码","mode":"script","script_name":"查菜鸟","steps":[{"action":"open_app","text":"菜鸟"},{"action":"read_screen"}]}
            ```""",
        )
        assertEquals("script", scriptPlanner.responseMode)
        assertEquals("查菜鸟", scriptPlanner.scriptName)
        assertEquals(2, scriptPlanner.steps.size)

        val visionStep = PhoneAgentScriptCodec.parsePlannerResponse(
            """{"say":"点击图中目标","action":"tap_xy","x":480,"y":620}""",
        )
        assertEquals("step", visionStep.responseMode)
        assertEquals("tap_xy", visionStep.singleAction?.action)
        assertEquals(480, visionStep.singleAction?.x)

        assertTrue(PhoneAgentSafety.isStepHighRisk(PhoneScriptStep(action = "click_text", targetText = "立即支付")))
        assertTrue(PhoneAgentSafety.isStepHighRisk(PhoneScriptStep(action = "open_uri", text = "tel:10086")))
        assertFalse(PhoneAgentSafety.isStepHighRisk(PhoneScriptStep(action = "read_screen", note = "读屏")))
        assertTrue(PhoneAgentSafety.isSensitiveBlocked("请输入短信验证码"))
        assertFalse(
            PhoneAgentSafety.containsMutatingSteps(
                listOf(PhoneScriptStep(action = "read_screen"), PhoneScriptStep(action = "wait_for_text", targetText = "OK")),
            ),
        )
        assertTrue(
            PhoneAgentSafety.containsMutatingSteps(
                listOf(PhoneScriptStep(action = "repeat", repeatCount = 2, thenSteps = listOf(PhoneScriptStep(action = "click_text", targetText = "更多")))),
            ),
        )

        val dumpA = StructuredScreenDump(
            packageName = "com.example.app",
            appName = "示例应用",
            nodes = listOf(
                CapturedUiNode(1, "按钮", "确定", "", true, false, android.graphics.Rect(10, 20, 110, 80), viewId = "btn_ok", normX = 500, normY = 200),
            ),
        )
        val dumpB = dumpA.copy(
            nodes = listOf(
                CapturedUiNode(1, "按钮", "完成", "", true, false, android.graphics.Rect(10, 20, 110, 80), viewId = "btn_ok", normX = 500, normY = 200),
            ),
        )
        assertEquals(dumpA.fingerprint(), dumpA.copy().fingerprint())
        assertTrue(dumpA.fingerprint() != dumpB.fingerprint())

        val phonePlan = ChatPlanCodec.decode(
            """{"reply":"","tasks":[],"memory":[],"todos":[],"phone_action":{"goal":"打开菜鸟查快递","preset":"查菜鸟快递","mode":"script"}}""",
        )
        assertNotNull(phonePlan.phoneAction)
        assertEquals("查菜鸟快递", phonePlan.phoneAction!!.preset)
        assertEquals("script", phonePlan.phoneAction!!.mode)

        // 0.19.1: Hybrid script handoff_to_ai + Douyin send/forward risk boundaries
        val handoffPlanner = PhoneAgentScriptCodec.parsePlannerResponse(
            """{"say":"先打开抖音进消息页，再动态识别火花好友","mode":"script","script_name":"抖音续火花","handoff_to_ai":true,"steps":[{"action":"open_app","text":"抖音"},{"action":"wait_for_text","target_text":"消息"},{"action":"click_text","target_text":"消息"}]}""",
        )
        assertTrue(handoffPlanner.handoffToAi)
        assertEquals(3, handoffPlanner.steps.size)
        assertTrue(PhoneAgentSafety.isStepHighRisk(PhoneScriptStep(action = "click_text", targetText = "发送")))
        assertFalse(PhoneAgentSafety.isStepHighRisk(PhoneScriptStep(action = "click_text", targetText = "发消息或按住说话...")))
        assertFalse(PhoneAgentSafety.isStepHighRisk(PhoneScriptStep(action = "click_text", targetText = "转发")))

        // 0.19.2: Every PhoneAgent prompt sent with jsonObject=true MUST mention "json", and UTF-16 truncation must not split emojis
        assertTrue(PhoneAgentEngine.READ_ONLY_SYSTEM_PROMPT.contains("json", ignoreCase = true))
        assertTrue(PhoneAgentEngine.STEP_SYSTEM_PROMPT.contains("json", ignoreCase = true))
        assertTrue(PhoneAgentEngine.SCRIPT_PLANNER_SYSTEM_PROMPT.contains("json", ignoreCase = true))
        val clippedEmoji = sanitizeUtf16("续火花🔥测试", 4)
        assertEquals("续火花", clippedEmoji)
        assertFalse(Character.isHighSurrogate(clippedEmoji.last()))
        assertEquals("ab", sanitizeUtf16("a\uD83Db"))

        // 0.19.3: Obfuscated view ID filtering (keeps semantic msg_et/btn_send/searchBar, drops mw4/a1b)
        assertFalse(isSemanticViewId("mw4"))
        assertFalse(isSemanticViewId("a1b"))
        assertFalse(isSemanticViewId("k9"))
        assertTrue(isSemanticViewId("msg_et"))
        assertTrue(isSemanticViewId("btn_send"))
        assertTrue(isSemanticViewId("searchBar"))

        // 0.19.4: Alias normalization, non-silent script parse errors, and conversation export
        val aliasSteps = PhoneAgentScriptCodec.parseSteps(
            """[
              {"action":"click","target_text":"消息"},
              {"action":"click","view_id":"btn_send"},
              {"action":"click","x":500,"y":600},
              {"action":"long_click","x":500,"y":600}
            ]""",
        ).getOrThrow()
        assertEquals("click_text", aliasSteps[0].action)
        assertEquals("click_id", aliasSteps[1].action)
        assertEquals("tap_xy", aliasSteps[2].action)
        assertEquals("long_press", aliasSteps[3].action)

        val brokenPlan = PhoneAgentScriptCodec.parsePlannerResponse(
            """{"say":"尝试","mode":"script","steps":[{"action":"tap_xy","x":1999,"y":20}]}""",
        )
        assertTrue(brokenPlan.scriptParseError.isNotBlank())

        PhoneAgentBus.clearMessages()
        PhoneAgentBus.appendMessage("user", "测试导出内容")
        PhoneAgentBus.appendDebug("TEST", "diag summary", "detail line")
        assertTrue(PhoneAgentBus.exportMessagesText().contains("测试导出内容"))
        assertTrue(PhoneAgentBus.exportDebugReport(instrumentation.targetContext).contains("diag summary"))
        PhoneAgentBus.clearMessages()

        // 0.19.5: Sticky goal continuation command detection
        assertTrue(isContinuationCommand("继续"))
        assertTrue(isContinuationCommand("下一步。"))
        assertTrue(isContinuationCommand("继续转发"))
        assertFalse(isContinuationCommand("打开抖音给张三发火花"))

        // 0.19.6: Share-completion intercept & mid-flight correction goal preservation
        assertTrue(shouldBlockAlreadySharedClick("转发火花给其余好友", "click_node", "捎句话"))
        assertTrue(shouldBlockAlreadySharedClick("转发火花给其余好友", "click_text", "已分享"))
        assertTrue(shouldBlockAlreadySharedClick("你不要重复点啊，点了一次分享，就变成捎句话了", "click_node", "捎句话"))
        assertFalse(shouldBlockAlreadySharedClick("转发火花给其余好友", "click_node", "分享"))
        assertFalse(shouldBlockAlreadySharedClick("点击捎句话并留言你好", "click_node", "捎句话"))
        assertTrue(isMidFlightCorrection("你不要重复点啊，点了一次分享，就变成捎句话了，就全乱了"))
        assertFalse(isMidFlightCorrection("打开抖音给张三发火花"))
    }

    fun testClipboardExportLengthCaps() {
        PhoneAgentBus.clearMessages()
        try {
            repeat(40) { idx ->
                PhoneAgentBus.appendMessage(
                    role = if (idx % 2 == 0) "user" else "assistant",
                    text = "Msg#$idx " + "x".repeat(220),
                )
            }
            repeat(30) { idx ->
                PhoneAgentBus.appendDebug(
                    phase = "DECISION",
                    summary = "Step#$idx click_node",
                    detail = "{\"raw_json_dump\":\"${"y".repeat(1200)}\"}",
                )
            }
            val fullReport = PhoneAgentBus.exportDebugReport(instrumentation.targetContext)
            assertTrue(fullReport.length > 10000)

            val clipMsgs = PhoneAgentBus.exportMessagesForClipboard(3600)
            assertTrue(clipMsgs.isNotEmpty())
            assertTrue(clipMsgs.length <= 3600)
            assertTrue(clipMsgs.contains("Msg#39"))

            val clipMsgsSmall = PhoneAgentBus.exportMessagesForClipboard(600)
            assertTrue(clipMsgsSmall.length <= 600)
            assertTrue(clipMsgsSmall.contains("Msg#39"))

            val clipDebug = PhoneAgentBus.exportCompactDebugForClipboard(instrumentation.targetContext, 3600)
            assertTrue(clipDebug.isNotEmpty())
            assertTrue(clipDebug.length <= 3600)
            assertFalse(clipDebug.contains("raw_json_dump"))
            assertTrue(clipDebug.contains("Step#29"))
        } finally {
            PhoneAgentBus.clearMessages()
        }
    }

    fun testSwipeGestureSpecZeroFlingAndOverlap() {
        val downSpec = computeSwipeGestureSpec(1080f, 2400f, "down")
        assertEquals(2400f * 0.76f, downSpec.sy, 0.5f)
        assertEquals(2400f * 0.42f, downSpec.ey, 0.5f)
        assertEquals(600L, downSpec.dragMs)
        assertEquals(180L, downSpec.holdMs)

        val upSpec = computeSwipeGestureSpec(1080f, 2400f, "up")
        assertEquals(2400f * 0.42f, upSpec.sy, 0.5f)
        assertEquals(2400f * 0.76f, upSpec.ey, 0.5f)
        assertEquals(600L, upSpec.dragMs)
        assertEquals(180L, upSpec.holdMs)

        val leftSpec = computeSwipeGestureSpec(1080f, 2400f, "left")
        assertEquals(320L, leftSpec.dragMs)
        assertEquals(0L, leftSpec.holdMs)

        val rightSpec = computeSwipeGestureSpec(1080f, 2400f, "right")
        assertEquals(320L, rightSpec.dragMs)
        assertEquals(0L, rightSpec.holdMs)

        val customVertical = computeSwipeGestureSpec(1080f, 2400f, "down", 500, 800, 500, 500)
        assertEquals(1080f * 0.5f, customVertical.sx, 0.5f)
        assertEquals(2400f * 0.8f, customVertical.sy, 0.5f)
        assertEquals(2400f * 0.5f, customVertical.ey, 0.5f)
        assertEquals(600L, customVertical.dragMs)
        assertEquals(180L, customVertical.holdMs)

        val customHorizontal = computeSwipeGestureSpec(1080f, 2400f, "left", 800, 500, 200, 500)
        assertEquals(320L, customHorizontal.dragMs)
        assertEquals(0L, customHorizontal.holdMs)
    }

    fun testPromptTextAnnotatesSameRowRepeatedActions() {
        val dump = StructuredScreenDump(
            packageName = "com.ss.android.ugc.aweme",
            appName = "抖音",
            nodes = listOf(
                CapturedUiNode(1, "输入框", "搜索", "", clickable = true, editable = true, bounds = Rect(0, 0, 10, 10), normX = 533, normY = 274),
                CapturedUiNode(2, "文本", "猎奇", "", clickable = false, editable = false, bounds = Rect(0, 0, 10, 10), normX = 261, normY = 333),
                CapturedUiNode(3, "文本", "(15)", "", clickable = false, editable = false, bounds = Rect(0, 0, 10, 10), normX = 344, normY = 333),
                CapturedUiNode(4, "文本", "分享", "", clickable = false, editable = false, bounds = Rect(0, 0, 10, 10), normX = 855, normY = 333),
                CapturedUiNode(5, "文本", "苦瓜不苦", "", clickable = false, editable = false, bounds = Rect(0, 0, 10, 10), normX = 303, normY = 415),
                CapturedUiNode(6, "文本", "110", "", clickable = false, editable = false, bounds = Rect(0, 0, 10, 10), normX = 491, normY = 416),
                CapturedUiNode(7, "文本", "分享", "", clickable = false, editable = false, bounds = Rect(0, 0, 10, 10), normX = 855, normY = 416),
            ),
        )
        val prompt = dump.toPromptText()
        assertTrue(prompt.contains("[4] 文本 \"分享\" (855,333) [同行: 猎奇 | (15) | 无火花标识]"))
        assertTrue(prompt.contains("[7] 文本 \"分享\" (855,416) [同行: 苦瓜不苦 | 火花天数=110]"))
        assertTrue(prompt.contains("切勿跨行误点"))
    }

    fun testSparkGuardAndMidFlightCorrections() {
        assertTrue(isMidFlightCorrection("怎么不往下滑？下面万一有人呢？"))
        assertTrue(isMidFlightCorrection("下面有人没续火花怎么办？"))
        assertTrue(isMidFlightCorrection("没有火花标识的就不用续"))
        assertTrue(isMidFlightCorrection("没有火花表示不用续啊，你怎么还点？"))
        assertFalse(isMidFlightCorrection("打开抖音给张三发火花"))

        val groupNameNode = CapturedUiNode(2, "文本", "猎奇", "", false, false, Rect(0, 0, 10, 10), normX = 261, normY = 333)
        val groupCountNode = CapturedUiNode(3, "文本", "(15)", "", false, false, Rect(0, 0, 10, 10), normX = 344, normY = 333)
        val groupShareNode = CapturedUiNode(4, "文本", "分享", "", false, false, Rect(0, 0, 10, 10), normX = 855, normY = 333)

        val friendNameNode = CapturedUiNode(5, "文本", "苦瓜不苦", "", false, false, Rect(0, 0, 10, 10), normX = 303, normY = 415)
        val sparkDaysNode = CapturedUiNode(6, "文本", "110", "", false, false, Rect(0, 0, 10, 10), normX = 491, normY = 416)
        val friendShareNode = CapturedUiNode(7, "文本", "分享", "", false, false, Rect(0, 0, 10, 10), normX = 855, normY = 416)

        val plainFriendNode = CapturedUiNode(8, "文本", "久孤", "", false, false, Rect(0, 0, 10, 10), normX = 261, normY = 500)
        val plainFriendShareNode = CapturedUiNode(9, "文本", "分享", "", false, false, Rect(0, 0, 10, 10), normX = 855, normY = 500)

        val digitNameNode = CapturedUiNode(10, "文本", "12345", "", false, false, Rect(0, 0, 10, 10), normX = 280, normY = 580)
        val digitNameShareNode = CapturedUiNode(11, "文本", "分享", "", false, false, Rect(0, 0, 10, 10), normX = 855, normY = 580)

        val dump = StructuredScreenDump(
            packageName = "com.ss.android.ugc.aweme",
            appName = "抖音",
            nodes = listOf(
                CapturedUiNode(1, "输入框", "搜索", "", true, true, Rect(0, 0, 10, 10), normX = 533, normY = 274),
                groupNameNode, groupCountNode, groupShareNode,
                friendNameNode, sparkDaysNode, friendShareNode,
                plainFriendNode, plainFriendShareNode,
                digitNameNode, digitNameShareNode,
            ),
        )
        val goal = "转发给所有带火花标识的好友，没有火花标识的就不用续"
        assertTrue(shouldBlockNonSparkShareClick(goal, "click_node", groupShareNode, dump))
        assertTrue(shouldBlockNonSparkShareClick(goal, "click_node", plainFriendShareNode, dump))
        assertFalse(shouldBlockNonSparkShareClick(goal, "click_node", friendShareNode, dump))
        assertFalse(rowHasSparkIndicator(listOf(digitNameNode)))
        assertTrue(shouldBlockNonSparkShareClick(goal, "click_node", digitNameShareNode, dump))

        val dialogCancelNode = CapturedUiNode(1, "按钮", "取消", "", true, false, Rect(0, 0, 10, 10), normX = 320, normY = 535)
        val dialogConfirmNode = CapturedUiNode(2, "按钮", "分享", "", true, false, Rect(0, 0, 10, 10), normX = 678, normY = 535)
        val confirmDump = StructuredScreenDump(
            packageName = "com.ss.android.ugc.aweme",
            appName = "抖音",
            nodes = listOf(dialogCancelNode, dialogConfirmNode),
        )
        assertFalse(shouldBlockNonSparkShareClick(goal, "click_node", dialogConfirmNode, confirmDump))

        val pendingGuidance = buildSparkShareGuidance(goal, dump, swipeDownCount = 0, consecutiveNoNewSparkSwipes = 0, unchangedStreak = 0)
        assertTrue(pendingGuidance.contains("#7 苦瓜不苦"))

        val noPendingDump = StructuredScreenDump(
            packageName = "com.ss.android.ugc.aweme",
            appName = "抖音",
            nodes = listOf(
                friendNameNode, sparkDaysNode,
                CapturedUiNode(7, "文本", "捎句话", "", false, false, Rect(0, 0, 10, 10), normX = 855, normY = 416),
                plainFriendNode, plainFriendShareNode,
            ),
        )
        val mustScrollGuidance = buildSparkShareGuidance(goal, noPendingDump, swipeDownCount = 0, consecutiveNoNewSparkSwipes = 0, unchangedStreak = 0)
        assertTrue(mustScrollGuidance.contains("swipe(direction=\"down\")"))
        assertTrue(mustScrollGuidance.contains("严禁直接返回 done"))

        val finishGuidance = buildSparkShareGuidance(goal, noPendingDump, swipeDownCount = 2, consecutiveNoNewSparkSwipes = 2, unchangedStreak = 0)
        assertTrue(finishGuidance.contains("action=\"done\""))
    }

    fun testBuiltInDouyinSparkPreset() {
        val preset = PhoneAgentPresetStore.BUILT_IN_PRESETS.firstOrNull { it.id == "builtin_douyin_spark" }
        assertNotNull(preset)
        preset!!
        assertEquals("抖音续火花", preset.name)
        assertEquals(PhoneAgentMode.SCRIPT_AUTO, preset.mode)
        assertTrue(preset.builtIn)
        assertTrue(preset.handoffToAi)
        assertEquals(4, preset.steps.size)
        assertEquals("open_app", preset.steps.first().action)
        assertEquals("抖音", preset.steps.first().text)
        assertTrue(isSparkOnlyGoal(preset.prompt))

        val encoded = PhoneAgentScriptCodec.encodePreset(preset)
        val decoded = PhoneAgentScriptCodec.decodePreset(encoded)
        assertNotNull(decoded)
        assertTrue(decoded!!.handoffToAi)

        val found = PhoneAgentPresetStore(instrumentation.targetContext).findByNameOrId("抖音续火花")
        assertNotNull(found)
        assertEquals("builtin_douyin_spark", found!!.id)
    }

    fun testApiUsageStoreBalanceAndChatRouter() {
        val store = ApiUsageStore(instrumentation.targetContext)
        store.clearLocalUsage()
        try {
            val now = 1_795_866_000_000L
            val chatRoot = buildJsonObject {
                putJsonObject("usage") {
                    put("prompt_tokens", 1200L)
                    put("completion_tokens", 300L)
                    put("total_tokens", 1500L)
                    put("prompt_cache_hit_tokens", 900L)
                    put("prompt_cache_miss_tokens", 300L)
                }
            }
            val fallbackCacheRoot = buildJsonObject {
                putJsonObject("usage") {
                    put("prompt_tokens", 500L)
                    put("completion_tokens", 100L)
                    put("total_tokens", 600L)
                    putJsonObject("prompt_tokens_details") {
                        put("cached_tokens", 200L)
                    }
                }
            }
            store.recordUsage("chat", "deepseek-chat", chatRoot, 420L, success = true, httpStatus = 200, nowMs = now)
            store.recordUsage("phone_agent", "deepseek-flash", fallbackCacheRoot, 180L, success = true, httpStatus = 200, nowMs = now + 1000L)
            store.recordUsage("task", "deepseek-chat", null, 950L, success = false, httpStatus = 429, nowMs = now + 2000L)

            val overview = store.loadOverview(nowMs = now + 3000L)
            assertEquals(3, overview.today.calls)
            assertEquals(1, overview.today.failedCalls)
            assertEquals(2100L, overview.today.totalTokens)
            assertEquals(1100L, overview.today.cacheHitTokens)
            assertEquals(600L, overview.today.cacheMissTokens)
            assertEquals(64, overview.today.cacheHitRatePercent)
            assertEquals(3, overview.today.byScene.size)
            assertEquals(2, overview.today.byModel.size)
            assertEquals(3, overview.recentRecords.size)
            assertEquals("task", overview.recentRecords.first().scene)

            repeat(55) { i ->
                store.recordUsage("chat", "deepseek-chat", chatRoot, 100L, success = true, httpStatus = 200, nowMs = now + 5000L + i)
            }
            assertEquals(50, store.loadOverview(nowMs = now + 10_000L).recentRecords.size)

            assertTrue(DeepSeekBalanceClient.isOfficialDeepSeekEndpoint("https://api.deepseek.com/v1"))
            assertFalse(DeepSeekBalanceClient.isOfficialDeepSeekEndpoint("https://relay.example.com/v1"))
            assertTrue(DeepSeekBalanceClient.isOfficialDeepSeekEndpoint("http://127.0.0.1:9918/v1", allowLoopbackForTest = true))
            assertEquals("https://api.deepseek.com/user/balance", DeepSeekBalanceClient.resolveBalanceUrl("https://api.deepseek.com/v1").toString())

            val parsed1 = DeepSeekBalanceClient.parseBalancePayload(
                buildJsonObject {
                    put("is_available", true)
                    put("balance_infos", buildJsonArray {
                        add(buildJsonObject {
                            put("currency", "CNY")
                            put("total_balance", "18.50")
                            put("granted_balance", "2.00")
                            put("topped_up_balance", "16.50")
                        })
                    })
                },
                endpointHost = "api.deepseek.com",
                fetchedAtMs = now,
            )
            val saved1 = store.saveBalanceSnapshot(parsed1)
            assertFalse(isLowBalance(saved1))

            val parsed2 = DeepSeekBalanceClient.parseBalancePayload(
                buildJsonObject {
                    put("is_available", true)
                    put("balance_infos", buildJsonArray {
                        add(buildJsonObject {
                            put("currency", "CNY")
                            put("total_balance", "4.20")
                            put("granted_balance", "0.00")
                            put("topped_up_balance", "4.20")
                        })
                    })
                },
                endpointHost = "api.deepseek.com",
                fetchedAtMs = now + 1000L,
            )
            val saved2 = store.saveBalanceSnapshot(parsed2)
            assertTrue(isLowBalance(saved2))
            assertEquals("18.50", saved2.balances.first().previousTotalBalance)

            store.clearLocalUsage()
            val afterClear = store.loadOverview(nowMs = now + 2000L)
            assertEquals(0, afterClear.allTime.calls)
            assertEquals(0, afterClear.recentRecords.size)
            assertNotNull(afterClear.cachedBalance)
            assertEquals("4.20", afterClear.cachedBalance!!.balances.first().totalBalance)

            assertTrue(ApiUsageChatRouter.isApiUsageQuery("查一下 DeepSeek 余额"))
            assertTrue(ApiUsageChatRouter.isApiUsageQuery("今天 API 用了多少"))
            assertTrue(ApiUsageChatRouter.isApiUsageQuery("查看 API 使用情况"))
            assertTrue(ApiUsageChatRouter.isApiUsageQuery("token统计"))
            assertFalse(ApiUsageChatRouter.isApiUsageQuery("帮我开发一个查看API用量的功能"))
            assertFalse(ApiUsageChatRouter.isApiUsageQuery("明天提醒我充值"))
            assertFalse(ApiUsageChatRouter.isApiUsageQuery("打开抖音续火花"))
        } finally {
            store.clearLocalUsage()
        }
    }

    fun testTimetableParsersCalculatorAndChatHelper() {
        val wakeupSample = """
            {"courseLen":45,"id":1,"name":"默认","sameBreakLen":false,"sameLen":true,"theBreakLen":10}
            [{"endTime":"08:45","node":1,"startTime":"08:00","timeTable":1},{"endTime":"09:40","node":2,"startTime":"08:55","timeTable":1},{"endTime":"10:45","node":3,"startTime":"10:00","timeTable":1},{"endTime":"11:40","node":4,"startTime":"10:55","timeTable":1}]
            {"tableName":"2026秋课表","startDate":"2026-08-31","maxWeek":20,"nodes":12,"showSat":true,"showSun":true,"showOtherWeekCourse":true}
            [{"courseName":"高等数学","id":0,"color":"#FF3B82F6","note":""},{"courseName":"计算机组成原理","id":1,"color":"#FF10B981","note":"双周实验"}]
            [{"id":0,"day":1,"startNode":1,"step":2,"startWeek":1,"endWeek":16,"type":0,"room":"教一-101","teacher":"张老师"},{"id":1,"day":3,"startNode":3,"step":2,"startWeek":1,"endWeek":16,"type":2,"room":"实验楼-404","teacher":"李老师"}]
        """.trimIndent()

        val wakeupCfg = TimetableImporter.parseWakeUpSchedule(wakeupSample).getOrThrow()
        assertEquals("2026秋课表", wakeupCfg.termName)
        assertEquals("2026-08-31", wakeupCfg.startDate)
        assertEquals(2, wakeupCfg.courses.size)
        assertEquals("高等数学", wakeupCfg.courses[0].name)
        assertEquals("#3B82F6", wakeupCfg.courses[0].colorHex)
        assertEquals(2, wakeupCfg.courses[1].weekType)

        // Week 1 Monday (2026-08-31) -> only 高等数学 (type 0); Wednesday -> 计算机组成原理 hidden (odd week vs even course)
        val w1Mon = TimetableCalculator.sessionsForDate(wakeupCfg, LocalDate.of(2026, 8, 31))
        assertEquals(1, w1Mon.size)
        val w1Wed = TimetableCalculator.sessionsForDate(wakeupCfg, LocalDate.of(2026, 9, 2))
        assertEquals(0, w1Wed.size)
        val w2Wed = TimetableCalculator.sessionsForDate(wakeupCfg, LocalDate.of(2026, 9, 9))
        assertEquals(1, w2Wed.size)
        assertEquals("计算机组成原理", w2Wed.first().entry.name)

        // Highlight ongoing / upcoming
        val (ongoingSession, isOngoing) = TimetableCalculator.nextOrOngoingSession(
            wakeupCfg,
            LocalDateTime.of(2026, 8, 31, 8, 20),
        )
        assertNotNull(ongoingSession)
        assertTrue(isOngoing)
        assertEquals("高等数学", ongoingSession!!.entry.name)

        // Pre-class reminder trigger respects opt-in flag & quiet hours
        val trigger = TimetableCalculator.findNextClassTrigger(
            wakeupCfg.copy(preClassReminderEnabled = true, preClassLeadMinutes = 15),
            ZonedDateTime.of(2026, 8, 31, 7, 30, 0, 0, ZoneId.of("Asia/Shanghai")),
            QuietHoursConfig(enabled = false),
        )
        assertNotNull(trigger)
        assertEquals(ReminderKind.COURSE, trigger!!.kind)
        assertTrue(trigger.title.contains("高等数学"))

        // .ics import (RFC 5545 folded lines + RRULE)
        val icsSample = """
            BEGIN:VCALENDAR
            VERSION:2.0
            X-WR-CALNAME:教务导出的课表
            BEGIN:VEVENT
            SUMMARY:数据结构
            LOCATION:一教 205
            DESCRIPTION:教师: 王教授
            DTSTART;TZID=Asia/Shanghai:20260901T080000
            DTEND;TZID=Asia/Shanghai:20260901T094000
            RRULE:FREQ=WEEKLY;COUNT=12
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        val icsCfg = TimetableImporter.parseIcsCalendar(icsSample).getOrThrow()
        assertEquals("教务导出的课表", icsCfg.termName)
        assertEquals(1, icsCfg.courses.size)
        assertEquals(2, icsCfg.courses.first().dayOfWeek) // 2026-09-01 is Tuesday
        assertEquals(12, icsCfg.courses.first().endWeek)

        // Direct 0-token query router & negatives
        assertTrue(TimetableChatHelper.isTimetableDirectQuery("今天有什么课"))
        assertTrue(TimetableChatHelper.isTimetableDirectQuery("下一节课在哪"))
        assertTrue(TimetableChatHelper.isTimetableDirectQuery("现在第几周"))
        assertFalse(TimetableChatHelper.isTimetableDirectQuery("帮我添加一个桌面课表组件"))
        assertFalse(TimetableChatHelper.isTimetableDirectQuery("明天提醒我交高数作业"))
        val ans = TimetableChatHelper.answerDirectQuery(wakeupCfg, "今天有什么课", LocalDateTime.of(2026, 8, 31, 7, 0))
        assertTrue(ans.contains("高等数学"))

        // Backup recovery round-trip via learning/课程表.md
        val tStore = TimetableStore(instrumentation.targetContext)
        val md = tStore.buildLibraryMarkdown(wakeupCfg)
        val recovered = TimetableImporter.autoImport(md, TimetableStore.LIBRARY_PATH).getOrThrow()
        assertEquals(wakeupCfg.termName, recovered.termName)
        assertEquals(wakeupCfg.courses.size, recovered.courses.size)
    }
}
