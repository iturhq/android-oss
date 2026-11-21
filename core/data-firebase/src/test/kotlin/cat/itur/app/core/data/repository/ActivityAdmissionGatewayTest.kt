/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.repository

import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.model.ParticipantSignal
import com.google.android.gms.tasks.Tasks
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import com.google.firebase.functions.HttpsCallableReference
import com.google.firebase.functions.HttpsCallableResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ActivityAdmissionGatewayTest {
    private val functions = mockk<FirebaseFunctions>()
    private val callable = mockk<HttpsCallableReference>()
    private val gateway = FirebaseFunctionsActivityAdmissionGateway(functions)

    @Test
    fun `GIVEN backend rejects capacity WHEN joining THEN neutral structured error is mapped`() = runBlocking {
        every { functions.getHttpsCallable("joinActivity") } returns callable
        val failure = mockk<FirebaseFunctionsException> {
            every { message } returns "Untrusted capacity detail"
            every { details } returns mapOf("reason" to "activity-full")
        }
        every { callable.call(mapOf("activityId" to "Activity000000000001")) } returns
            Tasks.forException(failure)

        val result = gateway.join(IturActivityId("Activity000000000001"))

        val error = assertIs<DataResult.Error>(result)
        assertEquals(DataErrorCode.ACTIVITY_FULL, error.code)
        assertEquals("This activity is full.", error.message)
    }

    @Test
    fun `GIVEN backend rejects monthly start WHEN starting THEN neutral structured error is mapped`() = runBlocking {
        every { functions.getHttpsCallable("startActivity") } returns callable
        val failure = mockk<FirebaseFunctionsException> {
            every { message } returns "Untrusted monthly limit detail"
            every { details } returns mapOf("reason" to "activity-start-limit-reached")
        }
        every { callable.call(emptyMap<String, String>()) } returns Tasks.forException(failure)

        val result = gateway.start()

        val error = assertIs<DataResult.Error>(result)
        assertEquals(DataErrorCode.ACTIVITY_START_LIMIT_REACHED, error.code)
        assertEquals("Activity start limit reached.", error.message)
    }

    @Test
    fun `WHEN leaving THEN trusted leave callable receives the activity id`() = runBlocking {
        every { functions.getHttpsCallable("leaveActivity") } returns callable
        every { callable.call(mapOf("activityId" to "Activity000000000001")) } returns
            Tasks.forResult(
                HttpsCallableResult::class.java
                    .getConstructor(Any::class.java)
                    .newInstance(mapOf("activityId" to "Activity000000000001")),
            )

        val result = gateway.leave(IturActivityId("Activity000000000001"))

        assertEquals(IturActivityId("Activity000000000001"), assertIs<DataResult.Success<IturActivityId>>(result).data)
    }

    @Test
    fun `WHEN setting a signal THEN the trusted callable receives no participant id`() = runBlocking {
        every { functions.getHttpsCallable("setParticipantSignal") } returns callable
        every {
            callable.call(
                mapOf(
                    "activityId" to "Activity000000000001",
                    "signal" to ParticipantSignal.DELAYED.name,
                ),
            )
        } returns Tasks.forResult(
            HttpsCallableResult::class.java
                .getConstructor(Any::class.java)
                .newInstance(mapOf("activityId" to "Activity000000000001")),
        )

        val result = gateway.setParticipantSignal(
            IturActivityId("Activity000000000001"),
            ParticipantSignal.DELAYED,
        )

        assertEquals(IturActivityId("Activity000000000001"), assertIs<DataResult.Success<IturActivityId>>(result).data)
    }

    @Test
    fun `WHEN clearing a signal THEN the trusted callable sends an explicit null tombstone`() = runBlocking {
        every { functions.getHttpsCallable("setParticipantSignal") } returns callable
        every {
            callable.call(
                mapOf<String, Any?>(
                    "activityId" to "Activity000000000001",
                    "signal" to null,
                ),
            )
        } returns Tasks.forResult(
            HttpsCallableResult::class.java
                .getConstructor(Any::class.java)
                .newInstance(mapOf("activityId" to "Activity000000000001")),
        )

        val result = gateway.setParticipantSignal(IturActivityId("Activity000000000001"), null)

        assertEquals(IturActivityId("Activity000000000001"), assertIs<DataResult.Success<IturActivityId>>(result).data)
    }

    @Test
    fun `GIVEN a malformed join response WHEN joining THEN it is rejected`() = runBlocking {
        every { functions.getHttpsCallable("joinActivity") } returns callable
        every { callable.call(mapOf("activityId" to "Activity000000000001")) } returns
            Tasks.forResult(
                HttpsCallableResult::class.java
                    .getConstructor(Any::class.java)
                    .newInstance(mapOf("unexpected" to "response")),
            )

        val result = gateway.join(IturActivityId("Activity000000000001"))

        assertEquals(
            "The activity service returned an invalid response",
            assertIs<DataResult.Error>(result).message,
        )
    }

    @Test
    fun `GIVEN an unclassified silent failure WHEN leaving THEN a stable fallback is returned`() = runBlocking {
        every { functions.getHttpsCallable("leaveActivity") } returns callable
        every { callable.call(mapOf("activityId" to "Activity000000000001")) } returns
            Tasks.forException(IllegalStateException())

        val result = gateway.leave(IturActivityId("Activity000000000001"))

        assertEquals("Activity admission failed", assertIs<DataResult.Error>(result).message)
    }

    @Test
    fun `unknown transport detail never enters the admission result`() = runBlocking {
        every { functions.getHttpsCallable("startActivity") } returns callable
        val failure = mockk<FirebaseFunctionsException> {
            every { message } returns "UNAVAILABLE: internal transport detail"
            every { details } returns mapOf("reason" to "unrecognized-technical-reason")
            every { code } returns FirebaseFunctionsException.Code.UNAVAILABLE
        }
        every { callable.call(emptyMap<String, String>()) } returns Tasks.forException(failure)

        assertEquals(
            DataResult.Error("Activity admission failed", DataErrorCode.ACTIVITY_START_UNAVAILABLE),
            gateway.start(),
        )
    }

    @Test
    fun `permission rejection never looks like start infrastructure failure`() = runBlocking {
        every { functions.getHttpsCallable("startActivity") } returns callable
        val failure = mockk<FirebaseFunctionsException> {
            every { details } returns null
            every { code } returns FirebaseFunctionsException.Code.PERMISSION_DENIED
        }
        every { callable.call(emptyMap<String, String>()) } returns Tasks.forException(failure)

        assertEquals(DataResult.Error("Activity admission failed"), gateway.start())
    }

    @Test
    fun `known backend not found carries only the requested activity identity`() = runBlocking {
        val id = IturActivityId("Activity000000000001")
        every { functions.getHttpsCallable("joinActivity") } returns callable
        val failure = mockk<FirebaseFunctionsException> {
            every { message } returns "Internal missing record detail"
            every { details } returns null
            every { code } returns FirebaseFunctionsException.Code.NOT_FOUND
        }
        every { callable.call(mapOf("activityId" to id.value)) } returns Tasks.forException(failure)

        assertEquals(DataResult.NotFound(id.value), gateway.join(id))
    }

    @Test
    fun `frozen Event Pass and lapse reasons use their stable business outcomes`() = runBlocking {
        every { functions.getHttpsCallable("startActivity") } returns callable
        val cases = listOf(
            Triple(
                "event-pass-confirmation-required",
                DataErrorCode.EVENT_PASS_CONFIRMATION_REQUIRED,
                "Confirm Event Pass redemption before starting this activity.",
            ),
            Triple(
                "entitlement-lapsed",
                DataErrorCode.ACTIVITY_ENTITLEMENT_LAPSED,
                "Continuous Premium or Pro coverage has lapsed.",
            ),
        )
        for ((reason, code, expectedMessage) in cases) {
            val failure = mockk<FirebaseFunctionsException> {
                every { message } returns "Untrusted backend detail"
                every { details } returns mapOf("reason" to reason)
            }
            every { callable.call(emptyMap<String, String>()) } returns Tasks.forException(failure)
            assertEquals(DataResult.Error(expectedMessage, code), gateway.start())
        }
    }

    @Test
    fun `GIVEN callable cancellation WHEN starting THEN cancellation is propagated`() = runBlocking {
        every { functions.getHttpsCallable("startActivity") } returns callable
        every { callable.call(emptyMap<String, String>()) } returns
            Tasks.forException(CancellationException("caller cancelled"))

        val failure = assertFailsWith<CancellationException> { gateway.start() }

        assertEquals("caller cancelled", failure.message)
    }
}
