package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.io.File

@Suppress("DEPRECATION")
class BlankRestorePreflightTest : InstrumentationTestCase() {
    private fun isolated(run: (LocalStore, File) -> Unit) {
        val app = instrumentation.targetContext
        val root = File(app.cacheDir, "blank-restore-${System.nanoTime()}").apply { check(mkdir()) }
        val context = object : ContextWrapper(app) { override fun getFilesDir(): File = root }
        try { run(LocalStore(context), root) } finally { root.deleteRecursively() }
    }

    private fun zip(store: LocalStore, version: String = "fixture"): ByteArray = ByteArrayOutputStream().also {
        BackupArchive.write(it, store.exportFiles(), version)
    }.toByteArray()

    private fun preflight(store: LocalStore, zip: ByteArray) =
        BackupArchive.previewForBlankRestore(zip.inputStream(), store.backupTargetSnapshot()).blankRestore!!

    fun testInitialTemplatesAreBlankAndPreviewIsReadOnly() = isolated { store, root ->
        val zip = zip(store)
        fun bytes() = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() }
        val before = bytes()
        val bound = preflight(store, zip) as BlankRestorePreflight.Bound
        assertEquals(BlankRestorePreflight.Recheck.MATCH, bound.recheck(preflight(store, zip)))
        assertEquals(before, bytes())
    }

    fun testDifferentArchiveBytesInvalidateBinding() = isolated { store, _ ->
        val bound = preflight(store, zip(store)) as BlankRestorePreflight.Bound
        assertEquals(BlankRestorePreflight.Recheck.ARCHIVE_CHANGED, bound.recheck(preflight(store, zip(store, "changed"))))
    }

    fun testExactStateChangeInvalidatesEvenIfStillBlank() = isolated { store, root ->
        val zip = zip(store)
        val bound = preflight(store, zip) as BlankRestorePreflight.Bound
        File(root, BackupArchive.STATE).appendText("\n")
        assertTrue(store.backupTargetSnapshot().blank)
        assertEquals(BlankRestorePreflight.Recheck.TARGET_CHANGED, bound.recheck(preflight(store, zip)))
    }

    fun testNewChatStopsRecheck() = isolated { store, _ ->
        val zip = zip(store)
        val bound = preflight(store, zip) as BlankRestorePreflight.Bound
        store.appendChat("user", "fixture")
        assertEquals(BlankRestorePreflight.Recheck.TARGET_NOT_BLANK, bound.recheck(preflight(store, zip)))
    }

    fun testEditedStarterDocumentIsNotBlank() = isolated { store, root ->
        val zip = zip(store)
        File(root, "personal/todo/index.md").appendText("\nfixture note\n")
        assertEquals(BlankRestorePreflight.ExistingData, preflight(store, zip))
    }

    fun testArchiveAndRecoverySidecarsIndependentlyBlock() = isolated { store, root ->
        val zip = zip(store)
        val archived = File(root, "assistant-archive/test.md").apply { writeText("fixture") }
        assertEquals(BlankRestorePreflight.ExistingData, preflight(store, zip))
        assertTrue(archived.delete())
        val state = File(root, BackupArchive.STATE)
        val sidecar = File(state.path + ".bak").apply { writeBytes(state.readBytes()) }
        assertEquals(BlankRestorePreflight.ExistingData, preflight(store, zip))
        assertTrue(sidecar.isFile)
    }

    fun testUnrecognizedPersonalEntryBlocks() = isolated { store, root ->
        val zip = zip(store)
        File(root, "personal/life/unrecognized.bin").writeText("fixture")
        assertEquals(BlankRestorePreflight.ExistingData, preflight(store, zip))
    }

    fun testBindingCannotTransferToDifferentStore() = isolated { store, _ ->
        val zip = zip(store)
        val bound = preflight(store, zip) as BlankRestorePreflight.Bound
        isolated { other, _ ->
            assertEquals(BlankRestorePreflight.Recheck.TARGET_CHANGED, bound.recheck(preflight(other, zip)))
        }
    }
}
