/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package cat.itur.app

import android.Manifest
import android.content.Context
import android.util.Base64
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import cat.itur.app.core.auth.repository.GoogleCredentialSource
import cat.itur.app.core.auth.config.GoogleSignInConfig
import cat.itur.app.core.auth.health.FirebaseAuthBackendHealthCheck
import cat.itur.app.core.auth.repository.FirebaseUserRepository
import cat.itur.app.core.data.health.BackendHealthCheck
import cat.itur.app.core.data.health.FirestoreBackendHealthCheck
import cat.itur.app.core.data.repository.ActivityRepository
import cat.itur.app.core.data.repository.FirebaseActivityRepository
import cat.itur.app.core.data.repository.FirebaseLocationRepository
import cat.itur.app.core.data.repository.LocationRepository
import cat.itur.app.core.data.repository.ParticipantSignalRepository
import cat.itur.app.core.data.repository.UserRepository
import cat.itur.app.di.AppConfigModule
import cat.itur.app.feature.map.config.LocationUpdateConfig
import cat.itur.app.feature.map.config.MapStyleConfig
import cat.itur.app.feature.map.health.BackendHealthRecoveryCoordinator
import cat.itur.app.feature.map.health.MapStyleBackendHealthCheck
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.url
import cat.itur.app.core.ui.theme.IturTheme
import cat.itur.app.feature.map.HiltTestActivity
import cat.itur.app.feature.map.ui.MapScreen
import com.google.android.gms.tasks.Tasks
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.functions.FirebaseFunctions
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer
import java.util.UUID
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.concurrent.thread

/** The chooser is controlled; the app, Firebase repository and Auth emulator remain real. */
@HiltAndroidTest
@UninstallModules(AppConfigModule::class)
class FirebaseActorSignInTest {
    @Inject lateinit var health: BackendHealthRecoveryCoordinator
    @Inject lateinit var userRepository: UserRepository
    @Inject lateinit var activityRepository: ActivityRepository
    @Inject lateinit var locationRepository: LocationRepository
    @Inject lateinit var signalRepository: ParticipantSignalRepository
    @Inject lateinit var healthChecks: Set<@JvmSuppressWildcards BackendHealthCheck>
    private val subject = "actor-${UUID.randomUUID()}"
    private var credentialMode = "valid"
    private val chooserReturned = AtomicBoolean(false)
    private val styleServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val styleThread = thread(name = "actor-style-fixture", isDaemon = true) {
        while (!styleServer.isClosed) {
            val socket = try { styleServer.accept() } catch (_: java.io.IOException) { break }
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

    @BindValue @JvmField val mapStyle = MapStyleConfig("http://127.0.0.1:${styleServer.localPort}/style.json")
    @BindValue @JvmField val signInConfig = GoogleSignInConfig("actor-test")
    @BindValue @JvmField val locationConfig = LocationUpdateConfig(2_000L)

    @BindValue
    @JvmField
    val credentials: GoogleCredentialSource = object : GoogleCredentialSource() {
        override suspend fun getCredential(context: Context, request: GetCredentialRequest): GetCredentialResponse {
            chooserReturned.set(true)
            if (credentialMode == "cancel") throw GetCredentialCancellationException("cancelled by actor")
            val now = System.currentTimeMillis() / 1000
            val header = encode("""{"alg":"none","typ":"JWT"}""")
            val payload = encode("""{"iss":"https://accounts.google.com","aud":"actor-test","sub":"$subject","email":"$subject@example.test","email_verified":true,"iat":$now,"exp":${now + 3600}}""")
            val credential = GoogleIdTokenCredential.Builder()
                .setId("$subject@example.test")
                .setIdToken(if (credentialMode == "invalid") "invalid-token" else "$header.$payload.")
                .build()
            return GetCredentialResponse(CustomCredential(credential.type, credential.data))
        }
    }

    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val permissions = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.CAMERA,
        Manifest.permission.POST_NOTIFICATIONS,
    )
    @get:Rule(order = 2) val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun launch() {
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
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After
    fun cleanup() {
        try {
            scenario?.close()
            FirebaseAuth.getInstance().currentUser?.let { Tasks.await(it.delete(), 15, TimeUnit.SECONDS) }
            FirebaseAuth.getInstance().signOut()
        } finally {
            styleServer.close()
            styleThread.join(5_000)
        }
    }

    @Test
    fun signInUsesFirebaseAuthAndShowsOrganizerActions() {
        waitFor("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        waitFor("start_activity_fab")
        compose.onNodeWithTag("start_activity_fab").assertIsDisplayed()
        assertEquals("$subject@example.test", FirebaseAuth.getInstance().currentUser?.email)
    }

    @Test
    fun chooserCancellationKeepsTheActorSignedOut() {
        credentialMode = "cancel"
        waitFor("sign_in_fab")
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
        waitFor("sign_in_fab")
        val before = requireNotNull(FirebaseAuth.getInstance().currentUser)
        compose.onNodeWithTag("sign_in_fab").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Sign-in isn’t configured for this app.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        val after = requireNotNull(FirebaseAuth.getInstance().currentUser)
        assertTrue(after.isAnonymous)
        assertEquals(before.uid, after.uid)
    }

    @Test
    fun organizerStartsAndFinishesAnActivityThroughTheApp() {
        waitFor("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        waitFor("start_activity_fab")
        compose.onNodeWithTag("start_activity_fab").performClick()
        waitFor("show_qr_fab")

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
    fun participantJoinsByControlledQrAndLeavesThroughTheApp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixtureApp = FirebaseApp.initializeApp(
            context,
            FirebaseOptions.Builder().setProjectId("demo-itur")
                .setApplicationId("1:1234567890:android:organizerfixture")
                .setApiKey("AIzaSy000000000000000000000000000000000").build(),
            "actor-organizer-${UUID.randomUUID()}",
        )
        val organizerAuth = FirebaseAuth.getInstance(fixtureApp).also { it.useEmulator("10.0.2.2", 42005) }
        var mapScenario: ActivityScenario<HiltTestActivity>? = null
        try {
            Tasks.await(
                organizerAuth.createUserWithEmailAndPassword("organizer-${UUID.randomUUID()}@example.test", "correct-horse-battery-staple"),
                15,
                TimeUnit.SECONDS,
            )
            val functions = FirebaseFunctions.getInstance(fixtureApp).also { it.useEmulator("10.0.2.2", 42007) }
            val result = Tasks.await(functions.getHttpsCallable("startActivity").call(emptyMap<String, Any>()), 30, TimeUnit.SECONDS)
            val activityId = requireNotNull((result.data as? Map<*, *>)?.get("activityId") as? String)
            val organizerId = requireNotNull(organizerAuth.currentUser).uid
            scenario?.close()
            scenario = null
            mapScenario = ActivityScenario.launch(HiltTestActivity::class.java)
            mapScenario.onActivity { activity ->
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
            waitFor("join_activity_fab")
            compose.onNodeWithTag("join_activity_fab").performClick()
            waitFor("actor_emit_qr")
            compose.onNodeWithTag("actor_emit_qr").performClick()
            waitFor("hail_organiser_fab")

            val participantId = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
            val fixtureStore = FirebaseFirestore.getInstance(fixtureApp).also { it.useEmulator("10.0.2.2", 42006) }
            val participant = fixtureStore.collection("activities").document(activityId)
                .collection("participants").document(participantId)
            assertEquals(true, Tasks.await(participant.get(), 15, TimeUnit.SECONDS).exists())
            compose.onNodeWithTag("stop_activity_fab").performClick()
            waitFor("join_activity_fab")
            assertEquals(false, Tasks.await(participant.get(), 15, TimeUnit.SECONDS).exists())
            assertEquals(organizerId, requireNotNull(organizerAuth.currentUser).uid)
        } finally {
            mapScenario?.close()
            organizerAuth.currentUser?.let { Tasks.await(it.delete(), 15, TimeUnit.SECONDS) }
            fixtureApp.delete()
        }
    }

    private fun waitFor(tag: String) = compose.waitUntil(30_000) {
        health.checkGeneration.value > 0 &&
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() &&
            compose.onAllNodesWithText("Service unavailable").fetchSemanticsNodes().isEmpty()
    }

    private fun encode(value: String): String = Base64.encodeToString(
        value.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
    )
}
