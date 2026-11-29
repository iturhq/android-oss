/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.config

/** Application-owned location acquisition, reporting cadence, and marker-recency policy. */
data class LocationUpdateConfig(
    val updateIntervalMillis: Long,
    val movingReportIntervalMillis: Long = updateIntervalMillis,
    val stoppedReportIntervalMillis: Long = 10_000L,
    val movingSpeedThresholdMetersPerSecond: Float = 2.0f,
    val stoppedDwellMillis: Long = 10_000L,
    val staleMarkerAfterMillis: Long = 30_000L,
) {
    init {
        require(updateIntervalMillis >= SERVICE_THROTTLE_MILLIS)
        require(movingReportIntervalMillis >= SERVICE_THROTTLE_MILLIS)
        require(stoppedReportIntervalMillis >= movingReportIntervalMillis)
        require(movingSpeedThresholdMetersPerSecond > 0f)
        require(stoppedDwellMillis >= 0L)
        require(staleMarkerAfterMillis >= stoppedReportIntervalMillis * STALE_INTERVAL_MULTIPLIER)
    }
}

const val SERVICE_THROTTLE_MILLIS = 1_000L
private const val STALE_INTERVAL_MULTIPLIER = 3L
