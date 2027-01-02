package org.aprsdroid.app.ui.viewmodel

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.aprsdroid.app.data.repository.StationDetailsData
import org.aprsdroid.app.data.repository.StationDetailsSource
import org.aprsdroid.app.model.StationItem
import org.aprsdroid.app.service.AprsPacketEvent
import org.aprsdroid.app.service.ServiceEventBus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StationViewModelTest {

    private val testScheduler = TestCoroutineScheduler()
    private val bus = ServiceEventBus()
    private var viewModel: StationViewModel? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        
    }

    @After
    fun tearDown() {
        viewModel?.viewModelScope?.cancel()
        Dispatchers.resetMain()
    }

    private class FakeStationDetailsSource : StationDetailsSource {
        var queryCount = 0

        override suspend fun getStationDetails(
            targetCall: String,
            myCall: String,
            postLimit: Int,
        ): StationDetailsData {
            queryCount++
            return StationDetailsData(
                myLat = 39904200,
                myLon = 116407400,
                stationItem = StationItem(
                    id = 1L,
                    call = targetCall,
                    comment = "Test Station",
                    qrg = "438.500MHz",
                    symbol = "/[",
                    lat = 31230400,
                    lon = 121473700,
                    ts = 1000L,
                ),
                ssidList = emptyList(),
                postList = emptyList(),
            )
        }
    }

    @Test
    fun initialStateIsEmpty() {
        val fakeSource = FakeStationDetailsSource()
        viewModel = StationViewModel(fakeSource, bus)

        val state = viewModel!!.uiState.value
        assertEquals("", state.targetCall)
        assertNull(state.stationItem)
        assertEquals(0, state.myLat)
        assertEquals(0, state.myLon)
    }

    @Test
    fun firstSelectionLoadsWithoutWaitingForPackets() = runTest(testScheduler) {
        val fakeSource = FakeStationDetailsSource()
        viewModel = StationViewModel(fakeSource, bus)

        viewModel!!.requestRefresh("BG1ABC", "N0CALL")

        runCurrent()
        assertEquals(1, fakeSource.queryCount)

        val state = viewModel!!.uiState.value
        assertEquals("BG1ABC", state.targetCall)
        assertEquals(39904200, state.myLat)
        assertEquals(116407400, state.myLon)
        assertEquals("BG1ABC", state.stationItem?.call)
        assertEquals("438.500MHz", state.stationItem?.qrg)
    }

    @Test
    fun packetBurstKeepsOneFixedWindowAfterFirstLoad() = runTest(testScheduler) {
        val fake = FakeStationDetailsSource()
        val vm = StationViewModel(fake, bus).also { viewModel = it }
        vm.requestRefresh("BG1ABC", "N0CALL")
        runCurrent()
        val event = AprsPacketEvent("BG1ABC", 3, "test", "BG1ABC>APRS:>test")
        bus.postPacketEvent(event)
        runCurrent()
        advanceTimeBy(249)
        repeat(50) { bus.postPacketEvent(event) }
        runCurrent()
        assertEquals(1, fake.queryCount)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, fake.queryCount)
        advanceUntilIdle()
        assertEquals(2, fake.queryCount)
    }

    @Test
    fun switchingStationBypassesPendingPacketWindow() = runTest(testScheduler) {
        val fake = FakeStationDetailsSource()
        val vm = StationViewModel(fake, bus).also { viewModel = it }
        vm.requestRefresh("BG1ABC", "N0CALL")
        runCurrent()
        bus.postPacketEvent(AprsPacketEvent("BG1ABC", 3, "test", "BG1ABC>APRS:>test"))
        runCurrent()
        advanceTimeBy(50)
        vm.requestRefresh("BG2DEF", "N0CALL")
        runCurrent()
        assertEquals("BG2DEF", vm.uiState.value.stationItem?.call)
        advanceUntilIdle()
        assertEquals(2, fake.queryCount)
    }

    @Test
    fun rapidConsecutiveRequestsAreConflatedIntoSingleQuery() = runTest(testScheduler) {
        val fakeSource = FakeStationDetailsSource()
        viewModel = StationViewModel(fakeSource, bus)

        // Dispatch multiple rapid bursts within batching window
        viewModel!!.requestRefresh("BG1ABC-1", "N0CALL")
        viewModel!!.requestRefresh("BG1ABC-2", "N0CALL")
        viewModel!!.requestRefresh("BG1ABC-9", "N0CALL")

        advanceUntilIdle()

        // Only the latest query should be executed due to Conflated Channel
        assertEquals(1, fakeSource.queryCount)
        assertEquals("BG1ABC-9", viewModel!!.uiState.value.targetCall)
    }

    @Test
    fun serviceEventBusPacketEventTriggersAutomaticRefresh() = runTest(testScheduler) {
        val fakeSource = FakeStationDetailsSource()
        viewModel = StationViewModel(fakeSource, bus)

        viewModel!!.requestRefresh("BG1ABC-9", "N0CALL")
        advanceUntilIdle()
        assertEquals(1, fakeSource.queryCount)

        bus.postPacketEvent(
            AprsPacketEvent(
                callsign = "BG1ABC-9",
                type = 3,
                source = "IC-705",
                packet = "BG1ABC-9>APRS:>Hello",
            )
        )

        advanceUntilIdle()
        assertEquals(2, fakeSource.queryCount)
    }
}
