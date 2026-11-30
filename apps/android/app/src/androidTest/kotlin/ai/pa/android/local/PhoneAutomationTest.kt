package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

@Suppress("DEPRECATION")
class PhoneAutomationTest : InstrumentationTestCase() {

    fun testPresetCodecWithVariablesScheduleLastRunAndBuiltinOverrides() {
        val real = instrumentation.targetContext
        val prefix = "r19-auto-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val preset = PhoneAgentPreset(
                id = "custom_wx_1",
                name = "给指定人发消息",
                description = "自动打开微信发送问候",
                category = "自定义",
                mode = PhoneAgentMode.SCRIPT_AUTO,
                prompt = "给{{联系人}}发{{内容}}",
                steps = listOf(
                    PhoneScriptStep(action = "open_app", text = "微信"),
                    PhoneScriptStep(action = "click_text", targetText = "{{联系人}}"),
                    PhoneScriptStep(action = "input_text", text = "{{内容}}"),
                    PhoneScriptStep(action = "click_text", targetText = "发送", needsConfirm = true),
                ),
                variables = listOf(
                    PhoneScriptVariable(name = "联系人", label = "联系人名称", defaultValue = "文件传输助手"),
                    PhoneScriptVariable(name = "内容", label = "发送内容", defaultValue = "早上好 {{今天日期}}"),
                ),
                allowAiSelfHeal = false,
                schedule = PhoneAutomationSchedule(
                    enabled = true,
                    timeHm = "08:30",
                    daysOfWeek = listOf(1, 3, 5),
                    respectQuietHours = true,
                ),
                lastRun = PhoneAutomationRunRecord(
                    timestampMs = 1_700_000_000_000L,
                    ok = true,
                    summary = "已准备消息草稿",
                    durationMs = 1234L,
                    triggerSource = "定时",
                ),
            )

            val encoded = PhoneAgentScriptCodec.encodePreset(preset)
            val decoded = PhoneAgentScriptCodec.decodePreset(encoded)
            assertNotNull(decoded)
            assertEquals(false, decoded!!.allowAiSelfHeal)
            assertEquals(2, decoded.variables.size)
            assertEquals("联系人", decoded.variables[0].name)
            assertEquals("文件传输助手", decoded.variables[0].defaultValue)
            assertEquals(true, decoded.schedule?.enabled)
            assertEquals("08:30", decoded.schedule?.timeHm)
            assertEquals(listOf(1, 3, 5), decoded.schedule?.daysOfWeek)
            assertEquals(true, decoded.lastRun?.ok)
            assertEquals("定时", decoded.lastRun?.triggerSource)
            assertTrue(decoded.steps[0].humanSummary().contains("微信"))

            val store = PhoneAgentPresetStore(isolated)
            store.saveCustomPreset(preset)
            val builtIn = PhoneAgentPresetStore.BUILT_IN_PRESETS.first()
            store.updatePresetSchedule(
                builtIn.id,
                PhoneAutomationSchedule(enabled = true, timeHm = "20:00", daysOfWeek = emptyList(), respectQuietHours = true),
            )
            store.recordPresetRun(
                builtIn.id,
                PhoneAutomationRunRecord(
                    timestampMs = 1_700_000_500_000L,
                    ok = true,
                    summary = "测试执行完成",
                    durationMs = 450L,
                    triggerSource = "桌面快捷",
                ),
            )
            val loadedBuiltIn = store.listAll().first { it.id == builtIn.id }
            assertEquals("20:00", loadedBuiltIn.schedule?.timeHm)
            assertEquals("桌面快捷", loadedBuiltIn.lastRun?.triggerSource)
        } finally {
            real.deleteSharedPreferences("$prefix-phone_agent_presets_v1")
        }
    }

    fun testTemplateEngineVariablesDefaultsBuiltinsAndNaturalLanguageArgs() {
        val preset = PhoneAgentPreset(
            id = "custom_tpl",
            name = "微信打卡",
            description = "通知 {{联系人}} 日期 {{今天日期}}",
            category = "自定义",
            mode = PhoneAgentMode.SCRIPT_AUTO,
            prompt = "在{{今天日期}}通知{{联系人}}：{{内容}}",
            steps = listOf(
                PhoneScriptStep(action = "click_text", targetText = "{{联系人}}"),
                PhoneScriptStep(action = "input_text", text = "{{内容}} {{当前时间}}"),
                PhoneScriptStep(
                    action = "if_exists",
                    targetText = "确认",
                    thenSteps = listOf(PhoneScriptStep(action = "click_text", targetText = "{{联系人}}")),
                ),
            ),
            variables = listOf(
                PhoneScriptVariable(name = "联系人", defaultValue = "小助手"),
                PhoneScriptVariable(name = "内容", defaultValue = "打卡完成"),
            ),
        )

        val vars = PhoneScriptTemplateEngine.extractUserVariables(preset)
        assertEquals(listOf("联系人", "内容"), vars.map { it.name })

        val now = ZonedDateTime.of(2026, 11, 30, 9, 15, 0, 0, ZoneId.of("Asia/Shanghai"))
        val appliedDefaults = PhoneScriptTemplateEngine.applyVariables(preset, emptyMap(), context = null, now = now)
        assertEquals("通知 小助手 日期 2026-11-30", appliedDefaults.description)
        assertEquals("小助手", appliedDefaults.steps[0].targetText)
        assertEquals("打卡完成 09:15", appliedDefaults.steps[1].text)
        assertEquals("小助手", appliedDefaults.steps[2].thenSteps[0].targetText)

        val extracted = PhoneScriptTemplateEngine.extractArgsFromNaturalLanguage(
            "运行微信打卡脚本，联系人=妈妈，内容=我到学校了",
            preset,
        )
        assertEquals("妈妈", extracted["联系人"])
        assertEquals("我到学校了", extracted["内容"])

        val heuristic = PhoneScriptTemplateEngine.extractArgsFromNaturalLanguage(
            "帮我用微信打卡给妈妈发我到了",
            preset,
        )
        assertEquals("妈妈", heuristic["联系人"])
        assertEquals("我到了", heuristic["内容"])
    }

    fun testRecorderSessionBufferCoalescingAndPrivacyGuards() {
        val buf = RecorderSessionBuffer()
        assertFalse(RecorderSessionBuffer.isIgnoredPackage("com.demo.app", "ai.pa.android.cowork", setOf("com.google.android.inputmethod.latin")))
        assertTrue(RecorderSessionBuffer.isIgnoredPackage("com.google.android.inputmethod.latin", "ai.pa.android.cowork"))
        assertTrue(RecorderSessionBuffer.isIgnoredPackage("com.miui.home", "ai.pa.android.cowork"))

        assertTrue(buf.recordAppWindow("com.tencent.mm", "微信", isLaunchable = true, nowMs = 1000L))
        // Sensitive password / OTP inputs must never be recorded
        assertFalse(buf.recordClick("com.tencent.mm", "请输入支付密码", "pwd_et", 500, 500, isLongClick = false, isEditable = true, isPassword = true, nowMs = 1200L))
        assertFalse(buf.recordTextChanged("com.tencent.mm", "123456", "pwd_et", isPassword = true, nowMs = 1300L))
        assertFalse(buf.recordTextChanged("com.tencent.mm", "短信验证码 6688", "otp_et", isPassword = false, nowMs = 1400L))

        // Editable blank focus tap followed by multi-keystroke typing coalesces into single input_text
        assertTrue(buf.recordClick("com.tencent.mm", "", "chat_input", 400, 900, isLongClick = false, isEditable = true, isPassword = false, nowMs = 2000L))
        assertTrue(buf.recordTextChanged("com.tencent.mm", "你", "chat_input", isPassword = false, nowMs = 2100L))
        assertTrue(buf.recordTextChanged("com.tencent.mm", "你好呀", "chat_input", isPassword = false, nowMs = 2300L))

        // Burst scrolls coalesce
        assertTrue(buf.recordScroll("com.tencent.mm", "down", nowMs = 3000L))
        assertFalse(buf.recordScroll("com.tencent.mm", "down", nowMs = 3200L))
        assertTrue(buf.recordScroll("com.tencent.mm", "down", nowMs = 4200L))

        // High-risk send click is flagged needsConfirm = true
        assertTrue(buf.recordClick("com.tencent.mm", "发送", "send_btn", 920, 900, isLongClick = false, isEditable = false, isPassword = false, nowMs = 5000L))

        val steps = buf.snapshotSteps()
        assertEquals(6, steps.size)
        assertEquals("open_app", steps[0].action)
        assertEquals("wait", steps[1].action)
        assertEquals("input_text", steps[2].action)
        assertEquals("你好呀", steps[2].text)
        assertEquals("swipe", steps[3].action)
        assertEquals("swipe", steps[4].action)
        assertEquals("click_text", steps[5].action)
        assertTrue(steps[5].needsConfirm)
    }

    fun testScheduleNextTriggerWeekdayAndQuietHours() {
        val zone = ZoneId.of("Asia/Shanghai")
        // Monday 2026-11-30 10:00
        val now = ZonedDateTime.of(2026, 11, 30, 10, 0, 0, 0, zone)
        val quiet = QuietHoursConfig(enabled = true, start = "23:00", end = "07:00")

        // Today 08:30 already passed -> next matching Wed (3) is Dec 2 08:30
        val weekdaySched = PhoneAutomationSchedule(
            enabled = true,
            timeHm = "08:30",
            daysOfWeek = listOf(1, 3),
            respectQuietHours = true,
        )
        val wedNext = PhoneAutomationScheduler.computeNextTrigger(weekdaySched, now, quiet)
        assertNotNull(wedNext)
        assertEquals(2026, wedNext!!.first.year)
        assertEquals(12, wedNext.first.monthValue)
        assertEquals(2, wedNext.first.dayOfMonth)
        assertEquals(8, wedNext.first.hour)
        assertEquals(30, wedNext.first.minute)
        assertFalse(wedNext.second)

        // Quiet hours defer 23:30 -> next day 07:00 when respectQuietHours = true
        val nightSched = PhoneAutomationSchedule(enabled = true, timeHm = "23:30", respectQuietHours = true)
        val nightNext = PhoneAutomationScheduler.computeNextTrigger(nightSched, now, quiet)
        assertNotNull(nightNext)
        assertEquals(12, nightNext!!.first.monthValue)
        assertEquals(1, nightNext.first.dayOfMonth)
        assertEquals(7, nightNext.first.hour)
        assertEquals(0, nightNext.first.minute)
        assertTrue(nightNext.second)

        // When respectQuietHours = false, triggers at exact 23:30
        val forceNight = nightSched.copy(respectQuietHours = false)
        val exactNext = PhoneAutomationScheduler.computeNextTrigger(forceNight, now, quiet)
        assertNotNull(exactNext)
        assertEquals(23, exactNext!!.first.hour)
        assertEquals(30, exactNext.first.minute)
        assertFalse(exactNext.second)
    }

    fun testChatPlanCodecPhoneActionArgs() {
        val json = """{"reply":"","tasks":[],"memory":[],"todos":[],"phone_action":{"goal":"给妈妈发我到了","preset":"微信打卡","mode":"script","args":{"联系人":"妈妈","内容":"我到了"}}}"""
        val plan = ChatPlanCodec.decode(json)
        assertNotNull(plan.phoneAction)
        assertEquals("微信打卡", plan.phoneAction!!.preset)
        assertEquals("script", plan.phoneAction!!.mode)
        assertEquals("妈妈", plan.phoneAction!!.args["联系人"])
        assertEquals("我到了", plan.phoneAction!!.args["内容"])
    }
}
