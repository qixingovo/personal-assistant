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
}
