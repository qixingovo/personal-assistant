package ai.pa.android.local

/** Content versions, not a grant to write. A future transaction must recheck under its store lock. */
internal data class BackupTargetSnapshot(
    val fingerprints: Map<String, String>,
    val exactStateHash: String,
    val blank: Boolean,
    val storeIdentity: String,
)

internal sealed interface BlankRestorePreflight {
    data object ExistingData : BlankRestorePreflight
    class Bound internal constructor(
        val archiveSha256: String,
        private val target: BackupTargetSnapshot,
    ) : BlankRestorePreflight {
        /** Compare a newly validated preview and a fresh snapshot, never reopen an unchecked stream to write. */
        fun recheck(fresh: BlankRestorePreflight): Recheck = when {
            fresh is ExistingData -> Recheck.TARGET_NOT_BLANK
            fresh !is Bound -> Recheck.RECHECK_REQUIRED
            archiveSha256 != fresh.archiveSha256 -> Recheck.ARCHIVE_CHANGED
            target != fresh.target -> Recheck.TARGET_CHANGED
            else -> Recheck.MATCH
        }
    }

    enum class Recheck { MATCH, ARCHIVE_CHANGED, TARGET_CHANGED, TARGET_NOT_BLANK, RECHECK_REQUIRED }
}
