package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class MemoryPresentationTest : InstrumentationTestCase() {
    private fun isolated(block: (LocalStore, Context) -> Unit) {
        val root = File(instrumentation.targetContext.cacheDir, "memory-presentation-${UUID.randomUUID()}").apply { mkdirs() }
        val ctx = object : ContextWrapper(instrumentation.targetContext) { override fun getFilesDir() = root }
        try { block(LocalStore(ctx), ctx) } finally { root.deleteRecursively() }
    }
    fun testAppliedSnapshotLabelsCurrentChangedAndArchivedDocuments() = isolated { store, ctx ->
        val id = store.applyExplicitMemory("life/preference.md", "OLD_FACT", null, "synthetic", "save-1")
        fun entry(s: LocalStore = store) = s.snapshot().rows("proposals").single { it.str("id") == id }
        assertEquals("applied_version", entry().str("document_status"))
        assertEquals("true", entry().str("can_undo"))
        val initial = store.readFile("life/preference.md")
        val edited = store.saveFile("life/preference.md", "NEW_FACT", initial.str("revision"))
        assertEquals("changed", entry().str("document_status"))
        assertEquals("false", entry().str("can_undo"))
        assertTrue(entry().str("content").contains("OLD_FACT"))
        assertEquals("NEW_FACT", store.readFile("life/preference.md").str("content"))
        store.deleteFile("life/preference.md", edited.str("revision"))
        assertEquals("absent", entry(LocalStore(ctx)).str("document_status"))
        assertEquals("false", entry().str("can_undo"))
    }
    fun testPendingProposalShowsConflictWithoutMutatingOrOverwriting() = isolated { store, ctx ->
        val original = store.saveFile("life/notes.md", "BASE", null)
        val id = store.addProposal("life/notes.md", "STALE_PROPOSAL", original.str("revision"), "synthetic", "p1")
        fun entry() = store.snapshot().rows("proposals").single { it.str("id") == id }
        assertEquals("true", entry().str("can_apply"))
        store.saveFile("life/notes.md", "USER_EDIT", original.str("revision"))
        assertEquals("true", entry().str("proposal_conflict"))
        assertEquals("false", entry().str("can_apply"))
        try { store.resolveProposal(id, true); fail("stale proposal must conflict") } catch (expected: LocalStore.StoreException) { assertEquals("REVISION_CONFLICT", expected.code) }
        assertEquals("USER_EDIT", LocalStore(ctx).readFile("life/notes.md").str("content"))
        assertEquals("pending", entry().str("status"))
        store.resolveProposal(id, false)
        assertEquals("false", entry().str("can_apply"))
    }
    fun testCreateOnlyProposalStaysAvailableUntilDocumentAppears() = isolated { store, _ ->
        val id = store.addProposal("learning/new.md", "NEW", null, "synthetic", "p2")
        fun entry() = store.snapshot().rows("proposals").single { it.str("id") == id }
        assertEquals("absent", entry().str("document_status"))
        assertEquals("true", entry().str("can_apply"))
        store.saveFile("learning/new.md", "MANUAL", null)
        assertEquals("true", entry().str("proposal_conflict"))
        assertEquals("false", entry().str("can_apply"))
    }
}
