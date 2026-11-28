/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app

import android.Manifest
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
import org.junit.rules.TestRule

class AppSurfaceTest {
    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.CAMERA,
    )

    @get:Rule(order = 1)
    val notificationPermissionRule: TestRule = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        TestRule { base, _ -> base }
    }

    @get:Rule(order = 2)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun applicationStartsAtTheMapRouteAndShowsItsLicenseAction() {
        assertEquals("map", IturDestinations.MAP_ROUTE)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetPackage = instrumentation.targetContext.packageName
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(device.wait(Until.hasObject(By.pkg(targetPackage).depth(0)), 10_000))
        assertEquals(targetPackage, device.currentPackageName)
        composeRule.onNodeWithTag("oss_licenses_button").assertIsDisplayed()
        println("foregroundPackage=$targetPackage licenseAction=oss_licenses_button")
    }

    @Test
    fun appOwnedConfigurationAndLocalObservabilityAreAvailable() {
        assertEquals(2_000L, AppConfigModule.provideLocationUpdateConfig().updateIntervalMillis)
        NoOpObservabilityInitializer().initialize()
    }
}
