package org.aprsdroid.app.model

data class StationItem(
    val id: Long,
    val call: String,
    val comment: String?,
    val qrg: String?,
    val symbol: String,
    val lat: Int,
    val lon: Int,
    val ts: Long,
    val flags: Int = 0,
    val phgRaw: String? = null,
    val rngMilesVal: Double? = null,
) {
    val isFmo: Boolean
        get() = flags and StationFlags.FLAG_FMO != 0
    val phg: org.aprsdroid.app.aprs.PhgData?
        get() = phgRaw?.let { org.aprsdroid.app.aprs.AprsPhg.decode(it) }
            ?: org.aprsdroid.app.AprsPacket.parsePhg(comment)
    val rngMiles: Double?
        get() = rngMilesVal ?: comment?.let { org.aprsdroid.app.aprs.AprsPhg.parseRngMiles(it) }
    val coverageRadiusMeters: Double?
        get() = org.aprsdroid.app.aprs.AprsPhg.estimateRangeMeters(phg, rngMiles)
    val displayComment: String?
        get() = org.aprsdroid.app.aprs.AprsCommentCleaner.clean(comment)
}

data class LogPostItem(
    val id: Long,
    val ts: Long,
    val tss: String,
    val type: Int,
    val status: String?,
    val message: String
)

data class ConversationItem(
    val id: Long,
    val call: String,
    val lastMessage: String,
    val ts: Long
)

data class MessageItem(
    val id: Long,
    val call: String,
    val type: Int,
    val text: String,
    val ts: Long,
    val tss: String,
    val retryCnt: Int,
    val msgId: String?
)

object PostType {
    const val TYPE_POST = 0
    const val TYPE_INFO = 1
    const val TYPE_ERROR = 2
    const val TYPE_INCMG = 3
    const val TYPE_TX = 4
}

object StationFlags {
    const val FLAG_MSGCAPABLE = 1
    const val FLAG_OBJECT = 2
    const val FLAG_MOVING = 4
    const val FLAG_FMO = 8
}

object MessageType {
    const val TYPE_INCOMING = 1
    const val TYPE_OUT_NEW = 2
    const val TYPE_OUT_ACKED = 3
    const val TYPE_OUT_REJECTED = 4
    const val TYPE_OUT_ABORTED = 5
    const val TYPE_OUT_UNSUPPORTED_TEXT = 6
    const val TYPE_OUT_FAILED = 7
}
