package org.aprsdroid.app.service

import net.ab0oo.aprs.parser.APRSPacket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Acceptance by the local transport is distinct from a recipient's APRS ACK. */
internal enum class SendDisposition { ACCEPTED, BUSY, OFFLINE, UNSUPPORTED_TEXT, FAILED }

internal data class PacketSubmission(
    val status: String,
    val disposition: SendDisposition = SendDisposition.ACCEPTED,
)

/** All backend submissions and outbox scans share one worker. No blocking waits between executors. */
internal class PacketSendCoordinator(
    private val updateBackend: (APRSPacket) -> PacketSubmission?,
    private val onTxPost: (status: String, packetText: String) -> Unit,
    private val onErrorPost: (errorText: String) -> Unit,
    private val postToMain: ((() -> Unit) -> Unit),
    private val onFinished: (String) -> Unit,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor(),
) {
    fun execute(task: () -> Unit) {
        executor.submit(task)
    }

    fun send(packet: APRSPacket, statusPostfix: String = "") {
        execute { sendNow(packet, statusPostfix) }
    }

    /** Only call from the send worker. Deferred messages stay queued without a fake TX notification. */
    fun sendNow(packet: APRSPacket, statusPostfix: String = "", queued: Boolean = false): SendDisposition {
        val result = executePacketSend(
            updateBackend = { updateBackend(packet) },
            packetText = { packet.toString() },
            statusPostfix = statusPostfix,
            onTxPost = onTxPost,
            onErrorPost = onErrorPost,
        )
        if (!queued || (result.disposition != SendDisposition.BUSY && result.disposition != SendDisposition.OFFLINE)) {
            postToMain { onFinished(result.status) }
        }
        return result.disposition
    }

    fun shutdownNow() {
        executor.shutdownNow()
    }
}

internal fun executePacketSend(
    updateBackend: () -> PacketSubmission?,
    packetText: () -> String,
    statusPostfix: String,
    onTxPost: (status: String, packetText: String) -> Unit,
    onErrorPost: (errorText: String) -> Unit,
    reportException: (Exception) -> Unit = { it.printStackTrace() },
): PacketSubmission {
    val result = try {
        updateBackend() ?: PacketSubmission("No poster", SendDisposition.OFFLINE)
    } catch (e: Exception) {
        reportException(e)
        PacketSubmission(e.toString(), SendDisposition.FAILED)
    }
    val status = result.status + statusPostfix
    try {
        when (result.disposition) {
            SendDisposition.ACCEPTED -> onTxPost(status, packetText())
            SendDisposition.UNSUPPORTED_TEXT, SendDisposition.FAILED -> onErrorPost(result.status)
            SendDisposition.OFFLINE, SendDisposition.BUSY -> Unit
        }
    } catch (e: Exception) {
        // A logging failure cannot undo an accepted transmission or justify sending it twice.
        reportException(e)
        if (result.disposition == SendDisposition.ACCEPTED) {
            try {
                onErrorPost(e.toString())
            } catch (loggingError: Exception) {
                reportException(loggingError)
            }
        }
        return result.copy(status = e.toString())
    }
    return result.copy(status = status)
}
