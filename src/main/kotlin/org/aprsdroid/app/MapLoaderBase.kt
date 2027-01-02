package org.aprsdroid.app

import org.aprsdroid.app.data.repository.MapStationRepository
import org.aprsdroid.app.data.repository.StationRepository
import org.aprsdroid.app.data.local.DatabaseStore
import android.graphics.Point
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.util.ArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aprsdroid.app.service.ServiceEventBus

open class Station(
    val call: String,
    val origin: String?,
    val symbol: String?,
    val lat: Double,
    val lon: Double,
    val qrg: String?,
    val comment: String?,
    val speed: Int,
    val course: Int,
    val movelog: List<Point>?
)

abstract class MapLoaderBase(
    protected val eventBus: ServiceEventBus
) : MapMenuHelper() {

    val db: DatabaseStore by lazy { DatabaseStore.get(this) }
    private var packetCollector: Job? = null

    override fun onDestroy() {
        packetCollector?.cancel()
        super.onDestroy()
    }

    open fun newStation(
        call: String, origin: String?, symbol: String?,
        lat: Double, lon: Double,
        qrg: String?, comment: String?, speed: Int, course: Int,
        movelog: List<Point>?
    ): Station {
        return Station(call, origin, symbol, lat, lon, qrg, comment, speed, course, movelog)
    }

    abstract fun onStationUpdate(sl: ArrayList<Station>)

    fun startLoading() {
        packetCollector?.cancel()
        packetCollector = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                eventBus.packetVersion.collect {
                    loadCurrentStations()
                }
            }
        }
    }

    protected fun reloadStations() {
        lifecycleScope.launch {
            loadCurrentStations()
        }
    }

    private suspend fun loadCurrentStations() {
        onStartLoading()
        try {
            val stations = withContext(Dispatchers.IO) { load_stations() }
            load_finished(stations)
        } finally {
            onStopLoading()
        }
    }

    protected val stationRepository by lazy { StationRepository(db) }
    private val mapRepository by lazy { MapStationRepository(db, prefs) }

    private suspend fun load_stations(): ArrayList<Station> {
        val stations = ArrayList<Station>()
        for (row in mapRepository.rows(showObjects, targetcall)) {
            val call = row.call?.takeIf { it.isNotEmpty() } ?: continue
            stations.add(newStation(
                call, row.origin, row.symbol, (row.lat ?: 0) / 1_000_000.0, (row.lon ?: 0) / 1_000_000.0,
                row.qrg, row.comment, row.speed ?: 0, row.course ?: 0, null,
            ))
        }
        return stations
    }

    fun load_finished(s: ArrayList<Station>) {
        onStationUpdate(s)
    }
}
