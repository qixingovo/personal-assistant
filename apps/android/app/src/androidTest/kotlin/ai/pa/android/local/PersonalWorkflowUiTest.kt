package ai.pa.android.local

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.platform.ComposeView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Real Compose UI on emulator, synthetic local evidence and DOCX only; no provider request or user data. */
@Suppress("DEPRECATION")
class PersonalWorkflowUiTest : InstrumentationTestCase() {
    fun testPickerConfirmationWordCopyAndEvidenceNavigation() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "personal-ui-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val settings = ModelSettings(context)
        val runtime = LocalRuntime(context, store, settings)
        val attachments = runtime.attachmentStore
        val evidence = attachments.importFile(File(root, "ui-evidence.txt").apply { writeText("UI 合成获奖证明") }, "UI-佐证.txt", "text/plain")
        val photoSource = File(root, "ui-photo.png")
        val photoBitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(30, 120, 200)) }
        FileOutputStream(photoSource).use { photoBitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        attachments.importFile(photoSource, "UI-照片.png", "image/png")
        // The picker deliberately reads the app's own recent-attachment store, not the isolated model store.
        val pickerStore = AttachmentStore(real)
        pickerStore.importFile(File(root, "ui-evidence.txt"), "UI-佐证.txt", "text/plain")
        pickerStore.importFile(photoSource, "UI-照片.png", "image/png")
        runtime.personalStore.newDraft(
            facts = listOf(
                ProfileFactCandidate("姓名", "UI合成姓名", listOf(evidence.id), "姓名：UI合成姓名", 0.99),
                ProfileFactCandidate("联系电话", "13800000000", emptyList(), "电话：13800000000", 0.98),
            ),
            awards = listOf(AwardCandidate(title = "UI合成奖学金", level = "校级", issuer = "合成大学", date = "2026-10-01", recipient = "UI合成姓名", source = "获UI合成奖学金", confidence = 0.98, evidenceIds = listOf(evidence.id))),
            sourceLabel = "UI 合成材料",
        )
        val word = attachments.importFile(File(root, "ui-form.docx").apply { writeBytes(wordFixture()) }, "UI-申请表.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        store.appendChat("user", "请核对这个合成申请表", attachments = kotlinx.serialization.json.JsonArray(listOf(word.toJson())))
        lateinit var model: LocalViewModel
        instrumentation.runOnMainSync {
            model = LocalViewModel(real.applicationContext as Application, runtime)
            model.refresh()
        }
        waitUntil { model.personalDrafts.isNotEmpty() && model.libraryDocuments.isNotEmpty() }
        val activity = instrumentation.startActivitySync(android.content.Intent(real, ai.pa.android.MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply { setContent { LocalApp(model) } }) }
            waitFor("添加图片或文件")

            swipeLeft("消息输入")
            waitFor("设为待办状态")
            assertText("设为个人资料状态"); assertText("设为获奖信息状态"); assertText("设为填写 Word状态")
            click("设为待办状态")
            waitUntil { model.composerMode == ComposerMode.TODO }
            waitFor("发送时按待办处理")
            click("取消待办状态")
            waitUntil { model.composerMode == ComposerMode.CHAT }
            swipeLeft("消息输入")
            click("设为个人资料状态")
            waitUntil { model.composerMode == ComposerMode.PROFILE }
            click("取消个人资料状态")
            waitUntil { model.composerMode == ComposerMode.CHAT }

            click("添加图片或文件")
            waitFor("选择照片或文件")
            assertText("最近"); assertText("照片"); assertText("文件")
            capture(real, "cr021-picker.png")
            click("预览"); waitFor("关闭预览"); assertText("原始图片 UI-照片.png")
            click("关闭预览")
            click("文件"); waitFor("添加常用文件夹")
            click("最近"); waitFor("UI-佐证.txt")
            setText("搜索名称", "不存在"); waitFor("没有匹配")
            click("清除搜索"); waitFor("UI-佐证.txt")
            click("UI-佐证.txt")
            click("添加 1 项")
            waitUntil { model.pendingAttachments.any { it.name == "UI-佐证.txt" } }
            waitFor("知道了"); click("知道了")
            waitUntil { find("知道了") == null }
            click("移除附件 UI-佐证.txt")
            waitUntil { model.pendingAttachments.isEmpty() }
            assertTrue(pickerStore.list().any { it.name == "UI-佐证.txt" })

            click("资料"); waitFor("待确认提取")
            click("待确认提取"); waitFor("核对后确认入库")
            assertText("姓名：UI合成姓名"); assertText("UI合成奖学金")
            click("确认勾选入库")
            waitUntil { runtime.personalStore.pending().isEmpty() }
            waitFor("知道了"); click("知道了")
            waitUntil { find("知道了") == null }
            assertTrue(store.readFile("profile.md").str("content").contains("UI合成姓名"))
            assertEquals(1, runtime.personalStore.listAwards().size)

            click("对话"); waitFor("UI-申请表.docx")
            click("UI-申请表.docx"); waitFor("填写此申请表")
            click("填写此申请表")
            waitUntil(15_000) { store.snapshot().rows("events").any { it.str("content").contains("已生成 Word 填写副本") } }
            waitFor("UI-申请表-已填写.docx")
            capture(real, "cr021-word-result.png")
            click("UI-申请表-已填写.docx"); waitFor("导出副本")
            click("关闭原文")
            waitUntil(20_000) { find("关闭原文") == null }

            click("资料"); waitFor("获奖与佐证", timeout = 20_000)
            click("获奖与佐证"); waitFor("搜索奖项、级别或颁发方", timeout = 20_000)
            assertTrue(find("attachment:") == null)
            assertTrue(find("UI-佐证.txt") == null)
            setText("搜索奖项、级别或颁发方", "不存在"); waitFor("没有匹配结果")
            setText("搜索奖项、级别或颁发方", ""); waitFor("UI合成奖学金")
            click("缺佐证"); waitFor("没有匹配结果")
            click("有佐证"); waitFor("UI合成奖学金")
            capture(real, "cr021-awards.png")
            click("展开佐证（1）"); waitFor("UI-佐证.txt"); waitFor("收起佐证")
            click("收起佐证"); waitUntil { find("UI-佐证.txt") == null }
            click("详情"); waitFor("佐证材料")
            click("UI-佐证.txt"); waitFor("关闭原文")
            waitFor("UI 合成获奖证明")
            click("关闭原文")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            runtime.close()
        }
    }

    private fun waitFor(text: String, timeout: Long = 8_000): AccessibilityNodeInfo {
        val end = android.os.SystemClock.uptimeMillis() + timeout
        while(android.os.SystemClock.uptimeMillis() < end) {
            find(text)?.let { return it }
            instrumentation.waitForIdleSync(); Thread.sleep(60)
        }
        capture(instrumentation.targetContext, "cr021-ui-failure.png")
        fail("UI text not found: $text"); throw AssertionError()
    }

    private fun roots(): List<AccessibilityNodeInfo> {
        val windows = runCatching { instrumentation.uiAutomation.windows.mapNotNull { it.root } }.getOrDefault(emptyList())
        return windows.ifEmpty { listOfNotNull(instrumentation.uiAutomation.rootInActiveWindow) }
    }

    private fun find(text: String): AccessibilityNodeInfo? = roots().asSequence().flatMap { flatten(it) }
        .firstOrNull { it.text?.toString()?.contains(text) == true || it.contentDescription?.toString()?.contains(text) == true }

    private fun flatten(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo) { add(node); for(index in 0 until node.childCount) node.getChild(index)?.let(::visit) }
        visit(root)
    }

    private fun click(text: String) {
        val end = android.os.SystemClock.uptimeMillis() + 8_000
        while(android.os.SystemClock.uptimeMillis() < end) {
            val matches = roots().flatMap { flatten(it) }.filter { it.text?.toString()?.contains(text) == true || it.contentDescription?.toString()?.contains(text) == true }
            val exact = matches.filter { it.text?.toString() == text || it.contentDescription?.toString() == text }
            (if(exact.isNotEmpty()) exact else matches).forEach { match ->
                var node: AccessibilityNodeInfo? = match
                while(node != null) {
                    if(node!!.isClickable && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        instrumentation.waitForIdleSync(); return
                    }
                    node = node.parent
                }
            }
            Thread.sleep(60)
        }
        capture(instrumentation.targetContext, "cr021-ui-click-failure.png")
        fail("UI element not clickable: $text")
    }

    private fun swipeLeft(text: String) {
        val node = waitFor(text)
        val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        val downTime = android.os.SystemClock.uptimeMillis()
        val y = rect.centerY().toFloat()
        val startX = rect.right - 20f
        val endX = rect.left + 12f
        fun inject(action: Int, x: Float, eventTime: Long) {
            val event = android.view.MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
            assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            event.recycle()
        }
        inject(android.view.MotionEvent.ACTION_DOWN, startX, downTime)
        for(step in 1..8) {
            val fraction = step / 8f
            inject(android.view.MotionEvent.ACTION_MOVE, startX + (endX - startX) * fraction, downTime + step * 18L)
        }
        inject(android.view.MotionEvent.ACTION_UP, endX, downTime + 170L)
        instrumentation.waitForIdleSync()
    }

    private fun setText(label: String, value: String) {
        val all = roots().flatMap { flatten(it) }
        val field = all.firstOrNull {
            (it.text?.toString()?.contains(label) == true || it.contentDescription?.toString()?.contains(label) == true) &&
                (it.isEditable || it.className?.toString()?.contains("EditText") == true)
        } ?: all.firstOrNull { it.isEditable || it.className?.toString()?.contains("EditText") == true }
        assertNotNull("Editable field not found: $label", field)
        val arguments = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        assertTrue(field!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
        instrumentation.waitForIdleSync()
    }

    private fun assertText(text: String) { assertNotNull("Missing UI text: $text", find(text)) }
    private fun waitUntil(timeout: Long = 8_000, condition: () -> Boolean) {
        val end = android.os.SystemClock.uptimeMillis() + timeout
        while(android.os.SystemClock.uptimeMillis() < end) {
            if(condition()) return
            instrumentation.waitForIdleSync(); Thread.sleep(60)
        }
        fail("UI condition timed out")
    }

    private fun capture(context: Context, name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        FileOutputStream(File(context.getExternalFilesDir(null) ?: context.cacheDir, name)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun wordFixture(): ByteArray {
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>UI合成申请表</w:t></w:r></w:p><w:tbl><w:tr><w:tc><w:p><w:r><w:t>姓名</w:t></w:r></w:p></w:tc><w:tc><w:p/></w:tc></w:tr><w:tr><w:tc><w:p><w:r><w:t>联系电话</w:t></w:r></w:p></w:tc><w:tc><w:p/></w:tc></w:tr><w:tr><w:tc><w:p><w:r><w:t>申请理由</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>待填写</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>"""
        return ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml")); zip.write(xml.toByteArray()); zip.closeEntry()
        } }.toByteArray()
    }
}
