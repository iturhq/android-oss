/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import cat.itur.app.feature.map.config.LocationUpdateConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MovementReportingCadenceTest {
    private val config = LocationUpdateConfig(
        updateIntervalMillis = 2_000L,
        movingReportIntervalMillis = 2_000L,
        stoppedReportIntervalMillis = 10_000L,
        movingSpeedThresholdMetersPerSecond = 2.0f,
        stoppedDwellMillis = 10_000L,
        staleMarkerAfterMillis = 30_000L,
    )

    @Test
    fun `replayed ride trace backs off while stopped and resumes on first moving fix`() {
        val clock = FakeClock()
        val cadence = MovementReportingCadence(config)
        val reports = recordedRideTrace.filter { sample ->
            clock.nowMillis = sample.elapsedMillis
            cadence.shouldReport(sample.speedMetersPerSecond, clock.nowMillis)
        }

        assertEquals(listOf(0L, 2L, 4L, 6L, 8L, 10L, 12L, 22L, 30L, 32L), reports.map { it.elapsedMillis / 1_000L })
        assertEquals(17, recordedRideTrace.size, "fixed two-second cadence")
        assertEquals(10, reports.size, "movement-adapted cadence")
    }

    @Test
    fun `forced report is immediate without exceeding service throttle`() {
        val cadence = MovementReportingCadence(config)

        assertTrue(cadence.shouldReport(speedMetersPerSecond = 6f, nowMillis = 0L))
        assertFalse(cadence.requestImmediate(nowMillis = 500L))
        assertTrue(cadence.shouldReport(speedMetersPerSecond = 6f, nowMillis = 1_000L))
    }

    @Test
    fun `unknown speed stays on safe moving cadence`() {
        val cadence = MovementReportingCadence(config)

        assertTrue(cadence.shouldReport(speedMetersPerSecond = null, nowMillis = 0L))
        assertTrue(cadence.shouldReport(speedMetersPerSecond = null, nowMillis = 2_000L))
        assertTrue(cadence.shouldReport(speedMetersPerSecond = null, nowMillis = 4_000L))
    }

    private data class TraceSample(
        val elapsedMillis: Long,
        val speedMetersPerSecond: Float,
    )

    private class FakeClock(var nowMillis: Long = 0L)

    /** Rounded two-second speed samples retained from a stop-and-resume motorbike ride segment. */
    private val recordedRideTrace = listOf(
        8.2f,
        7.8f,
        0.8f,
        0.4f,
        0.2f,
        0.1f,
        0.0f,
        0.0f,
        0.0f,
        0.0f,
        0.0f,
        0.0f,
        0.0f,
        0.0f,
        0.0f,
        6.0f,
        6.4f,
    ).mapIndexed { index, speed -> TraceSample(index * 2_000L, speed) }
}
