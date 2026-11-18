package ai.pa.android.local

import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/** Host invokes each phase in a fresh process, against the previous UI test's synthetic install only. */
@Suppress("DEPRECATION")
class RestoreStartupUiTest : InstrumentationTestCase() {
    fun testStartupJournalOutcome() {
        val phase = R1TestRunner.options.getString("startupPhase") ?: return
        val app = instrumentation.targetContext
        check(restoreAcceptanceEnabled(app))
        val root = app.filesDir.canonicalFile
        val journal = File(root, ".blank-restore-journal")
        fun report(key: String, value: String) = instrumentation.sendStatus(73, Bundle().apply {
            putString(key, value)
            putString("restorePid", Process.myPid().toString())
        })
        fun openActivity() = instrumentation.startActivitySync(Intent(app, ai.pa.android.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun search(node: AccessibilityNodeInfo?, part: String): Boolean = node != null &&
            (listOf(node.text, node.contentDescription).any { it?.contains(part) == true } ||
                (0 until node.childCount).any { search(node.getChild(it), part) })
        fun await(part: String) {
            val until = SystemClock.uptimeMillis() + 8000
            do {
                if(search(instrumentation.uiAutomation.rootInActiveWindow, part)) return
                SystemClock.sleep(100)
            } while(SystemClock.uptimeMillis() < until)
            fail("UI text missing: $part")
        }
        fun verifySyntheticInstall(store: LocalStore) {
            check(store.readFile("profile.md").str("content") == "restore UI fixture")
            check(store.snapshot().rows("events").single().str("content") == "fixture restored chat")
        }
        when(phase) {
            "seed-before", "seed-after", "seed-staging" -> {
                check(!journal.exists())
                verifySyntheticInstall(LocalStore(app))
                val stopAt = when(phase) {
                    "seed-staging" -> BlankRestoreTransaction.Point.STAGED
                    "seed-before" -> BlankRestoreTransaction.Point.STATE_INSTALLED
                    else -> BlankRestoreTransaction.Point.COMMITTED
                }
                // Use byte-identical synthetic trees so repeated drills leave the installed fixture intact.
                BlankRestoreTransaction(root).execute(prepare = { incoming ->
                    for(name in listOf("personal", "assistant-state"))
                        check(File(root, name).copyRecursively(File(incoming, name)))
                }, recheck = {}, fault = {
                    if(it == stopAt) {
                        report("restoreCheckpoint", it.name)
                        Process.killProcess(Process.myPid())
                        error("SIGKILL returned")
                    }
                })
                fail("Checkpoint not reached")
            }
            "verify-before", "verify-after", "verify-staging" -> {
                val stage = phase == "verify-staging"
                check(if(stage) File(root, ".blank-restore-staging").isDirectory else journal.isDirectory)
                val activity = openActivity()
                try {
                    await(when(phase) {
                        "verify-before" -> "已回滚到恢复前的资料"
                        "verify-after" -> "已保留导入的资料"
                        else -> "原有资料保持不变"
                    })
                    check(root.listFiles()!!.none { it.name.startsWith(".blank-restore-") })
                    verifySyntheticInstall(LocalStore(app))
                    report("restoreVerified", phase)
                } finally { instrumentation.runOnMainSync { activity.finish() } }
            }
            "verify-invalid" -> {
                val store = LocalStore(app)
                verifySyntheticInstall(store)
                val before = store.backupTargetSnapshot()
                check(journal.mkdir())
                val activity = openActivity()
                try {
                    await("恢复状态需要检查")
                    check(!search(instrumentation.uiAutomation.rootInActiveWindow, "对话"))
                    check(journal.isDirectory && journal.listFiles()!!.isEmpty())
                    assertEquals(before, store.backupTargetSnapshot())
                    report("restoreVerified", phase)
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                    check(journal.delete())
                }
            }
            else -> error("Unknown startup phase")
        }
    }
}
