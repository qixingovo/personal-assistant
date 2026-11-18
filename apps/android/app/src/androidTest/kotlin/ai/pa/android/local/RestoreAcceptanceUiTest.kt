package ai.pa.android.local

import android.content.ContentValues
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.provider.MediaStore
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.util.UUID

/** Run only against the dedicated package, starting with pristine app data. */
@Suppress("DEPRECATION")
class RestoreAcceptanceUiTest : InstrumentationTestCase() {
    fun testSystemPickerCancelConfirmAndRejectSecondRestore() {
        val app = instrumentation.targetContext
        check(restoreAcceptanceEnabled(app))
        val target = LocalStore(app)
        val before = target.backupTargetSnapshot()
        check(before.blank) { "A pristine acceptance install is required; no data was cleared" }
        val id = UUID.randomUUID().toString().take(8)
        val root = File(app.cacheDir, "restore-ui-source-$id")
        val filename = "pa-restore-$id.zip"
        val resolver = app.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, filename)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }))
        val activity = instrumentation.startActivitySync(Intent(app, ai.pa.android.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            val source = LocalStore(object : ContextWrapper(app) { override fun getFilesDir() = root })
            source.saveFile("profile.md", "restore UI fixture", null)
            source.appendChat("user", "fixture restored chat")
            source.addTodo("fixture todo", "2030-01-01")
            source.createTask("fixture task", "fixture", "general", "life", "running")
            source.addProposal("life/fixture.md", "fixture memory", null, "test")
            checkNotNull(resolver.openOutputStream(uri)).use { BackupArchive.write(it, source.exportFiles(), "restore-ui-fixture") }
            click("设置")
            fun choose() {
                if(waitNode("校验并预览备份", 600) == null) {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    check(scrollForward(root)) { "Settings could not scroll: ${describe()}" }
                }
                click("校验并预览备份")
                // DocumentsUI can open Recent or the last selected location.
                if(waitNode(filename, 3000) == null) {
                    click("Show roots", "显示根目录", "打开导航抽屉", "Open navigation drawer")
                    click("Downloads", "下载内容", "下载")
                }
                click(filename)
                requireNode("备份校验预览")
            }
            choose()
            click("进入恢复确认", exact = true)
            click("取消恢复")
            requireNode("进入恢复确认")
            assertEquals(before, target.backupTargetSnapshot())
            click("进入恢复确认", exact = true)
            click("确认恢复", exact = true)
            requireNode("恢复完成。")
            click("知道了")
            assertEquals("restore UI fixture", target.readFile("profile.md").str("content"))
            val snapshot = target.snapshot()
            assertEquals("fixture restored chat", snapshot.rows("events").single().str("content"))
            assertEquals("fixture todo", snapshot.rows("todos").single().str("title"))
            assertEquals("interrupted", snapshot.rows("tasks").single().str("status"))
            assertEquals("fixture memory", snapshot.rows("proposals").single().str("content"))
            val restored = target.backupTargetSnapshot()
            choose()
            requireNode("目标不是空白环境")
            assertNull(waitNode("进入恢复确认", 700))
            click("关闭预览")
            assertEquals(restored, target.backupTargetSnapshot())
        } finally {
            resolver.delete(uri, null, null)
            root.deleteRecursively()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun requireNode(label: String) = checkNotNull(waitNode(label)) { "Missing '$label': ${describe()}" }
    private fun click(vararg labels: String, exact: Boolean = false) {
        var node: AccessibilityNodeInfo? = null
        val until = SystemClock.uptimeMillis() + 9000
        while(node == null && SystemClock.uptimeMillis() < until) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            node = labels.firstNotNullOfOrNull { find(root, it, exact) }
            if(node == null) SystemClock.sleep(150)
        }
        checkNotNull(node) { "Missing ${labels.toList()}: ${describe()}" }
        while(node != null) {
            if(node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            node = node.parent
        }
        error("Not clickable: ${labels.toList()}")
    }
    private fun waitNode(label: String, millis: Long = 9000): AccessibilityNodeInfo? {
        val until = SystemClock.uptimeMillis() + millis
        do {
            find(instrumentation.uiAutomation.rootInActiveWindow, label, false)?.let { return it }
            SystemClock.sleep(150)
        } while(SystemClock.uptimeMillis() < until)
        return null
    }
    private fun find(node: AccessibilityNodeInfo?, label: String, exact: Boolean): AccessibilityNodeInfo? {
        if(node == null) return null
        if(listOf(node.text, node.contentDescription).any { if(exact) it?.toString() == label else it?.contains(label, ignoreCase = true) == true }) return node
        for(i in 0 until node.childCount) find(node.getChild(i), label, exact)?.let { return it }
        return null
    }
    private fun scrollForward(node: AccessibilityNodeInfo?): Boolean {
        if(node == null) return false
        if(node.isScrollable && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
        return (0 until node.childCount).any { scrollForward(node.getChild(it)) }
    }
    private fun describe(): String = buildString {
        fun visit(node: AccessibilityNodeInfo?) {
            if(node == null) return
            append(" [${node.text}|${node.contentDescription}]")
            for(i in 0 until node.childCount) visit(node.getChild(i))
        }
        visit(instrumentation.uiAutomation.rootInActiveWindow)
    }.take(1600)
}
