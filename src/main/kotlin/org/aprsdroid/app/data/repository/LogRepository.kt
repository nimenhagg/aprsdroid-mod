package org.aprsdroid.app.data.repository

import androidx.room3.withWriteTransaction
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.model.LogPostItem
import org.aprsdroid.app.model.PostType
import java.io.Writer

interface LogSource {
    suspend fun getLogs(limit: Int? = null): List<LogPostItem>
}

class LogRepository(private val store: DatabaseStore) : LogSource {
    override suspend fun getLogs(limit: Int?) = store.database().posts().recent(limit ?: -1)

    suspend fun trim(before: Long = System.currentTimeMillis() - 2L * 24 * 3600 * 1000) {
        val db = store.database()
        db.withWriteTransaction {
            db.posts().trim(before)
            db.positions().trim(before)
            if (before == Long.MAX_VALUE) db.stations().trim(before)
        }
    }

    suspend fun export(call: String?, writer: Writer): Boolean {
        val dao = store.database().posts()
        val upper = dao.lastId() ?: return false
        val prefix = call?.let { "$it%" }
        var after: Long? = null
        do {
            val batch = dao.export(after, upper, prefix)
            if (batch.isEmpty()) break
            for (post in batch) {
                val direction = if (post.type == PostType.TYPE_INCMG) "RX" else "TX"
                writer.write(post.tss + "\t$direction\t" + post.message + "\n")
            }
            after = batch.last().id
        } while (after != upper)
        return after != null
    }
}
