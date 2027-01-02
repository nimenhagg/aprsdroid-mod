package org.aprsdroid.app.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.aprsdroid.app.PrefsWrapper
import org.aprsdroid.app.map.MapStation
import org.aprsdroid.app.data.local.DatabaseStore

interface MapStationSource {
    suspend fun getStations(showObjects: Boolean, targetCall: String = ""): List<MapStation>
}

class MapStationRepository(
    private val db: DatabaseStore,
    private val prefs: PrefsWrapper
) : MapStationSource {
    suspend fun rows(showObjects: Boolean, targetCall: String) =
        db.database().stations().map(showObjects, System.currentTimeMillis() - prefs.getShowAge(), targetCall)

    override suspend fun getStations(showObjects: Boolean, targetCall: String): List<MapStation> = withContext(Dispatchers.IO) {
        rows(showObjects, targetCall).mapNotNull { row ->
            val call = row.call?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            MapStation(
                call = call, symbol = row.symbol ?: "/$",
                lat = (row.lat ?: 0) / 1_000_000.0, lon = (row.lon ?: 0) / 1_000_000.0,
                comment = row.comment.orEmpty(),
            )
        }
    }
}
