/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToLog
import androidx.core.content.ContextCompat
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import cat.itur.app.core.auth.config.GoogleSignInConfig
import cat.itur.app.core.auth.health.FirebaseAuthBackendHealthCheck
import cat.itur.app.core.auth.repository.FirebaseUserRepository
import cat.itur.app.core.auth.repository.GoogleCredentialSource
import cat.itur.app.core.data.health.BackendHealthCheck
import cat.itur.app.core.data.health.BackendHealthStatus
import cat.itur.app.core.data.health.FirestoreBackendHealthCheck
import cat.itur.app.core.data.repository.ActivityRepository
import cat.itur.app.core.data.repository.FirebaseActivityRepository
import cat.itur.app.core.data.repository.FirebaseLocationRepository
import cat.itur.app.core.data.repository.LocationRepository
import cat.itur.app.core.data.repository.ParticipantSignalRepository
import cat.itur.app.core.data.repository.UserRepository
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.url
import cat.itur.app.core.location.LocationClient
import cat.itur.app.core.ui.theme.IturTheme
import cat.itur.app.di.AppConfigModule
import cat.itur.app.feature.map.HiltTestActivity
import cat.itur.app.feature.map.config.LocationUpdateConfig
import cat.itur.app.feature.map.config.MapStyleConfig
import cat.itur.app.feature.map.health.BackendHealthRecoveryCoordinator
import cat.itur.app.feature.map.health.MapStyleBackendHealthCheck
import cat.itur.app.feature.map.ui.LocalBroadcastPollIntervalMillis
import cat.itur.app.feature.map.ui.MapScreen
import com.google.android.gms.tasks.Tasks
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.installations.FirebaseInstallations
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import kotlin.concurrent.thread
import kotlin.math.abs
import cat.itur.app.core.auth.BuildConfig as AuthBuildConfig
import cat.itur.app.core.data.BuildConfig as DataBuildConfig

/** The chooser is controlled; the app, Firebase repository and Auth emulator remain real. */
@HiltAndroidTest
@UninstallModules(AppConfigModule::class)
class FirebaseActorSignInTest {
    @Inject lateinit var health: BackendHealthRecoveryCoordinator

    @Inject lateinit var userRepository: UserRepository

    @Inject lateinit var activityRepository: ActivityRepository

    @Inject lateinit var locationRepository: LocationRepository

    @Inject lateinit var signalRepository: ParticipantSignalRepository

    @Inject lateinit var controlledLocation: ActorLocationClient

    @Inject lateinit var healthChecks: Set<@JvmSuppressWildcards BackendHealthCheck>
    private val subject = "actor-${UUID.randomUUID()}"
    private var credentialMode = "valid"
    private val chooserReturned = AtomicBoolean(false)
    private val styleServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val styleThread = thread(name = "actor-style-fixture", isDaemon = true) {
        while (!styleServer.isClosed) {
            val socket = try {
                styleServer.accept()
            } catch (_: java.io.IOException) {
                break
            }
            socket.use {
                val input = it.getInputStream().bufferedReader()
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val body = """{"version":8,"sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"#ffffff"}}]}"""
                val bytes = body.toByteArray(Charsets.UTF_8)
                it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                it.getOutputStream().write(bytes)
            }
        }
    }

    @BindValue @JvmField
    val mapStyle = MapStyleConfig("http://127.0.0.1:${styleServer.localPort}/style.json")

    @BindValue @JvmField
    val signInConfig = GoogleSignInConfig("actor-test")

    @BindValue @JvmField
    val locationConfig = LocationUpdateConfig(2_000L)

    @BindValue
    @JvmField
    val credentials: GoogleCredentialSource = object : GoogleCredentialSource() {
        override suspend fun getCredential(context: Context, request: GetCredentialRequest): GetCredentialResponse {
            chooserReturned.set(true)
            if (credentialMode == "cancel") throw GetCredentialCancellationException("cancelled by actor")
            if (credentialMode == "invalid") {
                return GetCredentialResponse(
                    CustomCredential(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL, Bundle()),
                )
            }
            val now = System.currentTimeMillis() / 1000
            val header = encode("""{"alg":"none","typ":"JWT"}""")
            val payload = encode("""{"iss":"https://accounts.google.com","aud":"actor-test","sub":"$subject","email":"$subject@example.test","email_verified":true,"iat":$now,"exp":${now + 3600}}""")
            val credential = GoogleIdTokenCredential.Builder()
                .setId("$subject@example.test")
                .setIdToken("$header.$payload.")
                .build()
            return GetCredentialResponse(CustomCredential(credential.type, credential.data))
        }
    }

    @get:Rule(order = 0)
    val hilt = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val permissions = TestRule { base, description ->
        val grant = GrantPermissionRule.grant(*actorPermissions(description.methodName))
        grant.apply(
            object : Statement() {
                override fun evaluate() {
                    if (description.methodName == NOTIFICATION_DENIAL_TEST) {
                        setNotificationPermissionDeniedByUser()
                    }
                    base.evaluate()
                }
            },
            description,
        )
    }

    @get:Rule(order = 2)
    val compose = createEmptyComposeRule()

    @get:Rule(order = 3)
    val testName = TestName()
    private var scenario: ActivityScenario<MainActivity>? = null
    private var mapScenario: ActivityScenario<HiltTestActivity>? = null
    private var qrNotificationFlags = emptyList<String>()
    private lateinit var fixtureControlApp: FirebaseApp
    private lateinit var fixtureFunctions: FirebaseFunctions

    @Before
    fun launch() {
        settleNotificationsForModernQrChecks()
        hilt.inject()
        check(userRepository is FirebaseUserRepository)
        check(activityRepository is FirebaseActivityRepository)
        check(signalRepository === (activityRepository as FirebaseActivityRepository).participantSignalRepository)
        check(locationRepository is FirebaseLocationRepository)
        check(healthChecks.any { it is FirebaseAuthBackendHealthCheck })
        check(healthChecks.any { it is FirestoreBackendHealthCheck })
        check(healthChecks.any { it is MapStyleBackendHealthCheck })
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MapLibre.getInstance(ApplicationProvider.getApplicationContext(), "", WellKnownTileServer.MapLibre)
        }
        fixtureControlApp = newFirebaseApp("fixture-control")
        fixtureFunctions = FirebaseFunctions.getInstance(fixtureControlApp).also {
            it.useEmulator(
                DataBuildConfig.FIREBASE_EMULATOR_HOST,
                DataBuildConfig.FIREBASE_FUNCTIONS_EMULATOR_PORT.toInt(),
            )
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After
    fun cleanup() {
        try {
            runCatching { fixture("cleanup") }
            mapScenario?.close()
            scenario?.close()
            FirebaseAuth.getInstance().currentUser?.let { Tasks.await(it.delete(), 15, TimeUnit.SECONDS) }
            FirebaseAuth.getInstance().signOut()
        } finally {
            if (qrNotificationFlags.isNotEmpty()) {
                val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
                executeDeviceShell(
                    "pm clear-permission-flags $packageName ${Manifest.permission.POST_NOTIFICATIONS} " +
                        qrNotificationFlags.joinToString(" "),
                )
            }
            if (::fixtureControlApp.isInitialized) fixtureControlApp.deleteAfterInstallationsReady()
            styleServer.close()
            styleThread.join(5_000)
        }
    }

    @Test
    fun signInUsesFirebaseAuthAndShowsOrganizerActions() {
        waitForReady("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        waitFor("start_activity_fab")
        compose.onNodeWithTag("start_activity_fab").assertIsDisplayed()
        assertEquals("$subject@example.test", FirebaseAuth.getInstance().currentUser?.email)
    }

    @Test
    fun chooserCancellationKeepsTheActorSignedOut() {
        credentialMode = "cancel"
        waitForReady("sign_in_fab")
        val before = requireNotNull(FirebaseAuth.getInstance().currentUser)
        assertTrue(before.isAnonymous)
        compose.onNodeWithTag("sign_in_fab").performClick()
        compose.waitUntil(30_000) { chooserReturned.get() }
        compose.onNodeWithTag("sign_in_fab").assertIsDisplayed()
        val after = requireNotNull(FirebaseAuth.getInstance().currentUser)
        assertTrue(after.isAnonymous)
        assertEquals(before.uid, after.uid)
    }

    @Test
    fun invalidCredentialDoesNotCreateAnAuthenticatedSession() {
        credentialMode = "invalid"
        waitForReady("sign_in_fab")
        val before = requireNotNull(FirebaseAuth.getInstance().currentUser)
        compose.onNodeWithTag("sign_in_fab").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Sign-in couldn't be completed. Try again.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        val after = requireNotNull(FirebaseAuth.getInstance().currentUser)
        assertTrue(after.isAnonymous)
        assertEquals(before.uid, after.uid)
    }

    @Test
    fun unsignedActorCannotStartAnActivity() {
        waitForReady("sign_in_fab")
        val user = requireNotNull(FirebaseAuth.getInstance().currentUser)
        assertTrue(user.isAnonymous)
        assertTrue(compose.onAllNodesWithTag("start_activity_fab").fetchSemanticsNodes().isEmpty())
        val inspection = fixture("countOrganizerActivities", "userId" to user.uid)
        assertEquals(0, (inspection["count"] as Number).toInt())
    }

    @Test
    fun authLossDuringCreateShowsAnErrorWithoutCreatingAnActivity() {
        waitForReady("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        waitForReady("start_activity_fab")
        val userId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
        FirebaseAuth.getInstance().signOut()

        compose.onNodeWithTag("start_activity_fab").performClick()
        waitForError()

        val inspection = fixture("countOrganizerActivities", "userId" to userId)
        assertEquals(0, (inspection["count"] as Number).toInt())
    }

    @Test
    fun invalidQrKeepsTheScannerOpenWithoutJoining() {
        launchQrActor("not-an-itur-activity-link")
        compose.onNodeWithTag("actor_emit_qr").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithTag("hail_organiser_fab").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun foreignTenantQrIsRejectedBeforeJoining() {
        val activityId = UUID.randomUUID().toString().replace("-", "").take(20)
        launchQrActor("https://itur.cat/t/another/a/$activityId")
        waitForText("This activity belongs to an organisation this version of Itur doesn't support")
        assertTrue(compose.onAllNodesWithTag("hail_organiser_fab").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun missingActivityQrShowsTheProductionNotFoundOutcome() {
        val missing = IturActivityId(UUID.randomUUID().toString().replace("-", "").take(20))
        launchQrActor(missing.url)
        qrStage("missing activity result") {
            waitForText("Activity ${missing.value} does not exist.")
        }
    }

    @Test
    fun terminalActivityQrIsRejectedByTheProductionService() {
        val organizer = createOrganizerActivity()
        try {
            fixture("setActivityStatus", "activityId" to organizer.activityId, "status" to "FINISHED")
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForError()
            assertTrue(compose.onAllNodesWithTag("hail_organiser_fab").fetchSemanticsNodes().isEmpty())
        } finally {
            organizer.close()
        }
    }

    @Test
    fun authenticationLossMakesAnOtherwiseValidQrJoinDenied() {
        val organizer = createOrganizerActivity()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url) {
                val participantId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
                fixture("deleteUser", "userId" to participantId)
                FirebaseAuth.getInstance().signOut()
                assertTrue("Expected the local Firebase session to be absent before scanning", FirebaseAuth.getInstance().currentUser == null)
            }
            try {
                qrStage("unsigned join result") { waitForText("Authentication required.") }
            } finally {
                val members = organizer.store.collection("activities").document(organizer.activityId)
                    .collection("participants")
                val actual = Tasks.await(members.get(Source.SERVER), 15, TimeUnit.SECONDS)
                val regainedSession = FirebaseAuth.getInstance().currentUser != null
                Log.i("ActorQrStage", "Auth loss result: sessionReestablished=$regainedSession, members=${actual.size()}")
                assertTrue("The lost or a replacement principal was admitted during the unsigned join", actual.isEmpty)
            }
            assertTrue(compose.onAllNodesWithTag("hail_organiser_fab").fetchSemanticsNodes().isEmpty())
        } finally {
            organizer.close()
        }
    }

    @Test
    fun organizerStartsAndFinishesAnActivityThroughTheApp() {
        waitForReady("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        waitForReady("start_activity_fab")
        compose.onNodeWithTag("start_activity_fab").performClick()
        waitForOutcome("show_qr_fab")

        val uid = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
        val activities = FirebaseFirestore.getInstance().collection("activities")
        val created = Tasks.await(activities.whereEqualTo("organizerId", uid).get(), 15, TimeUnit.SECONDS)
        assertEquals(1, created.size())
        val activity = created.documents.single()
        assertEquals("ONGOING", activity.getString("status"))

        compose.onNodeWithTag("stop_activity_fab").performClick()
        compose.onNodeWithTag("confirm_stop_activity").performClick()
        waitFor("start_activity_fab")
        val finished = Tasks.await(activity.reference.get(), 15, TimeUnit.SECONDS)
        assertEquals("FINISHED", finished.getString("status"))
    }

    @Test
    fun deniedLocationPermissionKeepsTheRealActivityWithoutStartingTheProvider() {
        waitForReady("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        waitForReady("start_activity_fab")
        scenario?.close()
        scenario = null
        val providerRequestsBeforeDeniedScreen = controlledLocation.requestCount.get()
        mapScenario = ActivityScenario.launch(HiltTestActivity::class.java)
        requireNotNull(mapScenario).onActivity { activity ->
            activity.setContent {
                IturTheme {
                    MapScreen(
                        locationPermissionCheck = { false },
                        locationPermissionRequest = { result -> result(false) },
                    )
                }
            }
        }
        waitForReady("start_activity_fab")
        compose.onNodeWithTag("start_activity_fab").performClick()
        waitForOutcome("show_qr_fab")
        val userId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
        val activities = Tasks.await(
            FirebaseFirestore.getInstance().collection("activities")
                .whereEqualTo("organizerId", userId)
                .get(),
            15,
            TimeUnit.SECONDS,
        )
        val activity = activities.documents.single()
        fixture("tagActivity", "activityId" to activity.id)

        assertEquals("ONGOING", activity.getString("status"))
        assertEquals(providerRequestsBeforeDeniedScreen, controlledLocation.requestCount.get())
        assertTrue(compose.onAllNodesWithTag("recenter_fab").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun controlledLocationIsSharedThroughTheRealFirebaseRepository() {
        grantLocationPermissions()
        val organizer = createOrganizerActivity()
        val peerApp = newFirebaseApp("camera-peer")
        val peerAuth = FirebaseAuth.getInstance(peerApp).also {
            it.useEmulator(AuthBuildConfig.FIREBASE_EMULATOR_HOST, AuthBuildConfig.FIREBASE_AUTH_EMULATOR_PORT.toInt())
        }
        try {
            Tasks.await(peerAuth.signInAnonymously(), 15, TimeUnit.SECONDS)
            val peerFunctions = FirebaseFunctions.getInstance(peerApp).also {
                it.useEmulator(DataBuildConfig.FIREBASE_EMULATOR_HOST, DataBuildConfig.FIREBASE_FUNCTIONS_EMULATOR_PORT.toInt())
            }
            Tasks.await(peerFunctions.getHttpsCallable("joinActivity").call(mapOf("activityId" to organizer.activityId)), 30, TimeUnit.SECONDS)
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            fixture(
                "seedLocation",
                "activityId" to organizer.activityId,
                "userId" to requireNotNull(organizer.auth.currentUser).uid,
                "latitude" to 41.3920,
                "longitude" to 2.1649,
            )
            fixture(
                "seedLocation",
                "activityId" to organizer.activityId,
                "userId" to requireNotNull(peerAuth.currentUser).uid,
                "latitude" to 41.3960,
                "longitude" to 2.1750,
            )
            compose.waitUntil(15_000) { controlledLocation.requestCount.get() > 0 }

            controlledLocation.emit(41.3874, 2.1686)

            val userId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
            val locations = FirebaseFirestore.getInstance().collection("locations")
            compose.waitUntil(15_000) {
                val matches = Tasks.await(
                    locations.whereEqualTo("activityId", organizer.activityId).get(),
                    15,
                    TimeUnit.SECONDS,
                )
                matches.size() == 3 && matches.documents.any { it.getString("userId") == userId }
            }
            waitFor("recenter_fab")
            try {
                // Membership refresh runs every 15 seconds; allow multiple real refreshes.
                compose.waitUntil(45_000) {
                    val text = mapAccessibilityDescriptions().joinToString("; ")
                    "self" in text && "organiser" in text && "participant" in text
                }
            } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Expected all map roles, observed ${mapAccessibilityDescriptions()}", failure)
            }
            val descriptions = mapAccessibilityDescriptions().joinToString("; ")
            assertTrue("Expected self marker role in: $descriptions", "self" in descriptions)
            assertTrue("Expected organiser marker role in: $descriptions", "organiser" in descriptions)
            assertTrue("Expected other participant marker role in: $descriptions", "participant" in descriptions)
            val activityBefore = activityData(organizer)
            val map = awaitActorMap()
            waitForCamera(map) { camera -> camera.near(41.3874, 2.1686) }
            val beforeGroup = establishTightSelfViewport(map)
            assertTrue("Initial viewport excludes self: $beforeGroup", beforeGroup.contains(41.3874, 2.1686))
            assertTrue("Initial viewport must exclude the peer: $beforeGroup", !beforeGroup.contains(41.3960, 2.1750))
            compose.onNodeWithTag("zoom_group_fab").performClick().assertIsSelected()
            waitForCamera(map, "group fit from $beforeGroup") { camera ->
                camera.contains(41.3874, 2.1686) &&
                    camera.contains(41.3920, 2.1649) &&
                    camera.contains(41.3960, 2.1750) &&
                    !camera.sameCamera(beforeGroup)
            }
            val groupCamera = settledCamera(map)
            assertTrue("Settled group viewport excludes a participant: $groupCamera", groupCamera.contains(41.3874, 2.1686) && groupCamera.contains(41.3920, 2.1649) && groupCamera.contains(41.3960, 2.1750))
            assertTrue("Group camera did not move: $beforeGroup -> $groupCamera", !groupCamera.sameCamera(beforeGroup))
            assertTrue("Group camera is already centered on self: $groupCamera", !groupCamera.near(41.3874, 2.1686))
            compose.onNodeWithTag("recenter_fab").performClick().assertIsSelected()
            waitForCamera(map, "recenter from $groupCamera") { camera -> camera.near(41.3874, 2.1686) && !camera.sameCamera(groupCamera) }
            val recentered = settledCamera(map)
            assertTrue("Settled camera did not recenter: $recentered", recentered.near(41.3874, 2.1686))
            assertTrue("Recenter did not move the camera: $groupCamera -> $recentered", !recentered.sameCamera(groupCamera))
            compose.onNodeWithTag("zoom_group_fab").assertIsNotSelected()
            assertEquals(activityBefore, activityData(organizer))
        } finally {
            peerAuth.currentUser?.let { runCatching { Tasks.await(it.delete(), 15, TimeUnit.SECONDS) } }
            peerApp.deleteAfterInstallationsReady()
            organizer.close()
        }
    }

    @Test
    fun unavailableLocationProviderOffersActorRetry() {
        signInAndStartActivity()
        scenario?.close()
        scenario = null
        controlledLocation.requestFailure = IllegalStateException("provider disabled by actor")
        val providerRequestsBeforeFailure = controlledLocation.requestCount.get()
        mapScenario = ActivityScenario.launch(HiltTestActivity::class.java)
        requireNotNull(mapScenario).onActivity { activity ->
            activity.setContent { IturTheme { MapScreen() } }
        }

        compose.waitUntil(15_000) {
            controlledLocation.requestCount.get() > providerRequestsBeforeFailure
        }
        waitForText("Location provider is unavailable.")
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test
    fun absentGroupLocationsKeepGroupTrackingUsable() {
        val organizer = createOrganizerActivity()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")

            val locations = Tasks.await(
                organizer.store.collection("locations")
                    .whereEqualTo("activityId", organizer.activityId)
                    .get(),
                15,
                TimeUnit.SECONDS,
            )
            assertTrue(locations.isEmpty)
            val beforeData = activityData(organizer)
            val map = awaitActorMap()
            val before = settledCamera(map)
            compose.onNodeWithTag("zoom_group_fab").assertIsNotSelected().performClick()
            waitForText("No group locations are available yet.")
            compose.onNodeWithTag("zoom_group_fab").assertIsNotSelected()
            Thread.sleep(1_000)
            val after = settledCamera(map)
            assertTrue("Empty group changed camera: $before -> $after", before.sameCamera(after))
            assertEquals(beforeData, activityData(organizer))
        } finally {
            organizer.close()
        }
    }

    @Test
    fun absentSelfLocationKeepsRecenterDegraded() {
        val organizer = createOrganizerActivity()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")

            val beforeData = activityData(organizer)
            val map = awaitActorMap()
            val cameraBefore = settledCamera(map)
            compose.onNodeWithTag("recenter_fab").assertIsNotSelected().performClick()
            waitForText("Your location is not available yet.")
            compose.onNodeWithTag("recenter_fab").assertIsNotSelected()
            val cameraAfter = settledCamera(map)
            assertTrue("Absent self location changed camera: $cameraBefore -> $cameraAfter", cameraBefore.sameCamera(cameraAfter))
            assertEquals(beforeData, activityData(organizer))
        } finally {
            organizer.close()
        }
    }

    @Test
    fun oversizedLocationDocumentWriteFailureOffersRetry() {
        grantLocationPermissions()
        val organizer = createOrganizerActivity()
        try {
            val providerRequestsBeforeJoin = controlledLocation.requestCount.get()
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            compose.waitUntil(15_000) {
                controlledLocation.requestCount.get() > providerRequestsBeforeJoin
            }
            val participantId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
            fixture(
                "seedLocationWriteFailure",
                "activityId" to organizer.activityId,
                "userId" to participantId,
            )

            controlledLocation.emit(41.3874, 2.1686)

            waitForText("Location sharing is temporarily unavailable.")
            waitFor("map_state_recoverable_error")
        } finally {
            organizer.close()
        }
    }

    @Test
    fun participantJoinsByControlledQrAndLeavesThroughTheApp() {
        val fixtureApp = newFirebaseApp("organizer")
        val organizerAuth = FirebaseAuth.getInstance(fixtureApp).also {
            it.useEmulator(AuthBuildConfig.FIREBASE_EMULATOR_HOST, AuthBuildConfig.FIREBASE_AUTH_EMULATOR_PORT.toInt())
        }
        try {
            Tasks.await(
                organizerAuth.createUserWithEmailAndPassword("organizer-${UUID.randomUUID()}@example.test", "correct-horse-battery-staple"),
                15,
                TimeUnit.SECONDS,
            )
            val functions = FirebaseFunctions.getInstance(fixtureApp).also {
                it.useEmulator(
                    DataBuildConfig.FIREBASE_EMULATOR_HOST,
                    DataBuildConfig.FIREBASE_FUNCTIONS_EMULATOR_PORT.toInt(),
                )
            }
            val result = Tasks.await(functions.getHttpsCallable("startActivity").call(emptyMap<String, Any>()), 30, TimeUnit.SECONDS)
            val activityId = requireNotNull((result.data as? Map<*, *>)?.get("activityId") as? String)
            fixture("tagActivity", "activityId" to activityId)
            val organizerId = requireNotNull(organizerAuth.currentUser).uid
            scenario?.close()
            scenario = null
            mapScenario = ActivityScenario.launch(HiltTestActivity::class.java)
            requireNotNull(mapScenario).onActivity { activity ->
                activity.setContent {
                    IturTheme {
                        MapScreen(qrScanSheet = { _, onScan ->
                            Button(onClick = { onScan(IturActivityId(activityId).url) }, modifier = Modifier.testTag("actor_emit_qr")) {
                                Text("Scan fixture QR")
                            }
                        })
                    }
                }
            }
            waitForReady("join_activity_fab")
            compose.onNodeWithTag("join_activity_fab").performClick()
            waitFor("actor_emit_qr")
            compose.onNodeWithTag("actor_emit_qr").performClick()
            waitForOutcome("hail_organiser_fab")

            val participantId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
            val fixtureStore = FirebaseFirestore.getInstance(fixtureApp).also {
                it.useEmulator(
                    DataBuildConfig.FIREBASE_EMULATOR_HOST,
                    DataBuildConfig.FIREBASE_FIRESTORE_EMULATOR_PORT.toInt(),
                )
            }
            val participant = fixtureStore.collection("activities").document(activityId)
                .collection("participants").document(participantId)
            assertEquals(true, Tasks.await(participant.get(), 15, TimeUnit.SECONDS).exists())
            compose.onNodeWithTag("stop_activity_fab").performClick()
            waitFor("join_activity_fab")
            assertEquals(false, Tasks.await(participant.get(), 15, TimeUnit.SECONDS).exists())
            assertEquals(organizerId, requireNotNull(organizerAuth.currentUser).uid)
        } finally {
            mapScenario?.close()
            mapScenario = null
            organizerAuth.currentUser?.let { Tasks.await(it.delete(), 15, TimeUnit.SECONDS) }
            fixtureApp.deleteAfterInstallationsReady()
        }
    }

    @Test
    fun participantWritesAndClearsSafetyThroughTheProductionService() {
        val organizer = createOrganizerActivity()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            val participantId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
            val signal = organizer.store.collection("activities").document(organizer.activityId)
                .collection("participantSignals").document(participantId)

            compose.onNodeWithTag("hail_organiser_fab").performClick()
            compose.waitUntil(15_000) {
                Tasks.await(signal.get(), 15, TimeUnit.SECONDS).getString("signal") == "NEEDS_HELP"
            }

            waitFor("safety_ok_fab")
            compose.onNodeWithTag("safety_ok_fab").performClick()
            compose.waitUntil(15_000) {
                val cleared = Tasks.await(signal.get(), 15, TimeUnit.SECONDS)
                cleared.exists() && cleared.getString("signal") == null
            }
        } finally {
            organizer.close()
        }
    }

    @Test
    fun organizerRoleCannotPublishAParticipantSafetySignal() {
        signInAndStartActivity()

        assertTrue(compose.onAllNodesWithTag("hail_organiser_fab").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithTag("safety_delayed_fab").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithTag("safety_ok_fab").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun terminalActivityRejectsParticipantSafetyWrite() {
        val organizer = createOrganizerActivity()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            fixture("setActivityStatus", "activityId" to organizer.activityId, "status" to "FINISHED")

            compose.onNodeWithTag("hail_organiser_fab").performClick()

            waitForText("Your safety status could not be updated. Please try again.")
        } finally {
            organizer.close()
        }
    }

    @Test
    fun departedMemberCannotPublishASafetySignal() {
        val organizer = createOrganizerActivity()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            val participantId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
            fixture(
                "removeParticipant",
                "activityId" to organizer.activityId,
                "userId" to participantId,
            )

            compose.onNodeWithTag("hail_organiser_fab").performClick()

            waitForText("Your safety status could not be updated. Please try again.")
        } finally {
            organizer.close()
        }
    }

    @Test
    fun participantLeaveFailureRemainsRetryable() {
        val organizer = createOrganizerActivity()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            fixture("deleteActivity", "activityId" to organizer.activityId)

            compose.onNodeWithTag("stop_activity_fab").performClick()

            waitForText("Failed to leave activity ${organizer.activityId}")
            waitFor("map_state_recoverable_error")
        } finally {
            organizer.close()
        }
    }

    @Test
    fun organizerFinishFailureRemainsRetryable() {
        val activity = signInAndStartActivity()
        fixture("deleteActivity", "activityId" to activity.id)

        compose.onNodeWithTag("stop_activity_fab").performClick()
        compose.onNodeWithTag("confirm_stop_activity").performClick()

        waitForText("Failed to leave activity ${activity.id}")
        waitFor("map_state_recoverable_error")
    }

    @Test
    fun operatorBroadcastAppearsThroughTheProductionService() {
        val organizer = createOrganizerActivity()
        val message = "Return to checkpoint ${UUID.randomUUID()}"
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")

            sendOperatorBroadcast(organizer.activityId, message)

            waitForText("Alert: $message")
        } finally {
            organizer.close()
        }
    }

    @Test
    fun notificationPermissionDenialKeepsTheInAppBroadcast() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        val organizer = createOrganizerActivity()
        val message = "Permission fallback ${UUID.randomUUID()}"
        try {
            assertEquals(
                PackageManager.PERMISSION_DENIED,
                ContextCompat.checkSelfPermission(
                    InstrumentationRegistry.getInstrumentation().targetContext,
                    Manifest.permission.POST_NOTIFICATIONS,
                ),
            )
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")

            sendOperatorBroadcast(organizer.activityId, message)

            waitForText("Alert: $message")
        } finally {
            clearNotificationPermissionUserDecision()
            organizer.close()
        }
    }

    @Test
    fun broadcastReadRetriesAfterTheRealFirestoreTransportRecovers() {
        val organizer = createOrganizerActivity()
        val message = "Retry broadcast ${UUID.randomUUID()}"
        val firestore = FirebaseFirestore.getInstance()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            Tasks.await(firestore.disableNetwork(), 15, TimeUnit.SECONDS)
            sendOperatorBroadcast(organizer.activityId, message)
            assertTrue(compose.onAllNodesWithText("Alert: $message").fetchSemanticsNodes().isEmpty())

            Tasks.await(firestore.enableNetwork(), 15, TimeUnit.SECONDS)

            waitForText("Alert: $message")
        } finally {
            runCatching { Tasks.await(firestore.enableNetwork(), 15, TimeUnit.SECONDS) }
            organizer.close()
        }
    }

    @Test
    fun leavingCancelsPendingBroadcastDelivery() {
        val organizer = createOrganizerActivity()
        val message = "Must not arrive ${UUID.randomUUID()}"
        val firestore = FirebaseFirestore.getInstance()
        try {
            launchQrActor(IturActivityId(organizer.activityId).url)
            waitForOutcome("hail_organiser_fab")
            Tasks.await(firestore.disableNetwork(), 15, TimeUnit.SECONDS)
            sendOperatorBroadcast(organizer.activityId, message)

            compose.onNodeWithTag("stop_activity_fab").performClick()
            waitFor("join_activity_fab")
            Tasks.await(firestore.enableNetwork(), 15, TimeUnit.SECONDS)
            Thread.sleep(ACTOR_BROADCAST_POLL_INTERVAL_MS * 3)

            assertTrue(compose.onAllNodesWithText(message).fetchSemanticsNodes().isEmpty())
        } finally {
            runCatching { Tasks.await(firestore.enableNetwork(), 15, TimeUnit.SECONDS) }
            organizer.close()
        }
    }

    private fun waitFor(tag: String) {
        try {
            compose.waitUntil(30_000) {
                hasTag(tag)
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            runCatching { compose.onRoot(useUnmergedTree = true).printToLog("ActorE2E-$tag") }
            throw failure
        }
    }

    private fun mapAccessibilityDescriptions(): List<String> = compose.onAllNodes(
        hasContentDescription("Participant locations.", substring = true),
        useUnmergedTree = true,
    ).fetchSemanticsNodes().flatMap { node ->
        node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
    }

    private fun awaitActorMap(): MapLibreMap {
        val result = AtomicReference<MapLibreMap>()
        compose.waitUntil(30_000) {
            if (result.get() == null) {
                requireNotNull(mapScenario).onActivity { activity ->
                    findMapView(activity.window.decorView)?.getMapAsync { result.set(it) }
                }
            }
            result.get() != null
        }
        return requireNotNull(result.get())
    }

    private fun findMapView(view: View): MapView? {
        if (view is MapView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findMapView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun cameraSnapshot(map: MapLibreMap): ActorCameraSnapshot {
        val result = AtomicReference<ActorCameraSnapshot>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val camera = map.cameraPosition
            val target = requireNotNull(camera.target)
            result.set(ActorCameraSnapshot(target.latitude, target.longitude, camera.zoom, camera.bearing, camera.tilt, map.projection.visibleRegion.latLngBounds))
        }
        return requireNotNull(result.get())
    }

    private fun waitForCamera(map: MapLibreMap, description: String = "camera", condition: (ActorCameraSnapshot) -> Boolean) {
        try {
            compose.waitUntil(30_000) { condition(cameraSnapshot(map)) }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for $description; last=${cameraSnapshot(map)}", failure)
        }
    }

    private fun settledCamera(map: MapLibreMap): ActorCameraSnapshot {
        var previous = cameraSnapshot(map)
        var unchanged = 0
        repeat(40) {
            Thread.sleep(100)
            val current = cameraSnapshot(map)
            unchanged = if (current.sameCamera(previous)) unchanged + 1 else 0
            if (unchanged >= 5) return current
            previous = current
        }
        throw AssertionError("Map camera did not settle: $previous")
    }

    private fun establishTightSelfViewport(map: MapLibreMap): ActorCameraSnapshot {
        var camera = settledCamera(map)
        repeat(16) {
            if (!camera.contains(41.3960, 2.1750)) return camera
            compose.onNodeWithTag("map_surface").performTouchInput { doubleClick(center) }
            camera = settledCamera(map)
        }
        throw AssertionError("Actor zoom gestures did not exclude the peer: $camera")
    }

    private fun activityData(organizer: OrganizerFixture): Pair<Map<String, Any?>?, Map<String, Map<String, Any?>?>> {
        val activity = organizer.store.collection("activities").document(organizer.activityId)
        val data = Tasks.await(activity.get(), 15, TimeUnit.SECONDS).data
        val members = Tasks.await(activity.collection("participants").get(), 15, TimeUnit.SECONDS)
            .documents.associate { it.id to it.data }
        return data to members
    }
    private fun waitForText(text: String) {
        try {
            compose.waitUntil(30_000) {
                hasText(text)
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            runCatching { compose.onRoot(useUnmergedTree = true).printToLog("ActorE2E-text") }
            throw failure
        }
    }

    private fun waitForError() = compose.waitUntil(30_000) {
        hasTag("map_state_error") || hasTag("map_state_recoverable_error")
    }

    private fun waitForOutcome(tag: String) {
        compose.waitUntil(30_000) {
            hasTag(tag) || hasTag("map_state_error") || hasTag("map_state_recoverable_error")
        }
        if (!hasTag(tag)) {
            runCatching { compose.onRoot(useUnmergedTree = true).printToLog("ActorE2E-$tag-outcome") }
            throw AssertionError("Actor flow entered an error state before showing $tag")
        }
    }

    private fun waitForReady(tag: String) = compose.waitUntil(30_000) {
        health.checkGeneration.value > 0 &&
            health.services.value.all { it.status == BackendHealthStatus.WORKING } &&
            hasTag(tag) &&
            !hasText("Service unavailable")
    }

    private fun setNotificationPermissionDeniedByUser() {
        val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        executeDeviceShell("pm revoke $packageName ${Manifest.permission.POST_NOTIFICATIONS}")
        executeDeviceShell(
            "pm set-permission-flags $packageName ${Manifest.permission.POST_NOTIFICATIONS} user-set user-fixed",
        )
    }

    private fun clearNotificationPermissionUserDecision() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        executeDeviceShell(
            "pm clear-permission-flags $packageName ${Manifest.permission.POST_NOTIFICATIONS} user-set user-fixed",
        )
    }

    private fun executeDeviceShell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    private fun hasTag(tag: String): Boolean = runCatching {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)

    private fun hasText(text: String): Boolean = runCatching {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)

    private fun encode(value: String): String = Base64.encodeToString(
        value.toByteArray(Charsets.UTF_8),
        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
    )

    private fun fixture(operation: String, vararg values: Pair<String, Any?>): Map<*, *> {
        val lease = InstrumentationRegistry.getArguments().getString("fixtureLease")
            ?: error("fixtureLease instrumentation argument is required")
        val request = mutableMapOf<String, Any?>("lease" to lease, "operation" to operation)
        request.putAll(values)
        val response = Tasks.await(
            fixtureFunctions.getHttpsCallable("actorFixture").call(request),
            30,
            TimeUnit.SECONDS,
        )
        return response.data as? Map<*, *> ?: emptyMap<String, Any?>()
    }

    private fun newFirebaseApp(role: String): FirebaseApp = FirebaseApp.initializeApp(
        ApplicationProvider.getApplicationContext(),
        FirebaseOptions.Builder().setProjectId("demo-itur")
            .setApplicationId("1:1234567890:android:${role}${UUID.randomUUID()}")
            .setApiKey("AIzaSy000000000000000000000000000000000").build(),
        "actor-$role-${UUID.randomUUID()}",
    ).also(FirebaseApp::awaitInstallationId)

    private fun createOrganizerActivity(): OrganizerFixture {
        val app = newFirebaseApp("organizer")
        val auth = FirebaseAuth.getInstance(app).also {
            it.useEmulator(
                AuthBuildConfig.FIREBASE_EMULATOR_HOST,
                AuthBuildConfig.FIREBASE_AUTH_EMULATOR_PORT.toInt(),
            )
        }
        Tasks.await(
            auth.createUserWithEmailAndPassword(
                "organizer-${UUID.randomUUID()}@example.test",
                "correct-horse-battery-staple",
            ),
            15,
            TimeUnit.SECONDS,
        )
        val functions = FirebaseFunctions.getInstance(app).also {
            it.useEmulator(
                DataBuildConfig.FIREBASE_EMULATOR_HOST,
                DataBuildConfig.FIREBASE_FUNCTIONS_EMULATOR_PORT.toInt(),
            )
        }
        val result = Tasks.await(
            functions.getHttpsCallable("startActivity").call(emptyMap<String, Any>()),
            30,
            TimeUnit.SECONDS,
        )
        val activityId = requireNotNull((result.data as? Map<*, *>)?.get("activityId") as? String)
        fixture("tagActivity", "activityId" to activityId)
        val store = FirebaseFirestore.getInstance(app).also {
            it.useEmulator(
                DataBuildConfig.FIREBASE_EMULATOR_HOST,
                DataBuildConfig.FIREBASE_FIRESTORE_EMULATOR_PORT.toInt(),
            )
        }
        return OrganizerFixture(app, auth, functions, store, activityId)
    }

    private fun signInAndStartActivity(): com.google.firebase.firestore.DocumentSnapshot {
        waitForReady("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        waitForReady("start_activity_fab")
        compose.onNodeWithTag("start_activity_fab").performClick()
        waitForOutcome("show_qr_fab")
        val userId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
        val activities = Tasks.await(
            FirebaseFirestore.getInstance().collection("activities")
                .whereEqualTo("organizerId", userId)
                .get(),
            15,
            TimeUnit.SECONDS,
        )
        assertEquals(1, activities.size())
        val activity = activities.documents.single()
        fixture("tagActivity", "activityId" to activity.id)
        return activity
    }

    private fun grantLocationPermissions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.ACCESS_COARSE_LOCATION)
        instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun settleNotificationsForModernQrChecks() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            testName.methodName !in MODERN_QR_CHECKS
        ) {
            return
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) return

        fun permissionState(): String = executeDeviceShell("dumpsys package ${context.packageName}")
            .lineSequence()
            .first { "$permission: granted=false" in it }

        val priorState = permissionState()
        qrNotificationFlags = listOf("user-set", "user-fixed").filterNot {
            it.replace('-', '_').uppercase() in priorState
        }
        if (qrNotificationFlags.isNotEmpty()) {
            executeDeviceShell(
                "pm set-permission-flags ${context.packageName} $permission " +
                    qrNotificationFlags.joinToString(" "),
            )
        }
        val settledState = permissionState()
        assertTrue("Expected a settled notification denial before launch", "USER_SET" in settledState && "USER_FIXED" in settledState)
    }

    private fun sendOperatorBroadcast(activityId: String, message: String) {
        val app = newFirebaseApp("operator")
        val auth = FirebaseAuth.getInstance(app).also {
            it.useEmulator(
                AuthBuildConfig.FIREBASE_EMULATOR_HOST,
                AuthBuildConfig.FIREBASE_AUTH_EMULATOR_PORT.toInt(),
            )
        }
        try {
            Tasks.await(
                auth.createUserWithEmailAndPassword(
                    "operator-${UUID.randomUUID()}@example.test",
                    "correct-horse-battery-staple",
                ),
                15,
                TimeUnit.SECONDS,
            )
            val user = requireNotNull(auth.currentUser)
            fixture("setAdminClaim", "userId" to user.uid)
            Tasks.await(user.getIdToken(true), 15, TimeUnit.SECONDS)
            val functions = FirebaseFunctions.getInstance(app).also {
                it.useEmulator(
                    DataBuildConfig.FIREBASE_EMULATOR_HOST,
                    DataBuildConfig.FIREBASE_FUNCTIONS_EMULATOR_PORT.toInt(),
                )
            }
            Tasks.await(
                functions.getHttpsCallable("sendBroadcast").call(
                    mapOf("activityId" to activityId, "message" to message),
                ),
                30,
                TimeUnit.SECONDS,
            )
        } finally {
            auth.currentUser?.let { runCatching { Tasks.await(it.delete(), 15, TimeUnit.SECONDS) } }
            app.deleteAfterInstallationsReady()
        }
    }

    private fun launchQrActor(code: String, beforeScan: () -> Unit = {}) {
        scenario?.close()
        scenario = null
        mapScenario = ActivityScenario.launch(HiltTestActivity::class.java)
        requireNotNull(mapScenario).onActivity { activity ->
            activity.setContent {
                CompositionLocalProvider(LocalBroadcastPollIntervalMillis provides ACTOR_BROADCAST_POLL_INTERVAL_MS) {
                    IturTheme {
                        MapScreen(qrScanSheet = { _, onScan ->
                            Button(
                                onClick = { onScan(code) },
                                modifier = Modifier.testTag("actor_emit_qr"),
                            ) {
                                Text("Scan fixture QR")
                            }
                        })
                    }
                }
            }
        }
        qrStage("join entry ready") { waitForReady("join_activity_fab") }
        qrStage("scanner ready") {
            compose.onNodeWithTag("join_activity_fab").performClick()
            waitFor("actor_emit_qr")
        }
        beforeScan()
        qrStage("scan submitted") { compose.onNodeWithTag("actor_emit_qr").performClick() }
    }

    private fun qrStage(label: String, action: () -> Unit) {
        try {
            action()
            Log.i("ActorQrStage", "${testName.methodName}: $label")
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val focus = runCatching {
                InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.packageName
            }.getOrNull()
            throw AssertionError("${testName.methodName}: $label timed out, focused package=$focus", failure)
        }
    }
}

private const val ACTOR_BROADCAST_POLL_INTERVAL_MS = 100L
private val MODERN_QR_CHECKS = setOf(
    "authenticationLossMakesAnOtherwiseValidQrJoinDenied",
    "missingActivityQrShowsTheProductionNotFoundOutcome",
)

private data class ActorCameraSnapshot(
    val latitude: Double,
    val longitude: Double,
    val zoom: Double,
    val bearing: Double,
    val tilt: Double,
    val bounds: LatLngBounds,
) {
    fun contains(latitude: Double, longitude: Double): Boolean = bounds.contains(LatLng(latitude, longitude))
    fun near(latitude: Double, longitude: Double): Boolean = abs(this.latitude - latitude) < 0.0001 && abs(this.longitude - longitude) < 0.0001
    fun sameCamera(other: ActorCameraSnapshot): Boolean = abs(latitude - other.latitude) < 0.000001 &&
        abs(longitude - other.longitude) < 0.000001 &&
        abs(zoom - other.zoom) < 0.000001 &&
        abs(bearing - other.bearing) < 0.000001 &&
        abs(tilt - other.tilt) < 0.000001
}

private data class OrganizerFixture(
    val app: FirebaseApp,
    val auth: FirebaseAuth,
    val functions: FirebaseFunctions,
    val store: FirebaseFirestore,
    val activityId: String,
) {
    fun close() {
        auth.currentUser?.let { runCatching { Tasks.await(it.delete(), 15, TimeUnit.SECONDS) } }
        app.deleteAfterInstallationsReady()
    }
}

private fun FirebaseApp.awaitInstallationId() {
    // Functions resolves a Firebase Installations ID on a background executor. Complete
    // that first lookup while this secondary app is alive so deletion cannot race the
    // executor's later read of the FirebaseApp application context.
    Tasks.await(FirebaseInstallations.getInstance(this).id, 15, TimeUnit.SECONDS)
}

private fun FirebaseApp.deleteAfterInstallationsReady() {
    // The cached lookup also makes teardown fail synchronously instead of crashing a later
    // instrumentation case if Firebase changes the initialization behavior.
    awaitInstallationId()
    delete()
}

class ActorLocationClient : LocationClient {
    private var callback: ((Location) -> Unit)? = null
    var requestFailure: Throwable? = null
    val requestCount = AtomicInteger()

    override fun requestUpdates(intervalMillis: Long, onLocation: (Location) -> Unit) {
        requestCount.incrementAndGet()
        requestFailure?.let { throw it }
        callback = onLocation
    }

    override fun removeUpdates(onLocation: (Location) -> Unit) {
        if (callback === onLocation) callback = null
    }

    fun emit(latitude: Double, longitude: Double) {
        callback?.invoke(
            Location("actor").also {
                it.latitude = latitude
                it.longitude = longitude
            },
        )
    }
}

private const val NOTIFICATION_DENIAL_TEST = "notificationPermissionDenialKeepsTheInAppBroadcast"

private fun actorPermissions(methodName: String?): Array<String> = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    add(Manifest.permission.CAMERA)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && methodName != NOTIFICATION_DENIAL_TEST) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}.toTypedArray()
