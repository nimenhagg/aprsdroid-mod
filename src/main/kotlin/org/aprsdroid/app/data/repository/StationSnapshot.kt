package org.aprsdroid.app.data.repository

import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.CourseAndSpeedExtension
import net.ab0oo.aprs.parser.Position as AprsPosition
import org.aprsdroid.app.AprsPacket
import org.aprsdroid.app.aprs.AprsCharsetDecoder
import org.aprsdroid.app.aprs.AprsCommentCleaner
import org.aprsdroid.app.aprs.AprsDao
import org.aprsdroid.app.aprs.AprsPhg
import org.aprsdroid.app.data.local.StationRow
import org.aprsdroid.app.model.StationFlags

internal fun stationSnapshot(
    ts: Long,
    ap: APRSPacket,
    pos: AprsPosition,
    cse: CourseAndSpeedExtension?,
    objectName: String?,
): StationRow {
    val call = ap.sourceCall
    val rawComment = ap.aprsInformation.comment
    val cleanComment = AprsCharsetDecoder.repairNullable(rawComment)
    val dao = AprsDao.parseDao(cleanComment, isNorth = pos.latitude >= 0, isEast = pos.longitude >= 0)
    val latDeg = if (dao != null) pos.latitude + dao.deltaLatDegrees else pos.latitude
    val lonDeg = if (dao != null) pos.longitude + dao.deltaLonDegrees else pos.longitude
    val lat: Int = (latDeg * 1000000).toInt()
    val lon: Int = (lonDeg * 1000000).toInt()
    val sym = "${pos.symbolTable}${pos.symbolCode}"

    // Extract metadata before stripping from comment
    val phgData = AprsPacket.parsePhg(cleanComment)
    val rngMiles = AprsPhg.parseRng(cleanComment) ?: phgData?.let { AprsPhg.estimateRadioRangeMiles(it) }
    val qrg = AprsPacket.parseQrg(cleanComment)
    val isMicE = ap.toString().substringAfter(':', "").firstOrNull() in listOf('\'', '`')
    val strippedComment = AprsCommentCleaner.clean(cleanComment, stripMicEDeviceSuffix = isMicE)

    var flags = 0
    if (objectName != null) flags = flags or StationFlags.FLAG_OBJECT
    if (cse != null && cse.speed > 0) flags = flags or StationFlags.FLAG_MOVING
    val destination = ap.toString().substringBefore(':').substringAfter('>', "").substringBefore(',')
    if (destination.startsWith("APFMO", ignoreCase = true)) flags = flags or StationFlags.FLAG_FMO
    return StationRow(
        ts = ts, call = objectName ?: call, lat = lat, lon = lon, symbol = sym,
        origin = if (objectName != null) call else null,
        comment = strippedComment, qrg = qrg, phg = phgData?.rawCode, rng = rngMiles,
        flags = flags, speed = cse?.speed, course = cse?.course,
    )
}
