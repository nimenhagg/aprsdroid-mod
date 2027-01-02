package org.aprsdroid.app.service

import org.aprsdroid.app.model.PostType

internal enum class PostFollowUp {
    NONE,
    SEND_PENDING_MESSAGES,
    STOP_SERVICE,
}

internal fun shouldDispatchServicePost(
    postType: Int,
    connectionLoggingEnabled: Boolean,
): Boolean {
    return postType != PostType.TYPE_INFO || connectionLoggingEnabled
}

internal fun postFollowUp(postType: Int): PostFollowUp = when (postType) {
    PostType.TYPE_INCMG -> PostFollowUp.SEND_PENDING_MESSAGES
    PostType.TYPE_ERROR -> PostFollowUp.STOP_SERVICE
    else -> PostFollowUp.NONE
}

internal data class ServicePost(
    val type: Int,
    val status: String?,
    val message: String,
    val afterCommit: () -> Unit = {},
)

internal class ServicePostCoordinator(
    private val submit: (ServicePost) -> Unit,
    private val statusText: (Int) -> String,
    private val postToMain: ((() -> Unit) -> Unit),
    private val connectionLoggingEnabled: () -> Boolean,
    private val sendPendingMessages: () -> Unit,
    private val stopService: () -> Unit,
) {
    fun post(postType: Int, statusId: Int, message: String) {
        if (!shouldDispatchServicePost(postType, connectionLoggingEnabled())) return
        submit(ServicePost(postType, statusText(statusId), message) {
            when (postFollowUp(postType)) {
                PostFollowUp.SEND_PENDING_MESSAGES -> postToMain { sendPendingMessages() }
                PostFollowUp.STOP_SERVICE -> postToMain { stopService() }
                PostFollowUp.NONE -> Unit
            }
        })
    }

    fun postInfo(message: String) = submit(ServicePost(PostType.TYPE_INFO, null, message))
}
