/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map

import android.Manifest
import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import cat.itur.app.core.data.TestFixtures
import cat.itur.app.core.data.repository.SignInFailureReason
import cat.itur.app.core.data.repository.SignInResult
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.url
import cat.itur.app.core.model.Broadcast
import cat.itur.app.core.model.IturActivityStatus
import cat.itur.app.core.model.ParticipantSignal
import cat.itur.app.core.ui.theme.IturTheme
import cat.itur.app.feature.map.ui.LocalBroadcastPollIntervalMillis
import cat.itur.app.feature.map.ui.MapScreen
import cat.itur.app.feature.map.ui.components.map.LocalLocationRecencyThresholds
import cat.itur.app.feature.map.ui.components.map.LocationRecencyThresholds
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer
import java.util.Date
import javax.inject.Inject

/**
 * Executable scenarios for UC-03 through UC-24. Permission-dialog scenarios UC-01/02 live in
 * [PermissionUseCasesTest], where UIAutomator can drive the OS-owned dialog.
 */
@HiltAndroidTest
class CanonicalUseCasesTest {
    private var injectedScanCode: String? = null
    private var scanCallback: ((String) -> Unit)? = null

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.CAMERA,
    )

    @get:Rule(order = 2)
    val notificationPermissionRule = NotificationPermissionRule()

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<HiltTestActivity>()

    @Inject
    lateinit var users: ScenarioUserRepository

    @Inject
    lateinit var activities: ScenarioActivityRepository

    @Inject
    lateinit var locations: ScenarioLocationRepository

    @Inject
    lateinit var locationClient: FakeLocationClient

    @Before
    fun setUp() {
        hiltRule.inject()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MapLibre.getInstance(
                ApplicationProvider.getApplicationContext<Context>(),
                "",
                WellKnownTileServer.MapLibre,
            )
        }
    }

    private fun launch(
        scanCode: String? = null,
        initialTag: String = "join_activity_fab",
        recencyThresholds: LocationRecencyThresholds = LocationRecencyThresholds(),
        broadcastPollIntervalMillis: Long = 15_000L,
        readyTag: String? = null,
    ) {
        injectedScanCode = scanCode
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLocationRecencyThresholds provides recencyThresholds,
                LocalBroadcastPollIntervalMillis provides broadcastPollIntervalMillis,
            ) {
                IturTheme {
                    MapScreen(
                        locationPermissionCheck = { true },
                        qrScanSheet = { _, onScanSuccess ->
                            SideEffect {
                                scanCallback = onScanSuccess
                            }
                            Dialog(onDismissRequest = {}) {
                                Column {
                                    Text("Scan an activity QR to join")
                                    scanCode?.let { code ->
                                        Button(
                                            onClick = { onScanSuccess(code) },
                                            modifier = Modifier.testTag("emit_qr_scan"),
                                        ) {
                                            Text("Emit test scan")
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            activities.initialLookupComplete.get()
        }
        waitForTag(readyTag ?: initialTag)
        composeRule.onNodeWithTag("map_surface").assertIsDisplayed()
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun signIn() {
        composeRule.onNodeWithTag("sign_in_fab").performClick()
        waitForTag("sign_out_fab")
    }

    private fun startAsOrganizer() {
        // The default fixture seeds an ONGOING activity already owned by this same organizer
        // (needed by uc20's auto-resume scenario, which doesn't go through this helper) --
        // clear it first so MEMB-4B18's single-active-activity rule doesn't block this
        // "start a brand new activity" flow with a activity the test itself never asked for.
        activities.replaceActivities(emptyList())
        signIn()
        // The seeded fixture can leave the prior ongoing controls composed while the
        // sign-in transition settles. Observe the fresh idle state first so the
        // following ongoing controls belong to the activity created by this helper.
        waitForTag("start_activity_fab")
        composeRule.onNodeWithTag("start_activity_fab").performClick()
        waitForTag("show_qr_fab")
        composeRule.waitUntil(timeoutMillis = 10_000) { locationClient.hasActiveRequest }
    }

    private fun joinAsParticipant() {
        composeRule.onNodeWithTag("join_activity_fab").performClick()
        composeRule.onNodeWithText("Scan an activity QR to join").assertIsDisplayed()
        emitScan()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            users.anonymous.id in
                activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)?.participantIds.orEmpty() ||
                activities.addParticipantCount.get() == 1
        }
        waitForTag("hail_organiser_fab")
    }

    private fun emitScan() {
        composeRule.runOnIdle {
            checkNotNull(scanCallback).invoke(requireNotNull(injectedScanCode))
        }
    }

    @Test
    fun uc03_signInHappyPath() {
        activities.replaceActivities(emptyList())
        launch()
        signIn()

        composeRule.onNodeWithTag("join_activity_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("start_activity_fab").assertIsDisplayed()
        assertEquals(users.registered, users.current)
    }

    @Test
    fun uc04_signInFailureStaysAnonymousAndShowsStableRetry() {
        activities.replaceActivities(emptyList())
        users.signInResult = SignInResult.Failure(SignInFailureReason.SERVICE_UNAVAILABLE)
        launch()

        composeRule.onNodeWithTag("sign_in_fab").performClick()

        composeRule.onNodeWithText(
            "Sign-in is temporarily unavailable. Check your connection and try again.",
        ).assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsDisplayed()
        composeRule.onNodeWithTag("sign_in_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("start_activity_fab").assertDoesNotExist()
        listOf(
            "Requests from this Android client application cat.itur.app.pro are blocked",
            "FirebaseAuthException",
            "api_key=provider-secret",
            "token=provider-token",
        ).forEach { rawDetail -> composeRule.onNodeWithText(rawDetail).assertDoesNotExist() }

        users.signInResult = null
        composeRule.onNodeWithText("Try again").performClick()
        waitForTag("sign_out_fab")
        assertEquals(users.registered, users.current)
    }

    @Test
    fun uc04_cancelledSignInStaysAnonymousAndIdle() {
        users.signInResult = SignInResult.Cancelled
        launch()

        composeRule.onNodeWithTag("sign_in_fab").performClick()

        composeRule.onNodeWithTag("sign_in_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("start_activity_fab").assertDoesNotExist()
        assertEquals(users.anonymous, users.current)
    }

    @Test
    fun uc04_invalidSignInStaysAnonymousWithoutOfferingRetry() {
        users.signInResult = SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED)
        launch()

        composeRule.onNodeWithTag("sign_in_fab").performClick()

        composeRule.onNodeWithText("Sign-in isn't configured for this app.").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
        composeRule.onNodeWithTag("start_activity_fab").assertDoesNotExist()
        assertEquals(users.anonymous, users.current)
    }

    @Test
    fun uc05_signOutReturnsToAnonymousIdleState() {
        activities.replaceActivities(emptyList())
        launch()
        signIn()

        composeRule.onNodeWithTag("sign_out_fab").performClick()

        waitForTag("sign_in_fab")
        composeRule.onNodeWithTag("start_activity_fab").assertDoesNotExist()
        assertEquals(users.anonymous, users.current)
    }

    @Test
    fun uc06_startActivityHappyPath() {
        launch()
        startAsOrganizer()

        assertTrue(
            users.registered.id in activities.activity(IturActivityId("createdActivity00001"))
                ?.participantIds.orEmpty(),
        )
        composeRule.onNodeWithTag("recenter_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("zoom_group_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("stop_activity_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("hail_organiser_fab").assertDoesNotExist()
    }

    @Test
    fun uc07_anonymousUserMustSignInBeforeStartIsOffered() {
        launch()

        composeRule.onNodeWithTag("sign_in_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("start_activity_fab").assertDoesNotExist()
        composeRule.onNodeWithTag("show_qr_fab").assertDoesNotExist()
    }

    @Test
    fun uc08_activityCreationFailureReturnsToIdleWithError() {
        // See startAsOrganizer()'s comment: the default fixture seeds an ONGOING activity
        // already owned by this organizer, which would otherwise trip MEMB-4B18's
        // single-active-activity rule before this test's own induced failure ever runs.
        activities.replaceActivities(emptyList())
        launch()
        signIn()
        val createGate = CompletableDeferred<Unit>()
        activities.createGate = createGate
        activities.createFailure = "Activity creation failed"

        composeRule.onNodeWithTag("start_activity_fab").performClick()
        waitForTag("map_preparation_container")
        composeRule.onNodeWithTag("map_preparation_progress").assertIsDisplayed()
        createGate.complete(Unit)

        waitForText("Couldn't start the activity. Try again.")
        composeRule.onNodeWithText("Couldn't start the activity. Try again.").assertIsDisplayed()
        composeRule.onNodeWithTag("map_preparation_container").assertDoesNotExist()
        composeRule.onNodeWithTag("map_surface").assertIsDisplayed()
        composeRule.onNodeWithTag("start_activity_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("show_qr_fab").assertDoesNotExist()
    }

    @Test
    fun uc09_joinActivityFromValidQr() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()

        composeRule.onNodeWithContentDescription("Exit activity").assertIsDisplayed()
        composeRule.onNodeWithTag("show_qr_fab").assertDoesNotExist()
    }

    @Test
    fun uc11_invalidQrIsIgnoredAndScannerStaysOpen() {
        launch("https://example.invalid/not-an-itur-activity")

        composeRule.onNodeWithTag("join_activity_fab").performClick()
        composeRule.onNodeWithText("Scan an activity QR to join").assertIsDisplayed()
        emitScan()

        composeRule.onNodeWithText("Scan an activity QR to join").assertIsDisplayed()
        composeRule.onNodeWithTag("stop_activity_fab").assertDoesNotExist()
    }

    @Test
    fun uc12_missingActivityReturnsToIdleWithSpecificError() {
        val missing = IturActivityId("ZZZZZZZZZZZZZZZZZZZZ")
        launch(missing.url)

        composeRule.onNodeWithTag("join_activity_fab").performClick()
        composeRule.onNodeWithText("Scan an activity QR to join").assertIsDisplayed()
        emitScan()

        waitForText("Activity not found")
        composeRule.onNodeWithText("Activity not found").assertIsDisplayed()
        composeRule.onNodeWithTag("hail_organiser_fab").assertDoesNotExist()
    }

    @Test
    fun uc12_terminalActivityIsNotJoinedAndExplainsThatItEnded() {
        val terminal =
            TestFixtures.ongoingActivity.copy(
                status = IturActivityStatus.FINISHED,
                participantIds = TestFixtures.ongoingActivity.participantIds - users.anonymous.id,
            )
        activities.replaceActivities(listOf(terminal))
        launch(terminal.id.url)

        composeRule.onNodeWithTag("join_activity_fab").performClick()
        composeRule.onNodeWithText("Scan an activity QR to join").assertIsDisplayed()
        emitScan()

        waitForText("Couldn't join the activity. Try again.")
        composeRule.onNodeWithText("Couldn't join the activity. Try again.").assertIsDisplayed()
        assertFalse(users.anonymous.id in activities.activity(terminal.id)?.participantIds.orEmpty())
    }

    @Test
    fun uc13_organizerDisplaysGeneratedQr() {
        launch()
        startAsOrganizer()

        composeRule.onNodeWithTag("show_qr_fab").performClick()

        composeRule.onNodeWithText("Scan this QR to join the activity").assertIsDisplayed()
        waitForTag("activity_qr_image")
        composeRule.onNodeWithTag("activity_qr_image").assertIsDisplayed()
    }

    @Test
    fun uc14_organizerStopsActivityForEveryone() {
        launch()
        startAsOrganizer()
        val activityId = activities.activity(IturActivityId("createdActivity00001"))?.id
        val statusBeforeConfirmation = activityId?.let(activities::activity)?.status

        composeRule.onNodeWithTag("stop_activity_fab").performClick()
        composeRule.onNodeWithText("Stop activity?").assertIsDisplayed()
        assertEquals(statusBeforeConfirmation, activityId?.let(activities::activity)?.status)
        assertEquals(0, locations.removeCount.get())
        composeRule.onNodeWithTag("confirm_stop_activity").performClick()

        waitForTag("join_activity_fab")
        composeRule.onNodeWithText("You are no longer participating in an activity")
            .assertIsDisplayed()
        assertEquals(IturActivityStatus.FINISHED, activityId?.let(activities::activity)?.status)
        assertEquals(1, locations.removeCount.get())
    }

    @Test
    fun uc14_organizerCanCancelStopWithoutCleanup() {
        launch()
        startAsOrganizer()
        val activityId = activities.activity(IturActivityId("createdActivity00001"))?.id
        val statusBeforeConfirmation = activityId?.let(activities::activity)?.status

        composeRule.onNodeWithTag("stop_activity_fab").performClick()
        composeRule.onNodeWithTag("cancel_stop_activity").performClick()

        composeRule.onNodeWithTag("stop_activity_fab").assertIsDisplayed()
        assertEquals(statusBeforeConfirmation, activityId?.let(activities::activity)?.status)
        assertEquals(0, locations.removeCount.get())
    }

    @Test
    fun uc14_organizerCanRetryFailedStop() {
        launch()
        startAsOrganizer()
        val activityId = activities.activity(IturActivityId("createdActivity00001"))?.id
        locations.removeFailure = IllegalStateException("test removal failure")

        composeRule.onNodeWithTag("stop_activity_fab").performClick()
        composeRule.onNodeWithTag("confirm_stop_activity").performClick()

        composeRule.onNodeWithText("Failed to leave activity $activityId").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsDisplayed()
        locations.removeFailure = null
        composeRule.onNodeWithText("Try again").performClick()

        waitForTag("join_activity_fab")
        assertEquals(IturActivityStatus.FINISHED, activityId?.let(activities::activity)?.status)
        assertEquals(1, locations.removeCount.get())
    }

    @Test
    fun uc14_finishFailureKeepsTheActivityOngoingAndOffersRetry() {
        launch()
        startAsOrganizer()
        val activityId = IturActivityId("createdActivity00001")
        activities.updateFailure = IllegalStateException("test finish failure")

        composeRule.onNodeWithTag("stop_activity_fab").performClick()
        composeRule.onNodeWithTag("confirm_stop_activity").performClick()

        composeRule.onNodeWithText("Failed to leave activity $activityId").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsDisplayed()
        assertEquals(IturActivityStatus.ONGOING, activities.activity(activityId)?.status)
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.onNodeWithTag("stop_activity_fab").assertIsDisplayed()
    }

    @Test
    fun uc15_participantExitsWithoutFinishingActivity() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()

        composeRule.onNodeWithTag("stop_activity_fab").performClick()

        waitForTag("join_activity_fab")
        assertEquals(
            IturActivityStatus.ONGOING,
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)?.status,
        )
    }

    @Test
    fun uc16_leaveFailureIsVisibleAndDoesNotCrash() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()
        locations.removeFailure = IllegalStateException("test removal failed")

        composeRule.onNodeWithTag("stop_activity_fab").performClick()

        composeRule.onNodeWithText(
            "Failed to leave activity ${TestFixtures.ONGOING_ACTIVITY_ID}",
        ).assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.onNodeWithTag("hail_organiser_fab").assertIsDisplayed()
        assertTrue(users.anonymous.id in activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)?.participantIds.orEmpty())
    }

    @Test
    fun uc17_locationProviderFailureIsVisibleAndCanRetry() {
        locationClient.requestFailure = IllegalStateException("provider unavailable")
        launch()

        composeRule.onNodeWithText("Location provider is unavailable.").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertIsDisplayed()
        locationClient.requestFailure = null
        composeRule.onNodeWithText("Try again").performClick()
        composeRule.waitUntil { locationClient.hasActiveRequest }
        composeRule.onNodeWithTag("join_activity_fab").assertIsDisplayed()
    }

    @Test
    fun uc17_locationWriteFailureShowsRecoverableDegradedState() {
        launch()
        startAsOrganizer()
        locations.updateFailure = IllegalStateException("test location write failure")

        locationClient.emit(51.5, -0.1)

        waitForText("Location sharing is temporarily unavailable.")
        composeRule.onNodeWithText("Location sharing is temporarily unavailable.")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("location_report_retry").assertIsDisplayed()
        assertEquals(1, locations.updateCount.get())
        locations.updateFailure = null
        composeRule.onNodeWithTag("location_report_retry").performClick()
        composeRule.waitUntil { locations.updateCount.get() == 2 }
        composeRule.onNodeWithText("Location sharing is temporarily unavailable.").assertDoesNotExist()
        composeRule.onNodeWithTag("stop_activity_fab").assertIsDisplayed()
    }

    @Test
    fun uc17_recenterAfterLocationFixKeepsOngoingState() {
        launch()
        startAsOrganizer()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            locationClient.emit(51.5, -0.1)
        }
        composeRule.waitUntil(timeoutMillis = 10_000) { locations.updateCount.get() == 1 }

        composeRule.onNodeWithTag("recenter_fab").performClick()

        composeRule.onNodeWithTag("stop_activity_fab").assertIsDisplayed()
        assertFalse(locations.lastUpdateThreadName.get().orEmpty().contains("main", ignoreCase = true))
    }

    @Test
    fun idleLocationFixDoesNotPublish() {
        launch()

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            locationClient.emit(51.5, -0.1)
        }
        composeRule.waitForIdle()

        assertEquals(0, locations.updateCount.get())
    }

    @Test
    fun uc18_trackGroupWithKnownLocationsKeepsOngoingState() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()
        locationClient.emit(51.5, -0.1)

        composeRule.onNodeWithTag("zoom_group_fab").performClick()

        composeRule.onNodeWithTag("hail_organiser_fab").assertIsDisplayed()
    }

    @Test
    fun uc19_participantCanEscalateAndClearSafetySignal() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()
        val participantId = users.anonymous.id

        composeRule.onNodeWithTag("safety_delayed_fab").performClick()
        composeRule.waitUntil {
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(participantId) == ParticipantSignal.DELAYED
        }
        composeRule.onNodeWithTag("safety_delayed_fab").assertIsNotEnabled()
        composeRule.onNodeWithTag("safety_ok_fab").assertIsDisplayed()
        assertEquals(1, activities.signalRequestCount.get())

        composeRule.onNodeWithTag("hail_organiser_fab").performClick()
        composeRule.waitUntil {
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(participantId) == ParticipantSignal.NEEDS_HELP
        }

        composeRule.onNodeWithTag("hail_organiser_fab").assertIsNotEnabled()
        assertEquals(2, activities.signalRequestCount.get())
        composeRule.onNodeWithTag("safety_ok_fab").performClick()
        composeRule.waitUntil {
            participantId !in activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals.orEmpty()
        }
        composeRule.onNodeWithTag("safety_ok_fab").assertDoesNotExist()
        assertEquals(3, activities.signalRequestCount.get())
        composeRule.onNodeWithTag("safety_delayed_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("hail_organiser_fab").assertIsDisplayed()
    }

    @Test
    fun uc19_safetyWriteFailurePreservesConfirmedStateAndCanRetry() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()
        activities.signalFailure = IllegalStateException("offline")

        composeRule.onNodeWithTag("safety_delayed_fab").performClick()
        waitForText("Your safety status could not be updated. Please try again. offline")
        assertEquals(
            null,
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(users.anonymous.id),
        )
        activities.signalFailure = null
        composeRule.onNodeWithTag("safety_delayed_fab").assertIsEnabled().performClick()
        composeRule.waitUntil {
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(users.anonymous.id) == ParticipantSignal.DELAYED
        }
        composeRule.onNodeWithTag("safety_ok_fab").assertIsDisplayed()
    }

    @Test
    fun uc19_terminalActivityRejectsAStaleSafetyAction() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()
        activities.replaceActivities(
            listOf(
                activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)!!.copy(
                    status = IturActivityStatus.FINISHED,
                ),
            ),
        )

        composeRule.onNodeWithTag("safety_delayed_fab").performClick()
        waitForText(
            "Your safety status could not be updated. Please try again. " +
                "Only a current participant can change their safety signal",
        )
        assertEquals(
            null,
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(users.anonymous.id),
        )
    }

    @Test
    fun broadcastAppearsInAppDuringAnOngoingActivity() {
        activities.addBroadcast(
            TestFixtures.ONGOING_ACTIVITY_ID,
            Broadcast("return", "Return to the meeting point", Date()),
        )
        launch(
            scanCode = TestFixtures.ONGOING_ACTIVITY_ID.url,
            broadcastPollIntervalMillis = 25L,
        )
        joinAsParticipant()

        waitForText("Alert: Return to the meeting point")
        assertTrue(activities.broadcastReadCount.get() > 0)
    }

    @Test
    fun broadcastReadFailureIsSilentAndLaterPollDeliversTheAlert() {
        activities.addBroadcast(
            TestFixtures.ONGOING_ACTIVITY_ID,
            Broadcast("retry", "The route has changed", Date()),
        )
        activities.broadcastFailuresRemaining = 1
        launch(
            scanCode = TestFixtures.ONGOING_ACTIVITY_ID.url,
            broadcastPollIntervalMillis = 25L,
        )
        joinAsParticipant()
        composeRule.waitUntil { activities.broadcastReadCount.get() >= 2 }
        composeRule.onNodeWithText("Safety status could not be updated.").assertDoesNotExist()

        waitForText("Alert: The route has changed")
    }

    @Test
    fun broadcastPollingStopsAfterLeavingTheActivity() {
        launch(
            scanCode = TestFixtures.ONGOING_ACTIVITY_ID.url,
            broadcastPollIntervalMillis = 25L,
        )
        joinAsParticipant()
        composeRule.waitUntil { activities.broadcastReadCount.get() > 0 }

        composeRule.onNodeWithTag("stop_activity_fab").performClick()
        waitForTag("join_activity_fab")
        val readsAfterLeave = activities.broadcastReadCount.get()
        activities.addBroadcast(
            TestFixtures.ONGOING_ACTIVITY_ID,
            Broadcast("after-leave", "This must not be shown", Date()),
        )
        SystemClock.sleep(150L)
        composeRule.waitForIdle()

        assertEquals(readsAfterLeave, activities.broadcastReadCount.get())
        composeRule.onNodeWithText("Alert: This must not be shown").assertDoesNotExist()
    }

    @Test
    fun uc19_participantAttentionSignalIsClearedWhenLeaving() {
        launch(TestFixtures.ONGOING_ACTIVITY_ID.url)
        joinAsParticipant()
        val participantId = users.anonymous.id

        composeRule.onNodeWithTag("hail_organiser_fab").performClick()
        composeRule.waitUntil {
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(participantId) == ParticipantSignal.NEEDS_HELP
        }
        composeRule.onNodeWithTag("stop_activity_fab").performClick()

        waitForTag("join_activity_fab")
        assertEquals(
            null,
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(participantId),
        )
    }

    @Test
    fun uc20_organizerActivityAutoResumesOnColdStart() {
        users.current = users.registered
        launch(initialTag = "show_qr_fab")
        composeRule.onNodeWithTag("stop_activity_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("hail_organiser_fab").assertDoesNotExist()
    }

    @Test
    fun uc20_participantActivityAutoResumesOnColdStart() {
        users.current = users.participant
        launch(initialTag = "hail_organiser_fab")
        composeRule.onNodeWithContentDescription("Exit activity").assertIsDisplayed()
        composeRule.onNodeWithTag("show_qr_fab").assertDoesNotExist()
    }

    @Test
    fun uc21_zeroParticipantActivityCanTrackGroup() {
        launch()
        startAsOrganizer()

        composeRule.onNodeWithTag("zoom_group_fab").performClick()

        composeRule.onNodeWithText("No group locations are available yet.").assertIsDisplayed()
        composeRule.onNodeWithTag("show_qr_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("stop_activity_fab").assertIsDisplayed()
    }

    @Test
    fun uc22_pendingHailsDoNotExposeParticipantActionToOrganizer() {
        users.current = users.registered
        activities.replaceActivities(
            listOf(
                TestFixtures.ongoingActivity.copy(
                    participantSignals = mapOf(
                        TestFixtures.PARTICIPANT_1_ID to ParticipantSignal.NEEDS_HELP,
                    ),
                ),
            ),
        )
        launch(initialTag = "show_qr_fab")
        composeRule.onNodeWithTag("hail_organiser_fab").assertDoesNotExist()
        assertEquals(
            ParticipantSignal.NEEDS_HELP,
            activities.activity(TestFixtures.ONGOING_ACTIVITY_ID)
                ?.participantSignals
                ?.get(TestFixtures.PARTICIPANT_1_ID),
        )
    }

    @Test
    fun uc23_autoResumeFailureCanRetry() {
        users.current = users.registered
        activities.getActivitySuccessesBeforeFailure = 1
        activities.getActivityFailuresRemaining = 1
        launch(initialTag = "map_state_recoverable_error")

        waitForText("The ongoing activity could not be resumed.")
        composeRule.onNodeWithText("The ongoing activity could not be resumed.").assertIsDisplayed()
        composeRule.onNodeWithTag("map_surface").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").performClick()

        waitForTag("show_qr_fab")
    }

    @Test
    fun uc24_finishedActivityReturnsSilentlyToIdle() {
        users.current = users.registered
        activities.replaceActivities(
            listOf(
                TestFixtures.ongoingActivity.copy(status = IturActivityStatus.FINISHED),
            ),
        )
        launch()

        composeRule.onNodeWithTag("join_activity_fab").assertIsDisplayed()
        composeRule.onNodeWithTag("show_qr_fab").assertDoesNotExist()
        composeRule.onNodeWithText("The ongoing activity could not be resumed.")
            .assertDoesNotExist()
    }

    @Test
    fun persistentMapSurvivesIdleLoadingAndOngoingStates() {
        launch()
        composeRule.onNodeWithTag("join_activity_fab").assertIsDisplayed()

        activities.replaceActivities(emptyList())
        signIn()
        val createGate = CompletableDeferred<Unit>()
        activities.createGate = createGate
        composeRule.onNodeWithTag("start_activity_fab").performClick()
        waitForText(composeRule.activity.getString(R.string.feature_map_preparing_activity))
        composeRule.onNodeWithTag("map_preparation_container").assertIsDisplayed()
        composeRule.onNodeWithTag("map_preparation_status").assertIsDisplayed()
        composeRule.onNodeWithTag("map_preparation_progress").assert(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
        )
        val root = activityBounds()
        val safeInsets = requireNotNull(
            ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView),
        ).getInsets(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout(),
        )
        val container = composeRule.onNodeWithTag("map_preparation_container")
            .fetchSemanticsNode().boundsInRoot
        val status = composeRule.onNodeWithTag(
            "map_preparation_status",
            useUnmergedTree = true,
        )
            .fetchSemanticsNode().boundsInRoot
        val progress = composeRule.onNodeWithTag(
            "map_preparation_progress",
            useUnmergedTree = true,
        )
            .fetchSemanticsNode().boundsInRoot
        assertTrue(container.left >= root.left + safeInsets.left)
        assertTrue(container.right <= root.right - safeInsets.right)
        assertTrue(container.bottom <= root.bottom - safeInsets.bottom)
        assertTrue(
            "Status $status must be vertically centred above progress $progress",
            status.center.y < progress.center.y,
        )
        composeRule.onNodeWithTag("map_surface").assertIsDisplayed()

        createGate.complete(Unit)
        waitForTag("show_qr_fab")
        composeRule.onNodeWithTag("map_surface").assertIsDisplayed()
        composeRule.onNodeWithTag("map_preparation_container").assertDoesNotExist()

        composeRule.onNodeWithTag("stop_activity_fab").performClick()
        composeRule.onNodeWithTag("confirm_stop_activity").performClick()
        waitForTag("join_activity_fab")
        composeRule.onNodeWithTag("map_surface").assertIsDisplayed()
    }

    @Test
    fun participantMarkerTransitionsToAccessibleStalePresentation() {
        users.current = users.participant
        locations.recordedAt = Date()
        val staleAfterMillis = 60_000L
        launch(
            initialTag = "hail_organiser_fab",
            recencyThresholds = LocationRecencyThresholds(
                agingAfterMillis = 45_000L,
                staleAfterMillis = staleAfterMillis,
            ),
        )

        composeRule.onNodeWithContentDescription("location is current", substring = true)
            .assertExists()
        locations.setRecordedAt(
            TestFixtures.ONGOING_ACTIVITY_ID,
            Date(System.currentTimeMillis() - staleAfterMillis),
        )
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithContentDescription(
                "location is stale",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("location is stale", substring = true)
            .assertExists()
    }

    private fun activityBounds(): Rect = composeRule.activity.window.decorView.run {
        Rect(0f, 0f, width.toFloat(), height.toFloat())
    }
}
