package org.aprsdroid.app.service

import org.aprsdroid.app.model.PostType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicePostCoordinatorTest {
    @Test
    fun infoPostIsSuppressedWhenConnectionLoggingIsDisabled() {
        val events = mutableListOf<String>()
        val coordinator = coordinator(events, loggingEnabled = false)

        coordinator.post(PostType.TYPE_INFO, 10, "info")

        assertTrue(events.isEmpty())
    }

    @Test
    fun infoPostIsQueuedWhenConnectionLoggingIsEnabled() {
        assertFalse(
            shouldDispatchServicePost(
                PostType.TYPE_INFO,
                connectionLoggingEnabled = false,
            )
        )
        assertTrue(
            shouldDispatchServicePost(
                PostType.TYPE_INFO,
                connectionLoggingEnabled = true,
            )
        )
    }

    @Test
    fun infoLoggingDecisionIsTakenBeforeBackgroundExecution() {
        val events = mutableListOf<String>()
        var loggingEnabled = true
        var queuedTask: (() -> Unit)? = null
        val coordinator = ServicePostCoordinator(
            statusText = Int::toString,
            submit = { post -> queuedTask = {
                events += "add:${post.type}:${post.status}:${post.message}"
                post.afterCommit()
            } },
            postToMain = { task -> task() },
            connectionLoggingEnabled = { loggingEnabled },
            sendPendingMessages = { events += "pending" },
            stopService = { events += "stop" },
        )

        coordinator.post(PostType.TYPE_INFO, 10, "info")
        loggingEnabled = false

        assertNotNull(queuedTask)
        queuedTask!!.invoke()
        assertEquals(listOf("add:1:10:info"), events)
    }

    @Test
    fun incomingPostPersistsInBackgroundBeforePendingMessageKickOnMain() {
        val events = mutableListOf<String>()
        val coordinator = coordinator(events, loggingEnabled = true)

        coordinator.post(PostType.TYPE_INCMG, 20, "rx")

        assertEquals(
            listOf(
                "bg",
                "add:3:20:rx",
                "main",
                "pending",
            ),
            events,
        )
    }

    @Test
    fun errorPostPersistsInBackgroundBeforeServiceStopOnMain() {
        val events = mutableListOf<String>()
        val coordinator = coordinator(events, loggingEnabled = true)

        coordinator.post(PostType.TYPE_ERROR, 30, "error")

        assertEquals(
            listOf(
                "bg",
                "add:2:30:error",
                "main",
                "stop",
            ),
            events,
        )
    }

    @Test
    fun normalPostHasNoFollowUp() {
        assertEquals(
            PostFollowUp.NONE,
            postFollowUp(PostType.TYPE_POST),
        )
    }

    @Test
    fun postInfoDispatchesBackgroundDirectly() {
        val events = mutableListOf<String>()
        val coordinator = coordinator(events, loggingEnabled = false)

        coordinator.postInfo("direct-info")

        assertEquals(
            listOf(
                "bg",
                "add:1:null:direct-info",
            ),
            events,
        )
    }

    private fun coordinator(
        events: MutableList<String>,
        loggingEnabled: Boolean,
    ): ServicePostCoordinator {
        return ServicePostCoordinator(
            statusText = Int::toString,
            submit = { post ->
                events += "bg"
                events += "add:${post.type}:${post.status}:${post.message}"
                post.afterCommit()
            },
            postToMain = { task ->
                events += "main"
                task()
            },
            connectionLoggingEnabled = { loggingEnabled },
            sendPendingMessages = { events += "pending" },
            stopService = { events += "stop" },
        )
    }
}
