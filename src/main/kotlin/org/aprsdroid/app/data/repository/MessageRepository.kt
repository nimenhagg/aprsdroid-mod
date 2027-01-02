package org.aprsdroid.app.data.repository

import androidx.room3.withWriteTransaction
import org.aprsdroid.app.AprsPacket.normalizeMessageCallsign
import org.aprsdroid.app.aprs.AprsCharsetDecoder
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.local.MessageRow
import org.aprsdroid.app.model.ConversationItem
import org.aprsdroid.app.model.MessageItem
import org.aprsdroid.app.model.MessageType
import org.aprsdroid.app.nextReplyAckMessageId

interface MessageSource {
    suspend fun getConversations(): List<ConversationItem>
    suspend fun getMessages(call: String): List<MessageItem>
    suspend fun deleteMessage(id: Long)
    suspend fun deleteMessages(call: String)
    suspend fun deleteAllMessages()
    suspend fun retry(id: Long): Int
    suspend fun cancel(id: Long): Int
}

class MessageRepository(private val store: DatabaseStore) : MessageSource {
    private suspend fun dao() = store.database().messages()

    override suspend fun getConversations() = dao().conversations()
    override suspend fun getMessages(call: String) = dao().chat(normalizeMessageCallsign(call))
    override suspend fun deleteMessage(id: Long) = dao().delete(id)
    override suspend fun deleteMessages(call: String) = dao().deleteChat(normalizeMessageCallsign(call))
    override suspend fun deleteAllMessages() = dao().deleteAll()
    override suspend fun retry(id: Long) = dao().retry(id, System.currentTimeMillis())
    override suspend fun cancel(id: Long) = dao().cancel(id)

    suspend fun receive(ts: Long, call: String, number: String, text: String?): Boolean {
        val body = AprsCharsetDecoder.repairNullable(text).orEmpty()
        val peer = normalizeMessageCallsign(call)
        val db = store.database()
        return db.withWriteTransaction {
            val messages = db.messages()
            if (number.isNotEmpty() && messages.duplicate(peer, number, body, ts - 3_600_000L)) {
                return@withWriteTransaction false
            }
            messages.insert(MessageRow(
                ts = ts, retryCnt = 0, call = call, msgId = number,
                type = MessageType.TYPE_INCOMING, text = body, peerKey = peer,
            ))
            true
        }
    }

    suspend fun enqueue(call: String, text: String): Long {
        val peer = normalizeMessageCallsign(call)
        val db = store.database()
        return db.withWriteTransaction {
            val messages = db.messages()
            var previous: Int? = null
            val pending = mutableSetOf<Int>()
            for (row in messages.numbers(peer)) {
                val number = row.msgid?.substringBefore('}')?.toIntOrNull() ?: continue
                if (previous == null) previous = number
                if (row.type == MessageType.TYPE_OUT_NEW && number in 1..99) pending += number
            }
            messages.insert(MessageRow(
                ts = System.currentTimeMillis(), retryCnt = 0, call = call,
                msgId = nextReplyAckMessageId(previous, pending).toString(),
                type = MessageType.TYPE_OUT_NEW, text = text, peerKey = peer,
            ))
        }
    }

    suspend fun acknowledge(call: String, number: String, state: Int): Int {
        require(state == MessageType.TYPE_OUT_ACKED || state == MessageType.TYPE_OUT_REJECTED)
        return dao().acknowledge(normalizeMessageCallsign(call), number, state)
    }

    suspend fun pending(limit: Int) = dao().pending(limit)

    suspend fun advance(
        row: MessageRow,
        state: Int,
        sentAt: Long = requireNotNull(row.ts),
        retries: Int = requireNotNull(row.retryCnt),
    ) = dao().advance(row.id, requireNotNull(row.ts), requireNotNull(row.retryCnt), state, sentAt, retries)
}
