package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

@Suppress("DEPRECATION")
class PhoneConnectorsTest : InstrumentationTestCase() {
    fun testAllConnectorsDefaultOffAndZeroSilentContext() = runBlocking {
        val real = instrumentation.targetContext
        val prefix = "r7-conn-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val mgr = PhoneConnectorsManager(isolated)
            val cfg = mgr.settings.load()
            assertFalse(cfg.alarmClockEnabled)
            assertFalse(cfg.calendarEnabled)
            assertFalse(cfg.calendarWriteEnabled)
            assertFalse(cfg.usageStatsEnabled)
            assertFalse(cfg.contactsEnabled)
            assertFalse(cfg.filesEnabled)
            assertFalse(cfg.locationEnabled)
            assertFalse(cfg.notificationsEnabled)
            assertFalse(cfg.smsEnabled)
            assertFalse(cfg.taobaoEnabled)
            assertFalse(cfg.neteaseMailEnabled)
            assertFalse(cfg.weixinEnabled)
            assertFalse(cfg.xiaomiHealthEnabled)
            // When connectors are OFF, main chat receives zero private phone data, while still knowing built-in connectors exist.
            assertEquals("", mgr.chatContextFor("今天日历有什么安排？手机用了多久？查下通讯录、短信、淘宝快递、网易邮箱、微信机器人、通知和当前位置", emptyList()))
            val manifestOff = mgr.statusSummaryPrompt()
            assertTrue(manifestOff.contains("闹钟和计时器：未开启"))
            assertTrue(manifestOff.contains("安卓日历（系统日历）：未开启"))
            assertTrue(manifestOff.contains("安卓使用时间（手机应用使用统计）：未开启"))
            assertTrue(manifestOff.contains("通讯录：未开启"))
            assertTrue(manifestOff.contains("安卓文件系统：未开启"))
            assertTrue(manifestOff.contains("安卓位置：未开启"))
            assertTrue(manifestOff.contains("通知：未开启"))
            assertTrue(manifestOff.contains("短信：未开启"))
            assertTrue(manifestOff.contains("淘宝 / 拼多多 / 快递：未开启"))
            assertTrue(manifestOff.contains("网易邮箱：未开启"))
            assertTrue(manifestOff.contains("微信（官方 ClawBot）：未开启"))
            assertTrue(manifestOff.contains("小米运动健康：未开启"))
            // Hard privacy invariant: weixin route stripped when OFF, allowed when ON.
            val wxDenied = BoundaryAuditor.parseConnectorRoute(
                """{"connectors":["weixin"],"reason":"查询微信状态"}""",
                enabledConnectors = mgr.enabledConnectorIds(),
            )
            assertFalse("weixin" in wxDenied.connectors)
            mgr.settings.setWeixin(true, botId = "bot_test_1", llmModel = "deepseek-chat")
            assertTrue(mgr.statusSummaryPrompt().contains("微信（官方 ClawBot）：已连接"))
            val wxAllowed = BoundaryAuditor.parseConnectorRoute(
                """{"connectors":["weixin"],"reason":"查询微信状态"}""",
                enabledConnectors = mgr.enabledConnectorIds(),
            )
            assertTrue("weixin" in wxAllowed.connectors)
            mgr.settings.setWeixin(false)
            assertEquals("", mgr.settings.loadWeixinBotId())
            // Turning usage stats on makes both manifest and "应用使用情况呢？" reflect it immediately.
            mgr.settings.setUsageStats(true)
            assertTrue(mgr.statusSummaryPrompt().contains("安卓使用时间（手机应用使用统计）：已"))
            assertTrue(mgr.chatContextFor("应用使用情况呢？", emptyList()).contains("手机应用使用统计"))
            assertTrue(mgr.chatContextFor("目前已经连接了什么应用了？", emptyList()).contains("手机应用使用统计"))
        } finally {
            real.deleteSharedPreferences("$prefix-phone_connectors_v1")
        }
    }

    fun testSystemAlarmParsingAndNewConnectorsPrivacyCleanup() = runBlocking {
        // 1. Alarm & timer natural-language parser
        val alarm1 = SystemAlarmConnector.parseCommand("给我定一个今天中午12点的闹钟") as? SystemAlarmConnector.Command.Alarm
        assertNotNull(alarm1)
        assertEquals(12, alarm1!!.hour)
        assertEquals(0, alarm1.minute)

        val alarm2 = SystemAlarmConnector.parseCommand("设一个明天早上7点半起床闹钟") as? SystemAlarmConnector.Command.Alarm
        assertNotNull(alarm2)
        assertEquals(7, alarm2!!.hour)
        assertEquals(30, alarm2.minute)

        val alarm3 = SystemAlarmConnector.parseCommand("帮我定个下午3点15分的开会闹钟") as? SystemAlarmConnector.Command.Alarm
        assertNotNull(alarm3)
        assertEquals(15, alarm3!!.hour)
        assertEquals(15, alarm3.minute)

        val timer1 = SystemAlarmConnector.parseCommand("开始一个5分钟倒计时") as? SystemAlarmConnector.Command.Timer
        assertNotNull(timer1)
        assertEquals(300, timer1!!.seconds)

        val timer2 = SystemAlarmConnector.parseCommand("倒计时1小时20分") as? SystemAlarmConnector.Command.Timer
        assertNotNull(timer2)
        assertEquals(4800, timer2!!.seconds)

        // Hard veto / query must NOT trigger alarm
        assertNull(SystemAlarmConnector.parseCommand("不要定明天7点的闹钟"))
        assertNull(SystemAlarmConnector.parseCommand("帮我看看闹钟有哪些"))

        // 2. SMS keyword retrieval
        val smsList = listOf(
            SmsItem("1069001", "【菜鸟驿站】您的包裹已到站，请凭取件码 8-2-1043 领取。", 2000L),
            SmsItem("12306", "【铁路12306】您购买的G123次列车11月27日08:15开，检票口B4。", 1500L),
            SmsItem("10086", "尊敬的客户，本月话费账单已出。", 1000L),
        )
        val pickup = SmsConnector.filterByQuery(smsList, "查一下我的快递取件码")
        assertEquals(1, pickup.size)
        assertTrue(pickup[0].body.contains("8-2-1043"))
        val train = SmsConnector.filterByQuery(smsList, "我的高铁车票是几号检票口")
        assertEquals(1, train.size)
        assertTrue(train[0].body.contains("G123"))

        // 2b. Taobao / Pinduoduo / Express structured logistics + promo/ad recommendation filtering
        val expressNotifs = listOf(
            CapturedNotification("com.taobao.taobao", "淘宝", "物流更新", "您购买的降噪耳机已发货，顺丰速运运单号 SF123456", 3000L),
            CapturedNotification("com.xunmeng.pinduoduo", "拼多多", "订单发货", "您购买的鼠标垫卖家已发货，圆通快递正在揽收", 2900L),
            CapturedNotification("com.xunmeng.pinduoduo", "拼多多", "现金打款", "恭喜您获得 100 元现金红包，快来提现领福利！", 2800L),
            CapturedNotification("com.taobao.taobao", "淘宝", "跪姿骑马椅", "人体工学跪姿骑马椅 48小时发货 顺丰包邮 ¥299", 2750L),
            CapturedNotification("com.taobao.taobao", "淘宝", "猜你喜欢", "冬季保暖拖鞋 24小时内发货 退货包运费", 2700L),
            CapturedNotification("com.cainiao.wireless", "菜鸟", "寄件福利", "送您一张5元寄件优惠券，满减立省，立即抢购！", 2650L),
            CapturedNotification("com.tencent.mm", "微信", "朋友", "晚上一起吃饭吗", 2500L),
        )
        val expressSms = listOf(
            SmsItem("1069001", "【菜鸟驿站】您的包裹已到站，请凭取件码 8-2-1043 领取。", 4000L),
            SmsItem("1069002", "【丰巢】您的快递已存入丰巢柜，取件码 482910。", 3500L),
            SmsItem("1069003", "【顺丰速运】寄件立减10元优惠券已到账，点击领取！", 3300L),
            SmsItem("10086", "您的登录验证码为 998877，请勿泄露。", 3200L),
        )
        val expressItems = TaobaoExpressConnector.extractExpressUpdates(expressNotifs, expressSms)
        assertEquals(4, expressItems.size)
        assertEquals("待取件", expressItems[0].status)
        assertEquals("8-2-1043", expressItems[0].pickupCode)
        assertEquals("菜鸟驿站", expressItems[0].courier)
        assertEquals("待取件", expressItems[1].status)
        assertEquals("482910", expressItems[1].pickupCode)
        assertEquals("丰巢", expressItems[1].courier)
        assertEquals("已发货", expressItems[2].status)
        assertEquals("顺丰", expressItems[2].courier)
        assertEquals("拼多多通知", expressItems[3].source)
        assertEquals("圆通", expressItems[3].courier)
        assertTrue(expressItems.none { it.summary.contains("现金红包") })
        assertTrue(expressItems.none { it.summary.contains("跪姿骑马椅") })
        assertTrue(expressItems.none { it.summary.contains("猜你喜欢") })
        assertTrue(expressItems.none { it.summary.contains("寄件优惠券") })
        assertTrue(expressItems.none { it.summary.contains("立减10元") })
        // Marking a parcel as picked up via todo-style toggle updates pickedUp flag cleanly.
        assertEquals("code:8-2-1043", expressItems[0].key)
        assertFalse(expressItems[0].pickedUp)
        val pickedItems = TaobaoExpressConnector.extractExpressUpdates(expressNotifs, expressSms, setOf("code:8-2-1043"))
        assertTrue(pickedItems[0].pickedUp)
        assertFalse(pickedItems[1].pickedUp)

        // 2c. NetEase Mail host mapping, RFC 2047 UTF-8/GBK decoding & IMAP FETCH parser
        assertEquals("imap.163.com", NeteaseMailConnector.resolveImapHost("test@163.com"))
        assertEquals("imap.126.com", NeteaseMailConnector.resolveImapHost("test@126.com"))
        assertEquals("imap.yeah.net", NeteaseMailConnector.resolveImapHost("test@yeah.net"))
        val utf8Subj = "=?UTF-8?B?5a6e6aqM5oql5ZGK5o+Q6YaS?=" // "实验报告提醒"
        assertEquals("实验报告提醒", NeteaseMailConnector.decodeMimeHeader(utf8Subj))
        val rawFetch = """
            * 12 FETCH (UID 501 FLAGS () INTERNALDATE "26-Nov-2026 17:45:00 +0800" BODY[HEADER.FIELDS (FROM SUBJECT DATE)] {90}
            From: =?UTF-8?B?546L6ICB5biI?= <prof@edu.cn>
            Subject: =?UTF-8?B?5a6e6aqM5oql5ZGK5o+Q6YaS?=
            Date: Thu, 26 Nov 2026 17:45:00 +0800
            )
            * 13 FETCH (UID 502 FLAGS (\Seen) INTERNALDATE "26-Nov-2026 18:00:00 +0800" BODY[HEADER.FIELDS (FROM SUBJECT DATE)] {70}
            From: billing@service.com
            Subject: Invoice November
            Date: Thu, 26 Nov 2026 18:00:00 +0800
            )
        """.trimIndent()
        val parsedMails = NeteaseMailConnector.parseFetchHeaders(rawFetch)
        assertEquals(2, parsedMails.size)
        assertEquals(501L, parsedMails[0].uid)
        assertTrue(parsedMails[0].unseen)
        assertTrue(parsedMails[0].from.contains("王老师"))
        assertEquals("实验报告提醒", parsedMails[0].subject)
        assertEquals("11-26 17:45", parsedMails[0].date)
        assertFalse(parsedMails[1].unseen)
        val matchedMail = NeteaseMailConnector.searchCached(parsedMails, "查下王老师发的实验报告邮件")
        assertEquals(501L, matchedMail.first().uid)

        // 3. Notifications ring buffer & disconnect wipe + dry-run alarm execution
        val real = instrumentation.targetContext
        val prefix = "r7-sys-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val mgr = PhoneConnectorsManager(isolated)
            mgr.settings.setNotifications(true)
            mgr.settings.appendCapturedNotification(
                CapturedNotification("com.tencent.mm", "微信", "导师", "下午三点讨论论文", System.currentTimeMillis()),
            )
            assertEquals(1, mgr.settings.loadCapturedNotifications().size)
            // Disconnecting immediately wipes buffer
            mgr.settings.setNotifications(false)
            assertTrue(mgr.settings.loadCapturedNotifications().isEmpty())

            // Dry-run alarm execution only fires when alarmClockEnabled is ON, and saves record for Today view
            assertFalse(SystemAlarmConnector.tryExecuteChatCommand(isolated, mgr.settings, "开始5分钟倒计时", dryRun = true).handled)
            mgr.settings.setAlarmClock(true)
            val exec = SystemAlarmConnector.tryExecuteChatCommand(isolated, mgr.settings, "开始5分钟倒计时", dryRun = true)
            assertTrue(exec.handled)
            assertTrue(exec.isTimer)
            assertTrue(exec.receipt.contains("5分钟"))
            val savedAlarms = mgr.settings.loadSavedAlarms()
            assertEquals(1, savedAlarms.size)
            assertEquals("5分钟", savedAlarms[0].timeLabel)
            mgr.settings.removeSavedAlarm(savedAlarms[0].id)
            assertTrue(mgr.settings.loadSavedAlarms().isEmpty())

            // Dedicated Assistant Folder works out-of-the-box without SAF folders & indexes into PhoneFilesConnector
            val testFileName = "pc_transfer_test_${UUID.randomUUID().toString().take(6)}.txt"
            try {
                AssistantFilesManager.saveFile(
                    context = real,
                    rawName = testFileName,
                    bytes = "hello from PC workbench".toByteArray(),
                    mimeType = "text/plain",
                    source = "电脑传送",
                    mirrorToPublicDownloads = false,
                )
                val list = AssistantFilesManager.listFiles(real)
                val rec = list.firstOrNull { it.name == testFileName }
                assertNotNull(rec)
                assertEquals("电脑传送", rec!!.source)
                assertTrue(AssistantFilesManager.readTextPreview(rec).orEmpty().contains("hello from PC workbench"))
                mgr.settings.setFiles(true)
                // Agent-routed connector read works with natural phrasing (zero keyword trigger words needed)
                val agentRoute = BoundaryAuditor.parseConnectorRoute(
                    """{"connectors":["files","sms"],"search_hint":"$testFileName 内容","reason":"用户想看刚传过来的文档"}""",
                    enabledConnectors = mgr.enabledConnectorIds(),
                )
                // Hard privacy invariant: sms is OFF so it must be stripped even if model returned it
                assertTrue("files" in agentRoute.connectors)
                assertFalse("sms" in agentRoute.connectors)
                val naturalCtx = mgr.chatContextFor("帮我看眼刚才那个里面写了啥", emptyList(), agentRoute)
                assertTrue(naturalCtx.contains(testFileName))
                assertTrue(naturalCtx.contains("hello from PC workbench"))
            } finally {
                AssistantFilesManager.deleteFile(real, testFileName)
            }
        } finally {
            real.deleteSharedPreferences("$prefix-phone_connectors_v1")
        }
    }

    fun testCalendarTodoConflictDetectionAndUsageInsight() {
        val zone = ZoneId.systemDefault()
        val start = LocalDateTime.of(2026, 11, 26, 14, 0).atZone(zone).toInstant().toEpochMilli()
        val end = LocalDateTime.of(2026, 11, 26, 15, 0).atZone(zone).toInstant().toEpochMilli()
        val events = listOf(
            CalendarEventItem(1L, "算法课", start, end, allDay = false, calendarName = "学习日历"),
            CalendarEventItem(2L, "全天考试周", start, end, allDay = true, calendarName = "学习日历"),
        )
        val todos = listOf(
            buildJsonObject { put("id", "t1"); put("title", "交实验报告"); put("status", "pending"); put("due_at", "2026-11-26 14:15") },
            buildJsonObject { put("id", "t2"); put("title", "已完成事项"); put("status", "done"); put("due_at", "2026-11-26 14:20") },
            buildJsonObject { put("id", "t3"); put("title", "晚上跑步"); put("status", "pending"); put("due_at", "2026-11-26 20:00") },
        )
        val conflicts = SystemCalendarConnector.detectConflicts(events, todos, zone)
        assertEquals(1, conflicts.size)
        assertEquals("t1", conflicts[0].todoId)
        assertTrue(conflicts[0].reason.contains("算法课"))

        val insight = AppUsageConnector.buildUsageInsight(
            320,
            listOf(AppUsageItem("com.example.video", "哔哩哔哩", 145), AppUsageItem("com.example.chat", "微信", 80)),
        )
        assertTrue(insight.contains("5 小时 20 分钟"))
        assertTrue(insight.contains("哔哩哔哩"))

        // Event-based foreground accumulator must stay strictly within window & close on screen off.
        val t0 = 1_700_000_000_000L
        val m = 60_000L
        val rawEvents = listOf(
            AppUsageConnector.RawUsageEvent("com.tencent.mm", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, t0 + 10 * m),
            AppUsageConnector.RawUsageEvent("com.tencent.mm", android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED, t0 + 35 * m),
            AppUsageConnector.RawUsageEvent("tv.danmaku.bili", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, t0 + 40 * m),
            AppUsageConnector.RawUsageEvent("", android.app.usage.UsageEvents.Event.SCREEN_NON_INTERACTIVE, t0 + 60 * m),
            AppUsageConnector.RawUsageEvent("com.miui.home", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, t0 + 65 * m),
        )
        val fg = AppUsageConnector.computeForegroundMillis(rawEvents, t0, t0 + 120 * m)
        assertEquals(25 * m, fg["com.tencent.mm"])
        assertEquals(20 * m, fg["tv.danmaku.bili"])
        assertNull(fg["com.miui.home"])
        assertEquals("微信", AppUsageConnector.resolveAppLabel(null, "com.tencent.mm"))
        assertEquals("哔哩哔哩", AppUsageConnector.resolveAppLabel(null, "tv.danmaku.bili"))
        assertEquals("抖音", AppUsageConnector.resolveAppLabel(null, "com.ss.android.ugc.aweme"))
    }

    fun testXiaomiHealthCsvAndJsonImportAndDisconnectCleanup() = runBlocking {
        val real = instrumentation.targetContext
        val prefix = "r7-mi-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val csv = "日期,步数,睡眠分钟,心率,热量\n2026-11-25,7420,435,68,310\n2026-11-26,8650,450,64,390"
            val multiCsv = XiaomiHealthConnector.parseXiaomiHealthExportMultiDay("mi_fitness_daily.csv", csv)
            assertEquals(2, multiCsv.size)
            assertEquals("2026-11-25", multiCsv[0].date)
            assertEquals(7420, multiCsv[0].steps)
            assertEquals("2026-11-26", multiCsv[1].date)
            assertEquals(8650, multiCsv[1].steps)
            assertEquals(450, multiCsv[1].sleepMinutes)
            assertEquals(64, multiCsv[1].heartRateBpm)
            assertEquals(390, multiCsv[1].activeCalories)

            val jsonStr = """[{"date":"2026-11-25","steps":7420,"sleep_minutes":435},{"date":"2026-11-26","steps":9120,"sleep_minutes":465,"heart_rate":62,"calories":420}]"""
            val multiJson = XiaomiHealthConnector.parseXiaomiHealthExportMultiDay("xiaomi.json", jsonStr)
            assertEquals(2, multiJson.size)
            assertEquals(9120, multiJson.last().steps)

            val mgr = PhoneConnectorsManager(isolated)
            mgr.settings.setXiaomiHealth(true)
            mgr.settings.saveHealthHistory(multiJson)
            val ctx = mgr.chatContextFor("分析小米健康的近两天数据", emptyList())
            assertTrue(ctx.contains("2026-11-25"))
            assertTrue(ctx.contains("7420"))
            assertTrue(ctx.contains("2026-11-26"))
            assertTrue(ctx.contains("9120"))
            assertTrue(ctx.contains("7 小时 45 分钟"))

            // Disconnecting immediately wipes imported cache and stops chat context injection.
            mgr.settings.setXiaomiHealth(false)
            assertNull(mgr.settings.loadImportedHealth())
            assertEquals("", mgr.chatContextFor("看看我今天小米健康步数和睡眠", emptyList()))
        } finally {
            real.deleteSharedPreferences("$prefix-phone_connectors_v1")
        }
    }

    fun testTodayFoldPrefsPersistence() {
        val real = instrumentation.targetContext
        val prefix = "r7-fold-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val fold1 = TodayFoldPrefs(isolated)
            assertFalse(fold1.isExpanded(TodayFoldPrefs.KEY_EXPRESS, false))
            assertFalse(fold1.isExpanded(TodayFoldPrefs.KEY_BRIEFING, false))
            assertTrue(fold1.isExpanded(TodayFoldPrefs.KEY_TODOS, true))
            fold1.setExpanded(TodayFoldPrefs.KEY_EXPRESS, true)
            fold1.setExpanded(TodayFoldPrefs.KEY_BRIEFING, true)
            fold1.setExpanded(TodayFoldPrefs.KEY_TODOS, false)
            val fold2 = TodayFoldPrefs(isolated)
            assertTrue(fold2.isExpanded(TodayFoldPrefs.KEY_EXPRESS, false))
            assertTrue(fold2.isExpanded(TodayFoldPrefs.KEY_BRIEFING, false))
            assertFalse(fold2.isExpanded(TodayFoldPrefs.KEY_TODOS, true))
        } finally {
            real.deleteSharedPreferences("$prefix-today_fold_prefs_v1")
        }
    }

    fun testAlarmAdvanceLeadTimeAndPlannedExecution() {
        val real = instrumentation.targetContext
        val prefix = "r7-alm-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val parsed = SystemAlarmConnector.parseCommand("明天早上10点45体测你帮我安排一个闹钟，提前一些时间。") as? SystemAlarmConnector.Command.Alarm
            assertNotNull(parsed)
            assertEquals(10, parsed!!.hour)
            assertEquals(15, parsed.minute)
            assertEquals("体测", parsed.message)

            assertNull(SystemAlarmConnector.parseCommand("你没有设置闹钟"))

            val mgr = PhoneConnectorsManager(isolated)
            val plannedAlarms = listOf(ChatPlanCodec.AlarmSpec(hour = 10, minute = 15, label = "体测"))
            val disabledExec = SystemAlarmConnector.executePlannedCommands(
                context = isolated,
                settings = mgr.settings,
                alarms = plannedAlarms,
                timers = emptyList(),
                userMessage = "明天早上10点45体测你帮我安排一个闹钟，提前一些时间。",
                dryRun = true,
            )
            assertTrue(disabledExec.handled)
            assertFalse(disabledExec.succeeded)
            assertTrue(disabledExec.needsEnableConnector)
            assertTrue(disabledExec.receipt.contains("尚未开启"))
            assertTrue(mgr.settings.loadSavedAlarms().isEmpty())

            mgr.settings.setAlarmClock(true)
            val enabledExec = SystemAlarmConnector.executePlannedCommands(
                context = isolated,
                settings = mgr.settings,
                alarms = plannedAlarms,
                timers = emptyList(),
                userMessage = "你没有设置闹钟",
                dryRun = true,
            )
            assertTrue(enabledExec.handled)
            assertTrue(enabledExec.succeeded)
            assertFalse(enabledExec.needsEnableConnector)
            val saved = mgr.settings.loadSavedAlarms()
            assertEquals(1, saved.size)
            assertEquals("10:15", saved.single().timeLabel)
            assertEquals("体测", saved.single().label)
        } finally {
            real.deleteSharedPreferences("$prefix-phone_connectors_v1")
        }
    }
}
