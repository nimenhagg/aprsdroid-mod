package org.aprsdroid.app

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageRetryDelayTest {

    @Test
    fun freshMessageIsDueImmediatelyAndFirstRetryWaitsThirtySeconds() {
        assertEquals(0L, MessageService.calculateRetryDelayMs(0))
        assertEquals(PendingMessageAction.SEND, pendingMessageAction(0, 7, MessageService.calculateRetryDelayMs(0)))
        assertEquals(30_000L, MessageService.calculateRetryDelayMs(1))
        assertEquals(PendingMessageAction.WAIT, pendingMessageAction(1, 7, MessageService.calculateRetryDelayMs(1)))
    }

    @Test
    fun retryDelayDoublesAndCapsAtThirtyTwoMinutes() {
        val expectedSeconds = listOf(30, 60, 120, 240, 480, 960, 1920, 1920, 1920, 1920)
        expectedSeconds.forEachIndexed { index, seconds ->
            assertEquals(seconds * 1000L, MessageService.calculateRetryDelayMs(index + 1))
        }
    }
}
