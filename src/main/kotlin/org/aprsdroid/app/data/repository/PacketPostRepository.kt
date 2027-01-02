package org.aprsdroid.app.data.repository

import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.CourseAndSpeedExtension
import net.ab0oo.aprs.parser.Position as AprsPosition
import androidx.room3.withWriteTransaction
import org.aprsdroid.app.PostCallResolver
import org.aprsdroid.app.aprs.AprsCharsetDecoder
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.local.PositionRow
import org.aprsdroid.app.data.local.PostRow

internal data class PacketLog(val ts: Long, val type: Int, val status: String?, val message: String, val call: String?)

internal interface PacketPostRepository {
    suspend fun addPosts(rows: List<PacketLog>) {
        for (row in rows) addPost(row.ts, row.type, row.status.orEmpty(), row.message, row.call)
    }

    suspend fun addPost(ts: Long, postType: Int, status: String, message: String, call: String? = null)

    suspend fun addPosition(
        ts: Long,
        packet: APRSPacket,
        position: AprsPosition,
        courseAndSpeed: CourseAndSpeedExtension?,
        objectName: String?,
    )
}

internal class RoomPacketPostRepository(
    private val store: DatabaseStore,
) : PacketPostRepository {
    override suspend fun addPost(ts: Long, postType: Int, status: String, message: String, call: String?) {
        addPosts(listOf(PacketLog(ts, postType, status, message, call)))
    }

    override suspend fun addPosts(rows: List<PacketLog>) {
        val db = store.database()
        db.posts().insertAll(rows.map { row ->
            val clean = AprsCharsetDecoder.repairString(row.message)
            val source = PostCallResolver.resolve(clean, row.type, row.call)
            PostRow(ts = row.ts, type = row.type, status = row.status.orEmpty(), message = clean, call = source)
        })
        val previous = store.postsSinceTrim.getAndUpdate { (it + rows.size) % 101 }
        if (previous == 0 || previous + rows.size > 101) LogRepository(store).trim()
    }

    override suspend fun addPosition(
        ts: Long,
        packet: APRSPacket,
        position: AprsPosition,
        courseAndSpeed: CourseAndSpeedExtension?,
        objectName: String?,
    ) {
        val row = stationSnapshot(ts, packet, position, courseAndSpeed, objectName)
        val db = store.database()
        db.withWriteTransaction {
            db.positions().insert(PositionRow(ts = ts, call = row.call, lat = row.lat, lon = row.lon))
            db.stations().replace(row)
        }
    }
}
