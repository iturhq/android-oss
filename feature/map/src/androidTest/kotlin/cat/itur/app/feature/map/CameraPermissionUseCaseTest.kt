/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import cat.itur.app.core.ui.theme.IturTheme
import cat.itur.app.feature.map.ui.MapScreen
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer

@HiltAndroidTest
class CameraPermissionUseCaseTest {

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val locationPermissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    @get:Rule(order = 2)
    val notificationPermissionRule = NotificationPermissionRule()

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<HiltTestActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        hiltRule.inject()
        instrumentation.runOnMainSync {
            MapLibre.getInstance(
                ApplicationProvider.getApplicationContext<Context>(),
                "",
                WellKnownTileServer.MapLibre,
            )
        }
        composeRule.setContent {
            IturTheme {
                MapScreen(
                    locationPermissionCheck = { true },
                    cameraPermissionRequest = { onResult -> onResult(false) },
                )
            }
        }
    }

    @Test
    fun uc10_deniedCameraPermissionKeepsIdleState() {
        val cameraPermission = ContextCompat.checkSelfPermission(
            ApplicationProvider.getApplicationContext(),
            Manifest.permission.CAMERA,
        )
        check(cameraPermission == PackageManager.PERMISSION_DENIED) {
            "Camera permission must start denied, but was $cameraPermission"
        }
        composeRule.onNodeWithTag("join_activity_fab").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(
            "Camera access is required",
            substring = true,
        ).assertIsDisplayed()
        composeRule.onNodeWithText("Scan an activity QR to join").assertDoesNotExist()
        composeRule.onNodeWithTag("join_activity_fab").assertIsDisplayed()
    }
}
