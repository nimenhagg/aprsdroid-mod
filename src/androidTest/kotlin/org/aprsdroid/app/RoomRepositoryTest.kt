package org.aprsdroid.app

import android.util.Log
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.StringWriter
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.aprsdroid.app.data.local.AprsDatabase
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.local.PositionRow
import org.aprsdroid.app.data.local.PostRow
import org.aprsdroid.app.data.local.StationRow
import org.aprsdroid.app.data.repository.LogRepository
import org.aprsdroid.app.data.repository.MessageRepository
import org.aprsdroid.app.data.repository.StationRepository
import org.aprsdroid.app.model.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RoomContract
@RunWith(AndroidJUnit4::class)
class RoomRepositoryTest {
    private fun isolated(test: suspend (DatabaseStore, AprsDatabase) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "room-" + UUID.randomUUID() + ".db"
        try {
            val store = DatabaseStore(context, name)
            val db = store.open().getOrThrow()
            try {
                test(store, db)
            } finally {
                db.close()
            }
        } finally {
            context.removeFixture(name)
        }
    }

    @Test fun notificationOpensTheAddressedConversation() = isolated { store, _ ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val messages = MessageRepository(store)
        messages.receive(1, "N0TEST", "01", "direct")
        messages.receive(2, "N0TEST-7", "02", "separate")
        val stack = ServiceNotifier.instance.messageIntents(context, "N0TEST-0")
        assertEquals(listOf(HubActivity::class.java.name, MessageActivity::class.java.name),
            stack.map { it.component?.className })
        assertEquals(org.aprsdroid.app.ui.navigation.MainRoutes.MESSAGES,
            stack.first().getStringExtra(HubActivity.EXTRA_START_DESTINATION))
        assertEquals("direct", messages.getMessages(requireNotNull(stack.last().dataString)).single().text)
    }

    @Test fun simultaneousRxRetainsOneNumberedMessageAndAllUnnumberedMessages() = isolated { store, _ ->
        val messages = MessageRepository(store)
        val results = coroutineScope {
            listOf("n0test-0", "N0TEST").map {
                async(Dispatchers.IO) { messages.receive(1, it, "01", "中文") }
            }.awaitAll()
        }
        assertEquals(1, results.count { it })
        assertFalse(messages.receive(3_600_001, "N0TEST", "01", "中文"))
        assertTrue(messages.receive(3_600_002, "N0TEST", "01", "中文"))
        assertTrue(messages.receive(3_600_002, "N0TEST", "01", "other"))
        assertTrue(messages.receive(3_600_002, "N0TEST-7", "01", "other"))
        repeat(2) { assertTrue(messages.receive(4, "N0TEST-0", "", "repeat")) }
        assertEquals(5, messages.getMessages("N0TEST").size)
        assertEquals(listOf("N0TEST", "N0TEST-7"), messages.getConversations().map { it.call })
        messages.deleteMessages("n0test-0")
        assertEquals(1, messages.getMessages("N0TEST-7").size)
        assertTrue(messages.getMessages("N0TEST").isEmpty())
    }

    @Test fun duplicatesStillEchoTheWireNumberAndReplyToQueries() = isolated { store, _ ->
        val messages = MessageRepository(store)
        val parsed = AprsMessageParser.reparseIncoming(net.ab0oo.aprs.parser.MessagePacket("N0CALL", "?PING?", "01}AB"))
        val acks = mutableListOf<String>()
        val replies = mutableListOf<String>()
        var notified = 0
        repeat(2) {
            receiveAddressedMessage(parsed, {
                if (messages.receive(1, "peer-0", parsed.packet.messageNumber, parsed.packet.messageBody)) notified++
            }, { acks.add(it) }, { replies.add(it) })
        }
        assertEquals(1, notified)
        assertEquals("peer-0", messages.getMessages("PEER").single().call)
        assertEquals(listOf("01}AB", "01}AB"), acks)
        assertEquals(listOf("?PING?", "?PING?"), replies)
    }

    @Test fun atomicEnqueueWraparoundAndStaleScans() = isolated { store, _ ->
        val messages = MessageRepository(store)
        coroutineScope {
            (1..20).map { index ->
                async(Dispatchers.IO) { messages.enqueue(if (index % 2 == 0) "test-0" else "TEST", "m$index") }
            }.awaitAll()
        }
        repeat(79) { messages.enqueue("test", "extra") }
        val rows = messages.pending(7)
        assertEquals((1..99).map { it.toString() }, rows.map { it.msgId })
        assertTrue(runCatching { messages.enqueue("test", "overflow") }.exceptionOrNull() is IllegalStateException)
        assertEquals(1, messages.acknowledge("test-0", "1", MessageType.TYPE_OUT_ACKED))
        assertEquals(0, messages.advance(rows[0], MessageType.TYPE_OUT_NEW, 111, 1))
        assertEquals(1, messages.acknowledge("test", "2", MessageType.TYPE_OUT_REJECTED))
        assertEquals(0, messages.advance(rows[1], MessageType.TYPE_OUT_ABORTED))
        assertEquals(0, messages.acknowledge("test", "2", MessageType.TYPE_OUT_ACKED))
        assertEquals(1, messages.cancel(rows[2].id))
        assertEquals(0, messages.advance(rows[2], MessageType.TYPE_OUT_NEW, 0, 5))
        assertEquals(1, messages.advance(rows[3], MessageType.TYPE_OUT_NEW, 100, 1))
        val stale = messages.pending(7).first()
        assertEquals(1, messages.retry(stale.id))
        assertEquals(0, messages.advance(stale, MessageType.TYPE_OUT_FAILED))
        messages.enqueue("test", "wrap")
        assertEquals("1", messages.pending(7).last().msgId)
        val chat = messages.getMessages("test")
        assertEquals(rows.map { it.id }, chat.dropLast(1).map { it.id })
        assertEquals(listOf(3, 4, 5, 2), chat.take(4).map { it.type })
        assertEquals(0, chat[3].retryCnt)
    }

    @Test fun nearbyFiltersBeforeLimitAndDetailsMergeLegacyRows() = isolated { store, db ->
        val stations = StationRepository(store)
        val now = System.currentTimeMillis()
        db.withWriteTransaction {
            repeat(301) {
                db.stations().replace(StationRow(ts = now, call = "T$it", lat = 1, lon = it))
            }
            db.stations().replace(StationRow(ts = 0, call = "OWN", lat = 0, lon = 0))
            db.stations().replace(StationRow(ts = now, call = "TEST-1", lat = 3, lon = 2000, comment = "%_'中文"))
            db.stations().replace(StationRow(ts = now, call = "OBJECT", lat = 2, lon = 8, origin = "TEST-1"))
            for ((call, text) in listOf("test-1" to "first", null to "TEST-1>old", null to "A:;TEST-1*",
                null to "A:) TEST-1", "TEST-1" to "last", "unrelated" to "TEST-1>ignored")) {
                db.posts().insert(PostRow(ts = now, type = 0, status = null, message = text, call = call))
            }
        }
        val hub = stations.getHubData("OWN", 60_000, 1, searchQuery = "%_'")
        assertEquals("TEST-1", hub.stations.single().call)
        assertEquals("OWN", stations.getHubData("OWN", 60_000, 1).stations.single().call)
        val detail = stations.getStationDetails("TEST-1", "OWN", 4)
        assertEquals(listOf("last", "A:) TEST-1", "A:;TEST-1*", "TEST-1>old"), detail.postList.map { it.message })
        assertEquals(listOf("TEST-1", "OBJECT"), detail.ssidList.map { it.call })
        assertFalse(db.stations().map(false, 1, "").any { it.call == "OBJECT" || it.call == "OWN" })
        assertTrue(db.stations().map(false, now + 1, "OBJECT").single().call == "OBJECT")
        assertTrue(db.stations().map(true, 1, "OWN").any { it.call == "OWN" })
    }

    @Test fun pagedExportAndIndependentRetention() = isolated { store, db ->
        val logs = LogRepository(store)
        val messages = MessageRepository(store)
        messages.enqueue("TEST", "keep")
        val now = System.currentTimeMillis()
        db.withWriteTransaction {
            repeat(1001) {
                db.posts().insert(PostRow(ts = 1, type = if (it % 2 == 0) 3 else 4,
                    status = null, message = "A>raw$it", call = null))
            }
            db.posts().insert(PostRow(ts = 1, type = 1, status = null, message = "A>ignore", call = "A"))
            db.posts().insert(PostRow(ts = now, type = 0, status = null, message = "B>raw", call = "A"))
            db.positions().insert(PositionRow(ts = 1, call = "A", lat = 0, lon = 0))
            db.stations().replace(StationRow(ts = 1, call = "A", lat = 0, lon = 0))
        }
        val writer = object : StringWriter() {
            override fun write(str: String) {
                if (buffer.isEmpty()) runBlocking {
                    db.posts().insert(PostRow(ts = 1, type = 3, status = null, message = "A>late", call = "A"))
                }
                super.write(str)
            }
        }
        assertTrue(logs.export("A", writer))
        val lines = writer.toString().trimEnd().lines()
        assertEquals(1001, lines.size)
        assertTrue(lines.first().endsWith("\tRX\tA>raw0"))
        assertTrue(lines[999].endsWith("\tTX\tA>raw999"))
        assertTrue(lines.last().endsWith("\tRX\tA>raw1000"))
        logs.trim()
        assertEquals("B>raw", logs.getLogs().single().message)
        assertEquals("0", db.scalar("SELECT count(*) FROM positions"))
        assertEquals("1", db.scalar("SELECT count(*) FROM stations"))
        logs.trim(Long.MAX_VALUE)
        assertTrue(logs.getLogs().isEmpty())
        assertEquals("0", db.scalar("SELECT count(*) FROM stations"))
        assertEquals("keep", messages.getMessages("TEST").single().text)
    }

    @Test fun queryPlans() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "plans-" + UUID.randomUUID() + ".db"
        try {
            runBlocking { DatabaseStore(context, name).open().getOrThrow().close() }
            // AndroidSQLiteDriver classifies EXPLAIN as a non-query. Inspect the closed fixture with rawQuery.
            context.openOrCreateDatabase(name, 0, null).use { conn ->
                for ((index, sql) in listOf(
                    "idx_messages_peer" to "SELECT * FROM messages WHERE peer_key='A' ORDER BY _id",
                    "idx_messages_dedup" to "SELECT 1 FROM messages WHERE peer_key='A' AND type=1 AND msgid='1' AND ts>1 AND text='hi' LIMIT 1",
                    "idx_posts_call" to "SELECT * FROM posts WHERE call='A' ORDER BY _id DESC LIMIT 300",
                    "idx_posts_call_ts" to "SELECT * FROM posts WHERE call='A' AND ts>1 ORDER BY ts DESC",
                    "idx_positions_ts" to "SELECT * FROM positions WHERE ts>1",
                    "idx_messages_peer" to "SELECT MAX(_id) FROM messages GROUP BY peer_key",
                )) {
                    val plan = conn.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { stmt ->
                        buildList { while (stmt.moveToNext()) add(stmt.getString(3)) }.joinToString()
                    }
                    Log.i("RoomPlan", plan)
                    assertTrue(plan, plan.contains(index))
                }
            }
        } finally {
            context.removeFixture(name)
        }
    }
}
