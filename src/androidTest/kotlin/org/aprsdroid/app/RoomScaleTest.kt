package org.aprsdroid.app

import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.local.PostRow
import org.aprsdroid.app.data.repository.StationRepository
import org.aprsdroid.app.service.ServiceEventBus
import org.aprsdroid.app.ui.viewmodel.StationViewModel
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in. Timings are observations, never assertions on shared CI hosts. */
@RunWith(AndroidJUnit4::class)
class RoomScaleTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "scale-${UUID.randomUUID()}.db"

    private fun seed(db: SQLiteDatabase) {
        StorageDatabaseUpgradeTest().createHistoricalSample(db, 7, true)
        for (table in listOf("posts", "positions", "messages", "stations")) db.execSQL("DELETE FROM $table")
        fun insert(into: String, count: Int, fields: String) {
            db.execSQL("""WITH RECURSIVE items(x) AS (VALUES(1) UNION ALL SELECT x+1 FROM items WHERE x<$count)
                INSERT INTO $into SELECT $fields FROM items""")
        }
        insert("posts (_id,ts,type,message,call)", 1000000,
            "x,x,3,'T'||(x%1000)||'>APRS:payload',CASE WHEN x%5!=0 THEN 'T'||(x%1000) END")
        insert("positions (_id,ts,call,lat,lon)", 1000000, "x,x,'T'||(x%1000),x,x")
        insert("messages (_id,ts,retrycnt,call,msgid,type,text)", 100000,
            "x,x,0,'T'||(x%1000),'01',1,'test'")
        insert("stations (_id,ts,call,lat,lon)", 1000, "x,x,'T'||(x-1),x,x")
    }

    private suspend fun measure(label: String, block: suspend () -> Unit) {
        repeat(3) { block() }
        val times = (1..20).map {
            val t = SystemClock.elapsedRealtimeNanos()
            block()
            (SystemClock.elapsedRealtimeNanos() - t) / 1000
        }.sorted()
        Log.i("RoomScale", "$label p95_us=${times[18]}")
    }

    private suspend fun writes(label: String, block: suspend (Int) -> Unit) {
        val start = SystemClock.elapsedRealtimeNanos()
        repeat(2000) { block(it) }
        Log.i("RoomScale", "$label inserts_per_s=${2000000000000L / (SystemClock.elapsedRealtimeNanos() - start)}")
    }

    /** Warm database, fresh detail ViewModel. Excludes Activity startup and drawing. */
    @Test fun stationFirstLoad() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stationTiming") == "true" && context.packageName.endsWith(".debug"))
        try {
            runBlocking(Dispatchers.IO) {
                context.openOrCreateDatabase(name, 0, null).use { db ->
                    check(db.enableWriteAheadLogging())
                    seed(db)
                }
                val store = DatabaseStore(context, name)
                val db = store.open().getOrThrow()
                try {
                    val repository = StationRepository(store)
                    val expected = repository.getStationDetails("T1", "T2")
                    assertEquals(300, expected.postList.size)
                    assertEquals("T1", expected.stationItem?.call)
                    suspend fun sample(): Long = withContext(Dispatchers.Main.immediate) {
                        val vm = StationViewModel(repository, ServiceEventBus())
                        try {
                            val start = SystemClock.elapsedRealtimeNanos()
                            vm.requestRefresh("T1", "T2")
                            val result = withTimeout(10000L) {
                                vm.uiState.first { it.stationItem != null }
                            }
                            val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                            assertEquals(expected.stationItem, result.stationItem)
                            assertEquals(expected.postList, result.postList)
                            elapsed
                        } finally {
                            vm.viewModelScope.cancel()
                        }
                    }
                    repeat(3) { sample() }
                    val times = (1..40).map { sample() }.sorted()
                    Log.i("StationTiming", "n=${times.size} median_us=${(times[19] + times[20]) / 2} " +
                        "p95_us=${times[37]} times_us=$times")
                } finally {
                    db.close()
                }
            }
        } finally {
            context.removeFixture(name)
        }
    }

    @Test fun compareV7AndV8() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("roomScale") == "true" && context.packageName.endsWith(".debug"))
        try {
            runBlocking(Dispatchers.IO) {
                context.openOrCreateDatabase(name, 0, null).use { db ->
                    check(db.enableWriteAheadLogging())
                    seed(db)
                    fun query(sql: String) = db.rawQuery(sql, null).use { rows ->
                        while (rows.moveToNext()) {
                            for (column in 0 until rows.columnCount) rows.getString(column)
                        }
                    }
                    measure("v7 chat") {
                        query("""SELECT *,datetime(ts/1000,'unixepoch','localtime') FROM messages
                            WHERE call='T1' COLLATE NOCASE OR call='T1-0' COLLATE NOCASE ORDER BY _id""")
                    }
                    measure("v7 map") { query("SELECT * FROM stations WHERE ts>0 ORDER BY call") }
                    measure("v7 detail") {
                        query("SELECT * FROM stations WHERE call LIKE 'T2' ORDER BY _id DESC LIMIT 1")
                        query("SELECT * FROM stations WHERE call='T1' OR call LIKE 'T1-%' OR origin='T1' OR origin LIKE 'T1-%'")
                        query("""SELECT *,datetime(ts/1000,'unixepoch','localtime') FROM posts WHERE call='T1' COLLATE NOCASE OR
                            (call IS NULL AND (message LIKE 'T1%' OR message LIKE '%;T1%' OR message LIKE '%) T1%'))
                            ORDER BY _id DESC LIMIT 300""")
                    }
                    measure("v7 threads") {
                        query("""SELECT * FROM messages WHERE _id IN (SELECT max(_id) FROM messages GROUP BY CASE WHEN upper(call) LIKE '%-0'
                            THEN substr(upper(call),1,length(call)-2) ELSE upper(call) END) ORDER BY _id DESC""")
                    }
                    val values = android.content.ContentValues().apply {
                        put("ts", 1L)
                        put("type", 3)
                        put("message", "A>raw")
                        put("call", "A")
                    }
                    writes("v7") { db.insertOrThrow("posts", "message", values) }
                    db.execSQL("DELETE FROM posts WHERE _id>1000000")
                }
                val file = context.getDatabasePath(name)
                val initial = file.length()
                var peak = initial
                var peakPss = 0
                val sampling = AtomicBoolean(true)
                val monitor = thread {
                    while (sampling.get()) {
                        peak = maxOf(peak, file.length() + java.io.File(file.path + "-wal").length() +
                            java.io.File(file.path + "-shm").length())
                        peakPss = maxOf(peakPss, Debug.getPss().toInt())
                        Thread.sleep(50)
                    }
                }
                val store = DatabaseStore(context, name)
                val start = SystemClock.elapsedRealtime()
                val db = try {
                    store.open().getOrThrow()
                } finally {
                    sampling.set(false)
                    monitor.join()
                }
                try {
                    Log.i("RoomScale", "ms=${SystemClock.elapsedRealtime() - start} initial=$initial peak=$peak peak_pss_kb=$peakPss")
                    assertEquals("1000000", db.scalar("SELECT count(*) FROM posts"))
                    assertEquals("1000000", db.scalar("SELECT count(*) FROM positions"))
                    assertEquals("100000", db.scalar("SELECT count(*) FROM messages"))
                    assertEquals("ok", db.scalar("PRAGMA integrity_check"))
                    val stations = StationRepository(store)
                    val reference = db.values("""SELECT _id FROM posts WHERE call='T1' COLLATE NOCASE OR
                        (call IS NULL AND (message LIKE 'T1%' OR message LIKE '%;T1%' OR message LIKE '%) T1%'))
                        ORDER BY _id DESC LIMIT 300""")
                    assertEquals(reference, stations.getStationDetails("T1", "T2").postList.map { it.id.toString() })
                    measure("v8 chat") { assertEquals(100, db.messages().chat("T1").size) }
                    measure("v8 map") { assertEquals(1000, db.stations().map(true, 0, "").size) }
                    measure("v8 detail") { assertEquals(300, stations.getStationDetails("T1", "T2").postList.size) }
                    measure("v8 legacy") { db.posts().legacy("T1%", "%;T1%", "%) T1%", 300) }
                    measure("v8 threads") { assertEquals(1000, db.messages().conversations().size) }
                    writes("v8") { db.posts().insert(PostRow(ts = 1, type = 3, status = null, message = "A>raw", call = "A")) }
                    assertEquals("1002000", db.scalar("SELECT count(*) FROM posts"))
                    val startBurst = SystemClock.elapsedRealtimeNanos()
                    (0 until 2000).chunked(64).forEach { ids ->
                        db.posts().insertAll(ids.map { PostRow(ts = 1, type = 3, status = null, message = "A>$it", call = "A") })
                    }
                    Log.i("RoomScale", "v8 burst_per_s=${2000000000000L / (SystemClock.elapsedRealtimeNanos() - startBurst)}")
                    assertEquals("1004000", db.scalar("SELECT count(*) FROM posts"))
                    assertEquals((1999 downTo 0).map { "A>$it" }, db.posts().recent(2000).map { it.message })
                } finally {
                    db.close()
                }
            }
        } finally {
            context.removeFixture(name)
        }
    }
}
