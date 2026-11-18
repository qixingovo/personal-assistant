package ai.pa.android.local

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** All calls hold LocalStore's root lock. Renames target the same filesystem. */
internal class BlankRestoreTransaction(private val root: File) {
    private val staging = File(root, ".blank-restore-staging")
    private val journal = File(root, ".blank-restore-journal")
    private val garbage = File(root, ".blank-restore-cleanup")
    private val names = listOf("personal", "assistant-state")

    enum class Point { STAGED, JOURNALED, PERSONAL_SAVED, PERSONAL_INSTALLED, STATE_SAVED, STATE_INSTALLED, COMMITTED }
    enum class Outcome { NONE, STAGING_DISCARDED, ROLLED_BACK, COMMITTED }
    enum class RecoveryPoint { RESTORED_STATE_DISCARDED, ORIGINAL_STATE_REINSTALLED }

    private fun syncDirectory(dir: File) {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) { "Expected restore directory" }
            Os.fsync(fd)
        } finally { Os.close(fd) }
    }

    private fun syncTree(dir: File) {
        check(directory(dir))
        checkNotNull(dir.listFiles()).forEach { child ->
            if(directory(child)) syncTree(child) else {
                check(Files.isRegularFile(child.toPath(), NOFOLLOW_LINKS))
                val fd = Os.open(child.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
                try { Os.fsync(fd) } finally { Os.close(fd) }
            }
        }
        syncDirectory(dir)
    }

    private fun exists(file: File) = Files.exists(file.toPath(), NOFOLLOW_LINKS)
    private fun directory(file: File) = Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)
    private fun move(from: File, to: File) {
        check(directory(from) && !exists(to)) { "Unexpected restore directory layout" }
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
        syncDirectory(to.parentFile!!)
        if(from.parentFile != to.parentFile) syncDirectory(from.parentFile!!)
    }

    private fun erase(file: File) {
        if(directory(file)) checkNotNull(file.listFiles()).forEach(::erase)
        Files.deleteIfExists(file.toPath()) // does not follow symbolic links
    }

    private fun retireJournal() {
        move(journal, garbage)
        erase(garbage)
        syncDirectory(root)
    }

    /** Before normal store initialization. A missing commit marker always selects rollback. */
    fun recover(observe: (RecoveryPoint) -> Unit = {}): Outcome {
        if(exists(garbage)) { erase(garbage); syncDirectory(root) }
        val discarded = exists(staging)
        if(discarded) { erase(staging); syncDirectory(root) }
        if(!exists(journal)) return if(discarded) Outcome.STAGING_DISCARDED else Outcome.NONE
        check(directory(journal)) { "Invalid restore journal" }
        val committed = File(journal, "committed")
        val originals = File(journal, "original")
        val incoming = File(journal, "incoming")
        check(directory(originals) && directory(incoming)) { "Incomplete restore journal" }
        val wasCommitted = exists(committed)
        if(wasCommitted) {
            check(Files.isRegularFile(committed.toPath(), NOFOLLOW_LINKS) && names.all { directory(File(root, it)) })
        } else for(name in names.asReversed()) {
            val saved = File(originals, name)
            val live = File(root, name)
            if(exists(saved)) {
                if(exists(live)) {
                    move(live, File(journal, "discard-$name"))
                    if(name == "assistant-state") observe(RecoveryPoint.RESTORED_STATE_DISCARDED)
                }
                move(saved, live)
                if(name == "assistant-state") observe(RecoveryPoint.ORIGINAL_STATE_REINSTALLED)
            } else check(directory(live)) { "Missing original restore directory" }
        }
        retireJournal()
        return if(wasCommitted) Outcome.COMMITTED else Outcome.ROLLED_BACK
    }

    fun execute(prepare: (File) -> Unit, recheck: () -> Unit, fault: (Point) -> Unit) {
        check(!exists(staging) && !exists(journal) && !exists(garbage)) { "Restore recovery required before retry" }
        try {
            Files.createDirectory(staging.toPath())
            Files.createDirectory(File(staging, "original").toPath())
            val incoming = File(staging, "incoming")
            Files.createDirectory(incoming.toPath())
            prepare(incoming)
            syncTree(staging)
            fault(Point.STAGED)
            recheck()
            names.forEach { syncTree(File(root, it)) }
            move(staging, journal)
            fault(Point.JOURNALED)
            for((index, name) in names.withIndex()) {
                val live = File(root, name)
                move(live, File(journal, "original/$name"))
                fault(if(index == 0) Point.PERSONAL_SAVED else Point.STATE_SAVED)
                move(File(journal, "incoming/$name"), live)
                fault(if(index == 0) Point.PERSONAL_INSTALLED else Point.STATE_INSTALLED)
            }
            val marker = File(journal, "commit-pending")
            FileOutputStream(marker).use { it.fd.sync() }
            Files.move(marker.toPath(), File(journal, "committed").toPath(), ATOMIC_MOVE)
        } catch(failure: Exception) {
            try { recover() } catch(recovery: Exception) { failure.addSuppressed(recovery) }
            throw failure
        }
        // If this sync fails, retain the journal and report the uncertain outcome, not rollback.
        try { syncDirectory(journal) } catch(e: Exception) {
            throw IllegalStateException("Restore commit durability uncertain; reopen the store", e)
        }
        fault(Point.COMMITTED)
        // Once committed, cleanup must not be reported as a rollback. Reopen can finish it.
        try { retireJournal() } catch(_: Exception) { /* committed; leave cleanup to reopen */ }
    }
}
