/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.repository

import android.util.Log
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.model.ParticipantSignal
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

internal interface ActivityAdmissionGateway {
    suspend fun start(activityId: IturActivityId? = null): DataResult<IturActivityId>

    suspend fun join(activityId: IturActivityId): DataResult<IturActivityId>

    suspend fun leave(activityId: IturActivityId): DataResult<IturActivityId>

    suspend fun setParticipantSignal(
        activityId: IturActivityId,
        signal: ParticipantSignal?,
    ): DataResult<IturActivityId>
}

internal class FirebaseFunctionsActivityAdmissionGateway(
    private val functions: FirebaseFunctions,
) : ActivityAdmissionGateway {
    @Suppress("MaxLineLength")
    override suspend fun start(activityId: IturActivityId?): DataResult<IturActivityId> = call("startActivity", activityId)

    @Suppress("MaxLineLength")
    override suspend fun join(activityId: IturActivityId): DataResult<IturActivityId> = call("joinActivity", activityId)

    @Suppress("MaxLineLength")
    override suspend fun leave(activityId: IturActivityId): DataResult<IturActivityId> = call("leaveActivity", activityId)

    override suspend fun setParticipantSignal(
        activityId: IturActivityId,
        signal: ParticipantSignal?,
    ): DataResult<IturActivityId> = call(
        "setParticipantSignal",
        mapOf("activityId" to activityId.value, "signal" to signal?.name),
    )

    private suspend fun call(
        functionName: String,
        activityId: IturActivityId?,
    ): DataResult<IturActivityId> = call(
        functionName,
        activityId?.let { mapOf("activityId" to it.value) } ?: emptyMap<String, String>(),
    )

    @Suppress("TooGenericExceptionCaught")
    private suspend fun call(
        functionName: String,
        request: Map<String, Any?>,
    ): DataResult<IturActivityId> = try {
        val response = functions.getHttpsCallable(functionName).call(request).await()
        val responseActivityId = (response.data as? Map<*, *>)?.get("activityId") as? String
        if (responseActivityId.isNullOrBlank()) {
            DataResult.Error(
                "The activity service returned an invalid response",
                DataErrorCode.ACTIVITY_START_UNAVAILABLE.takeIf { functionName == "startActivity" },
            )
        } else {
            DataResult.Success(IturActivityId(responseActivityId))
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        admissionFailure(functionName, request["activityId"] as? String, failure)
    }
}

private val technicalCallableFailures = setOf(
    FirebaseFunctionsException.Code.UNAVAILABLE,
    FirebaseFunctionsException.Code.INTERNAL,
    FirebaseFunctionsException.Code.DEADLINE_EXCEEDED,
    FirebaseFunctionsException.Code.UNKNOWN,
    FirebaseFunctionsException.Code.DATA_LOSS,
)

private fun admissionFailure(
    functionName: String,
    activityId: String?,
    failure: Exception,
): DataResult<Nothing> {
    val callable = failure as? FirebaseFunctionsException
    val rejection = when ((callable?.details as? Map<*, *>)?.get("reason")) {
        "activity-full" -> DataErrorCode.ACTIVITY_FULL
        "activity-start-limit-reached" -> DataErrorCode.ACTIVITY_START_LIMIT_REACHED
        "already-active" -> DataErrorCode.ACTIVITY_ALREADY_ACTIVE
        "event-pass-confirmation-required" -> DataErrorCode.EVENT_PASS_CONFIRMATION_REQUIRED
        "entitlement-lapsed" -> DataErrorCode.ACTIVITY_ENTITLEMENT_LAPSED
        "activity-not-ready" -> DataErrorCode.ACTIVITY_NOT_READY
        "scheduled-start-not-reached" -> DataErrorCode.ACTIVITY_SCHEDULED_START_NOT_REACHED
        else -> null
    }
    return when {
        rejection != null -> DataResult.Error(rejection.activityMessage, rejection)
        activityId != null && callable?.code == FirebaseFunctionsException.Code.NOT_FOUND ->
            DataResult.NotFound(activityId)
        else -> {
            Log.w(
                "ActivityAdmission",
                "Callable failed: operation=$functionName, status=${callable?.code?.name ?: "UNKNOWN"}",
            )
            DataResult.Error(
                "Activity admission failed",
                startFailureCode(functionName, callable?.code),
            )
        }
    }
}

private fun startFailureCode(
    functionName: String,
    status: FirebaseFunctionsException.Code?,
): DataErrorCode? = DataErrorCode.ACTIVITY_START_UNAVAILABLE.takeIf {
    functionName == "startActivity" && status in technicalCallableFailures
}
