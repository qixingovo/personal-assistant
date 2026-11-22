package ai.pa.android.local

import android.test.InstrumentationTestCase

@Suppress("DEPRECATION")
class ChatViewportTest : InstrumentationTestCase() {
    fun testEmptyStartupDoesNotConsumeFirstLatestPosition() {
        val state = ChatViewport()
        assertNull(state.target(0, null, null))
        assertEquals(99, state.target(100, "event-99", null))
        assertNull(state.target(100, "event-99", null))
    }
    fun testEveryTabReentryPreservesAnchorWithoutAnyScrollRequest() {
        val state = ChatViewport()
        state.target(100, "event-99", null)
        repeat(20) { assertNull(state.target(100, "event-99", null)) }
        state.userPosition(false)
        repeat(20) { assertNull(state.target(100, "event-99", null)) }
    }
    fun testNewMessagesFollowLatestOnlyWhileFollowing() {
        val state = ChatViewport()
        state.target(10, "tail-a", null)
        assertEquals(10, state.target(11, "tail-b", null))
        state.userPosition(false)
        assertNull(state.target(12, "tail-c", null))
        assertNull(state.target(12, "tail-c", null))
        state.userPosition(true)
        assertEquals(12, state.target(13, "tail-d", null))
    }
    fun testSearchWinsOverNewTailAndDoesNotImmediatelyJumpBack() {
        val state = ChatViewport()
        assertEquals(3, state.target(100, "tail", 3))
        assertFalse(state.followingLatest)
        assertNull(state.target(100, "tail", null))
        assertNull(state.target(101, "new-tail", null))
        assertEquals(100, state.target(101, "new-tail", 999))
        assertTrue(state.followingLatest)
        assertEquals(101, state.target(102, "another-tail", null))
    }
    fun testSameSizeRefreshDoesNotMoveUnlessTailActuallyChanges() {
        val state = ChatViewport()
        state.target(10, "tail", null)
        assertNull(state.target(10, "tail", null))
        assertEquals(9, state.target(10, "changed-tail", null))
        assertNull(state.target(10, "changed-tail", null))
    }
    fun testHiddenPageUpdateIsConsumedBeforeReturning() {
        val state = ChatViewport()
        state.target(20, "a", null)
        assertEquals(20, state.target(21, "b", null))
        assertNull(state.target(21, "b", null))
        state.userPosition(false)
        assertNull(state.target(22, "c", null))
        assertNull(state.target(22, "c", null))
    }
    fun testViewportHeightChangeKeepsTailOnlyWhileFollowingLatest() {
        val state = ChatViewport()
        assertNull(state.onViewportHeightChanged(640, 0))
        state.target(10, "tail-a", null)
        // First non-zero height sets baseline without extra scroll.
        assertNull(state.onViewportHeightChanged(640, 10))
        assertNull(state.onViewportHeightChanged(640, 10))
        // Shrinking (keyboard opens or multiline input grows) follows tail.
        assertEquals(9, state.onViewportHeightChanged(360, 10))
        assertEquals(9, state.onViewportHeightChanged(300, 10))
        // Restoring (keyboard closes) also keeps tail anchored.
        assertEquals(9, state.onViewportHeightChanged(640, 10))
    }
    fun testViewportHeightChangePreservesReadingPositionWhenReadingHistory() {
        val state = ChatViewport()
        state.target(20, "tail-a", null)
        assertNull(state.onViewportHeightChanged(640, 20))
        state.userPosition(false)
        assertNull(state.onViewportHeightChanged(360, 20))
        assertNull(state.onViewportHeightChanged(640, 20))
        state.userPosition(true)
        assertEquals(19, state.onViewportHeightChanged(400, 20))
    }
}
