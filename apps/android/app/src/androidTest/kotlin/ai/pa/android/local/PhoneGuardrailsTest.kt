package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.test.InstrumentationTestCase
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.UUID

@Suppress("DEPRECATION")
class PhoneGuardrailsTest : InstrumentationTestCase() {

    private fun node(
        id: Int,
        text: String,
        clickable: Boolean = true,
        editable: Boolean = false,
    ): CapturedUiNode = CapturedUiNode(
        id = id,
        role = if (editable) "输入框" else if (clickable) "按钮" else "文本",
        text = text,
        desc = "",
        clickable = clickable,
        editable = editable,
        bounds = Rect(100, 100, 300, 180),
    )

    fun testPopupGuardWhitelistAndDangerousContextVeto() {
        // 1. Splash ad skip allowed
        val splashDump = StructuredScreenDump(
            packageName = "com.demo.video",
            appName = "视频App",
            nodes = listOf(
                node(1, "精选短视频", clickable = false),
                node(2, "跳过广告 3s", clickable = true),
            ),
        )
        val splashHit = PhonePopupGuard.findHarmlessDismissTarget(splashDump)
        assertNotNull(splashHit)
        assertEquals(2, splashHit!!.node.id)
        assertEquals("开屏广告", splashHit.reason)

        // 2. Teenager mode / Update modal harmless dismiss allowed
        val updateDump = StructuredScreenDump(
            packageName = "com.demo.app",
            appName = "示例应用",
            nodes = listOf(
                node(1, "发现新版本 v3.2.0", clickable = false),
                node(2, "立即升级", clickable = true),
                node(3, "暂不更新", clickable = true),
            ),
        )
        val updateHit = PhonePopupGuard.findHarmlessDismissTarget(updateDump)
        assertNotNull(updateHit)
        assertEquals("暂不更新", updateHit!!.node.text)

        // 3. Privacy policy / payment / permission screen MUST veto any skip/dismiss
        val privacyDump = StructuredScreenDump(
            packageName = "com.demo.app",
            appName = "示例应用",
            nodes = listOf(
                node(1, "请阅读并同意用户协议和隐私政策", clickable = false),
                node(2, "跳过", clickable = true),
            ),
        )
        assertNull(PhonePopupGuard.findHarmlessDismissTarget(privacyDump))

        val paymentDump = StructuredScreenDump(
            packageName = "com.demo.shop",
            appName = "商城",
            nodes = listOf(
                node(1, "开通会员连续包月 19元", clickable = false),
                node(2, "暂不", clickable = true),
            ),
        )
        assertNull(PhonePopupGuard.findHarmlessDismissTarget(paymentDump))

        // 4. Quiz screen MUST NEVER trigger "跳过"
        val quizDump = StructuredScreenDump(
            packageName = "com.demo.study",
            appName = "题库",
            nodes = listOf(
                node(1, "1. 以下哪项正确？", clickable = false),
                node(2, "跳过", clickable = true),
                node(3, "下一题", clickable = true),
            ),
        )
        assertNull(PhonePopupGuard.findHarmlessDismissTarget(quizDump))
    }

    fun testAppSafetyFenceBuiltInCustomAndSessionAllow() {
        val real = instrumentation.targetContext
        val prefix = "r20-fence-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val prefs = PhoneGuardrailPrefs(isolated)
            assertTrue(prefs.isPopupSkipEnabled())
            assertTrue(prefs.isTouchVisualEnabled())
            assertTrue(prefs.isVolumeStopEnabled())
            assertTrue(prefs.isAppFenceEnabled())

            // Built-in Alipay & Banks blocked; everyday exempt apps allowed
            assertTrue(PhoneAppSafetyFence.evaluate(isolated, "com.eg.android.AlipayGphone", "支付宝").blocked)
            assertTrue(PhoneAppSafetyFence.evaluate(isolated, "cmb.pb", "招商银行").blocked)
            assertTrue(PhoneAppSafetyFence.evaluate(isolated, "com.unknown.mybank", "某地村镇银行").blocked)
            assertFalse(PhoneAppSafetyFence.evaluate(isolated, "com.tencent.mm", "微信").blocked)
            assertFalse(PhoneAppSafetyFence.evaluate(isolated, "com.ss.android.ugc.aweme", "抖音").blocked)

            // Session allow overrides for single task only
            assertFalse(
                PhoneAppSafetyFence.evaluate(
                    isolated,
                    "com.eg.android.AlipayGphone",
                    "支付宝",
                    sessionAllowed = setOf("com.eg.android.AlipayGphone"),
                ).blocked,
            )

            // Persistent custom block & override
            prefs.addCustomBlocked("com.demo.custom")
            assertTrue(PhoneAppSafetyFence.evaluate(isolated, "com.demo.custom", "测试App").blocked)
            prefs.addAllowedOverride("com.eg.android.AlipayGphone")
            assertFalse(PhoneAppSafetyFence.evaluate(isolated, "com.eg.android.AlipayGphone", "支付宝").blocked)
            prefs.resetAppFenceDefaults()
            assertTrue(PhoneAppSafetyFence.evaluate(isolated, "com.eg.android.AlipayGphone", "支付宝").blocked)
            assertFalse(PhoneAppSafetyFence.evaluate(isolated, "com.demo.custom", "测试App").blocked)
        } finally {
            real.deleteSharedPreferences("$prefix-phone_guardrails_v1")
        }
    }

    fun testVolumeDoublePressDetectorWindow() {
        val detector = VolumeDoublePressDetector(windowMs = 800L)
        // First press never triggers
        assertFalse(detector.onVolumeDownPressed(1000L))
        // Bounce < 40ms ignored / doesn't trigger false positive
        assertFalse(detector.onVolumeDownPressed(1020L))
        // Second press within 800ms triggers
        assertTrue(detector.onVolumeDownPressed(1450L))
        // Next press starts fresh window
        assertFalse(detector.onVolumeDownPressed(1600L))
        // Press outside 800ms window does not trigger
        assertFalse(detector.onVolumeDownPressed(2550L))
    }

    fun testManualTakeoverAndAppFenceBusSuspensions() = runBlocking {
        val takeoverDeferred = async {
            PhoneAgentBus.awaitManualTakeover(PendingManualTakeover("登录核验", "请输入短信验证码"))
        }
        delay(40L)
        assertNotNull(PhoneAgentBus.state.value.pendingTakeover)
        PhoneAgentBus.resolveTakeover(true)
        assertTrue(takeoverDeferred.await())
        assertNull(PhoneAgentBus.state.value.pendingTakeover)

        val fenceDeferred = async {
            PhoneAgentBus.awaitAppFenceOverride(
                PendingAppFenceConfirm("com.eg.android.AlipayGphone", "支付宝", "内置保护"),
            )
        }
        delay(40L)
        assertNotNull(PhoneAgentBus.state.value.pendingAppFence)
        PhoneAgentBus.resolveAppFenceOverride(false)
        assertFalse(fenceDeferred.await())
        assertNull(PhoneAgentBus.state.value.pendingAppFence)
    }
}
