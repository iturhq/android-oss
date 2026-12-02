/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map

import android.content.Context
import cat.itur.app.core.data.TestFixtures
import cat.itur.app.core.data.health.BackendHealthCheck
import cat.itur.app.core.data.health.BackendService
import cat.itur.app.core.data.repository.ActivityFilter
import cat.itur.app.core.data.repository.ActivityRepository
import cat.itur.app.core.data.repository.DataResult
import cat.itur.app.core.data.repository.LocationObservationScope
import cat.itur.app.core.data.repository.LocationReportMeasurement
import cat.itur.app.core.data.repository.LocationRepository
import cat.itur.app.core.data.repository.ParticipantSignalRepository
import cat.itur.app.core.data.repository.SignInResult
import cat.itur.app.core.data.repository.UserRepository
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.UserId
import cat.itur.app.core.domain.model.User
import cat.itur.app.core.model.Broadcast
import cat.itur.app.core.model.IturActivity
import cat.itur.app.core.model.IturActivityStatus
import cat.itur.app.core.model.Location
import cat.itur.app.core.model.ParticipantLocation
import cat.itur.app.core.model.ParticipantSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ScenarioBackendHealthCheck : BackendHealthCheck {
    override val service = BackendService("scenario-backend", "Scenario backend")
    var failure: Throwable? = null

    override suspend fun probe() {
        failure?.let { throw it }
    }

    override fun recognizes(cause: Throwable): Boolean = cause === failure
}

class ScenarioUserRepository : UserRepository {
    val anonymous = User.AnonymousUser(TestFixtures.PARTICIPANT_1_ID)
    val registered = User.RegisteredUser(
        id = TestFixtures.ORGANIZER_ID,
        name = "William Henry Harrisson",
        email = "william.henry.harrison@example.com",
    )
    val participant = User.RegisteredUser(
        id = TestFixtures.PARTICIPANT_2_ID,
        name = "James Iredell",
        email = "james.iredell@example.com",
    )

    var current: User = anonymous
    var signInResult: SignInResult? = null

    override suspend fun getCurrentUser(): User = current

    override suspend fun getAll(ids: List<UserId>): List<User> = listOf(anonymous, registered, participant).filter { it.id in ids }

    override suspend fun signIn(context: Context): SignInResult {
        signInResult?.let { return it }
        current = registered
        return SignInResult.Success(current)
    }

    override suspend fun signOut() {
        current = anonymous
    }
}

class ScenarioActivityRepository :
    ActivityRepository,
    ParticipantSignalRepository {
    // The anonymous actor starts outside every activity. Join scenarios add them explicitly;
    // organizer and registered-participant cold-start scenarios retain their fixture membership.
    private val activities = TestFixtures.activities.map { activity ->
        activity.copy(
            participantIds = activity.participantIds - TestFixtures.PARTICIPANT_1_ID,
        )
    }.toMutableList()

    var createFailure: String? = null
    var createGate: CompletableDeferred<Unit>? = null
    var addFailure: String? = null
    var removeFailure: Throwable? = null
    var updateFailure: Throwable? = null
    var signalFailure: Throwable? = null
    var broadcastFailuresRemaining = 0
    var getActivitySuccessesBeforeFailure = 0
    var getActivityFailuresRemaining = 0
    val initialLookupComplete = AtomicBoolean()
    val addParticipantCount = AtomicInteger()
    val attentionRequestCount = AtomicInteger()
    val signalRequestCount = AtomicInteger()
    val broadcastReadCount = AtomicInteger()
    private val broadcasts = mutableMapOf<IturActivityId, MutableList<Broadcast>>()

    fun replaceActivities(replacement: List<IturActivity>) {
        activities.clear()
        activities.addAll(replacement)
    }

    fun activity(id: IturActivityId): IturActivity? = activities.firstOrNull { it.id == id }

    fun addBroadcast(activityId: IturActivityId, broadcast: Broadcast) {
        broadcasts.getOrPut(activityId) { mutableListOf() }.add(broadcast)
    }

    override suspend fun getActivities(filter: ActivityFilter): DataResult<List<IturActivity>> = DataResult.Success(
        when (filter) {
            is ActivityFilter.ByOrganizer ->
                activities.filter { it.organizerId == filter.organizerId }

            is ActivityFilter.OngoingByOrganizer ->
                activities.filter {
                    it.organizerId == filter.organizerId &&
                        it.status == IturActivityStatus.ONGOING
                }.also { initialLookupComplete.set(true) }

            is ActivityFilter.OngoingByParticipant ->
                activities.filter {
                    filter.participantId in it.participantIds &&
                        it.status == IturActivityStatus.ONGOING
                }.also { initialLookupComplete.set(true) }
        },
    )

    override suspend fun getActivity(activityId: IturActivityId): DataResult<IturActivity> {
        if (getActivitySuccessesBeforeFailure > 0) {
            getActivitySuccessesBeforeFailure--
            return activity(activityId)?.let { DataResult.Success(it) }
                ?: DataResult.NotFound(activityId.value)
        }
        if (getActivityFailuresRemaining > 0) {
            getActivityFailuresRemaining--
            return DataResult.Error("temporary resume failure")
        }
        return activity(activityId)?.let { DataResult.Success(it) }
            ?: DataResult.NotFound(activityId.value)
    }

    override suspend fun getActiveActivityId(userId: UserId): DataResult<IturActivityId?> = DataResult.Success(
        activities.firstOrNull { activity ->
            activity.status == IturActivityStatus.ONGOING &&
                (activity.organizerId == userId || userId in activity.participantIds)
        }?.id,
    ).also { initialLookupComplete.set(true) }

    override suspend fun createActivity(organizerId: UserId): DataResult<IturActivity> {
        createGate?.await()
        createFailure?.let { return DataResult.Error(it) }
        val activity = IturActivity(
            id = IturActivityId("createdActivity00001"),
            organizerId = organizerId,
            status = IturActivityStatus.ONGOING,
            participantIds = listOf(organizerId),
        )
        activities.add(activity)
        return DataResult.Success(activity)
    }

    override suspend fun updateActivityStatus(
        id: IturActivityId,
        newStatus: IturActivityStatus,
    ): DataResult<IturActivity> {
        updateFailure?.let { throw it }
        val index = activities.indexOfFirst { it.id == id }
        if (index < 0) return DataResult.NotFound(id.value)
        activities[index] = activities[index].copy(status = newStatus)
        return DataResult.Success(activities[index])
    }

    override suspend fun deleteActivity(
        activityId: IturActivityId,
    ): DataResult<IturActivity> {
        val activity = activity(activityId) ?: return DataResult.NotFound(activityId.value)
        activities.remove(activity)
        return DataResult.Success(activity)
    }

    override suspend fun addParticipant(
        activityId: IturActivityId,
        userId: UserId,
    ): DataResult<IturActivity> {
        addParticipantCount.incrementAndGet()
        addFailure?.let { return DataResult.Error(it) }
        val index = activities.indexOfFirst { it.id == activityId }
        if (index < 0) return DataResult.NotFound(activityId.value)
        if (activities[index].status != IturActivityStatus.ONGOING) {
            return DataResult.Error("Activity ${activityId.value} has ended")
        }
        activities[index] = activities[index].copy(
            participantIds = (activities[index].participantIds + userId).distinct(),
        )
        return DataResult.Success(activities[index])
    }

    override suspend fun removeParticipant(
        activityId: IturActivityId,
        userId: UserId,
    ): DataResult<IturActivity> {
        removeFailure?.let { throw it }
        val index = activities.indexOfFirst { it.id == activityId }
        if (index < 0) return DataResult.NotFound(activityId.value)
        activities[index] = activities[index].copy(
            participantIds = activities[index].participantIds - userId,
            participantSignals = activities[index].participantSignals - userId,
        )
        return DataResult.Success(activities[index])
    }

    override suspend fun setParticipantSignal(
        activityId: IturActivityId,
        userId: UserId,
        signal: ParticipantSignal,
    ): DataResult<IturActivity> {
        signalRequestCount.incrementAndGet()
        signalFailure?.let { throw it }
        val index = activities.indexOfFirst { it.id == activityId }
        if (index < 0) return DataResult.NotFound(activityId.value)
        val activity = activities[index]
        if (
            activity.status != IturActivityStatus.ONGOING ||
            activity.organizerId == userId ||
            userId !in activity.participantIds
        ) {
            return DataResult.Error("Only a current participant can change their safety signal")
        }
        activities[index] = activities[index].copy(
            participantSignals = activities[index].participantSignals + (userId to signal),
        )
        return DataResult.Success(activities[index])
    }

    override suspend fun clearParticipantSignal(
        activityId: IturActivityId,
        userId: UserId,
    ): DataResult<IturActivity> {
        signalRequestCount.incrementAndGet()
        signalFailure?.let { throw it }
        val index = activities.indexOfFirst { it.id == activityId }
        if (index < 0) return DataResult.NotFound(activityId.value)
        val activity = activities[index]
        if (
            activity.status != IturActivityStatus.ONGOING ||
            activity.organizerId == userId ||
            userId !in activity.participantIds
        ) {
            return DataResult.Error("Only a current participant can change their safety signal")
        }
        activities[index] = activities[index].copy(
            participantSignals = activities[index].participantSignals - userId,
        )
        return DataResult.Success(activities[index])
    }

    override suspend fun requestAttention(activityId: IturActivityId, userId: UserId) {
        attentionRequestCount.incrementAndGet()
        setParticipantSignal(activityId, userId, ParticipantSignal.NEEDS_HELP)
    }

    override suspend fun getBroadcastsSince(
        activityId: IturActivityId,
        since: Date?,
    ): List<Broadcast> {
        broadcastReadCount.incrementAndGet()
        if (broadcastFailuresRemaining > 0) {
            broadcastFailuresRemaining--
            throw IllegalStateException("temporarily offline")
        }
        return broadcasts[activityId].orEmpty().filter { since == null || it.sentOn.after(since) }
    }
}

class ScenarioLocationRepository(
    @Suppress("UNUSED_PARAMETER") activities: ScenarioActivityRepository,
) : LocationRepository {
    private val locations = mutableMapOf(
        TestFixtures.ONGOING_ACTIVITY_ID to TestFixtures.ongoingActivityLocations
            .associate { it.userId to it.location }
            .toMutableMap(),
    )
    private val snapshots =
        mutableMapOf<IturActivityId, MutableStateFlow<List<ParticipantLocation>>>()

    var removeFailure: Throwable? = null
    var updateFailure: Throwable? = null
    var recordedAt: Date? = Date()
    val readCount = AtomicInteger()
    val updateCount = AtomicInteger()
    val lastUpdateThreadName = AtomicReference<String?>()
    val removeCount = AtomicInteger()

    override suspend fun getForActivity(
        activityId: IturActivityId,
    ): List<ParticipantLocation> {
        readCount.incrementAndGet()
        return snapshot(activityId)
    }

    override fun observeForActivity(activityId: IturActivityId): Flow<List<ParticipantLocation>> = snapshots.getOrPut(activityId) { MutableStateFlow(snapshot(activityId)) }

    override suspend fun reconcileObservation(scope: LocationObservationScope) = Unit

    private fun snapshot(activityId: IturActivityId): List<ParticipantLocation> = locations[activityId].orEmpty().map { (userId, location) ->
        ParticipantLocation(
            activityId = activityId,
            userId = userId,
            userName = "User ${userId.value}",
            location = location,
            recordedAt = recordedAt,
        )
    }

    private fun publish(activityId: IturActivityId) {
        snapshots[activityId]?.value = snapshot(activityId)
    }

    fun seedLocation(activityId: IturActivityId, userId: UserId, location: Location) {
        locations.getOrPut(activityId) { mutableMapOf() }[userId] = location
        publish(activityId)
    }

    fun setRecordedAt(activityId: IturActivityId, value: Date?) {
        recordedAt = value
        publish(activityId)
    }

    override suspend fun updateForParticipant(
        userId: UserId,
        activityId: IturActivityId,
        location: Location,
        measurement: LocationReportMeasurement,
    ) {
        lastUpdateThreadName.set(Thread.currentThread().name)
        updateCount.incrementAndGet()
        updateFailure?.let { throw it }
        locations.getOrPut(activityId) { mutableMapOf() }[userId] = location
        publish(activityId)
    }

    override suspend fun removeForActivity(activityId: IturActivityId) {
        removeFailure?.let { throw it }
        removeCount.incrementAndGet()
        locations.remove(activityId)
        publish(activityId)
    }

    override suspend fun removeForParticipant(userId: UserId, activityId: IturActivityId) {
        removeFailure?.let { throw it }
        removeCount.incrementAndGet()
        locations[activityId]?.remove(userId)
        publish(activityId)
    }
}
