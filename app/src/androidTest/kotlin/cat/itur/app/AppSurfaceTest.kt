/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app

import android.Manifest
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cat.itur.app.di.AppConfigModule
import cat.itur.app.observability.NoOpObservabilityInitializer
import cat.itur.app.ui.IturDestinations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AppSurfaceTest {
    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.CAMERA,
    )

    @get:Rule(order = 1)
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    @Test
    fun applicationStartsAtTheMapRouteAndShowsItsLicenseAction() {
        assertEquals("map", IturDestinations.MAP_ROUTE)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val description = instrumentation.targetContext.getString(R.string.open_source_licenses)
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(device.wait(Until.hasObject(By.desc(description)), 10_000))
    }

    @Test
    fun appOwnedConfigurationAndLocalObservabilityAreAvailable() {
        assertEquals(2_000L, AppConfigModule.provideLocationUpdateConfig().updateIntervalMillis)
        NoOpObservabilityInitializer().initialize()
    }
}
