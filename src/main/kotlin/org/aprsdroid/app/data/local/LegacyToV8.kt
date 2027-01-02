package org.aprsdroid.app.data.local

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import java.io.IOException
import java.util.Locale

internal class MigrationSpaceException : IOException("Insufficient storage to upgrade APRS history")

/** Room owns the transaction and the version write. Never open a second connection here. */
internal class LegacyToV8(from: Int, private val available: () -> Long) : Migration(from, 8) {
    override suspend fun migrate(connection: SQLiteConnection) {
        Upgrade(connection, startVersion).run(available())
    }
}

internal fun legacyMigrations(available: () -> Long) =
    (1..7).map { LegacyToV8(it, available) }.toTypedArray()

private const val TRACK = "_id,ts,call,lat,lon"
private const val META = "speed,course,alt,symbol,comment,origin,qrg"
private const val MESSAGE = "_id,ts,retrycnt,call,msgid,type,text"
private const val POST = "_id,ts,type,status,message"
private const val SNAPSHOT = "ts,call,lat,lon,$META"
private const val BATCH = 500

private class Upgrade(private val db: SQLiteConnection, private val version: Int) {
    private data class Source(
        val name: String,
        val dest: String,
        val fields: String,
        val count: Long,
        val highWater: Long,
    )

    private fun long(sql: String) = db.prepare(sql).use {
        check(it.step())
        it.getLong(0)
    }

    private fun strings(sql: String, col: Int = 0) = db.prepare(sql).use {
        buildList { while (it.step()) add(it.getText(col)) }
    }

    private fun sources(): List<Source> {
        val fields = linkedMapOf("posts" to if (version < 6) POST else "$POST,call")
        if (version < 3) {
            fields["position"] = "$TRACK,$META"
        } else {
            fields["positions"] = TRACK
            // v3 -> v4 added indexes only. The missing flags column was repaired in v7.
            val flags = version >= 7 || (version in 4..6 && "flags" in strings("PRAGMA table_info(stations)", 1))
            fields["stations"] = "$TRACK,$META" + (if (flags) ",flags" else "") +
                (if (version >= 5) ",phg,rng" else "")
        }
        if (version >= 2) fields[if (version == 2) "message" else "messages"] = MESSAGE
        val tables = strings("""SELECT name FROM sqlite_master WHERE type='table'
            AND name NOT GLOB 'sqlite_*' AND name!='android_metadata'""")
        check(tables.toSet() == fields.keys) { "Unexpected v$version tables" }
        check(long("SELECT count(*) FROM sqlite_master WHERE type IN ('trigger','view')") == 0L)
        val indexes = strings("SELECT name FROM sqlite_master WHERE type='index' AND sql IS NOT NULL")
        val known = setOf("idx_positions_ts", "idx_stations_ts", "idx_stations_lat", "idx_stations_lon",
            "idx_posts_ts", "idx_posts_call", "idx_messages_call", "idx_messages_type")
        for (name in indexes) {
            check(name in known) { "Unknown v$version index" }
            val table = name.substringAfter("idx_").substringBefore('_')
            check(strings("SELECT tbl_name FROM sqlite_master WHERE name='$name'").single() == table)
            check(strings("PRAGMA index_info($name)", 2) == listOf(name.substringAfterLast('_')))
        }
        return fields.map { (table, columns) ->
            validateColumns(table, columns)
            val dest = when (table) {
                "position" -> "positions"
                "message" -> "messages"
                else -> table
            }
            Source(table, dest, columns, long("SELECT count(*) FROM $table"), sequence(table))
        }
    }

    private fun validateColumns(table: String, columns: String) {
        // Historic SQLite column order varies. Reject incompatible affinities before copying.
        val remaining = columns.split(',').toMutableSet()
        db.prepare("PRAGMA table_info($table)").use { stmt ->
            while (stmt.step()) {
                val field = stmt.getText(1)
                val type = stmt.getText(2).uppercase(Locale.US)
                val compatible = when (field) {
                    "_id" -> type == "INTEGER"
                    "ts" -> type == "LONG" || type == "INTEGER"
                    "rng" -> type == "REAL"
                    "status", "message", "call", "symbol", "comment", "origin", "qrg",
                    "phg", "msgid", "text" -> type == "TEXT"
                    else -> type == "INT" || type == "INTEGER"
                }
                check(remaining.remove(field) && compatible &&
                    stmt.getLong(5) == (if (field == "_id") 1L else 0L)) {
                    "Unexpected v$version column in $table"
                }
            }
        }
        check(remaining.isEmpty()) { "Missing v$version columns in $table" }
    }

    private fun sequence(name: String) =
        long("SELECT COALESCE(MAX(seq),0) FROM sqlite_sequence WHERE name='$name'")

    fun run(available: Long) {
        val liveBytes = (long("PRAGMA page_count") - long("PRAGMA freelist_count")) * long("PRAGMA page_size")
        // Reserve room for the second table set, new indexes, temporary sort and WAL.
        if (available < liveBytes * 3 + 8L * 1024 * 1024) throw MigrationSpaceException()
        val sources = sources()
        val pending = sources.find { it.dest == "messages" }?.let {
            long("SELECT count(*) FROM ${it.name} WHERE type=2")
        } ?: 0L
        sources.forEach { db.execSQL("ALTER TABLE ${it.name} RENAME TO old_${it.name}") }
        tablesV8.forEach { db.execSQL(it) }
        val unique = indexesV8.single { it.startsWith("CREATE UNIQUE") }
        db.execSQL(unique)
        for (src in sources) {
            val cols = if (src.name == "position") TRACK else src.fields
            db.execSQL("INSERT INTO ${src.dest} ($cols) SELECT $cols FROM old_${src.name}")
            check(long("SELECT count(*) FROM ${src.dest}") == src.count)
            // Primary-key lookups keep validation bounded, including on million-row packet logs.
            val unequal = cols.split(',').joinToString(" OR ") { "s.$it IS NOT d.$it COLLATE BINARY" }
            check(long("""SELECT EXISTS(SELECT 1 FROM old_${src.name} s
                LEFT JOIN ${src.dest} d ON d._id=s._id WHERE $unequal)""") == 0L)
            check(long("""SELECT EXISTS(SELECT 1 FROM ${src.dest} d
                LEFT JOIN old_${src.name} s ON s._id=d._id WHERE s._id IS NULL)""") == 0L)
        }
        if (version < 3) splitStations()
        if (version < 5) backfillComments()
        if (version < 6) {
            val call = """CASE WHEN type IN (0,3,4) AND instr(message,'>')>0
                THEN substr(message,1,instr(message,'>')-1) END"""
            db.execSQL("UPDATE posts SET call=$call WHERE call IS NULL AND type IN (0,3,4)")
            check(long("SELECT EXISTS(SELECT 1 FROM posts WHERE call COLLATE BINARY IS NOT ($call))") == 0L)
        }
        backfillPeers()
        check(long("SELECT count(*) FROM messages WHERE type=2") == pending)
        for (src in sources) {
            db.execSQL("DROP TABLE old_${src.name}")
            val high = maxOf(src.highWater, long("SELECT COALESCE(MAX(_id),0) FROM ${src.dest}"))
            if (high > sequence(src.dest)) {
                db.execSQL("DELETE FROM sqlite_sequence WHERE name='${src.dest}'")
                db.execSQL("INSERT INTO sqlite_sequence(name,seq) VALUES('${src.dest}',$high)")
            }
            check(sequence(src.dest) >= high)
        }
        indexesV8.filterNot { it == unique }.forEach { db.execSQL(it) }
        check(long("SELECT count(*) FROM sqlite_master WHERE name GLOB 'old_*'") == 0L)
        for (ddl in indexesV8) {
            val name = ddl.substringAfter('`').substringBefore('`')
            check(strings("SELECT sql FROM sqlite_master WHERE name='$name'").single() == ddl)
        }
        check(strings("PRAGMA index_xinfo(idx_posts_call)", 4).first() == "NOCASE")
        check(strings("PRAGMA quick_check") == listOf("ok"))
    }

    private fun splitStations() {
        db.execSQL("""INSERT OR REPLACE INTO stations ($SNAPSHOT)
            SELECT $SNAPSHOT FROM old_position WHERE call IS NOT NULL ORDER BY ts,_id""")
        check(long("SELECT count(*) FROM stations") == long("SELECT count(DISTINCT call) FROM old_position"))
        db.execSQL("CREATE INDEX old_snapshot ON old_position(call,ts,_id)")
        val unequal = SNAPSHOT.split(',').joinToString(" OR ") { "s.$it IS NOT d.$it" }
        check(long("""SELECT EXISTS(SELECT 1 FROM stations d JOIN old_position s
            ON s._id=(SELECT _id FROM old_position WHERE call=d.call ORDER BY ts DESC,_id DESC LIMIT 1)
            WHERE $unequal)""") == 0L)
    }

    private fun batches(
        table: String,
        field: String,
        verify: (SQLiteStatement, String) -> Boolean,
        write: (Long, String) -> Unit,
    ) {
        var last: Long? = null
        while (true) {
            val range = last?.let { "AND _id > $it" }.orEmpty()
            val rows = db.prepare("""SELECT _id,$field FROM $table WHERE $field IS NOT NULL
                $range ORDER BY _id LIMIT $BATCH""").use { stmt ->
                buildList { while (stmt.step()) add(stmt.getLong(0) to stmt.getText(1)) }
            }
            if (rows.isEmpty()) return
            for ((id, text) in rows) write(id, text)
            val derived = if (table == "messages") "peer_key" else "comment,phg,rng"
            db.prepare("""SELECT _id,$derived FROM $table WHERE _id BETWEEN ${rows.first().first}
                AND ${rows.last().first} ORDER BY _id""").use { stmt ->
                for ((id, raw) in rows) {
                    do {
                        check(stmt.step())
                    } while (stmt.getLong(0) < id)
                    check(stmt.getLong(0) == id && verify(stmt, raw)) { "Invalid derived value in $table" }
                }
            }
            last = rows.last().first
        }
    }

    // Frozen counterpart of AprsPacket.normalizeMessageCallsign at schema v8.
    private fun peer(value: String) = value.trim().uppercase(Locale.US).removeSuffix("-0")

    private fun backfillPeers() {
        db.prepare("UPDATE messages SET peer_key=? WHERE _id=?").use { stmt ->
            batches("messages", "call", { row, raw -> !row.isNull(1) && row.getText(1) == peer(raw) }) { id, value ->
                stmt.bindText(1, peer(value))
                stmt.bindLong(2, id)
                stmt.step()
                stmt.reset()
            }
        }
        check(long("SELECT count(*) FROM messages WHERE (call IS NULL)!=(peer_key IS NULL)") == 0L)
    }

    private fun backfillComments() {
        db.prepare("UPDATE stations SET comment=?, phg=?, rng=? WHERE _id=?").use { stmt ->
            batches("stations", "comment", { row, raw ->
                val (clean, phg, rng) = LegacyComment.parse(raw)
                (if (row.isNull(1)) null else row.getText(1)) == clean &&
                    (if (row.isNull(2)) null else row.getText(2)) == phg &&
                    (if (row.isNull(3)) null else row.getDouble(3)) == rng
            }) { id, raw ->
                val (clean, phg, rng) = LegacyComment.parse(raw)
                if (phg == null && rng == null && clean == raw) return@batches
                stmt.optional(1, clean)
                stmt.optional(2, phg)
                if (rng == null) stmt.bindNull(3) else stmt.bindDouble(3, rng)
                stmt.bindLong(4, id)
                stmt.step()
                stmt.reset()
            }
        }
    }

    private fun SQLiteStatement.optional(index: Int, value: String?) {
        if (value == null) bindNull(index) else bindText(index, value)
    }
}

// Frozen v5 parsing rules. Later packet-decoder changes must not reinterpret historic rows.
private object LegacyComment {
    fun parse(raw: String): Triple<String?, String?, Double?> {
        if (raw.isBlank()) return Triple(raw, null, null)
        return Triple(clean(raw), phg.find(raw)?.value?.takeIf { it.last() != '9' },
            rng.find(raw)?.groupValues?.get(1)?.toDoubleOrNull())
    }

    private val phg = Regex("""PHG[0-9]{4}(?!\d)""")
    private val rng = Regex("""\bRNG([0-9]{4})\b""")
    private val patterns = listOf(
        Regex("""!([wWyY])([!-~])([!-~])!"""),
        Regex("""\bPHG[0-9]{4}(?!\d)"""),
        rng,
        Regex("""(?:^|[\s/])A=(\d{6})(?!\d)"""),
        Regex("""(?:^|[\s/])\d{2,4}\.\d{3,4}MHz\b""", RegexOption.IGNORE_CASE),
        Regex("""(?:_?\d{8})?c\d{3}s\d{3}(?:g\d{3})?(?:t-?\d{2,3})?(?:r\d{3})?(?:p\d{3})?(?:P\d{3})?(?:h\d{2})?(?:b\d{5})?"""),
    )
    private val spaces = Regex("""\s+""")
    private fun clean(raw: String): String? = patterns.fold(raw) { text, pattern -> text.replace(pattern, " ") }
        .replace(spaces, " ").trim().trim('/', '-', '|', ' ').trim().takeIf { it.isNotEmpty() }
}
