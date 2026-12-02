/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import cat.itur.app.core.data.TestFixtures
import cat.itur.app.core.data.repository.LocationReportMeasurement
import cat.itur.app.core.data.repository.LocationReportOutcome
import cat.itur.app.core.data.repository.LocationReportStage
import cat.itur.app.core.data.repository.LocationRepository
import cat.itur.app.core.domain.model.User
import cat.itur.app.core.location.LocationClient
import cat.itur.app.core.model.Location
import cat.itur.app.feature.map.config.LocationUpdateConfig
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import android.location.Location as AndroidLocation

class LocationReportControllerTest {

    @Test
    fun `cached fix is reported immediately after joining and after a status send`() = runTest {
        val measurements = listOf(Measurement(), Measurement())
        val repository = mockk<LocationRepository>(relaxed = true) {
            every { newReportMeasurement() } returnsMany measurements
        }
        val locationClient = CapturingLocationClient()
        var activityId: cat.itur.app.core.domain.id.IturActivityId? = null
        var nowMillis = 0L
        val written = mutableListOf<Location>()
        val controller = LocationReportController(
            dependencies = LocationReportDependencies(
                locationsRepository = repository,
                locationClient = locationClient,
                locationUpdateConfig = LocationUpdateConfig(updateIntervalMillis = 2_000L),
                scope = this,
                clockMillis = { nowMillis },
            ),
            callbacks = LocationReportCallbacks(
                ongoingActivityId = { activityId },
                currentUser = { User.AnonymousUser(TestFixtures.PARTICIPANT_1_ID) },
                onLocationReceived = {},
                writeReport = { report ->
                    written += report.location
                    report.measurement.complete(LocationReportOutcome.SUCCESS)
                },
            ),
        )
        controller.start()
        locationClient.callback(androidLocation(speedMetersPerSecond = 0f))
        assertTrue(written.isEmpty())

        activityId = TestFixtures.ONGOING_ACTIVITY_ID
        controller.reportLatestNow(resetMovement = true)
        withTimeout(5_000L) { measurements[0].completed.await() }
        nowMillis = 1_000L
        controller.reportLatestNow()
        withTimeout(5_000L) { measurements[1].completed.await() }

        assertEquals(2, written.size)
        assertEquals(listOf(2.17, 2.17), written.map(Location::longitude))
    }

    @Test
    fun `request before first fix preserves the immediate report`() = runTest {
        val measurement = Measurement()
        val repository = mockk<LocationRepository>(relaxed = true) {
            every { newReportMeasurement() } returns measurement
        }
        val locationClient = CapturingLocationClient()
        val written = mutableListOf<Location>()
        val controller = LocationReportController(
            dependencies = LocationReportDependencies(
                locationsRepository = repository,
                locationClient = locationClient,
                locationUpdateConfig = LocationUpdateConfig(updateIntervalMillis = 2_000L),
                scope = this,
                clockMillis = { 1_000L },
            ),
            callbacks = LocationReportCallbacks(
                ongoingActivityId = { TestFixtures.ONGOING_ACTIVITY_ID },
                currentUser = { User.AnonymousUser(TestFixtures.PARTICIPANT_1_ID) },
                onLocationReceived = {},
                writeReport = { report ->
                    written += report.location
                    report.measurement.complete(LocationReportOutcome.SUCCESS)
                },
            ),
        )
        controller.start()

        controller.reportLatestNow(resetMovement = true)
        locationClient.callback(androidLocation(speedMetersPerSecond = 0f))
        withTimeout(5_000L) { measurement.completed.await() }

        assertEquals(listOf(2.17), written.map(Location::longitude))
    }

    @Test
    fun `GIVEN a fix arrives as its writer retires THEN a new writer drains it`() = runTest {
        val writtenLongitudes = ConcurrentLinkedQueue<Double>()
        val releaseCount = AtomicInteger()
        val firstMeasurement = Measurement()
        val latestMeasurement = Measurement()
        val latestReport = report(longitude = 2.18, sequence = 1L, measurement = latestMeasurement)
        lateinit var controller: LocationReportController
        controller = LocationReportController(
            dependencies = LocationReportDependencies(
                locationsRepository = mockk<LocationRepository>(relaxed = true),
                locationClient = mockk<LocationClient>(relaxed = true),
                locationUpdateConfig = LocationUpdateConfig(updateIntervalMillis = 1_000L),
                scope = this,
            ),
            callbacks = LocationReportCallbacks(
                ongoingActivityId = { TestFixtures.ONGOING_ACTIVITY_ID },
                currentUser = { null },
                onLocationReceived = {},
                writeReport = { queued ->
                    writtenLongitudes += queued.location.longitude
                    queued.measurement.complete(LocationReportOutcome.SUCCESS)
                },
                onWriterReleased = {
                    if (releaseCount.getAndIncrement() == 0) controller.enqueue(latestReport)
                },
            ),
        )
        controller.start()

        controller.enqueue(report(longitude = 2.16, sequence = 0L, measurement = firstMeasurement))
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) { latestMeasurement.completed.await() }
        }

        assertEquals(listOf(2.16, 2.18), writtenLongitudes.toList())
        assertEquals(LocationReportOutcome.SUCCESS, firstMeasurement.outcome)
        assertEquals(LocationReportOutcome.SUCCESS, latestMeasurement.outcome)
    }

    private fun report(
        longitude: Double,
        sequence: Long,
        measurement: Measurement,
    ) = QueuedLocationReport(
        userId = TestFixtures.PARTICIPANT_1_ID,
        activityId = TestFixtures.ONGOING_ACTIVITY_ID,
        location = Location(latitude = 41.0, longitude = longitude),
        measurement = measurement,
        generation = 0L,
        sequence = sequence,
    )

    private fun androidLocation(speedMetersPerSecond: Float): AndroidLocation = mockk(relaxed = true) {
        every { latitude } returns 41.38
        every { longitude } returns 2.17
        every { time } returns 1_000L
        every { hasSpeed() } returns true
        every { speed } returns speedMetersPerSecond
    }

    private class CapturingLocationClient : LocationClient {
        lateinit var callback: (AndroidLocation) -> Unit

        override fun requestUpdates(intervalMillis: Long, onLocation: (AndroidLocation) -> Unit) {
            callback = onLocation
        }

        override fun removeUpdates(onLocation: (AndroidLocation) -> Unit) = Unit
    }

    private class Measurement : LocationReportMeasurement {
        val completed = CompletableDeferred<Unit>()
        var outcome: LocationReportOutcome? = null
            private set

        override fun stageStarted(stage: LocationReportStage) = Unit

        override fun stageFinished(stage: LocationReportStage) = Unit

        override fun complete(outcome: LocationReportOutcome) {
            this.outcome = outcome
            completed.complete(Unit)
        }
    }
}
