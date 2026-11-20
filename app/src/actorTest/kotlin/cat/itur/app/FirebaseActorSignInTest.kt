/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package cat.itur.app

import android.Manifest
import android.content.Context
import android.util.Base64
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
import cat.itur.app.di.AppConfigModule
import cat.itur.app.feature.map.config.LocationUpdateConfig
import cat.itur.app.feature.map.config.MapStyleConfig
import cat.itur.app.feature.map.health.BackendHealthRecoveryCoordinator
import com.google.android.gms.tasks.Tasks
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        compose.onNodeWithTag("sign_in_fab").performClick()
        compose.waitUntil(30_000) { chooserReturned.get() }
        compose.onNodeWithTag("sign_in_fab").assertIsDisplayed()
        assertNull(FirebaseAuth.getInstance().currentUser)
    }

    @Test
    fun invalidCredentialDoesNotCreateAnAuthenticatedSession() {
        credentialMode = "invalid"
        waitFor("sign_in_fab")
        compose.onNodeWithTag("sign_in_fab").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Sign-in isn’t configured for this app.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertNull(FirebaseAuth.getInstance().currentUser)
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

    private fun waitFor(tag: String) = compose.waitUntil(30_000) {
        health.checkGeneration.value > 0 &&
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() &&
            compose.onAllNodesWithText("Service unavailable").fetchSemanticsNodes().isEmpty()
    }

    private fun encode(value: String): String = Base64.encodeToString(
        value.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
    )
}
