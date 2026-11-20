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
import cat.itur.app.core.model.Location
import cat.itur.app.core.model.ParticipantLocation
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.GeoPoint
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

class FirebaseLocationRepository
@Inject
constructor(
    firestore: FirebaseFirestore,
    private val userRepository: UserRepository,
    private val backendHealthReporter: Lazy<BackendHealthReporter>,
) : LocationRepository {
    constructor(
        firestore: FirebaseFirestore,
        userRepository: UserRepository,
    ) : this(firestore, userRepository, Lazy { NoOpBackendHealthReporter })

    constructor(
        firestore: FirebaseFirestore,
        userRepository: UserRepository,
        backendHealthReporter: BackendHealthReporter,
    ) : this(firestore, userRepository, Lazy { backendHealthReporter })

    private val locationsCollection = firestore.collection(FirestoreCollections.LOCATIONS)
    override suspend fun getForActivity(activityId: IturActivityId): List<ParticipantLocation> = withContext(Dispatchers.IO) {
        val querySnapshot =
            locationsCollection.whereEqualTo("activityId", activityId.value)
                .get()
                .await()

        val dtoList = querySnapshot.toObjects(ParticipantLocationDTO::class.java)

        return@withContext toParticipantLocations(dtoList)
    }

    override fun observeForActivity(activityId: IturActivityId): Flow<List<ParticipantLocation>> = callbackFlow {
        val receivedSnapshot = AtomicLong()
        val emissionMutex = Mutex()
        var emittedSnapshot = 0L
        val registration = locationsCollection
            .whereEqualTo("activityId", activityId.value)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val dtoList = snapshot?.toObjects(ParticipantLocationDTO::class.java).orEmpty()
                val snapshotOrder = receivedSnapshot.incrementAndGet()
                launch {
                    val locations = toParticipantLocations(dtoList)
                    emissionMutex.withLock {
                        if (snapshotOrder > emittedSnapshot) {
                            trySend(locations)
                            emittedSnapshot = snapshotOrder
                        }
                    }
                }
            }
        awaitClose { registration.remove() }
    }

    private suspend fun toParticipantLocations(
        dtoList: List<ParticipantLocationDTO>,
    ): List<ParticipantLocation> {
        val userIds = dtoList.map { UserId(it.userId) }.distinct()
        val namesById = resolveVisibleUsers(userIds)

        return dtoList.map {
            val userId = UserId(it.userId)
            ParticipantLocation(
                activityId = IturActivityId(it.activityId),
                userId = userId,
                userName = namesById[userId]?.name ?: "<Not available>",
                location = Location(
                    latitude = it.location.latitude,
                    longitude = it.location.longitude,
                    providerTimestampMillis = it.providerTimestampMillis,
                    altitudeMeters = it.altitudeMeters,
                    speedMetersPerSecond = it.speedMetersPerSecond,
                    bearingDegrees = it.bearingDegrees,
                    horizontalAccuracyMeters = it.horizontalAccuracyMeters,
                    verticalAccuracyMeters = it.verticalAccuracyMeters,
                    speedAccuracyMetersPerSecond = it.speedAccuracyMetersPerSecond,
                    bearingAccuracyDegrees = it.bearingAccuracyDegrees,
                ),
                recordedAt = it.updatedOn.toDate(),
            )
        }
    }

    private suspend fun resolveVisibleUsers(userIds: List<UserId>) = if (userIds.isEmpty()) {
        emptyMap()
    } else {
        try {
            userRepository.getAll(userIds).associateBy { it.id }
        } catch (failure: FirebaseFirestoreException) {
            if (failure.code != FirebaseFirestoreException.Code.PERMISSION_DENIED) throw failure
            Log.d("FirestoreLocationRepo", "Participant profiles are private; rendering location roles without names")
            emptyMap()
        }
    }

    override suspend fun removeForActivity(activityId: IturActivityId) {
        withContext(Dispatchers.IO) {
            val querySnapshot = locationsCollection
                .whereEqualTo("activityId", activityId.value)
                .get()
                .await()
            if (querySnapshot.documents.isNotEmpty()) {
                backendHealthReporter.get().observeFirestoreMutation {
                    querySnapshot.documents.forEach { it.reference.delete().await() }
                }
            }
            Log.d(
                "FirestoreLocationRepo",
                "Removed ${querySnapshot.size()} location(s) for activity ${activityId.value}",
            )
        }
    }

    override suspend fun removeForParticipant(userId: UserId, activityId: IturActivityId) {
        withContext(Dispatchers.IO) {
            val querySnapshot = locationsCollection
                .whereEqualTo("activityId", activityId.value)
                .whereEqualTo("userId", userId.value)
                .get()
                .await()
            if (querySnapshot.documents.isNotEmpty()) {
                backendHealthReporter.get().observeFirestoreMutation {
                    querySnapshot.documents.forEach { it.reference.delete().await() }
                }
            }
            Log.d(
                "FirestoreLocationRepo",
                "Removed ${querySnapshot.size()} location(s) for user ${userId.value} in activity ${activityId.value}",
            )
        }
    }

    override suspend fun updateForParticipant(
        userId: UserId,
        activityId: IturActivityId,
        location: Location,
        measurement: LocationReportMeasurement,
    ): Unit = withContext(Dispatchers.IO) {
        val querySnapshot = locationsCollection
            .whereEqualTo("activityId", activityId.value)
            .whereEqualTo("userId", userId.value)
            .get()
            .await()

        val firebaseLocation = GeoPoint(location.latitude, location.longitude)

        // If there is no record of this user and activity...
        if (querySnapshot.isEmpty) {
            // ... create new location record...
            val newRecord = ParticipantLocationDTO(
                activityId = activityId.value,
                userId = userId.value,
                location = firebaseLocation,
                updatedOn = Timestamp.now(),
                version = LOCATION_RECORD_VERSION,
                providerTimestampMillis = location.providerTimestampMillis,
                altitudeMeters = location.altitudeMeters,
                speedMetersPerSecond = location.speedMetersPerSecond,
                bearingDegrees = location.bearingDegrees,
                horizontalAccuracyMeters = location.horizontalAccuracyMeters,
                verticalAccuracyMeters = location.verticalAccuracyMeters,
                speedAccuracyMetersPerSecond = location.speedAccuracyMetersPerSecond,
                bearingAccuracyDegrees = location.bearingAccuracyDegrees,
            )
            val newReference = backendHealthReporter.get().observeFirestoreMutation {
                locationsCollection.add(newRecord).await()
            }

            Log.d(
                "FirestoreLocationRepo",
                "Created location ${newReference.id} for user ${userId.value} in activity ${activityId.value}",
            )
        } else {
            // ...otherwise update the existing record.
            val documentId = querySnapshot.documents.first().id
            backendHealthReporter.get().observeFirestoreMutation {
                locationsCollection.document(documentId).update(
                    mapOf(
                        "location" to firebaseLocation,
                        "updatedOn" to Timestamp.now(),
                        "version" to LOCATION_RECORD_VERSION,
                        "providerTimestampMillis" to location.providerTimestampMillis,
                        "altitudeMeters" to location.altitudeMeters,
                        "speedMetersPerSecond" to location.speedMetersPerSecond,
                        "bearingDegrees" to location.bearingDegrees,
                        "horizontalAccuracyMeters" to location.horizontalAccuracyMeters,
                        "verticalAccuracyMeters" to location.verticalAccuracyMeters,
                        "speedAccuracyMetersPerSecond" to location.speedAccuracyMetersPerSecond,
                        "bearingAccuracyDegrees" to location.bearingAccuracyDegrees,
                    ),
                ).await()
            }

            Log.d(
                "FirestoreLocationRepo",
                "Updated location $documentId for user ${userId.value} in activity ${activityId.value}",
            )
        }
    }
}

data class ParticipantLocationDTO(
    var activityId: String = "",
    var userId: String = "",
    var location: GeoPoint = GeoPoint(0.0, 0.0),
    var updatedOn: Timestamp = Timestamp.now(),
    var version: Int = 1,
    var providerTimestampMillis: Long? = null,
    var altitudeMeters: Double? = null,
    var speedMetersPerSecond: Float? = null,
    var bearingDegrees: Float? = null,
    var horizontalAccuracyMeters: Float? = null,
    var verticalAccuracyMeters: Float? = null,
    var speedAccuracyMetersPerSecond: Float? = null,
    var bearingAccuracyDegrees: Float? = null,
)

private const val LOCATION_RECORD_VERSION = 2
