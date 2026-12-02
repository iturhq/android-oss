/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import android.location.Location
import android.os.SystemClock
import android.util.Log
import cat.itur.app.core.data.repository.LocationReportMeasurement
import cat.itur.app.core.data.repository.LocationReportOutcome
import cat.itur.app.core.data.repository.LocationReportStage
import cat.itur.app.core.data.repository.LocationRepository
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.model.User
import cat.itur.app.core.location.LocationClient
import cat.itur.app.feature.map.config.LocationUpdateConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

internal class LocationReportController(
    private val dependencies: LocationReportDependencies,
    private val callbacks: LocationReportCallbacks,
) {
    private val lock = Any()
    private var generation = 0L
    private var nextReportSequence = 0L
    private var latestReportSequence = -1L
    private var writer: Job? = null
    private val retiredWriters = mutableListOf<Job>()
    private var pendingReport: QueuedLocationReport? = null
    private var latestLocation: cat.itur.app.core.model.Location? = null
    private val cadence = MovementReportingCadence(dependencies.locationUpdateConfig)

    @Volatile
    var isActive = false
        private set

    private val locationCallback: (Location) -> Unit = locationCallback@{ location ->
        callbacks.onLocationReceived(location)
        val normalized = try {
            location.toIturLocation()
        } catch (_: Exception) {
            return@locationCallback
        }
        val fixAtMillis = (location.elapsedRealtimeNanos / NANOS_PER_MILLISECOND).takeIf { it > 0L }
            ?: dependencies.clockMillis()
        val destinationAvailable = callbacks.ongoingActivityId() != null && callbacks.currentUser() != null
        val shouldReport = synchronized(lock) {
            latestLocation = normalized
            isActive &&
                destinationAvailable &&
                cadence.shouldReport(normalized.speedMetersPerSecond, fixAtMillis)
        }
        if (shouldReport && !queue(normalized)) {
            synchronized(lock) { cadence.resetMovement() }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun start() {
        synchronized(lock) {
            if (isActive) return
            isActive = true
            cadence.resetMovement()
        }
        Log.d("MapScreen", "Requesting location updates")
        try {
            dependencies.locationClient.requestUpdates(
                dependencies.locationUpdateConfig.updateIntervalMillis,
                locationCallback,
            )
        } catch (failure: Exception) {
            synchronized(lock) { isActive = false }
            invalidate()
            throw failure
        }
        Log.d("MapScreen", "Location updates requested successfully")
    }

    fun stop() {
        synchronized(lock) {
            if (!isActive) return
            isActive = false
        }
        invalidate()
        dependencies.locationClient.removeUpdates(locationCallback)
    }

    /** Sends the latest fix at the earliest service-throttle-safe instant. */
    fun reportLatestNow(resetMovement: Boolean = false) {
        val location = synchronized(lock) {
            if (resetMovement) cadence.resetMovement()
            val latest = latestLocation
            if (!isActive || latest == null) {
                null
            } else {
                latest.takeIf { cadence.requestImmediate(dependencies.clockMillis()) }
            }
        }
        if (location == null) return
        if (!queue(location)) {
            synchronized(lock) { cadence.resetMovement() }
        }
    }

    fun enqueue(report: QueuedLocationReport) {
        synchronized(lock) {
            if (!isActive || report.generation != generation) {
                report.measurement.complete(LocationReportOutcome.CANCELLED)
            } else if (report.sequence < latestReportSequence) {
                report.measurement.complete(LocationReportOutcome.SUPERSEDED)
            } else if (writer == null) {
                latestReportSequence = report.sequence
                val newWriter = dependencies.scope.launch(
                    Dispatchers.IO,
                    start = CoroutineStart.LAZY,
                ) {
                    drain(report, report.generation)
                }
                writer = newWriter
                newWriter.start()
            } else {
                latestReportSequence = report.sequence
                pendingReport?.measurement?.complete(LocationReportOutcome.SUPERSEDED)
                pendingReport = report
            }
        }
    }

    fun invalidate() {
        cancelPending()
    }

    fun cancelPending(): List<Job> = synchronized(lock) {
        generation++
        pendingReport?.measurement?.complete(LocationReportOutcome.CANCELLED)
        pendingReport = null
        retiredWriters.removeAll { it.isCompleted }
        writer?.let {
            retiredWriters += it
            it.cancel()
        }
        writer = null
        retiredWriters.toList()
    }

    suspend fun invalidateAndJoin() {
        cancelPending().joinAll()
    }

    private fun queue(location: cat.itur.app.core.model.Location): Boolean {
        val destination = callbacks.ongoingActivityId()?.let { activityId ->
            callbacks.currentUser()?.let { participant -> activityId to participant }
        } ?: return false
        val measurement = dependencies.locationsRepository.newReportMeasurement()
        measurement.stageStarted(LocationReportStage.CALLBACK_QUEUE)
        val (reportGeneration, reportSequence) = synchronized(lock) {
            generation to nextReportSequence++
        }
        measurement.stageFinished(LocationReportStage.CALLBACK_QUEUE)
        measurement.stageStarted(LocationReportStage.NORMALIZATION)
        measurement.stageFinished(LocationReportStage.NORMALIZATION)
        enqueue(
            QueuedLocationReport(
                destination.second.id,
                destination.first,
                location,
                measurement,
                reportGeneration,
                reportSequence,
            ),
        )
        return true
    }

    private suspend fun drain(first: QueuedLocationReport, writerGeneration: Long) {
        val activeWriter = currentCoroutineContext().job
        var report = first
        try {
            while (true) {
                callbacks.writeReport(report)
                val nextReport = synchronized(lock) {
                    if (writerGeneration != generation) return@synchronized null
                    pendingReport?.also { pendingReport = null } ?: run {
                        if (writer === activeWriter) {
                            writer = null
                            callbacks.onWriterReleased()
                        }
                        null
                    }
                }
                report = nextReport ?: return
            }
        } finally {
            synchronized(lock) {
                if (writerGeneration == generation && writer === activeWriter) writer = null
            }
        }
    }
}

private const val NANOS_PER_MILLISECOND = 1_000_000L

internal data class LocationReportDependencies(
    val locationsRepository: LocationRepository,
    val locationClient: LocationClient,
    val locationUpdateConfig: LocationUpdateConfig,
    val scope: CoroutineScope,
    val clockMillis: () -> Long = SystemClock::elapsedRealtime,
)

internal data class LocationReportCallbacks(
    val ongoingActivityId: () -> IturActivityId?,
    val currentUser: () -> User?,
    val onLocationReceived: (Location) -> Unit,
    val writeReport: suspend (QueuedLocationReport) -> Unit,
    val onWriterReleased: () -> Unit = {},
)

internal data class QueuedLocationReport(
    val userId: cat.itur.app.core.domain.id.UserId,
    val activityId: IturActivityId,
    val location: cat.itur.app.core.model.Location,
    val measurement: LocationReportMeasurement,
    val generation: Long,
    val sequence: Long,
)
