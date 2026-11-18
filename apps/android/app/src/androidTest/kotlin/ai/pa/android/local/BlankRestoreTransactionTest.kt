package ai.pa.android.local

import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class BlankRestoreTransactionTest : InstrumentationTestCase() {
    private class PowerCut : Error()
    private class InjectedFailure : Exception()
    private val context get() = instrumentation.targetContext
    private fun open(root: File) = LocalStore.openRestoreRehearsal(context, root)
    private fun isolated(run: (File, LocalStore) -> Unit) {
        val root = File(context.cacheDir.canonicalFile, "restore-rehearsal-${UUID.randomUUID()}")
        try { run(root, open(root)) } finally { root.deleteRecursively() }
    }
    private fun zip(files: List<Pair<String, ByteArray>>) = ByteArrayOutputStream().also {
        BackupArchive.write(it, files, "restore-fixture")
    }.toByteArray()
    private fun source() = isolatedBytes()
    private fun isolatedBytes(): ByteArray {
        lateinit var bytes: ByteArray
        isolated { _, store ->
            store.saveFile("life/diary/2030-01-01/fixture.md", "# 日记\nfixture", null)
            store.saveFile("profile.md", "fixture profile", null)
            store.addTodo("fixture todo", "2030-01-01")
            store.appendChat("user", "fixture user")
            store.addProposal("life/fixture-memory.md", "fixture memory", null, "fixture")
            store.createTask("fixture task", "fixture prompt", "coding", "projects", "waiting_computer")
            store.setChatStatus("running")
            bytes = zip(store.exportFiles())
        }
        return bytes
    }
    private fun bind(store: LocalStore, bytes: ByteArray) = BackupArchive.previewForBlankRestore(bytes.inputStream(), store.backupTargetSnapshot()).blankRestore as BlankRestorePreflight.Bound
    private fun tree(root: File) = root.walkTopDown().associate { it.relativeTo(root).path to if(it.isFile) it.readBytes().toList() else null }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    fun testRestoreRoundTripAndInterruptActiveWork() = isolated { root, target ->
        val bytes = source()
        target.rehearseBlankRestore(bytes.inputStream(), bind(target, bytes))
        val reopened = open(root)
        val snapshot = reopened.snapshot()
        assertEquals("fixture profile", reopened.readFile("profile.md").text("content"))
        assertEquals("# 日记\nfixture", reopened.readFile("life/diary/2030-01-01/fixture.md").text("content"))
        assertEquals("fixture todo", snapshot.getValue("todos").jsonArray.single().jsonObject.text("title"))
        assertEquals("fixture user", snapshot.getValue("events").jsonArray.single().jsonObject.text("content"))
        assertEquals("fixture memory", snapshot.getValue("proposals").jsonArray.single().jsonObject.text("content"))
        assertEquals("interrupted", snapshot.text("chatStatus"))
        assertEquals("interrupted", snapshot.getValue("tasks").jsonArray.single().jsonObject.text("status"))
        assertFalse(reopened.backupTargetSnapshot().blank)
        assertFalse(root.listFiles()!!.any { it.name.startsWith(".blank-restore-") })
    }

    fun testExceptionsRollbackAtEveryPrecommitBoundary() {
        val bytes = source()
        for(point in BlankRestoreTransaction.Point.entries.filter { it != BlankRestoreTransaction.Point.COMMITTED }) isolated { root, target ->
            val before = tree(root)
            try {
                target.rehearseBlankRestore(bytes.inputStream(), bind(target, bytes), fault = { if(it == point) throw InjectedFailure() })
                fail("Fault was not exercised: $point")
            } catch(_: InjectedFailure) { }
            assertEquals(point.name, before, tree(root))
        }
    }

    fun testReopenRollsBackEveryUncommittedInterruption() {
        val bytes = source()
        for(point in BlankRestoreTransaction.Point.entries.filter { it != BlankRestoreTransaction.Point.COMMITTED }) isolated { root, target ->
            val before = tree(root)
            try {
                target.rehearseBlankRestore(bytes.inputStream(), bind(target, bytes), fault = { if(it == point) throw PowerCut() })
                fail("Fault was not exercised: $point")
            } catch(_: PowerCut) { }
            assertTrue(open(root).backupTargetSnapshot().blank)
            assertEquals(point.name, before, tree(root))
            open(root)
            assertEquals(point.name, before, tree(root))
        }
    }

    fun testReopenAfterCommitPreservesRestoredData() = isolated { root, target ->
        val bytes = source()
        try {
            target.rehearseBlankRestore(bytes.inputStream(), bind(target, bytes), fault = { if(it == BlankRestoreTransaction.Point.COMMITTED) throw PowerCut() })
            fail("Commit fault was not exercised")
        } catch(_: PowerCut) { }
        assertEquals("fixture profile", open(root).readFile("profile.md").text("content"))
        assertFalse(root.listFiles()!!.any { it.name.startsWith(".blank-restore-") })
    }

    fun testExistingDataAddedDuringStagingIsPreserved() = isolated { root, target ->
        val bytes = source()
        try {
            target.rehearseBlankRestore(bytes.inputStream(), bind(target, bytes), fault = {
                if(it == BlankRestoreTransaction.Point.STAGED) target.saveFile("life/local.md", "keep", null)
            })
            fail("Expected stale target")
        } catch(e: LocalStore.StoreException) { assertEquals("RESTORE_TARGET_NOT_BLANK", e.code) }
        assertEquals("keep", target.readFile("life/local.md").text("content"))
        assertFalse(File(root, "personal/profile.md").exists())
    }

    fun testChangedArchiveAndCorruptArchiveLeaveTargetUntouched() = isolated { root, target ->
        val bytes = source()
        val expected = bind(target, bytes)
        val before = tree(root)
        val changed = zip(target.exportFiles())
        try { target.rehearseBlankRestore(changed.inputStream(), expected); fail("Expected changed archive") }
        catch(e: LocalStore.StoreException) { assertEquals("RESTORE_ARCHIVE_CHANGED", e.code) }
        try { target.rehearseBlankRestore(bytes.copyOf(bytes.size - 10).inputStream(), expected); fail("Expected invalid archive") }
        catch(_: BackupArchive.Invalid) { }
        assertEquals(before, tree(root))
    }

    fun testNormalStorePathCannotEnterRehearsal() {
        try { open(context.filesDir); fail("Expected rehearsal confinement") }
        catch(_: IllegalArgumentException) { }
    }

    fun testStagedStoreRejectsBrokenTodoIndexBeforePublishing() = isolated { root, target ->
        val files = target.exportFiles().map { (path, content) -> path to if(path == "personal/todo/index.md") "<!-- pa:todo-index:start -->\nfixture".toByteArray() else content }
        val bytes = zip(files)
        val before = tree(root)
        try { target.rehearseBlankRestore(bytes.inputStream(), bind(target, bytes)); fail("Expected invalid index") }
        catch(e: LocalStore.StoreException) { assertEquals("TODO_INDEX_MARKERS_INVALID", e.code) }
        assertEquals(before, tree(root))
    }
}
