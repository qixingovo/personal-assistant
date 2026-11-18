package ai.pa.android.local

import android.os.Bundle
import android.os.Process
import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Explicit host-driven test. Each invocation is a fresh Android instrumentation process. */
@Suppress("DEPRECATION")
class RestoreProcessRestartTest : InstrumentationTestCase() {
    fun testHostDrivenRestart() {
        val args = R1TestRunner.options
        val phase = args.getString("restorePhase") ?: return
        val id = args.getString("restoreRun").orEmpty()
        require(id.matches(Regex("[a-f0-9]{32}")))
        val context = instrumentation.targetContext
        val parent = context.cacheDir.canonicalFile
        val root = File(parent, "restore-rehearsal-$id")
        val baseline = File(parent, "restore-evidence-$id")
        val journal = File(root, ".blank-restore-journal")
        fun digest(): String = root.walkTopDown().sortedBy { it.relativeTo(root).path }.joinToString("\n") {
            val hash = if(it.isFile) MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { b -> "%02x".format(b) } else "directory"
            "${it.relativeTo(root).path}:$hash"
        }
        fun terminate(point: String): Nothing {
            instrumentation.sendStatus(73, Bundle().apply {
                putString("restoreCheckpoint", point)
                putString("restorePid", Process.myPid().toString())
            })
            Process.killProcess(Process.myPid())
            error("SIGKILL returned")
        }
        when(phase) {
            "before", "after" -> {
                check(!root.exists() && !baseline.exists())
                val target = LocalStore.openRestoreRehearsal(context, root)
                FileOutputStream(baseline).use { it.write(digest().toByteArray()); it.fd.sync() }
                val source = File(parent, "restore-rehearsal-source-$id")
                val bytes = try {
                    val store = LocalStore.openRestoreRehearsal(context, source)
                    store.saveFile("profile.md", "restart fixture", null)
                    store.appendChat("user", "restart chat")
                    store.addTodo("restart todo", "2030-01-01")
                    ByteArrayOutputStream().also { BackupArchive.write(it, store.exportFiles(), "restart-fixture") }.toByteArray()
                } finally { check(source.deleteRecursively()) }
                val bound = BackupArchive.previewForBlankRestore(bytes.inputStream(), target.backupTargetSnapshot()).blankRestore as BlankRestorePreflight.Bound
                val point = if(phase == "before") BlankRestoreTransaction.Point.STATE_INSTALLED else BlankRestoreTransaction.Point.COMMITTED
                target.rehearseBlankRestore(bytes.inputStream(), bound, fault = { if(it == point) terminate(it.name) })
                fail("Commit checkpoint was not reached")
            }
            "rollback-discard", "rollback-reinstall" -> {
                check(journal.isDirectory && !File(journal, "committed").exists() && baseline.isFile)
                val point = if(phase == "rollback-discard") BlankRestoreTransaction.RecoveryPoint.RESTORED_STATE_DISCARDED else BlankRestoreTransaction.RecoveryPoint.ORIGINAL_STATE_REINSTALLED
                LocalStore.openRestoreRehearsal(context, root) { if(it == point) terminate(it.name) }
                fail("Recovery checkpoint was not reached")
            }
            "verify-rollback", "verify-commit" -> {
                val committed = phase == "verify-commit"
                assertTrue(journal.isDirectory)
                assertEquals(committed, File(journal, "committed").isFile)
                val store = LocalStore.openRestoreRehearsal(context, root)
                if(committed) {
                    assertEquals("restart fixture", store.readFile("profile.md")["content"].toString().trim('"'))
                    assertTrue(store.snapshot()["events"].toString().contains("restart chat"))
                    assertTrue(store.snapshot()["todos"].toString().contains("restart todo"))
                } else {
                    assertTrue(store.backupTargetSnapshot().blank)
                    assertEquals(baseline.readText(), digest())
                }
                assertFalse(root.listFiles()!!.any { it.name.startsWith(".blank-restore-") })
                val stable = digest()
                LocalStore.openRestoreRehearsal(context, root)
                assertEquals(stable, digest())
                instrumentation.sendStatus(74, Bundle().apply { putString("restorePid", Process.myPid().toString()) })
                check(root.deleteRecursively() && baseline.delete())
            }
            else -> error("Unknown test phase")
        }
    }
}
