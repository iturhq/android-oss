/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.freshness

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cat.itur.app.BuildConfig
import cat.itur.app.MainActivity
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.google.firebase.functions.FirebaseFunctions
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.module.http.HttpRequestUtil
import java.util.concurrent.TimeUnit

/**
 * Device half of the two-client location-freshness harness (`tools/freshness`).
 *
 * It takes the unmodified application through one activity as an anonymous participant and streams
 * timestamped observations to the host. It measures nothing by itself and is skipped unless the
 * host supplies a role, so an ordinary `connectedAndroidTest` run is unaffected.
 *
 * Everything here runs on the instrumentation thread or on the driver's own threads.
 */
@RunWith(AndroidJUnit4::class)
class FreshnessClientTest {
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments: Bundle = InstrumentationRegistry.getArguments()
    private val device by lazy { UiDevice.getInstance(instrumentation) }
    private val events = EventStream(instrumentation)

    @Test
    fun participate() {
        val role = arguments.getString("freshnessRole")
        assumeTrue("No freshness role was supplied", role != null)
        val activityId = requireNotNull(arguments.getString("freshnessActivity"))
        // Checked before any request leaves the device.
        assertEquals(
            "The build targets an unexpected Firebase project",
            arguments.getString("freshnessProject"),
            FirebaseApp.getInstance().options.projectId,
        )
        Configurator.getInstance().waitForIdleTimeout = 0

        val auth = FirebaseAuth.getInstance()
        val functions = FirebaseFunctions.getInstance()
        if (BuildConfig.FLAVOR == "local") {
            auth.useEmulator(EMULATOR_HOST, AUTH_EMULATOR_PORT)
            functions.useEmulator(EMULATOR_HOST, FUNCTIONS_EMULATOR_PORT)
        }
        val membership = mapOf("activityId" to activityId)
        if (role == "cleanup") {
            if (BuildConfig.FLAVOR == "local") {
                FirebaseFirestore.getInstance().useEmulator(EMULATOR_HOST, FIRESTORE_EMULATOR_PORT)
            }
            auth.currentUser?.let { removeEverything(it, functions, membership) }
            return
        }
        // The application only creates Firebase sessions through Google sign-in, so the driver
        // supplies the anonymous session that the backend needs to admit a participant.
        val user = requireNotNull(await(auth.signInAnonymously()).user)
        events.send("signed-in", "account" to user.uid)
        try {
            await(functions.getHttpsCallable("joinActivity").call(membership))
            events.send("joined")

            // The base map is not part of the measurement; a plain style needs no provider key.
            HttpRequestUtil.setOkHttpClient(PlainMapStyle.httpClient())
            launchApplication()
            when (role) {
                "sharer" -> FixRecorder(instrumentation.targetContext, events).use { awaitStop() }
                "viewer" -> {
                    followOwnPosition()
                    MarkerRecorder(
                        instrumentation.uiAutomation,
                        events,
                        device.findObject(By.res("map_state_ongoing")).visibleBounds,
                    ).recordUntil(::stopRequested)
                }
                else -> error("Unknown freshness role $role")
            }
            leaveThroughApplication()
        } finally {
            // Whatever the application managed to do, nothing may stay in the project.
            removeEverything(user, functions, membership)
        }
    }

    private fun removeEverything(user: FirebaseUser, functions: FirebaseFunctions, membership: Map<String, String>) {
        // The account goes last, and only if nothing else is left, because removing the rest needs it.
        cleanUp("positions") { removeOwnPositions(user.uid) } &&
            cleanUp("membership") { await(functions.getHttpsCallable("leaveActivity").call(membership)) } &&
            cleanUp("account") { await(user.delete()) }
    }

    private fun cleanUp(what: String, action: () -> Unit): Boolean = runCatching(action)
        .onSuccess { events.send("removed", "what" to what) }
        .onFailure { events.send("remove-failed", "what" to what, "reason" to it.toString()) }
        .isSuccess

    private fun removeOwnPositions(account: String) {
        // The application has already pointed this shared instance at its backend.
        val own = FirebaseFirestore.getInstance().collection("locations").whereEqualTo("userId", account)
        // The application may still be writing its last one, so this ends when none has returned.
        repeat(REMOVAL_ATTEMPTS) {
            await(own.get(Source.SERVER)).documents.forEach { await(it.reference.delete()) }
            SystemClock.sleep(REMOVAL_CHECK_MILLIS)
            if (await(own.get(Source.SERVER)).isEmpty) return
        }
        error("The application keeps writing positions")
    }

    private fun <T> await(task: Task<T>): T = Tasks.await(task, REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    /** Launches the real entry point, which restores the activity the participant has joined. */
    private fun launchApplication() {
        val context = instrumentation.targetContext
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        assertTrue(
            "The application did not show the ongoing activity",
            device.wait(Until.hasObject(By.res("map_state_ongoing")), STATE_TIMEOUT_MILLIS),
        )
        events.send("ready", "width" to device.displayWidth, "height" to device.displayHeight)
    }

    /** Brings the area around the viewer onto the map, as a person would. */
    private fun followOwnPosition() {
        val recenter = device.wait(Until.findObject(By.res("recenter_fab")), STATE_TIMEOUT_MILLIS)
        assertTrue("The application did not obtain the viewer's position", recenter != null)
        recenter.click()
    }

    private fun awaitStop() {
        while (!stopRequested()) SystemClock.sleep(STOP_POLL_MILLIS)
    }

    private fun stopRequested(): Boolean = Runtime.getRuntime()
        .exec(arrayOf("getprop", STOP_PROPERTY))
        .inputStream
        .bufferedReader()
        .use { it.readText().trim() == "1" }

    /** Presses the application's own exit button and reports whether it returned to the idle map. */
    private fun leaveThroughApplication() {
        val stillOngoing = device.hasObject(By.res("map_state_ongoing"))
        events.send("finished", "ongoing" to stillOngoing)
        assertTrue("The application left the ongoing state during the run", stillOngoing)
        device.findObject(By.res("stop_activity_fab")).click()
        val idle = device.wait(Until.hasObject(By.res("map_state_idle")), EXIT_TIMEOUT_MILLIS)
        events.send("application-exit", "completed" to (idle == true))
    }

    private companion object {
        const val EMULATOR_HOST = "10.0.2.2"
        const val AUTH_EMULATOR_PORT = 9099
        const val FIRESTORE_EMULATOR_PORT = 8080
        const val FUNCTIONS_EMULATOR_PORT = 5001
        const val REQUEST_TIMEOUT_SECONDS = 60L
        const val STATE_TIMEOUT_MILLIS = 60_000L
        const val EXIT_TIMEOUT_MILLIS = 15_000L
        const val REMOVAL_ATTEMPTS = 5
        const val REMOVAL_CHECK_MILLIS = 3_000L
        const val STOP_POLL_MILLIS = 500L
        const val STOP_PROPERTY = "debug.itur.freshness.stop"
    }
}

/** Streams events to the host through `am instrument -r`, stamped with the boot-time clock. */
internal class EventStream(private val instrumentation: Instrumentation) {
    fun send(event: String, vararg values: Pair<String, Any>) {
        val json = JSONObject().put("event", event).put("at", SystemClock.elapsedRealtime())
        values.forEach { (key, value) -> json.put(key, value) }
        instrumentation.sendStatus(STATUS_CODE, Bundle().apply { putString("freshness", json.toString()) })
    }

    private companion object {
        const val STATUS_CODE = 7
    }
}
