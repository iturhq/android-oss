/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import cat.itur.app.feature.map.config.LocationUpdateConfig
import cat.itur.app.feature.map.config.SERVICE_THROTTLE_MILLIS

/** Clock-driven reporting policy kept separate from Android location acquisition. */
internal class MovementReportingCadence(
    private val config: LocationUpdateConfig,
) {
    private var lastReportAtMillis: Long? = null
    private var belowThresholdSinceMillis: Long? = null
    private var stopped = false
    private var immediateReportPending = true

    fun resetMovement() {
        belowThresholdSinceMillis = null
        stopped = false
        immediateReportPending = true
    }

    fun shouldReport(speedMetersPerSecond: Float?, nowMillis: Long): Boolean {
        val wasStopped = stopped
        updateMovement(speedMetersPerSecond, nowMillis)
        if (wasStopped && !stopped) immediateReportPending = true

        val elapsed = lastReportAtMillis?.let(nowMillis::minus)
        val throttleAllows = elapsed == null || elapsed >= SERVICE_THROTTLE_MILLIS
        if (immediateReportPending && throttleAllows) return recordReport(nowMillis)

        val interval = if (stopped) {
            config.stoppedReportIntervalMillis
        } else {
            config.movingReportIntervalMillis
        }
        return if (elapsed == null || elapsed >= interval) recordReport(nowMillis) else false
    }

    fun requestImmediate(nowMillis: Long): Boolean {
        immediateReportPending = true
        val elapsed = lastReportAtMillis?.let(nowMillis::minus)
        return if (elapsed == null || elapsed >= SERVICE_THROTTLE_MILLIS) {
            recordReport(nowMillis)
        } else {
            false
        }
    }

    private fun updateMovement(speedMetersPerSecond: Float?, nowMillis: Long) {
        if (speedMetersPerSecond == null || speedMetersPerSecond >= config.movingSpeedThresholdMetersPerSecond) {
            belowThresholdSinceMillis = null
            stopped = false
            return
        }
        val belowSince = belowThresholdSinceMillis
        if (belowSince == null) {
            belowThresholdSinceMillis = nowMillis
        } else if (nowMillis - belowSince >= config.stoppedDwellMillis) {
            stopped = true
        }
    }

    private fun recordReport(nowMillis: Long): Boolean {
        lastReportAtMillis = nowMillis
        immediateReportPending = false
        return true
    }
}
