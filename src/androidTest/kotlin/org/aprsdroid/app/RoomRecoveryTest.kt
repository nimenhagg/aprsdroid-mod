package org.aprsdroid.app

import androidx.room3.Room
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.aprsdroid.app.data.local.AprsDatabase
import org.aprsdroid.app.data.local.LegacyToV8
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Driven by test_room_recovery.py. Never use the application database or kill another package. */
@RunWith(AndroidJUnit4::class)
class RoomRecoveryTest {
    @Test fun recover() {
        val args = InstrumentationRegistry.getArguments()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".debug") && args.containsKey("recoveryFixture"))
        val name = "recovery-${UUID.fromString(args.getString("recoveryFixture"))}.db"
        val file = context.getDatabasePath(name)
        val marker = File(context.filesDir, name)
        val fixtures = StorageDatabaseUpgradeTest()
        fun waitForKill() {
            marker.writeText("ready")
            CountDownLatch(1).await(120, TimeUnit.SECONDS)
            error("Host did not stop the test process")
        }
        when (args.getString("recoveryStep")) {
            "wal" -> {
                check(!file.exists())
                context.openOrCreateDatabase(name, 0, null).use {
                    check(it.enableWriteAheadLogging())
                    fixtures.createHistoricalSample(it, 7, true)
                    check(File(file.path + "-wal").length() > 32)
                    waitForKill()
                }
            }
            "copy" -> {
                check(!file.exists())
                context.openOrCreateDatabase(name, 0, null).use { fixtures.createHistoricalSample(it, 7, true) }
                val migration = object : Migration(7, 8) {
                    override suspend fun migrate(connection: SQLiteConnection) {
                        val proxy = object : SQLiteConnection by connection {
                            override fun prepare(sql: String): SQLiteStatement {
                                val stmt = connection.prepare(sql)
                                if (!sql.startsWith("INSERT INTO positions")) return stmt
                                return object : SQLiteStatement by stmt {
                                    override fun step(): Boolean {
                                        stmt.step()
                                        waitForKill()
                                        error("Unreachable")
                                    }
                                }
                            }
                        }
                        LegacyToV8(7) { Long.MAX_VALUE }.migrate(proxy)
                    }
                }
                val db = Room.databaseBuilder<AprsDatabase>(context, name).setDriver(AndroidSQLiteDriver())
                    .addMigrations(migration).build()
                try {
                    runBlocking { db.posts().lastId() }
                } finally {
                    db.close()
                }
            }
            "verify" -> {
                check(file.exists() && marker.exists())
                try {
                    context.openOrCreateDatabase(name, 0, null).use {
                        assertEquals(7, it.version)
                        assertEquals("ok", it.compileStatement("PRAGMA integrity_check").simpleQueryForString())
                    }
                    fixtures.verifyData(name, 7, true)
                    fixtures.verifyData(name, 7, true)
                } finally {
                    context.removeFixture(name)
                    marker.delete()
                }
            }
            else -> error("Unknown recovery step")
        }
    }
}
