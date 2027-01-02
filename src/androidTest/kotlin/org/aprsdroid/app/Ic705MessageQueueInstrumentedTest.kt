// SPDX-License-Identifier: GPL-2.0-or-later
package org.aprsdroid.app

import kotlinx.coroutines.runBlocking
import org.aprsdroid.app.data.repository.MessageRepository
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.model.MessageType
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.aprsdroid.app.model.MessageItem
import org.aprsdroid.app.service.ServiceEventBus
import org.aprsdroid.app.ui.viewmodel.MessageChatViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Requires Wi-Fi, the local-network permission and an isolated test install. Never targets a real radio. */
class Ic705MessageQueueInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val store by lazy { DatabaseStore.get(context) }
    private val db by lazy { MessageRepository(store) }
    private var chatActivity: MessageActivity? = null
    private val prefix = "probe${SystemClock.elapsedRealtime()}"
    private lateinit var radio: Loopback705

    private fun await(label: String, timeout: Long = 6000, ready: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!ready()) {
            radio.error.get()?.let { throw AssertionError("Simulator error", it) }
            check(SystemClock.elapsedRealtime() < end) {
                "$label: ${ServiceEventBus.liveStatus.value}, ${messages()}, PTT=${radio.ptt}, frames=${radio.frames}"
            }
            Thread.sleep(40)
        }
    }

    private fun messages() = runBlocking { db.getMessages("N0TEST") }.filter { it.text.startsWith(prefix) }

    private fun openChat(text: String? = null): MessageChatViewModel {
        val intent = Intent(context, MessageActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("call", "N0TEST")
        val activity = instrumentation.startActivitySync(intent) as MessageActivity
        chatActivity = activity
        lateinit var model: MessageChatViewModel
        instrumentation.runOnMainSync {
            model = ViewModelProvider(activity, activity.defaultViewModelProviderFactory)[MessageChatViewModel::class.java]
            // Keep the task's launch intent free of send commands when Android restores it from Recents.
            if (text != null) activity.sendMessage("$prefix$text")
        }
        return model
    }

    private fun transmitted(text: String, attempt: Int = 1, timeout: Long = 6500): MessageItem {
        await("$text PTT and audio", timeout) { radio.ptt.size >= 2 && radio.frames.isNotEmpty() }
        assertEquals(true, radio.ptt.remove())
        assertEquals(false, radio.ptt.remove())
        val row = messages().single { it.text == "$prefix$text" }
        assertEquals(attempt, row.retryCnt)
        assertEquals(":N0TEST   :${row.text}{${row.msgId}}", radio.frames.remove())
        return row
    }

    private fun acknowledge(model: MessageChatViewModel, row: MessageItem) {
        await("chat waiting for ACK") {
            model.uiState.value.messages.any { it.id == row.id && it.retryCnt == row.retryCnt && it.type == MessageType.TYPE_OUT_NEW }
        }
        radio.acknowledge(checkNotNull(row.msgId))
        await("ack in database and chat") {
            messages().any { it.id == row.id && it.type == MessageType.TYPE_OUT_ACKED } &&
                model.uiState.value.messages.any { it.id == row.id && it.type == MessageType.TYPE_OUT_ACKED }
        }
    }

    @Test
    fun storedMessageSendsOnFirstConnection() = withRadio(beforeStart = {
        runBlocking { db.enqueue("N0TEST", "${prefix}stored") }
    }) {
        // Wait for the actual frame before opening the chat: no interaction should be necessary.
        val row = transmitted("stored")
        acknowledge(openChat(), row)
        val changed = runBlocking {
            store.database().messages().advance(
                row.id, row.ts, row.retryCnt, MessageType.TYPE_OUT_ABORTED, row.ts, row.retryCnt,
            )
        }
        assertEquals(0, changed)
        assertEquals(MessageType.TYPE_OUT_ACKED, messages().single().type)
    }

    @Test
    fun rapidMessagesUseSeparateTransmissionsAndAcks() = withRadio {
        val chat = openChat("first")
        await("first queued") { messages().any { it.text == "${prefix}first" } }
        instrumentation.runOnMainSync { checkNotNull(chatActivity).sendMessage("${prefix}second") }
        val first = transmitted("first")
        val second = transmitted("second")
        assertTrue(first.msgId != second.msgId)
        acknowledge(chat, first)
        assertEquals(MessageType.TYPE_OUT_NEW, messages().single { it.id == second.id }.type)
        acknowledge(chat, second)
    }

    @Test
    fun pendingDuringReconnectSendsOnLinkUp() = withRadio {
        radio.disconnect()
        await("link down") { AprsService.link_error != 0 }
        val chat = openChat("reconnect")
        await("queued while disconnected") { messages().isNotEmpty() }
        assertEquals(0, messages().single().retryCnt)
        await("link up", 15000) { AprsService.link_error == 0 }
        acknowledge(chat, transmitted("reconnect"))
    }

    @Test
    fun unsupportedTextDoesNotCountAsSent() = withRadio {
        val chat = openChat("中文")
        await("local error") {
            chat.uiState.value.messages.any { it.text == "${prefix}中文" && it.type == MessageType.TYPE_OUT_UNSUPPORTED_TEXT }
        }
        assertEquals(0, messages().single().retryCnt)
        assertTrue(radio.ptt.isEmpty())
    }

    @Test
    fun missingAckRetriesAfterThirtySeconds() = withRadio {
        val chat = openChat("retry")
        val first = transmitted("retry")
        val second = transmitted("retry", 2, 36000)
        assertTrue(second.ts - first.ts >= 30_000L)
        acknowledge(chat, second)
    }

    private fun withRadio(beforeStart: () -> Unit = {}, runTest: () -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("simulated705") == "true")
        check(context.packageName.endsWith(".maintenance"))
        check(!AprsService.running)
        check(runBlocking { db.pending(7).isEmpty() }) { "Use an isolated empty outbox" }
        val prefs = PrefsWrapper(context).prefs
        val settings = mapOf(
            "callsign" to "N0CALL", "ssid" to "10", "proto" to "ic705", "loc_source" to "manual",
            "ic705.address" to "127.0.0.1", "ic705.username" to "fixture", "ic705.password" to "fixture",
            "ic705.model" to "IC-705", "ic705.civ_address" to "", "digi_path" to "WIDE1-1",
            "periodicposition" to false, "firstrun" to false, "service_running" to false,
        )
        val original = prefs.all
        val service = AprsService.intent(context, AprsService.SERVICE)
        Loopback705().use { peer ->
            radio = peer
            val changes = settings + ("ic705.control_port" to radio.port.toString())
            fun configure(values: Map<String, *>) {
                val editor = prefs.edit()
                for (key in changes.keys) when (val value = values[key]) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    null -> editor.remove(key)
                    else -> error("Unexpected preference type: $key")
                }
                check(editor.commit())
            }
            try {
                configure(changes)
                beforeStart()
                context.startForegroundService(service)
                await("radio ready", 16000) { prefs.getBoolean("service_running", false) }
                runTest()
                radio.error.get()?.let { throw AssertionError("Simulator error", it) }
            } finally {
                context.stopService(service)
                instrumentation.runOnMainSync { chatActivity?.finishAndRemoveTask() }
                try {
                    await("service stopped") { !AprsService.running }
                    messages().forEach { runBlocking { db.deleteMessage(it.id) } }
                } finally {
                    configure(original)
                }
            }
        }
    }
}
