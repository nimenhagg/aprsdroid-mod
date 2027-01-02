package org.aprsdroid.app.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

@Entity(tableName = "posts", indices = [
    Index("call", name = "idx_posts_call"),
    Index("call", "ts", orders = [Index.Order.ASC, Index.Order.DESC], name = "idx_posts_call_ts"),
    Index("ts", orders = [Index.Order.DESC], name = "idx_posts_ts"),
])
data class PostRow(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "_id") val id: Long = 0,
    val ts: Long?,
    val type: Int?,
    val status: String?,
    val message: String?,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val call: String?,
)

@Entity(tableName = "stations", indices = [
    Index("call", unique = true, name = "idx_stations_call"),
    Index("lat", name = "idx_stations_lat"),
    Index("lon", name = "idx_stations_lon"),
    Index("ts", name = "idx_stations_ts"),
])
data class StationRow(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "_id") val id: Long = 0,
    val ts: Long?,
    val call: String?,
    val lat: Int?,
    val lon: Int?,
    val speed: Int? = null,
    val course: Int? = null,
    val alt: Int? = null,
    val symbol: String? = null,
    val comment: String? = null,
    val origin: String? = null,
    val qrg: String? = null,
    val flags: Int? = null,
    val phg: String? = null,
    val rng: Double? = null,
)

@Entity(tableName = "positions", indices = [Index("ts", name = "idx_positions_ts")])
data class PositionRow(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "_id") val id: Long = 0,
    val ts: Long?,
    val call: String?,
    val lat: Int?,
    val lon: Int?,
)

@Entity(tableName = "messages", indices = [
    Index("peer_key", name = "idx_messages_peer"),
    Index("peer_key", "type", "msgid", "ts", name = "idx_messages_dedup"),
    Index("type", name = "idx_messages_type"),
])
data class MessageRow(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "_id") val id: Long = 0,
    val ts: Long?,
    @ColumnInfo(name = "retrycnt") val retryCnt: Int?,
    val call: String?,
    @ColumnInfo(name = "msgid") val msgId: String?,
    val type: Int?,
    val text: String?,
    @ColumnInfo(name = "peer_key") val peerKey: String?,
)
