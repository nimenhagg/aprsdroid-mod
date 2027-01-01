package org.aprsdroid.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

class PacketSendCoordinatorTest {
    @Test
    fun successAppendsPostfixAndPostsTxRecord() {
        val events = mutableListOf<String>()

        val result = executePacketSend(
            updateBackend = { PacketSubmission("Sent") },
            packetText = { "CALL>APRS:test" },
            statusPostfix = " (±5m)",
            onTxPost = { status, packet -> events += "tx:$status:$packet" },
            onErrorPost = { error -> events += "error:$error" },
            reportException = {},
        )

        assertEquals(PacketSubmission("Sent (±5m)"), result)
        assertEquals(listOf("tx:Sent (±5m):CALL>APRS:test"), events)
    }

    @Test
    fun missingBackendDoesNotRecordATransmission() {
        val events = mutableListOf<String>()

        val result = executePacketSend(
            updateBackend = { null },
            packetText = { "packet" },
            statusPostfix = "",
            onTxPost = { status, packet -> events += "tx:$status:$packet" },
            onErrorPost = { error -> events += "error:$error" },
            reportException = {},
        )

        assertEquals(PacketSubmission("No poster", SendDisposition.OFFLINE), result)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun backendExceptionBecomesErrorPostAndFinalStatus() {
        val events = mutableListOf<String>()
        val failure = IllegalStateException("boom")

        val result = executePacketSend(
            updateBackend = { throw failure },
            packetText = { "unused" },
            statusPostfix = "",
            onTxPost = { status, packet -> events += "tx:$status:$packet" },
            onErrorPost = { error -> events += "error:$error" },
            reportException = {},
        )

        assertEquals(PacketSubmission(failure.toString(), SendDisposition.FAILED), result)
        assertEquals(listOf("error:${failure}"), events)
    }

    @Test
    fun txPersistenceExceptionCannotUndoAcceptance() {
        val events = mutableListOf<String>()
        val failure = IllegalArgumentException("db")

        val result = executePacketSend(
            updateBackend = { PacketSubmission("Sent") },
            packetText = { "packet" },
            statusPostfix = "",
            onTxPost = { _, _ -> throw failure },
            onErrorPost = { error -> events += "error:$error" },
            reportException = {},
        )

        assertEquals(PacketSubmission(failure.toString(), SendDisposition.ACCEPTED), result)
        assertEquals(listOf("error:${failure}"), events)
    }

    @Test
    fun errorLogFailureCannotTriggerDuplicateSend() {
        val errors = mutableListOf<String?>()
        val result = executePacketSend(
            updateBackend = { PacketSubmission("Sent") },
            packetText = { "packet" },
            statusPostfix = "",
            onTxPost = { _, _ -> error("TX log") },
            onErrorPost = { error("error log") },
            reportException = { errors.add(it.message) },
        )
        assertEquals(SendDisposition.ACCEPTED, result.disposition)
        assertEquals(listOf("TX log", "error log"), errors)
    }

    @Test
    fun radioRefusalsNeverPostTxOrParseAPacket() {
        for (reason in listOf(SendDisposition.BUSY, SendDisposition.OFFLINE, SendDisposition.UNSUPPORTED_TEXT, SendDisposition.FAILED)) {
            val errors = mutableListOf<String>()
            val result = executePacketSend(
                updateBackend = { PacketSubmission("localized", reason) },
                packetText = { error("unexpected packet") },
                statusPostfix = "",
                onTxPost = { _, _ -> error("unexpected TX") },
                onErrorPost = { errors.add(it) },
            )
            assertEquals(reason, result.disposition)
            val terminal = reason == SendDisposition.UNSUPPORTED_TEXT || reason == SendDisposition.FAILED
            assertEquals(if (terminal) listOf("localized") else emptyList(), errors)
        }
    }
}
