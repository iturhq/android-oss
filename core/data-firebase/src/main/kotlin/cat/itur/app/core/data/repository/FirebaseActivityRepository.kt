/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.repository

import android.util.Log
import cat.itur.app.core.data.health.BackendHealthReporter
import cat.itur.app.core.data.health.NoOpBackendHealthReporter
import cat.itur.app.core.data.health.observeFirestoreMutation
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.UserId
import cat.itur.app.core.model.Broadcast
import cat.itur.app.core.model.IturActivity
import cat.itur.app.core.model.IturActivityStatus
import cat.itur.app.core.model.ParticipantSignal
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Transaction
import com.google.firebase.functions.FirebaseFunctions
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Date
import javax.inject.Inject

private const val TAG = "FBActivityRepo"
private const val ACTIVE_ACTIVITY_ID = "activeActivityId"
private const val PARTICIPANTS = "participants"
private const val PARTICIPANT_SIGNALS = "participantSignals"
private const val SIGNAL = "signal"

class FirebaseActivityRepository
private constructor(
    private val firestore: FirebaseFirestore,
    private val backendHealthReporter: Lazy<BackendHealthReporter>,
    private val transactionExecutor: FirestoreTransactionExecutor,
    private val admissionGateway: ActivityAdmissionGateway,
    private val canonicalParticipantStateLoader: suspend (DocumentReference) -> CanonicalParticipantState,
) : ActivityRepository {
    @Inject
    constructor(
        firestore: FirebaseFirestore,
        backendHealthReporter: Lazy<BackendHealthReporter>,
        functions: FirebaseFunctions,
    ) : this(
        firestore,
        backendHealthReporter,
        FirebaseFirestoreTransactionExecutor(firestore),
        FirebaseFunctionsActivityAdmissionGateway(functions),
        ::loadCanonicalParticipantState,
    )

    constructor(firestore: FirebaseFirestore) : this(
        firestore,
        Lazy { NoOpBackendHealthReporter },
        FirebaseFirestoreTransactionExecutor(firestore),
        FirebaseFunctionsActivityAdmissionGateway(FirebaseFunctions.getInstance()),
        ::loadCanonicalParticipantState,
    )

    constructor(
        firestore: FirebaseFirestore,
        functions: FirebaseFunctions,
    ) : this(
        firestore,
        Lazy { NoOpBackendHealthReporter },
        FirebaseFirestoreTransactionExecutor(firestore),
        FirebaseFunctionsActivityAdmissionGateway(functions),
        ::loadCanonicalParticipantState,
    )

    constructor(
        firestore: FirebaseFirestore,
        backendHealthReporter: BackendHealthReporter,
    ) : this(
        firestore,
        Lazy { backendHealthReporter },
        FirebaseFirestoreTransactionExecutor(firestore),
        FirebaseFunctionsActivityAdmissionGateway(FirebaseFunctions.getInstance()),
        ::loadCanonicalParticipantState,
    )

    internal constructor(
        firestore: FirebaseFirestore,
        backendHealthReporter: BackendHealthReporter,
        transactionExecutor: FirestoreTransactionExecutor,
        admissionGateway: ActivityAdmissionGateway,
        canonicalParticipantStateLoader: suspend (DocumentReference) -> CanonicalParticipantState = {
            CanonicalParticipantState()
        },
    ) : this(
        firestore,
        Lazy { backendHealthReporter },
        transactionExecutor,
        admissionGateway,
        canonicalParticipantStateLoader,
    )

    private val activitiesCollection = firestore.collection(FirestoreCollections.ACTIVITIES)
    private val usersCollection = firestore.collection(FirestoreCollections.USERS)
    val participantSignalRepository: ParticipantSignalRepository = FirebaseParticipantSignalRepository(
        admissionGateway = admissionGateway,
        activityLoader = ::getActivity,
    )

    override suspend fun getActiveActivityId(userId: UserId): DataResult<IturActivityId?> = try {
        withContext(Dispatchers.IO) {
            val snapshot = usersCollection.document(userId.value).get().await()
            val activeActivityId = if (snapshot.exists()) snapshot.getString("activeActivityId") else null
            DataResult.Success(activeActivityId?.let { IturActivityId(it) })
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to read active-activity record for ${userId.value}", e)
        DataResult.Error(e.message ?: "Failed to read active-activity record")
    }

    @Suppress("MaxLineLength")
    override suspend fun getActivity(activityId: IturActivityId): DataResult<IturActivity> = getActivity(activityId, loadCanonicalParticipantState = true)

    private suspend fun getActivity(
        activityId: IturActivityId,
        loadCanonicalParticipantState: Boolean,
    ): DataResult<IturActivity> {
        val reference = activitiesCollection.document(activityId.value)

        return try {
            withContext(Dispatchers.IO) {
                // Fetch the document.
                val snapshot = reference.get().await()

                if (!snapshot.exists()) {
                    return@withContext DataResult.NotFound(activityId.value)
                }

                // Convert to domain object.
                val canonicalState = if (loadCanonicalParticipantState) {
                    canonicalParticipantStateLoader(reference)
                } else {
                    CanonicalParticipantState()
                }
                val activity = snapshot.toObject(IturActivityDTO::class.java)
                    ?.withDocumentId(activityId.value)
                    ?.toDomain(canonicalState)

                // Convert to result.
                activity?.let { DataResult.Success(it) }
                    ?: DataResult.Error("DTO conversion failed")
            }
        } catch (e: Exception) {
            Log.e(TAG, e.message, e)
            DataResult.Error(e.message ?: "Undetermined error")
        }
    }

    override suspend fun getActivities(filter: ActivityFilter): DataResult<List<IturActivity>> {
        val query = when (filter) {
            is ActivityFilter.ByOrganizer -> {
                activitiesCollection
                    .whereEqualTo("organizerId", filter.organizerId.value)
            }

            is ActivityFilter.OngoingByOrganizer -> {
                activitiesCollection
                    .whereEqualTo("organizerId", filter.organizerId.value)
                    .whereEqualTo("status", IturActivityStatus.ONGOING.name)
            }

            is ActivityFilter.OngoingByParticipant -> {
                activitiesCollection
                    .whereArrayContains("participantIds", filter.participantId.value)
                    .whereEqualTo("status", IturActivityStatus.ONGOING.name)
            }
        }

        return try {
            withContext(Dispatchers.IO) {
                val activities = query.get()
                    .await()
                    .documents
                    .mapNotNull { snapshot ->
                        snapshot.toObject(IturActivityDTO::class.java)?.withDocumentId(snapshot.id)
                    }
                    .map { dto ->
                        Log.d(TAG, "Found activity ${dto.id}")
                        dto.toDomain()
                    }

                DataResult.Success(activities)
            }
        } catch (e: Exception) {
            Log.e(TAG, e.message, e)
            DataResult.Error(e.message ?: "Undetermined error")
        }
    }

    override suspend fun updateActivityStatus(
        id: IturActivityId,
        newStatus: IturActivityStatus,
    ): DataResult<IturActivity> {
        if (newStatus == IturActivityStatus.ONGOING) {
            return when (val admitted = admissionGateway.start(id)) {
                is DataResult.Success -> getActivity(admitted.data)
                is DataResult.Error -> admitted
                is DataResult.NotFound -> admitted
            }
        }
        val reference = activitiesCollection.document(id.value)

        return try {
            withContext(Dispatchers.IO) {
                val canonicalMemberIds = if (newStatus == IturActivityStatus.FINISHED) {
                    canonicalParticipantStateLoader(reference).memberIds.toList()
                } else {
                    emptyList()
                }
                val updated = backendHealthReporter.get().observeFirestoreMutation {
                    transactionExecutor.run { transaction ->
                        transaction.changeStatus(reference, id, newStatus, canonicalMemberIds)
                    }
                }
                DataResult.Success(updated.toDomain())
            }
        } catch (e: Exception) {
            Log.e(TAG, e.message, e)
            DataResult.Error(e.message ?: "Undetermined error")
        }
    }

    @Suppress("MaxLineLength")
    override suspend fun createActivity(organizerId: UserId): DataResult<IturActivity> = when (val admitted = admissionGateway.start()) {
        is DataResult.Success -> getActivity(admitted.data)
        is DataResult.Error -> admitted
        is DataResult.NotFound -> admitted
    }

    override suspend fun deleteActivity(activityId: IturActivityId): DataResult<IturActivity> {
        val reference = activitiesCollection.document(activityId.value)

        return try {
            withContext(Dispatchers.IO) {
                val deleted = backendHealthReporter.get().observeFirestoreMutation {
                    transactionExecutor.run { transaction ->
                        val before = transaction.get(reference)
                            .toObject(IturActivityDTO::class.java)
                            ?.withDocumentId(activityId.value)
                            ?: return@run null
                        val memberIds = if (before.status == IturActivityStatus.ONGOING.name) {
                            (listOf(before.organizerId) + before.participantIds).distinct().map(::UserId)
                        } else {
                            emptyList()
                        }
                        transaction.delete(reference)
                        memberIds.forEach { userId -> transaction.clearExistingReservation(userId) }
                        before
                    }
                }
                deleted?.toDomain()?.let {
                    DataResult.Success(it)
                } ?: DataResult.NotFound(activityId.value)
            }
        } catch (e: Exception) {
            DataResult.Error(e.message ?: "Failed to delete activity ${activityId.value}")
        }
    }

    private suspend fun performDataOperation(
        activityId: IturActivityId,
        operationName: String,
        dataOperation: (DocumentReference) -> Unit,
        needsRefresh: Boolean = true,
    ): DataResult<IturActivity> {
        val reference = activitiesCollection.document(activityId.value)

        return try {
            withContext(Dispatchers.IO) {
                // Retrieve the document.
                var snapshot = reference.get().await()
                if (snapshot.exists()) {
                    // Delete the document.
                    dataOperation(reference)

                    if (needsRefresh) {
                        snapshot = reference.get().await()
                    }
                }

                snapshot.toObject(IturActivityDTO::class.java)
                    ?.withDocumentId(activityId.value)
                    ?.toDomain()
                    ?.let {
                        DataResult.Success(it)
                    } ?: DataResult.NotFound(activityId.value)
            }
        } catch (e: Exception) {
            DataResult.Error(e.message ?: "Failed to $operationName activity ${activityId.value}")
        }
    }

    override suspend fun requestAttention(activityId: IturActivityId, userId: UserId) {
        participantSignalRepository
            .setParticipantSignal(activityId, userId, ParticipantSignal.NEEDS_HELP)
            .requireSuccess()
    }

    override suspend fun addParticipant(
        activityId: IturActivityId,
        userId: UserId,
    ): DataResult<IturActivity> = when (val admitted = admissionGateway.join(activityId)) {
        is DataResult.Success -> getActivity(admitted.data)
        is DataResult.Error -> admitted
        is DataResult.NotFound -> admitted
    }

    override suspend fun removeParticipant(
        activityId: IturActivityId,
        userId: UserId,
    ): DataResult<IturActivity> = when (
        val loaded = getActivity(activityId, loadCanonicalParticipantState = false)
    ) {
        is DataResult.Success -> when (val departed = admissionGateway.leave(activityId)) {
            is DataResult.Success -> DataResult.Success(
                loaded.data.copy(
                    participantIds = loaded.data.participantIds - userId,
                    participantSignals = loaded.data.participantSignals - userId,
                ),
            )
            is DataResult.Error -> departed
            is DataResult.NotFound -> departed
        }

        is DataResult.Error -> loaded
        is DataResult.NotFound -> loaded
    }

    override suspend fun getBroadcastsSince(activityId: IturActivityId, since: Date?): List<Broadcast> {
        var query: Query = activitiesCollection.document(activityId.value)
            .collection("broadcasts")
            .orderBy("sentOn")
        if (since != null) {
            query = query.whereGreaterThan("sentOn", Timestamp(since))
        }

        return try {
            withContext(Dispatchers.IO) {
                query.get().await().toObjects(BroadcastDTO::class.java).mapNotNull { it.toDomain() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch broadcasts for activity ${activityId.value}", e)
            throw e
        }
    }

    private fun Transaction.reserve(userId: UserId, activityId: IturActivityId) {
        set(
            usersCollection.document(userId.value),
            mapOf(ACTIVE_ACTIVITY_ID to activityId.value),
            SetOptions.merge(),
        )
    }

    private fun Transaction.requireReservationAvailable(
        existingActivityId: String?,
        userId: UserId,
        targetActivityId: IturActivityId,
    ) {
        if (existingActivityId == null || existingActivityId == targetActivityId.value) return
        val existing = get(activitiesCollection.document(existingActivityId))
            .toObject(IturActivityDTO::class.java)
            ?.withDocumentId(existingActivityId)
        val stillActive = existing?.status == IturActivityStatus.ONGOING.name &&
            (existing.organizerId == userId.value || userId.value in existing.participantIds)
        check(!stillActive) { "User is already active in another activity" }
    }

    private fun Transaction.changeStatus(
        reference: DocumentReference,
        activityId: IturActivityId,
        newStatus: IturActivityStatus,
        canonicalMemberIds: List<String>,
    ): IturActivityDTO {
        val before = get(reference).toObject(IturActivityDTO::class.java)
            ?.withDocumentId(activityId.value)
            ?: error("Activity ${activityId.value} not found")
        val transition = membershipTransition(before, newStatus, canonicalMemberIds)
        val reservations = if (transition.entersOngoing) {
            readReservations(listOf(UserId(before.organizerId)))
        } else {
            emptyMap()
        }
        if (transition.entersOngoing) {
            requireReservationsAvailable(reservations, activityId)
        }

        update(reference, statusUpdates(newStatus))
        applyReservationTransition(transition, activityId)
        return before.withStatus(newStatus)
    }

    private fun membershipTransition(
        before: IturActivityDTO,
        newStatus: IturActivityStatus,
        canonicalMemberIds: List<String> = emptyList(),
    ): MembershipTransition {
        val wasOngoing = before.status == IturActivityStatus.ONGOING.name
        val willBeOngoing = newStatus == IturActivityStatus.ONGOING
        val members = when {
            !wasOngoing && willBeOngoing ->
                (listOf(before.organizerId) + before.participantIds).distinct().map(::UserId)
            wasOngoing && !willBeOngoing ->
                (listOf(before.organizerId) + before.participantIds + canonicalMemberIds).distinct().map(::UserId)
            else -> emptyList()
        }
        return MembershipTransition(members, !wasOngoing && willBeOngoing, wasOngoing && !willBeOngoing)
    }

    @Suppress("MaxLineLength")
    private fun Transaction.readReservations(members: List<UserId>): Map<UserId, String?> = members.associateWith { userId ->
        get(usersCollection.document(userId.value)).getString(ACTIVE_ACTIVITY_ID)
    }

    private fun Transaction.requireReservationsAvailable(
        reservations: Map<UserId, String?>,
        activityId: IturActivityId,
    ) {
        reservations.forEach { (userId, existingActivityId) ->
            requireReservationAvailable(existingActivityId, userId, activityId)
        }
    }

    @Suppress("MaxLineLength")
    private fun statusUpdates(newStatus: IturActivityStatus): Map<String, Any> = mutableMapOf<String, Any>("status" to newStatus.name).apply {
        if (newStatus.isTerminal()) {
            this["finishedOn"] = FieldValue.serverTimestamp()
        }
    }

    private fun Transaction.applyReservationTransition(
        transition: MembershipTransition,
        activityId: IturActivityId,
    ) {
        when {
            transition.entersOngoing -> transition.members.forEach { reserve(it, activityId) }
            transition.leavesOngoing -> transition.members.forEach { userId -> clearExistingReservation(userId) }
        }
    }

    private fun Transaction.clearExistingReservation(userId: UserId) {
        update(usersCollection.document(userId.value), ACTIVE_ACTIVITY_ID, null)
    }
}

@Suppress("MaxLineLength")
private fun IturActivityStatus.isTerminal(): Boolean = this == IturActivityStatus.FINISHED || this == IturActivityStatus.CANCELLED

private data class MembershipTransition(
    val members: List<UserId>,
    val entersOngoing: Boolean,
    val leavesOngoing: Boolean,
)

private fun IturActivityDTO.withStatus(newStatus: IturActivityStatus): IturActivityDTO = copy(
    status = newStatus.name,
    finishedOn = if (newStatus.isTerminal()) Date() else finishedOn,
    participantSignals = if (newStatus.isTerminal()) emptyMap() else participantSignals,
    attentionRequests = if (newStatus.isTerminal()) emptyList() else attentionRequests,
)

internal interface FirestoreTransactionExecutor {
    suspend fun <T> run(operation: (Transaction) -> T): T
}

private class FirebaseFirestoreTransactionExecutor(
    private val firestore: FirebaseFirestore,
) : FirestoreTransactionExecutor {
    @Suppress("MaxLineLength")
    override suspend fun <T> run(operation: (Transaction) -> T): T = firestore.runTransaction(Transaction.Function(operation)).await()
}

private class FirebaseParticipantSignalRepository(
    private val admissionGateway: ActivityAdmissionGateway,
    private val activityLoader: suspend (IturActivityId) -> DataResult<IturActivity>,
) : ParticipantSignalRepository {
    override suspend fun setParticipantSignal(
        activityId: IturActivityId,
        userId: UserId,
        signal: ParticipantSignal,
    ): DataResult<IturActivity> = updateParticipantSignal(activityId, userId, signal)

    override suspend fun clearParticipantSignal(
        activityId: IturActivityId,
        userId: UserId,
    ): DataResult<IturActivity> = updateParticipantSignal(activityId, userId, null)

    private suspend fun updateParticipantSignal(
        activityId: IturActivityId,
        @Suppress("UNUSED_PARAMETER") userId: UserId,
        signal: ParticipantSignal?,
    ): DataResult<IturActivity> = when (val updated = admissionGateway.setParticipantSignal(activityId, signal)) {
        is DataResult.Success -> activityLoader(updated.data)
        is DataResult.Error -> updated
        is DataResult.NotFound -> updated
    }
}

private fun DataResult<IturActivity>.requireSuccess() {
    when (this) {
        is DataResult.Success -> Unit
        is DataResult.NotFound -> error("Activity $id not found")
        is DataResult.Error -> error(message)
    }
}

internal data class CanonicalParticipantState(
    val signals: Map<String, String?> = emptyMap(),
    val memberIds: Set<String> = emptySet(),
)

private suspend fun loadCanonicalParticipantState(reference: DocumentReference): CanonicalParticipantState {
    val signals = reference
        .collection(PARTICIPANT_SIGNALS)
        .get()
        .await()
        .documents
        .associate { signal -> signal.id to signal.getString(SIGNAL) }
    val memberIds = reference
        .collection(PARTICIPANTS)
        .get()
        .await()
        .documents
        .mapTo(mutableSetOf()) { participant -> participant.id }
    return CanonicalParticipantState(signals, memberIds)
}

data class IturActivityDTO(
    var id: String = "",
    var organizerId: String = "",
    var participantIds: List<String> = emptyList(),
    var status: String = IturActivityStatus.DRAFT.name,
    var createdOn: Date = Calendar.getInstance().time,
    var startTime: Date = createdOn,
    var finishedOn: Date? = null,
    var listed: Boolean = false,
    var participantSignals: Map<String, String> = emptyMap(),
    // Legacy binary requests are read as NEEDS_HELP until that participant is rewritten/cleared.
    var attentionRequests: List<String> = emptyList(),
)

private fun IturActivityDTO.withDocumentId(documentId: String): IturActivityDTO = copy(id = documentId)

private fun IturActivityDTO.toDomain(
    canonicalState: CanonicalParticipantState = CanonicalParticipantState(),
): IturActivity {
    val activityStatus = IturActivityStatus.valueOf(status)
    val organizerUserId = UserId(organizerId)
    val participantUserIds = (
        listOf(organizerId) + participantIds + canonicalState.memberIds
        )
        .filter(String::isNotBlank)
        .distinct()
        .map(::UserId)
    val signalEligibleIds = participantUserIds.toSet() - organizerUserId
    val signals = if (activityStatus.isTerminal()) {
        mutableMapOf()
    } else {
        attentionRequests
            .map { UserId(it) }
            .filter { it in signalEligibleIds }
            .associateWith { ParticipantSignal.NEEDS_HELP }
            .toMutableMap()
            .also { activeSignals ->
                activeSignals.applyLegacySignals(participantSignals, signalEligibleIds)
                activeSignals.applyCanonicalSignals(canonicalState.signals, signalEligibleIds)
            }
    }
    return IturActivity(
        id = IturActivityId(id),
        status = activityStatus,
        organizerId = organizerUserId,
        participantIds = participantUserIds,
        createdOn = createdOn,
        startTime = startTime,
        finishedOn = finishedOn,
        listed = listed,
        participantSignals = signals,
    )
}

private fun MutableMap<UserId, ParticipantSignal>.applyLegacySignals(
    storedSignals: Map<String, String>,
    eligibleIds: Set<UserId>,
) = storedSignals.forEach { (userId, storedSignal) ->
    val participantId = UserId(userId)
    if (participantId in eligibleIds) {
        storedSignal.toSignalOrNull()?.let { this[participantId] = it }
    }
}

private fun MutableMap<UserId, ParticipantSignal>.applyCanonicalSignals(
    storedSignals: Map<String, String?>,
    eligibleIds: Set<UserId>,
) = storedSignals.forEach { (userId, storedSignal) ->
    val participantId = UserId(userId)
    if (participantId !in eligibleIds) return@forEach

    if (storedSignal == null) {
        remove(participantId)
    } else {
        storedSignal.toSignalOrNull()?.let { this[participantId] = it }
    }
}

private fun String.toSignalOrNull(): ParticipantSignal? = runCatching { ParticipantSignal.valueOf(this) }.getOrNull()

data class BroadcastDTO(
    @DocumentId
    var id: String = "",
    var message: String? = null,
    var sentOn: Date? = null,
)

private fun BroadcastDTO.toDomain(): Broadcast? {
    val message = message ?: return null
    val sentOn = sentOn ?: return null
    return Broadcast(id = id, message = message, sentOn = sentOn)
}
