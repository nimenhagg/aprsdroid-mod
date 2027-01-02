package org.aprsdroid.app.data.repository

import androidx.room3.withReadTransaction
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.local.StationRow
import kotlin.math.PI
import kotlin.math.cos
import org.aprsdroid.app.model.LogPostItem
import org.aprsdroid.app.model.StationItem

data class HubData(
    val myLat: Int,
    val myLon: Int,
    val stations: List<StationItem>,
)

data class StationDetailsData(
    val myLat: Int,
    val myLon: Int,
    val stationItem: StationItem?,
    val ssidList: List<StationItem>,
    val postList: List<LogPostItem>,
)

interface StationDetailsSource {
    suspend fun getStationDetails(
        targetCall: String,
        myCall: String,
        postLimit: Int = 300,
    ): StationDetailsData
}

interface HubStationSource {
    suspend fun getHubData(
        myCall: String,
        maxAgeMs: Long,
        limit: Int = 300,
        includeStations: Boolean = true,
        searchQuery: String = "",
    ): HubData
}

private fun StationRow.item() = StationItem(
    id = id, call = call.orEmpty(), comment = comment, qrg = qrg, symbol = symbol ?: "/$",
    lat = lat ?: 0, lon = lon ?: 0, ts = ts ?: 0L, flags = flags ?: 0, phgRaw = phg, rngMilesVal = rng,
)

class StationRepository(private val store: DatabaseStore) : StationDetailsSource, HubStationSource {
    suspend fun location(call: String) = store.database().stations().location(call)?.item()
    suspend fun latest() = store.database().stations().latest()?.item()
    suspend fun exact(call: String) = store.database().stations().exact(call)?.item()

    override suspend fun getHubData(
        myCall: String,
        maxAgeMs: Long,
        limit: Int,
        includeStations: Boolean,
        searchQuery: String,
    ): HubData {
        val db = store.database()
        return db.withReadTransaction {
            val own = db.stations().location(myCall)
            val lat = own?.lat ?: 0
            val lon = own?.lon ?: 0
            val cosine = cos(PI * lat / 180000000.0)
            val rows = if (includeStations) db.stations().nearby(
                myCall, lat, lon, (cosine * cosine * 100).toInt(),
                System.currentTimeMillis() - maxAgeMs, searchQuery.trim(), limit,
            ) else emptyList()
            HubData(lat, lon, rows.map { it.item() })
        }
    }

    override suspend fun getStationDetails(
        targetCall: String,
        myCall: String,
        postLimit: Int,
    ): StationDetailsData {
        val db = store.database()
        return db.withReadTransaction {
            val own = db.stations().location(myCall)
            val bare = targetCall.split(Regex("[- _]+"))[0]
            val ssids = db.stations().ssids(bare, "$bare-%").map { it.item() }
            val target = ssids.find { it.call.equals(targetCall, ignoreCase = true) } ?: ssids.firstOrNull()
            val posts = db.posts().detail(targetCall, "$targetCall%", "%;$targetCall%", "%) $targetCall%", postLimit)
            StationDetailsData(own?.lat ?: 0, own?.lon ?: 0, target, ssids, posts)
        }
    }
}
