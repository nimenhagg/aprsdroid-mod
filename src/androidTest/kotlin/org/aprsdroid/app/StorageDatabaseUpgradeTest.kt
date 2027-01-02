package org.aprsdroid.app

import androidx.room3.Room
import androidx.room3.migration.Migration
import androidx.room3.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.AndroidSQLiteDriver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.aprsdroid.app.data.local.AprsDatabase
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.local.LegacyToV8
import org.aprsdroid.app.data.local.MigrationSpaceException
import org.aprsdroid.app.data.local.PostRow
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class RoomContract

internal fun Context.removeFixture(name: String) {
    require(name != "storage.db" && UUID.fromString(name.substringAfter('-').removeSuffix(".db")).toString() ==
        name.substringAfter('-').removeSuffix(".db"))
    deleteDatabase(name)
    getDatabasePath("$name.lck").delete()
    java.io.File(filesDir, "$name.lck").delete()
}

@RoomContract
@RunWith(AndroidJUnit4::class)
class StorageDatabaseUpgradeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun upgradesV1() = verifyUpgrade(1)
    @Test fun upgradesV2() = verifyUpgrade(2)
    @Test fun upgradesV3BeforeFlagsWereAdded() = verifyUpgrade(3)
    @Test fun upgradesV4() = verifyUpgrade(4)
    @Test fun upgradesV4WithoutFlags() = verifyUpgrade(4, hasFlags = false)
    @Test fun upgradesV5WithoutFlags() = verifyUpgrade(5, hasFlags = false)
    @Test fun upgradesV5() = verifyUpgrade(5)
    @Test fun upgradesV7() = verifyUpgrade(7)
    @Test fun upgradesV6WithExistingFlags() = verifyUpgrade(6)
    @Test fun repairsV6PreviouslyUpgradedFromV3() = verifyUpgrade(6, hasFlags = false)

    private fun verifyUpgrade(version: Int, hasFlags: Boolean = version >= 4) {
        val name = "migration-${UUID.randomUUID()}.db"
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                createHistoricalSample(db, version, hasFlags)
            }
            verifyData(name, version, hasFlags)
            verifyData(name, version, hasFlags)
        } finally {
            context.removeFixture(name)
        }
    }

    internal fun verifyData(name: String, version: Int, hasFlags: Boolean) {
        runBlocking {
            val storage = DatabaseStore(context, name).open().getOrThrow()
            try {
                assertEquals("8", storage.scalar("PRAGMA user_version"))
                assertEquals("wal", storage.scalar("PRAGMA journal_mode"))
                assertEquals("ok", storage.scalar("PRAGMA integrity_check"))
                val station = checkNotNull(storage.stations().exact("N0TEST-7"))
                assertEquals(200L, station.ts)
                assertEquals(39900000, station.lat)
                assertEquals(116400000, station.lon)
                assertEquals("Field test", station.comment)
                assertEquals("PHG5130", station.phg)
                assertEquals(12.0, requireNotNull(station.rng), 0.0)
                if (hasFlags) assertEquals(5, station.flags) else assertNull(station.flags)
                if (version >= 3) assertEquals(13L, station.id)
                assertEquals(
                    listOf("12:100:39800000:116300000", "11:200:39900000:116400000"),
                    storage.values("SELECT _id||':'||ts||':'||lat||':'||lon FROM positions WHERE call='N0TEST-7' ORDER BY ts"),
                )
                if (version < 3) {
                    assertEquals("winner", storage.stations().exact("TIE")?.comment)
                    assertEquals("1", storage.scalar("SELECT count(*) FROM positions WHERE call IS NULL AND ts IS NULL"))
                }
                val chat = storage.messages().chat("N0TEST-7")
                assertEquals(if (version == 1) 0 else 1, chat.size)
                if (version > 1) {
                    val row = chat.single()
                    assertEquals(21L, row.id)
                    assertEquals(201L, row.ts)
                    assertEquals(2, row.retryCnt)
                    assertEquals("1A", row.msgId)
                    assertEquals("Old outbound message", row.text)
                    val others = storage.messages().chat("PEER")
                    assertEquals((1..7).toList(), others.map { it.type })
                    assertTrue(others.all { it.msgId == "01}AB" && it.text == "历史" && it.call == "peer-0" })
                    assertEquals("1", storage.scalar("SELECT count(*) FROM messages WHERE call IS NULL AND peer_key IS NULL AND text IS NULL"))
                    assertEquals(2, storage.messages().pending(7).size)
                    assertEquals("9000000000", storage.scalar("SELECT seq FROM sqlite_sequence WHERE name='messages'"))
                }
                val post = storage.posts().byCall("n0test-7", 300).single()
                assertEquals(31L, post.id)
                assertEquals("N0TEST-7>APRS:historic packet", post.message)
                assertEquals("1", storage.scalar("SELECT count(*) FROM posts WHERE _id=32 AND call IS NULL"))
                assertEquals("9000000000", storage.scalar("SELECT seq FROM sqlite_sequence WHERE name='positions'"))
                val fresh = "clean-" + UUID.randomUUID() + ".db"
                try {
                    val empty = DatabaseStore(context, fresh).open().getOrThrow()
                    try {
                        val ddl = """SELECT sql FROM sqlite_master WHERE name IN ('posts','stations','positions','messages')
                            OR name GLOB 'idx_*' ORDER BY name"""
                        assertEquals(15, empty.values(ddl).size)
                        assertEquals(empty.values(ddl), storage.values(ddl))
                    } finally {
                        empty.close()
                    }
                } finally {
                    context.removeFixture(fresh)
                }
            } finally {
                storage.close()
            }
        }
    }

    @Test fun emptyWithHighSequenceAndConcurrentFirstOpen() = runBlocking {
        val name = "empty-" + UUID.randomUUID() + ".db"
        try {
            context.openOrCreateDatabase(name, 0, null).use { db ->
                createHistoricalSample(db, 7, true)
                for (table in listOf("posts","positions","stations","messages")) {
                    db.execSQL("DELETE FROM $table")
                    db.execSQL("UPDATE sqlite_sequence SET seq=9000000000 WHERE name='$table'")
                }
            }
            val store = DatabaseStore(context, name)
            val handles = (1..10).map { async { store.open().getOrThrow() } }.awaitAll()
            val db = handles.first()
            try {
                assertTrue(handles.all { it === db })
                assertEquals("4", db.scalar("SELECT count(*) FROM sqlite_sequence WHERE seq=9000000000"))
                db.posts().insert(PostRow(ts = 1, type = 0, status = null, message = null, call = null))
                assertEquals(9000000001L, db.posts().lastId())
            } finally {
                db.close()
            }
        } finally {
            context.removeFixture(name)
        }
    }

    @Test fun futureAndUnknownStructuresRemainUntouched() = runBlocking {
        for (change in listOf("PRAGMA user_version=9", "ALTER TABLE posts ADD COLUMN unknown TEXT",
            "CREATE TABLE old_posts (z)", "CREATE UNIQUE INDEX idx_stations_call ON stations (call)", "CREATE TRIGGER custom AFTER INSERT ON posts BEGIN SELECT 1; END")) {
            val name = "unknown-" + UUID.randomUUID() + ".db"
            try {
                context.openOrCreateDatabase(name, 0, null).use {
                    createHistoricalSample(it, 7, true)
                    it.execSQL(change)
                }
                val store = DatabaseStore(context, name)
                assertTrue(store.open().isFailure)
                context.openOrCreateDatabase(name, 0, null).use {
                    assertEquals(if (change.startsWith("PRAGMA")) 9 else 7, it.version)
                    assertEquals("Old outbound message", it.compileStatement("SELECT text FROM messages WHERE _id=21").simpleQueryForString())
                    if (change.startsWith("CREATE TRIGGER")) it.execSQL("DROP TRIGGER custom")
                }
                if (change.startsWith("CREATE TRIGGER")) store.open(retry = true).getOrThrow().close()
            } finally {
                context.removeFixture(name)
            }
        }
    }

    @Test fun lowSpaceAndInjectedFailuresRollBackAndRetry() = runBlocking {
        for (stage in listOf("space", "INSERT INTO positions", "DROP TABLE old_messages", "CREATE INDEX `idx_messages_type")) {
            val name = "rollback-" + UUID.randomUUID() + ".db"
            try {
                context.openOrCreateDatabase(name, 0, null).use { createHistoricalSample(it, 7, true) }
                var reached = false
                val migration = object : Migration(7, 8) {
                    override suspend fun migrate(connection: SQLiteConnection) {
                        val proxy = object : SQLiteConnection by connection {
                            override fun prepare(sql: String): SQLiteStatement {
                                val statement = connection.prepare(sql)
                                if (!sql.startsWith(stage)) return statement
                                return object : SQLiteStatement by statement {
                                    override fun step(): Boolean {
                                        statement.step()
                                        reached = true
                                        error("injected")
                                    }
                                }
                            }
                        }
                        LegacyToV8(7) { if (stage == "space") 0L else Long.MAX_VALUE }.migrate(proxy)
                    }
                }
                val db = Room.databaseBuilder<AprsDatabase>(context, name).setDriver(AndroidSQLiteDriver())
                    .addMigrations(migration).build()
                try {
                    val failure = runCatching { db.posts().lastId() }.exceptionOrNull()
                    checkNotNull(failure)
                    if (stage == "space") {
                        assertTrue(generateSequence(failure) { it.cause }.any { it is MigrationSpaceException })
                    } else assertTrue(stage, reached)
                } finally {
                    db.close()
                }
                context.openOrCreateDatabase(name, 0, null).use {
                    assertEquals(7, it.version)
                    assertEquals(0L, it.compileStatement("SELECT count(*) FROM sqlite_master WHERE name GLOB 'old_*'").simpleQueryForLong())
                    assertEquals("1A", it.compileStatement("SELECT msgid FROM messages WHERE _id=21").simpleQueryForString())
                }
                verifyData(name, 7, true)
            } finally {
                context.removeFixture(name)
            }
        }
    }

    internal fun createHistoricalSample(db: SQLiteDatabase, version: Int, hasFlags: Boolean) {
        val postColumns = "ts LONG, type INTEGER, status TEXT, message TEXT"
        val postCall = if (version >= 6) ", call TEXT" else ""
        createTable(db, "posts", postColumns + postCall)
        db.execSQL("INSERT INTO posts (_id, ts, type, status, message) VALUES (31, 200, 0, 'rx', 'N0TEST-7>APRS:historic packet')")
        db.execSQL("INSERT INTO posts (_id, ts, type, status, message) VALUES (32, 201, 1, 'info', 'log > detail')")
        if (version >= 6) {
            db.execSQL("CREATE INDEX idx_posts_call ON posts (call)")
            db.execSQL("CREATE INDEX idx_posts_ts ON posts (ts)")
            db.execSQL("UPDATE posts SET call = 'N0TEST-7' WHERE _id = 31")
        }

        if (version >= 2) {
            val table = if (version == 2) "message" else "messages"
            createTable(db, table, "ts LONG, retrycnt INT, call TEXT, msgid TEXT, type INTEGER, text TEXT")
            db.execSQL("INSERT INTO $table VALUES (21, 201, 2, 'N0TEST-7', '1A', 2, 'Old outbound message')")
        }

        // V1 and V2 used one table for tracks and metadata. V3 split it into two tables.
        // DDL from 8dd2237^, 8dd2237, 748fcdb, fc2885d^, fc2885d and e33859f.
        val metadata = "speed INTEGER, course INTEGER, alt INTEGER, symbol TEXT, comment TEXT, origin TEXT, qrg TEXT"
        if (version <= 2) {
            createTable(db, "position", "ts LONG, call TEXT, lat INTEGER, lon INTEGER, $metadata")
            db.execSQL("INSERT INTO position (_id, ts, call, lat, lon, comment) VALUES (11, 200, 'N0TEST-7', 39900000, 116400000, 'PHG5130 RNG0012 Field test')")
            db.execSQL("INSERT INTO position (_id, ts, call, lat, lon, comment) VALUES (12, 100, 'N0TEST-7', 39800000, 116300000, 'Earlier')")
        } else {
            val flags = if (hasFlags) ", flags INTEGER" else ""
            val extra = if (version >= 5) ", phg TEXT, rng REAL" else ""
            createTable(db, "stations", "ts LONG, call TEXT UNIQUE, lat INTEGER, lon INTEGER, $metadata$flags$extra")
            createTable(db, "positions", "ts LONG, call TEXT, lat INTEGER, lon INTEGER")
            db.execSQL("INSERT INTO positions VALUES (11, 200, 'N0TEST-7', 39900000, 116400000)")
            db.execSQL("INSERT INTO positions VALUES (12, 100, 'N0TEST-7', 39800000, 116300000)")
            val comment = if (version >= 5) "Field test" else "PHG5130 RNG0012 Field test"
            db.execSQL("INSERT INTO stations (_id, ts, call, lat, lon, comment) VALUES (13, 200, 'N0TEST-7', 39900000, 116400000, ?)", arrayOf(comment))
            if (hasFlags) db.execSQL("UPDATE stations SET flags = 5")
            if (version >= 5) db.execSQL("UPDATE stations SET phg = 'PHG5130', rng = 12")
            if (version >= 4) {
                db.execSQL("CREATE INDEX idx_positions_ts ON positions (ts)")
                db.execSQL("CREATE INDEX idx_stations_ts ON stations (ts)")
                db.execSQL("CREATE INDEX idx_messages_call ON messages (call)")
                db.execSQL("CREATE INDEX idx_messages_type ON messages (type)")
            }
            if (hasFlags) {
                db.execSQL("CREATE INDEX idx_stations_lat ON stations (lat)")
                db.execSQL("CREATE INDEX idx_stations_lon ON stations (lon)")
            }
        }
        if (version < 3) {
            db.execSQL("INSERT INTO position (_id, ts, call, comment) VALUES (40, 2, 'TIE', 'earlier'),(41, 2, 'TIE', 'winner'),(42,NULL,NULL,NULL)")
        }
        val track = if (version < 3) "position" else "positions"
        db.execSQL("INSERT INTO $track (_id) VALUES (9000000000)")
        db.execSQL("DELETE FROM $track WHERE _id=9000000000")
        if (version > 1) {
            val messages = if (version == 2) "message" else "messages"
            for (state in 1..7) {
                db.execSQL("INSERT INTO $messages (ts,retrycnt,call,msgid,type,text) VALUES (777,0,'peer-0','01}AB',$state,'历史')")
            }
            db.execSQL("INSERT INTO $messages (ts,retrycnt,type) VALUES (300,0,2)")
            db.execSQL("INSERT INTO $messages (_id) VALUES (9000000000)")
            db.execSQL("DELETE FROM $messages WHERE _id=9000000000")
        }
        db.version = version
    }

    private fun createTable(db: SQLiteDatabase, name: String, columns: String) {
        db.execSQL("CREATE TABLE $name (_id INTEGER PRIMARY KEY AUTOINCREMENT, $columns)")
    }
}

internal suspend fun AprsDatabase.values(sql: String): List<String> = useReaderConnection { connection ->
    connection.usePrepared(sql) { statement ->
        buildList { while (statement.step()) add(statement.getText(0)) }
    }
}

internal suspend fun AprsDatabase.scalar(sql: String) = values(sql).single()
