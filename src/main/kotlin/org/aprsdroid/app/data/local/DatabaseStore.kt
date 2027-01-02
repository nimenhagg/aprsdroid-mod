package org.aprsdroid.app.data.local

import android.content.Context
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.AndroidSQLiteDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** All entry points share the same open, including cold starts from a notification. */
class DatabaseStore internal constructor(private val app: Context, private val name: String) {
    companion object {
        @Volatile private var instance: DatabaseStore? = null

        fun get(context: Context): DatabaseStore = instance ?: synchronized(this) {
            instance ?: DatabaseStore(context.applicationContext, "storage.db").also { instance = it }
        }

        internal fun build(context: Context, name: String): AprsDatabase =
            Room.databaseBuilder<AprsDatabase>(context, name)
                .setDriver(AndroidSQLiteDriver())
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(*legacyMigrations { context.getDatabasePath(name).parentFile!!.usableSpace })
                .build()
    }

    internal val postsSinceTrim = java.util.concurrent.atomic.AtomicInteger()
    private val mutex = Mutex()
    @Volatile private var opened: Result<AprsDatabase>? = null

    suspend fun open(retry: Boolean = false): Result<AprsDatabase> {
        opened?.let { if (it.isSuccess || !retry) return it }
        return mutex.withLock {
            opened?.let { if (it.isSuccess || !retry) return it }
            // The first activity can be destroyed mid-upgrade. Publish the handle before cancellation.
            withContext(Dispatchers.IO + NonCancellable) {
                var handle: AprsDatabase? = null
                val result = try {
                    val db = build(app, name)
                    handle = db
                    db.posts().lastId()
                    Result.success(db)
                } catch (e: Exception) {
                    try {
                        handle?.close()
                    } catch (closeError: Exception) {
                        e.addSuppressed(closeError)
                    }
                    Result.failure(e)
                }
                opened = result
                result
            }
        }
    }

    suspend fun database(): AprsDatabase = open().getOrElse {
        // Entry points report the error and offer retry. Cancel any pending UI actions.
        throw CancellationException("APRS database unavailable", it)
    }
}
