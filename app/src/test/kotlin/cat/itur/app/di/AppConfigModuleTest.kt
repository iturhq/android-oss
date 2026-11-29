/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.di

import org.junit.Assert.assertEquals
import org.junit.Test

class AppConfigModuleTest {

    @Test
    fun configuredMapTilerKeyUsesTopoStyle() {
        assertEquals(
            "https://api.maptiler.com/maps/topo-v4/style.json?key=test-key",
            mapStyleUrl("test-key"),
        )
    }

    @Test
    fun locationCadenceUsesCostModelIntervalsAndRideThreshold() {
        val config = AppConfigModule.provideLocationUpdateConfig()

        assertEquals(2_000L, config.updateIntervalMillis)
        assertEquals(2_000L, config.movingReportIntervalMillis)
        assertEquals(10_000L, config.stoppedReportIntervalMillis)
        assertEquals(2.0f, config.movingSpeedThresholdMetersPerSecond)
        assertEquals(10_000L, config.stoppedDwellMillis)
        assertEquals(30_000L, config.staleMarkerAfterMillis)
    }
}
