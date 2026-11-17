package ai.pa.android.local

/** Kept by the page host, not recreated on every tab entry. No persisted chat mutations. */
internal class ChatViewport {
    private var initialized = false
    private var lastTail: String? = null
    var followingLatest = true
        private set

    fun userPosition(atLatest: Boolean) { followingLatest = atLatest }

    /** null means preserve the exact LazyListState anchor and pixel offset. */
    fun target(count: Int, tailId: String?, searchIndex: Int?): Int? {
        if(count == 0) return null // Empty startup refresh must not consume first positioning.
        val target = when {
            searchIndex != null -> searchIndex.coerceIn(0, count - 1)
            !initialized -> count - 1
            tailId != lastTail && followingLatest -> count - 1
            else -> null
        }
        if(searchIndex != null) followingLatest = target == count - 1
        initialized = true
        lastTail = tailId
        return target
    }
}
