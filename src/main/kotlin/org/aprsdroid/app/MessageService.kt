package org.aprsdroid.app

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.util.Log
import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.MessagePacket
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import org.aprsdroid.app.StorageDatabase.Companion.Message
import org.aprsdroid.app.service.AprsMessageEvent
import org.aprsdroid.app.service.SendDisposition
import org.aprsdroid.app.service.ServiceEventBus

internal enum class PendingMessageAction {
    SEND,
    WAIT,
    ABORT,
}

internal fun pendingMessageAction(retryCount: Int, maxRetries: Int, delayMillis: Long): PendingMessageAction =
    when {
        delayMillis > 0 -> PendingMessageAction.WAIT
        retryCount >= maxRetries -> PendingMessageAction.ABORT
        else -> PendingMessageAction.SEND
    }

class MessageService(val s: AprsService) {

    private var scanQueued = false
    @Volatile
    private var stopped = false
    private val retryLock = Any()
    private val replyAckState = ReplyAckState()

    companion object {
        const val TAG = "APRSdroid.MsgService"
        const val NUM_OF_RETRIES = 7

        fun calculateRetryDelayMs(retrycnt: Int): Long =
            if (retrycnt == 0) 0L else 30000L * (1 shl max(min(retrycnt - 1, 6), 0))
    }

    val pendingSender = Runnable { sendPendingMessages() }

    fun createMessageNotifier() = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            sendPendingMessages()
        }
    }

    fun storeNotifyMessage(ts: Long, srccall: String, msg: MessagePacket) {
        val isNew = s.db.addMessage(ts, srccall, msg)
        if (isNew) {
            ServiceNotifier.instance.notifyMessage(s, srccall, msg.messageBody)
        }

        ServiceEventBus.postMessageEvent(
            AprsMessageEvent(
                destination = msg.targetCallsign,
                sender = srccall,
                body = msg.messageBody,
                isOutgoing = false,
                timestamp = ts,
            )
        )

    }

    fun handleMessage(ts: Long, ap: APRSPacket, parsedMsg: MessagePacket) {
        val parsed = AprsMessageParser.reparseIncoming(parsedMsg)
        val msg = parsed.packet
        val callssid = s.prefs.getCallSsid()
        if (AprsPacket.sameMessageCallsign(msg.targetCallsign, callssid)) {
            if (msg.isAck || msg.isRej) {
                val newType = if (msg.isAck) {
                    Message.TYPE_OUT_ACKED
                } else {
                    Message.TYPE_OUT_REJECTED
                }
                s.db.updateMessageAcked(ap.sourceCall, msg.messageNumber, newType)
                ServiceEventBus.postMessageEvent(
                    AprsMessageEvent(
                        destination = ap.sourceCall,
                        sender = callssid,
                        body = if (msg.isAck) "ack" else "rej",
                        isOutgoing = false,
                        timestamp = ts,
                    )
                )
            } else {
                parsed.replyAck?.let { replyAck ->
                    if (replyAck.isNotEmpty()) {
                        s.db.updateMessageAcked(
                            ap.sourceCall,
                            replyAck,
                            Message.TYPE_OUT_ACKED,
                        )
                        ServiceEventBus.postMessageEvent(
                            AprsMessageEvent(
                                destination = ap.sourceCall,
                                sender = callssid,
                                body = "ack",
                                isOutgoing = false,
                                timestamp = ts,
                            )
                        )
                    }
                }

                if (parsed.replyAckCapable && msg.messageNumber.isNotEmpty()) {
                    replyAckState.rememberIncoming(ap.sourceCall, msg.messageNumber)
                }

                storeNotifyMessage(ts, ap.sourceCall, msg)
                if (msg.messageNumber.isNotEmpty()) {
                    val ack = s.newPacket(
                        MessagePacket(ap.sourceCall, "ack", parsed.wireMessageNumber),
                    )
                    s.sendPacket(ack)
                }
                checkAndReplyAprsQuery(ap.sourceCall, msg.messageBody)
            }
        } else if (msg.targetCallsign.split("-")[0].equals(s.prefs.getCallsign(), ignoreCase = true) && !msg.isAck && !msg.isRej) {
            if (AprsPacket.sameMessageCallsign(ap.sourceCall, callssid)) return
            Log.d(TAG, "incoming message for " + msg.targetCallsign)
            storeNotifyMessage(ts, ap.sourceCall, msg)
        }
    }

    fun getRetryDelayMS(retrycnt: Int): Long = calculateRetryDelayMs(retrycnt)

    private fun scheduleNextSend(delay: Long): Unit = synchronized(retryLock) {
        if (stopped) return@synchronized
        Log.d(TAG, "scheduling TX in " + (delay + 999) / 1000 + "s")
        s.handler.removeCallbacks(pendingSender)
        s.handler.postDelayed(pendingSender, (delay + 999) / 1000 * 1000)
    }

    fun stop() = synchronized(retryLock) {
        stopped = true
        s.handler.removeCallbacks(pendingSender)
    }

    fun sendPendingMessages(): Unit = synchronized(retryLock) {
        if (stopped) return@synchronized
        s.handler.removeCallbacks(pendingSender)
        if (scanQueued) return@synchronized
        scanQueued = true
        s.packetSendCoordinator.execute {
            synchronized(retryLock) { scanQueued = false }
            try {
                scanPendingMessages()
            } catch (e: Exception) {
                if (!stopped) {
                    Log.e(TAG, "Outbox scan failed", e)
                    scheduleNextSend(calculateRetryDelayMs(1))
                }
            }
        }
    }

    private fun scanPendingMessages() {
        if (stopped) return
        var nextRun = Long.MAX_VALUE
        // A link-up event wakes the queue. During PTT/cooldown try again shortly, not at the ACK timeout.
        var blocked = AprsService.link_error != 0

        s.db.getPendingMessages(NUM_OF_RETRIES).use { c ->
            while (!stopped && c.moveToNext()) {
                val id = c.getLong(0)
                val ts = c.getLong(Message.COLUMN_TS)
                val retrycnt = c.getInt(Message.COLUMN_RETRYCNT)
                val call = c.getString(Message.COLUMN_CALL)
                val tSend = if (retrycnt == 0) 0L else ts + getRetryDelayMS(retrycnt) - System.currentTimeMillis()

                fun update(values: ContentValues) {
                    if (s.db.updatePendingMessage(id, ts, retrycnt, values) != 0) {
                        ServiceEventBus.invalidateConversation(call)
                    }
                }

                fun finish(type: Int) = update(ContentValues().apply { put(Message.TYPE, type) })

                Log.d(TAG, "pending message $id: $retrycnt/$NUM_OF_RETRIES (${tSend / 1000}s)")
                when (pendingMessageAction(retrycnt, NUM_OF_RETRIES, tSend)) {
                    PendingMessageAction.ABORT -> finish(Message.TYPE_OUT_ABORTED)
                    PendingMessageAction.SEND -> {
                        if (blocked) continue
                        val msg = try {
                            val wireMsgId = replyAckState.decorateOutgoing(call, c.getString(Message.COLUMN_MSGID))
                            s.newPacket(MessagePacket(call, c.getString(Message.COLUMN_TEXT), wireMsgId))
                        } catch (e: RuntimeException) {
                            Log.e(TAG, "Cannot build queued message $id", e)
                            finish(Message.TYPE_OUT_FAILED)
                            continue
                        }
                        if (stopped) return
                        when (s.sendQueuedMessage(msg)) {
                            SendDisposition.ACCEPTED -> {
                                update(ContentValues().apply {
                                    put(Message.RETRYCNT, retrycnt + 1)
                                    put(Message.TS, System.currentTimeMillis())
                                })
                                nextRun = min(nextRun, getRetryDelayMS(retrycnt + 1))
                            }
                            SendDisposition.BUSY -> {
                                blocked = true
                                nextRun = min(nextRun, 1_000L)
                            }
                            SendDisposition.OFFLINE -> blocked = true
                            SendDisposition.UNSUPPORTED_TEXT -> finish(Message.TYPE_OUT_UNSUPPORTED_TEXT)
                            SendDisposition.FAILED -> finish(Message.TYPE_OUT_FAILED)
                        }
                    }
                    PendingMessageAction.WAIT -> {
                        // Includes the final post-send timeout. Queue rescans must not
                        // strand retrycnt == NUM_OF_RETRIES without a wake-up.
                        nextRun = min(nextRun, tSend)
                    }
                }
            }
        }

        if (nextRun != Long.MAX_VALUE) {
            scheduleNextSend(nextRun)
        }
    }

    private fun checkAndReplyAprsQuery(targetCall: String, body: String) {
        val query = body.trim().uppercase(Locale.US)
        val replyText = when {
            query == "?VER?" || query == "?VER" -> s.prefs.getVersion()
            query == "?PING?" || query == "?PING" -> "PONG"
            query == "?APRST" || query == "?APRST?" -> "APRSdroid Mod OK"
            else -> null
        }
        if (replyText != null) {
            val replyMsg = s.newPacket(
                MessagePacket(targetCall, replyText, "")
            )
            s.sendPacket(replyMsg)
        }
    }
}
