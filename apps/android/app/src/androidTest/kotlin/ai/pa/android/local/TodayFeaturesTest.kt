package ai.pa.android.local

import android.content.Intent
import android.net.Uri
import android.test.InstrumentationTestCase
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate

class TodayFeaturesTest : InstrumentationTestCase() {

    fun testShareIntentAndHtmlAndFollowUp() {
        val u1 = Uri.parse("content://example/file1.pdf")
        val u2 = Uri.parse("content://example/pic2.jpg")
        val singleIntent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_SUBJECT, "论文标题")
            putExtra(Intent.EXTRA_TEXT, "帮我精读这篇资料")
            putExtra(Intent.EXTRA_STREAM, u1)
        }
        val single = ShareIntentExtractor.extract(singleIntent)
        assertNotNull(single)
        assertTrue(single!!.text.contains("论文标题"))
        assertTrue(single.text.contains("帮我精读"))
        assertEquals(listOf(u1), single.uris)

        val multiIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(u1, u2, u1))
        }
        val multi = ShareIntentExtractor.extract(multiIntent)
        assertNotNull(multi)
        assertEquals(listOf(u1, u2), multi!!.uris)
        assertNull(ShareIntentExtractor.extract(Intent(Intent.ACTION_MAIN)))

        val fencedHtml = "这里是一个交互页面：\n```html\n<!DOCTYPE html><html><body><h1>Hi</h1></body></html>\n```"
        val extracted = HtmlBlockExtractor.extractHtml(fencedHtml)
        assertNotNull(extracted)
        assertTrue(extracted!!.contains("<h1>Hi</h1>"))
        assertNotNull(HtmlBlockExtractor.extractHtml("<!doctype html><html><body>OK</body></html>"))
        assertNull(HtmlBlockExtractor.extractHtml("普通文字回复，没有网页代码。"))

        assertEquals(2, FollowUpSuggester.suggest("你今天有一个菜鸟驿站快递，取件码 31-5-4700，请记得及时去取。").size)
        assertEquals(2, FollowUpSuggester.suggest("这段 Kotlin 代码有一个空指针边界问题，建议改用 safe call。").size)
        assertTrue(FollowUpSuggester.suggest("好的").isEmpty())
    }

    fun testLiveWidgetStoreCountdownHabitPomodoroAndOrder() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("today_live_widgets_v1")
        val store = LiveWidgetStore(ctx)
        val today = LocalDate.of(2026, 11, 26)
        assertEquals(10L, LiveWidgetStore.countdownDays("2026-12-06", today))
        assertEquals(0L, LiveWidgetStore.countdownDays("2026-11-26", today))

        store.add(LiveWidgetItem(id = "w1", type = "countdown", title = "期末考试", targetDate = "2026-12-06"))
        store.add(LiveWidgetItem(id = "w2", type = "habit", title = "每日阅读", streak = 2, lastCheckedDate = "2026-11-25"))
        store.add(LiveWidgetItem(id = "w3", type = "pomodoro", title = "深度专注", focusMinutes = 25))

        val afterHabit = store.toggleHabitToday("w2", today)
        val habit = afterHabit.first { it.id == "w2" }
        assertEquals(3, habit.streak)
        assertEquals("2026-11-26", habit.lastCheckedDate)

        val afterUntoggle = store.toggleHabitToday("w2", today)
        assertEquals(2, afterUntoggle.first { it.id == "w2" }.streak)

        val afterPomo = store.recordPomodoroDone("w3", today)
        assertEquals(1, afterPomo.first { it.id == "w3" }.completedToday)

        val reordered = store.moveUp("w3")
        assertEquals(listOf("w1", "w3", "w2"), reordered.map { it.id })

        val removed = store.remove("w1")
        assertEquals(2, removed.size)
        ctx.deleteSharedPreferences("today_live_widgets_v1")
    }

    fun testSkillsStoreAndPromptInjection() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("assistant_skills_v1")
        val store = SkillsStore(ctx)
        val defaults = store.load()
        assertEquals(6, defaults.size)
        assertEquals("", store.activePromptSection())

        store.setEnabled("sk_paper", true)
        assertTrue(store.activePromptSection().contains("论文与长文精读"))

        val withCustom = store.addCustom("面试模拟", "扮演技术面试官", "每次只问一个深入的技术问题并点评回答。")
        val custom = withCustom.first { !it.builtIn }
        assertTrue(store.activePromptSection().contains("面试模拟"))

        // Built-in skill cannot be deleted, custom skill can be deleted
        val afterTryBuiltIn = store.deleteCustom("sk_paper")
        assertTrue(afterTryBuiltIn.any { it.id == "sk_paper" })
        val afterDeleteCustom = store.deleteCustom(custom.id)
        assertFalse(afterDeleteCustom.any { it.id == custom.id })
        ctx.deleteSharedPreferences("assistant_skills_v1")
    }

    fun testMcpServerStoreAndManifest() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("remote_mcp_servers_v1")
        val store = McpServerStore(ctx)
        assertEquals("", store.enabledToolsManifest())

        val srv = McpServerConfig(
            id = "mcp_1",
            name = "Notion",
            url = "https://mcp.example.com/mcp",
            enabled = true,
            tools = listOf(McpToolDescriptor("search_pages", "搜索工作区笔记")),
        )
        store.upsert(srv)
        val manifest = store.enabledToolsManifest()
        assertTrue(manifest.contains("[Notion] search_pages"))

        store.setEnabled("mcp_1", false)
        assertEquals("", store.enabledToolsManifest())

        assertTrue(store.remove("mcp_1").isEmpty())
        ctx.deleteSharedPreferences("remote_mcp_servers_v1")
    }

    fun testHealthNotesAndRoutineCatalog() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("health_hub_notes_v1")
        val store = HealthNotesStore(ctx)
        val added = store.add("66.5", "精力充沛", "慢跑 5 公里")
        assertEquals(1, added.size)
        assertEquals("66.5", added.first().weightKg)
        assertTrue(store.remove(added.first().id).isEmpty())

        assertTrue(RoutineTemplateCatalog.templates.size >= 5)
        assertTrue(RoutineTemplateCatalog.templates.all { !it.autoExecute })
        ctx.deleteSharedPreferences("health_hub_notes_v1")
    }

    fun testAgentProfileAndRapportCalculator() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("agent_profile_v1")
        val store = AgentProfileStore(ctx)
        assertEquals("个人助理", store.load().name)
        assertEquals("", store.personaPromptSection())

        store.save(AgentProfileConfig(name = "小星", avatarStyle = "star", personaKey = "concise"))
        val prompt = store.personaPromptSection()
        assertTrue(prompt.contains("小星"))
        assertTrue(prompt.contains("极简干练"))

        val snap = buildJsonObject {
            put("events", buildJsonArray {
                repeat(12) { add(buildJsonObject { put("type", "user") }) }
            })
            put("todos", buildJsonArray {
                repeat(4) { add(buildJsonObject { put("status", "done") }) }
            })
            put("active_memories", buildJsonArray {
                repeat(3) { add(buildJsonObject { put("id", "m$it") }) }
            })
            put("tasks", buildJsonArray {
                add(buildJsonObject { put("status", "completed") })
            })
        }
        val rapport = RapportCalculator.compute(snap)
        assertEquals(12 * 2 + 4 * 5 + 3 * 4 + 8, rapport.score)
        assertTrue(rapport.level >= 3)
        assertTrue(rapport.milestones.size >= 4)
        ctx.deleteSharedPreferences("agent_profile_v1")
    }

    fun testAccessibilityAgentDefaultOffAndRamBuffer() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("accessibility_agent_v1")
        ScreenPerceptionBridge.clear()
        val prefs = AccessibilityAgentPrefs(ctx)
        assertFalse(prefs.isEnabled())

        for (i in 1..7) {
            ScreenPerceptionBridge.record(
                ScreenSnapshot(
                    packageName = "com.demo.app$i",
                    appName = "App$i",
                    excerpt = "测试屏幕文本内容 #$i",
                    capturedAtMillis = 1_700_000_000_000L + i * 1000L,
                ),
            )
        }
        val snaps = ScreenPerceptionBridge.recentSnapshots()
        assertEquals(5, snaps.size)
        assertEquals("App7", snaps.first().appName)

        // Disabled -> never exposes context
        assertEquals("", ScreenPerceptionBridge.chatContextIfEnabled(ctx, "帮我看一下刚才屏幕内容"))

        prefs.setEnabled(true)
        assertTrue(ScreenPerceptionBridge.chatContextIfEnabled(ctx, "帮我看一下刚才屏幕内容").contains("App7"))
        assertEquals("", ScreenPerceptionBridge.chatContextIfEnabled(ctx, "今天天气怎么样"))

        // Turning OFF wipes RAM buffer immediately
        prefs.setEnabled(false)
        assertTrue(ScreenPerceptionBridge.recentSnapshots().isEmpty())
        ctx.deleteSharedPreferences("accessibility_agent_v1")
    }

    fun testGitHubSkillImporterParsingAndUpsert() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("assistant_skills_v1")

        // 1. Shorthand owner/repo
        val t1 = GitHubSkillImporter.parseTarget("anthropics/skills") as GitHubSkillTarget.RepoTree
        assertEquals("anthropics", t1.owner)
        assertEquals("skills", t1.repo)
        assertNull(t1.branch)
        assertEquals("", t1.subPath)

        // 2. Repo tree with branch + subpath
        val t2 = GitHubSkillImporter.parseTarget("https://github.com/vercel-labs/agent-skills/tree/main/skills/react") as GitHubSkillTarget.RepoTree
        assertEquals("vercel-labs", t2.owner)
        assertEquals("agent-skills", t2.repo)
        assertEquals("main", t2.branch)
        assertEquals("skills/react", t2.subPath)

        // 3. Blob URL -> raw URL
        val t3 = GitHubSkillImporter.parseTarget("https://github.com/acme/repo/blob/main/skills/pdf/SKILL.md") as GitHubSkillTarget.DirectFile
        assertEquals("https://raw.githubusercontent.com/acme/repo/main/skills/pdf/SKILL.md", t3.rawUrl)
        assertEquals("acme/repo", t3.repoLabel)

        // 4. Raw URL
        val t4 = GitHubSkillImporter.parseTarget("https://raw.githubusercontent.com/acme/repo/dev/SKILL.md") as GitHubSkillTarget.DirectFile
        assertEquals("acme/repo", t4.repoLabel)

        // 5. YAML frontmatter parsing (including multiline folded description)
        val md = """
            ---
            name: deep-research
            description: >
              Structured research workflow
              with citations.
            ---
            # Deep Research
            Always verify sources before answering.
        """.trimIndent()
        val parsed = GitHubSkillImporter.parseSkillMarkdown(md, "fallback")
        assertEquals("deep-research", parsed.name)
        assertEquals("Structured research workflow with citations.", parsed.description)
        assertTrue(parsed.instruction.contains("Always verify sources"))

        // 6. Chat command detection (positive & negative)
        assertEquals(
            "https://github.com/anthropics/skills",
            GitHubSkillImporter.extractChatImportRequest("帮我从 https://github.com/anthropics/skills 下载 skill"),
        )
        assertEquals(
            "https://github.com/vercel-labs/agent-skills",
            GitHubSkillImporter.extractChatImportRequest("请导入 github.com/vercel-labs/agent-skills 里的技能"),
        )
        assertNull(GitHubSkillImporter.extractChatImportRequest("介绍一下 https://github.com/anthropics/skills 这个项目"))

        // 7. Store upsert deduplication by sourceUrl
        val store = SkillsStore(ctx)
        val first = AssistantSkill(
            id = "gh_1",
            name = "deep-research",
            icon = "📦",
            description = "v1",
            instruction = "Rule v1",
            enabled = true,
            builtIn = false,
            sourceRepo = "acme/repo",
            sourceUrl = "https://raw.githubusercontent.com/acme/repo/main/SKILL.md",
        )
        val afterAdd = store.upsertFromGitHub(listOf(first))
        assertEquals(7, afterAdd.size)
        val updated = first.copy(id = "gh_2", description = "v2", instruction = "Rule v2")
        val afterSync = store.upsertFromGitHub(listOf(updated))
        assertEquals(7, afterSync.size)
        assertEquals("v2", afterSync.first { it.sourceUrl == first.sourceUrl }.description)
        assertTrue(store.activePromptSection().contains("Rule v2"))

        ctx.deleteSharedPreferences("assistant_skills_v1")
    }

    fun testPhoneAgentPlanParserAndRiskGuardrails() {
        val ctx = instrumentation.targetContext
        ctx.deleteSharedPreferences("accessibility_agent_v1")
        val prefs = AccessibilityAgentPrefs(ctx)
        assertFalse(prefs.isEnabled())
        assertFalse(prefs.isOverlayEnabled())

        // Fenced JSON plan parsing
        val raw = """
            ```json
            {"say":"正在帮你点击搜索按钮","action":"click","node_id":2,"text":"","needs_confirm":false}
            ```
        """.trimIndent()
        val plan = PhoneAgentEngine.parsePlan(raw)
        assertEquals("click", plan.action)
        assertEquals(2, plan.nodeId)
        assertEquals("正在帮你点击搜索按钮", plan.say)
        assertFalse(plan.needsConfirm)

        // Risk guardrails: safe button vs payment/delete button
        val safeNode = CapturedUiNode(2, "按钮", "搜索", "", true, false, android.graphics.Rect(0, 0, 100, 50))
        val payNode = CapturedUiNode(3, "按钮", "立即支付 ¥99.00", "", true, false, android.graphics.Rect(0, 60, 100, 110))
        assertFalse(PhoneAgentEngine.isHighRisk(plan, safeNode))
        assertTrue(PhoneAgentEngine.isHighRisk(plan.copy(nodeId = 3), payNode))

        // Structured screen dump formatting
        val dump = StructuredScreenDump("com.example.shop", "购物", listOf(safeNode, payNode))
        val promptText = dump.toPromptText()
        assertTrue(promptText.contains("[2] 按钮 \"搜索\" (可点击)"))
        assertTrue(promptText.contains("[3] 按钮 \"立即支付 ¥99.00\" (可点击)"))

        // Disabling accessibility agent turns off overlay preference too
        prefs.setEnabled(true)
        prefs.setOverlayEnabled(true)
        assertTrue(prefs.isOverlayEnabled())
        prefs.setEnabled(false)
        assertFalse(prefs.isOverlayEnabled())

        PhoneAgentBus.clearMessages()
        PhoneAgentBus.appendMessage("user", "帮我看看当前页面")
        PhoneAgentBus.appendMessage("agent", "当前页面显示了购物首页。")
        assertEquals(2, PhoneAgentBus.state.value.messages.size)
        PhoneAgentBus.clearMessages()

        ctx.deleteSharedPreferences("accessibility_agent_v1")
    }

    fun testUnifiedSearchLinksFilesAndPhotos() {
        val imgAtt = AttachmentAsset(
            id = "att-img-1",
            name = "meal.jpg",
            kind = AttachmentKind.IMAGE,
            mime = "image/jpeg",
            size = 48_000L,
            sha256 = "abc123",
            relativePath = "att-img-1/meal.jpg",
        )
        val docxAtt = AttachmentAsset(
            id = "att-doc-1",
            name = "获奖经历汇总.docx",
            kind = AttachmentKind.WORD,
            mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            size = 40_960L,
            sha256 = "def456",
            relativePath = "att-doc-1/获奖经历汇总.docx",
        )
        val events = listOf(
            buildJsonObject {
                put("type", "user")
                put("content", "看看这道题 https://gplt.patest.cn/problem 和这张晚餐图")
                put("created_at", "2026-11-26T13:37:00Z")
                put("attachments", AttachmentAsset.toJsonArray(listOf(imgAtt)))
            },
            buildJsonObject {
                put("type", "reply")
                put("content", "推荐看 [网易社会招聘](https://hr.163.com/home) 以及 [团体程序设计天梯赛](https://gplt.patest.cn/rank)")
                put("created_at", "2026-11-23T10:00:00Z")
                put("attachments", AttachmentAsset.toJsonArray(listOf(docxAtt)))
            },
        )

        val allLinks = todaySearchRichLinks(events, emptyList(), "111", SearchSenderFilter.ALL, "")
        assertEquals(3, allLinks.size)
        assertTrue(allLinks.any { it.title == "网易社会招聘" && it.host == "hr.163.com" && it.senderLabel == "111" })
        val userOnlyLinks = todaySearchRichLinks(events, emptyList(), "111", SearchSenderFilter.USER, "")
        assertEquals(1, userOnlyLinks.size)
        assertEquals("gplt.patest.cn", userOnlyLinks.first().host)

        val files = todaySearchCollectFiles(events, emptyList(), emptyList(), "111", SearchSenderFilter.ASSISTANT, "")
        assertEquals(1, files.size)
        assertEquals("DOCX", files.first().extBadge)
        assertEquals("获奖经历汇总.docx", files.first().name)

        val photos = todaySearchCollectPhotos(events, emptyList(), { "/tmp/${it.name}" }, SearchSenderFilter.USER, "晚餐")
        assertEquals(1, photos.size)
        assertEquals("meal.jpg", photos.first().name)
        assertTrue(todaySearchCollectPhotos(events, emptyList(), { "/tmp/${it.name}" }, SearchSenderFilter.ASSISTANT, "").isEmpty())
    }
}
