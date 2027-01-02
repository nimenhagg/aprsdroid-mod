package org.aprsdroid.app.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import org.aprsdroid.app.model.ConversationItem
import org.aprsdroid.app.model.LogPostItem
import org.aprsdroid.app.model.MessageItem

private const val POST = """SELECT _id AS id, IFNULL(ts,0) AS ts,
    IFNULL(datetime(ts/1000,'unixepoch','localtime'),'') AS tss, IFNULL(type,0) AS type,
    status, IFNULL(message,'') AS message FROM posts """

@Dao
interface PostDao {
    @Insert suspend fun insert(row: PostRow)
    @Insert suspend fun insertAll(rows: List<PostRow>)

    @Query(POST + "ORDER BY _id DESC LIMIT :count")
    suspend fun recent(count: Int): List<LogPostItem>

    @Query(POST + "WHERE call=:call ORDER BY _id DESC LIMIT :count")
    suspend fun byCall(call: String, count: Int): List<LogPostItem>

    @Query(POST + """WHERE call IS NULL AND (message LIKE :prefix OR message LIKE :obj OR message LIKE :item)
        ORDER BY _id DESC LIMIT :count""")
    suspend fun legacy(prefix: String, obj: String, item: String, count: Int): List<LogPostItem>

    // Both disjoint branches share a SQLite snapshot. Fetch only the winning rows' payloads.
    @Query(POST + """WHERE _id IN (
        SELECT _id FROM (SELECT _id FROM posts WHERE call=:call ORDER BY _id DESC LIMIT :count)
        UNION ALL
        SELECT _id FROM (SELECT _id FROM posts WHERE call IS NULL AND
            (message LIKE :prefix OR message LIKE :obj OR message LIKE :item) ORDER BY _id DESC LIMIT :count)
        ORDER BY _id DESC LIMIT :count
    ) ORDER BY _id DESC""")
    suspend fun detail(call: String, prefix: String, obj: String, item: String, count: Int): List<LogPostItem>

    @Query("SELECT MAX(_id) FROM posts")
    suspend fun lastId(): Long?

    @Query(POST + """WHERE _id >= COALESCE(:after + 1, -9223372036854775808) AND _id <= :through AND type IN (0,3,4)
        AND (:prefix IS NULL OR message LIKE :prefix) ORDER BY _id LIMIT 500""")
    suspend fun export(after: Long?, through: Long, prefix: String?): List<LogPostItem>

    @Query("DELETE FROM posts WHERE ts < :before")
    suspend fun trim(before: Long)
}

@Dao
interface StationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun replace(row: StationRow): Long

    @Query("SELECT * FROM stations WHERE call LIKE :call ORDER BY _id DESC LIMIT 1")
    suspend fun location(call: String): StationRow?

    @Query("SELECT * FROM stations WHERE call=:call LIMIT 1")
    suspend fun exact(call: String): StationRow?

    @Query("SELECT * FROM stations ORDER BY ts DESC, _id DESC LIMIT 1")
    suspend fun latest(): StationRow?

    @Query("""SELECT * FROM stations WHERE call=:bare OR call LIKE :pattern
        OR origin=:bare OR origin LIKE :pattern ORDER BY _id""")
    suspend fun ssids(bare: String, pattern: String): List<StationRow>

    @Query("""SELECT * FROM stations WHERE (ts > :since OR call=:myCall)
        AND (:search='' OR instr(lower(call),lower(:search))>0 OR instr(lower(comment),lower(:search))>0)
        ORDER BY (lat - :lat)*(lat - :lat) + (lon - :lon)*(lon - :lon)*:correction/100, _id LIMIT :count""")
    suspend fun nearby(myCall: String, lat: Int, lon: Int, correction: Int, since: Long, search: String, count: Int): List<StationRow>

    @Query("""SELECT * FROM stations WHERE ((:objects OR origin IS NULL) AND ts > :since)
        OR call=:target ORDER BY call""")
    suspend fun map(objects: Boolean, since: Long, target: String): List<StationRow>

    @Query("DELETE FROM stations WHERE ts < :before")
    suspend fun trim(before: Long)
}

@Dao
interface PositionDao {
    @Insert suspend fun insert(row: PositionRow)
    @Query("DELETE FROM positions WHERE ts < :before")
    suspend fun trim(before: Long)
}

data class OutboundNumber(val msgid: String?, val type: Int)

private const val CHAT = """SELECT _id AS id, IFNULL(call,'') AS call, IFNULL(type,0) AS type,
    IFNULL(text,'') AS text, IFNULL(ts,0) AS ts, IFNULL(datetime(ts/1000,'unixepoch','localtime'),'') AS tss,
    IFNULL(retrycnt,0) AS retryCnt, msgid AS msgId FROM messages WHERE peer_key=:peer ORDER BY _id ASC"""
private const val THREADS = """SELECT _id AS id, IFNULL(peer_key,'') AS call, IFNULL(text,'') AS lastMessage,
    IFNULL(ts,0) AS ts FROM messages WHERE _id IN (SELECT MAX(_id) FROM messages GROUP BY peer_key)
    ORDER BY _id DESC"""

@Dao
interface MessageDao {
    @Insert suspend fun insert(row: MessageRow): Long
    @Query(CHAT) suspend fun chat(peer: String): List<MessageItem>
    @Query(CHAT) fun observeChat(peer: String): Flow<List<MessageItem>>
    @Query(THREADS) suspend fun conversations(): List<ConversationItem>
    @Query(THREADS) fun observeConversations(): Flow<List<ConversationItem>>

    @Query("""SELECT EXISTS(SELECT 1 FROM messages WHERE peer_key=:peer AND type=1
        AND msgid=:number AND text=:body AND ts>=:since)""")
    suspend fun duplicate(peer: String, number: String, body: String, since: Long): Boolean

    @Query("SELECT msgid,type FROM messages WHERE peer_key=:peer AND type!=1 ORDER BY _id DESC")
    suspend fun numbers(peer: String): List<OutboundNumber>

    @Query("""SELECT * FROM messages WHERE type=2 AND retrycnt<=:limit AND peer_key IS NOT NULL
        AND peer_key!='' AND ts IS NOT NULL AND text IS NOT NULL ORDER BY _id""")
    suspend fun pending(limit: Int): List<MessageRow>

    @Query("UPDATE messages SET type=:state WHERE type=2 AND peer_key=:peer AND msgid=:number")
    suspend fun acknowledge(peer: String, number: String, state: Int): Int

    @Query("""UPDATE messages SET type=:state, ts=:newTs, retrycnt=:newCount
        WHERE _id=:id AND type=2 AND ts=:ts AND retrycnt=:count""")
    suspend fun advance(id: Long, ts: Long, count: Int, state: Int, newTs: Long, newCount: Int): Int

    @Query("UPDATE messages SET type=2, retrycnt=0, ts=:now WHERE _id=:id AND type BETWEEN 2 AND 7")
    suspend fun retry(id: Long, now: Long): Int

    @Query("UPDATE messages SET type=5 WHERE _id=:id AND type=2")
    suspend fun cancel(id: Long): Int

    @Query("DELETE FROM messages WHERE _id=:id") suspend fun delete(id: Long)
    @Query("DELETE FROM messages WHERE peer_key=:peer") suspend fun deleteChat(peer: String)
    @Query("DELETE FROM messages") suspend fun deleteAll()
}
