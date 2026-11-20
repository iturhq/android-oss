/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.repository

import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.UserId
import cat.itur.app.core.domain.model.User
import cat.itur.app.core.model.Location
import cat.itur.app.core.model.ParticipantLocation
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.EventListener
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.GeoPoint
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QuerySnapshot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val ACTIVITY_ID = IturActivityId("TestActivity00000001")
private val USER_ID = UserId("user1")
private val DEPARTED_USER_ID = UserId("user2")
private val NEW_LOCATION = Location(
    latitude = 51.5,
    longitude = -0.1,
    providerTimestampMillis = 1_725_000_123_456L,
    altitudeMeters = 22.5,
    speedMetersPerSecond = 3.5f,
    bearingDegrees = 145f,
    horizontalAccuracyMeters = 4f,
    verticalAccuracyMeters = 5f,
    speedAccuracyMetersPerSecond = 0.5f,
    bearingAccuracyDegrees = 6f,
)

/**
 * `removeForActivity`, `removeForParticipant`, and `updateForParticipant` deliberately have no
 * try/catch of their own (fixed under AOSS-355C: they used to swallow failures that
 * `MapViewModel`'s own handling never got a chance to see) -- every test here that touches
 * Firestore also confirms an exception from it propagates out uncaught, to guard that fix.
 */
class FirebaseLocationRepositoryTest {
    private val locationsCollection = mockk<CollectionReference>()
    private val firestore = mockk<FirebaseFirestore> {
        every { collection(FirestoreCollections.LOCATIONS) } returns locationsCollection
    }
    private val userRepository = mockk<UserRepository>()
    private val repository = FirebaseLocationRepository(firestore, userRepository)

    // --- getForActivity ---

    @Test
    fun `GIVEN matching locations WHEN getting them for an activity THEN resolves the participant's real name`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val dto = ParticipantLocationDTO(
            activityId = ACTIVITY_ID.value,
            userId = USER_ID.value,
            location = GeoPoint(51.4, -0.2),
            updatedOn = com.google.firebase.Timestamp(Date(1_234_567L)),
            version = 2,
            providerTimestampMillis = NEW_LOCATION.providerTimestampMillis,
            altitudeMeters = NEW_LOCATION.altitudeMeters,
            speedMetersPerSecond = NEW_LOCATION.speedMetersPerSecond,
            bearingDegrees = NEW_LOCATION.bearingDegrees,
            horizontalAccuracyMeters = NEW_LOCATION.horizontalAccuracyMeters,
            verticalAccuracyMeters = NEW_LOCATION.verticalAccuracyMeters,
            speedAccuracyMetersPerSecond = NEW_LOCATION.speedAccuracyMetersPerSecond,
            bearingAccuracyDegrees = NEW_LOCATION.bearingAccuracyDegrees,
        )
        val querySnapshot = mockk<QuerySnapshot> { every { toObjects(ParticipantLocationDTO::class.java) } returns listOf(dto) }
        every { query.get() } returns successfulTask(querySnapshot)
        coEvery { userRepository.getAll(listOf(USER_ID)) } returns listOf(
            User.RegisteredUser(id = USER_ID, name = "Ada Lovelace", email = "ada@example.com"),
        )

        val result = repository.getForActivity(ACTIVITY_ID)

        assertEquals(1, result.size)
        assertEquals(USER_ID, result[0].userId)
        assertEquals("Ada Lovelace", result[0].userName)
        assertEquals(51.4, result[0].location.latitude)
        assertEquals(-0.2, result[0].location.longitude)
        assertEquals(Date(1_234_567L), result[0].recordedAt)
        assertEquals(NEW_LOCATION.providerTimestampMillis, result[0].location.providerTimestampMillis)
        assertEquals(NEW_LOCATION.altitudeMeters, result[0].location.altitudeMeters)
        assertEquals(NEW_LOCATION.speedMetersPerSecond, result[0].location.speedMetersPerSecond)
        assertEquals(NEW_LOCATION.bearingDegrees, result[0].location.bearingDegrees)
        assertEquals(NEW_LOCATION.horizontalAccuracyMeters, result[0].location.horizontalAccuracyMeters)
        assertEquals(NEW_LOCATION.verticalAccuracyMeters, result[0].location.verticalAccuracyMeters)
        assertEquals(
            NEW_LOCATION.speedAccuracyMetersPerSecond,
            result[0].location.speedAccuracyMetersPerSecond,
        )
        assertEquals(NEW_LOCATION.bearingAccuracyDegrees, result[0].location.bearingAccuracyDegrees)
    }

    @Test
    fun `GIVEN a participant's user record is not found WHEN getting locations for an activity THEN the name falls back to the placeholder`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val dto = ParticipantLocationDTO(
            activityId = ACTIVITY_ID.value,
            userId = USER_ID.value,
            location = GeoPoint(51.4, -0.2),
        )
        val querySnapshot = mockk<QuerySnapshot> { every { toObjects(ParticipantLocationDTO::class.java) } returns listOf(dto) }
        every { query.get() } returns successfulTask(querySnapshot)
        coEvery { userRepository.getAll(listOf(USER_ID)) } returns emptyList()

        val result = repository.getForActivity(ACTIVITY_ID)

        assertEquals("<Not available>", result[0].userName)
        assertNull(result[0].location.providerTimestampMillis)
        assertNull(result[0].location.altitudeMeters)
        assertNull(result[0].location.speedMetersPerSecond)
        assertNull(result[0].location.bearingDegrees)
        assertNull(result[0].location.horizontalAccuracyMeters)
        assertNull(result[0].location.verticalAccuracyMeters)
        assertNull(result[0].location.speedAccuracyMetersPerSecond)
        assertNull(result[0].location.bearingAccuracyDegrees)
    }

    @Test
    fun `GIVEN participant profiles are private WHEN getting locations THEN role markers still load`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val dto = ParticipantLocationDTO(
            activityId = ACTIVITY_ID.value,
            userId = USER_ID.value,
            location = GeoPoint(51.4, -0.2),
        )
        val querySnapshot = mockk<QuerySnapshot> {
            every { toObjects(ParticipantLocationDTO::class.java) } returns listOf(dto)
        }
        every { query.get() } returns successfulTask(querySnapshot)
        coEvery { userRepository.getAll(listOf(USER_ID)) } throws FirebaseFirestoreException(
            "private profile",
            FirebaseFirestoreException.Code.PERMISSION_DENIED,
        )

        val result = repository.getForActivity(ACTIVITY_ID)

        assertEquals(USER_ID, result.single().userId)
        assertEquals("<Not available>", result.single().userName)
    }

    @Test
    fun `GIVEN no matching locations WHEN getting them for an activity THEN returns an empty list without querying users`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val querySnapshot = mockk<QuerySnapshot> { every { toObjects(ParticipantLocationDTO::class.java) } returns emptyList() }
        every { query.get() } returns successfulTask(querySnapshot)

        assertTrue(repository.getForActivity(ACTIVITY_ID).isEmpty())
        coVerify(exactly = 0) { userRepository.getAll(any()) }
    }

    @Test
    fun `GIVEN Firestore throws WHEN getting locations for an activity THEN the exception propagates`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        every { query.get() } returns failedTask(RuntimeException("offline"))

        assertFailsWith<RuntimeException> { repository.getForActivity(ACTIVITY_ID) }
        Unit
    }

    @Test
    fun `GIVEN an activity listener WHEN Firestore pushes a change THEN the snapshot is emitted and listener removed`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val listener = slot<EventListener<QuerySnapshot>>()
        val registration = mockk<ListenerRegistration>(relaxed = true)
        every { query.addSnapshotListener(capture(listener)) } returns registration
        val dto = ParticipantLocationDTO(
            activityId = ACTIVITY_ID.value,
            userId = USER_ID.value,
            location = GeoPoint(51.4, -0.2),
        )
        val snapshot = mockk<QuerySnapshot> {
            every { toObjects(ParticipantLocationDTO::class.java) } returns listOf(dto)
        }
        coEvery { userRepository.getAll(listOf(USER_ID)) } returns listOf(
            User.RegisteredUser(id = USER_ID, name = "Ada Lovelace", email = "ada@example.com"),
        )

        val emitted = async(start = CoroutineStart.UNDISPATCHED) {
            repository.observeForActivity(ACTIVITY_ID).first()
        }
        withTimeout(1_000L) {
            while (!listener.isCaptured) yield()
        }
        listener.captured.onEvent(snapshot, null)

        assertEquals("Ada Lovelace", emitted.await().single().userName)
        verify(exactly = 1) { registration.remove() }
    }

    @Test
    fun `GIVEN overlapping snapshots WHEN an older lookup finishes last THEN departed participants stay removed across listener restarts`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val listeners = mutableListOf<EventListener<QuerySnapshot>>()
        val registration = mockk<ListenerRegistration>(relaxed = true)
        every { query.addSnapshotListener(capture(listeners)) } returns registration

        val presentDto = ParticipantLocationDTO(activityId = ACTIVITY_ID.value, userId = USER_ID.value)
        val departedDto = ParticipantLocationDTO(activityId = ACTIVITY_ID.value, userId = DEPARTED_USER_ID.value)
        val olderSnapshot = mockk<QuerySnapshot> {
            every { toObjects(ParticipantLocationDTO::class.java) } returns listOf(presentDto, departedDto)
        }
        val newerSnapshot = mockk<QuerySnapshot> {
            every { toObjects(ParticipantLocationDTO::class.java) } returns listOf(presentDto)
        }
        val presentUser = User.RegisteredUser(id = USER_ID, name = "Ada Lovelace", email = "ada@example.com")
        val departedUser = User.RegisteredUser(
            id = DEPARTED_USER_ID,
            name = "Grace Hopper",
            email = "grace@example.com",
        )
        val olderLookupStarted = List(2) { CompletableDeferred<Unit>() }
        val releaseOlderLookup = List(2) { CompletableDeferred<Unit>() }
        val olderLookupCompleted = List(2) { CompletableDeferred<Unit>() }
        val olderLookupIndex = AtomicInteger()
        coEvery { userRepository.getAll(listOf(USER_ID, DEPARTED_USER_ID)) } coAnswers {
            val index = olderLookupIndex.getAndIncrement()
            olderLookupStarted[index].complete(Unit)
            releaseOlderLookup[index].await()
            olderLookupCompleted[index].complete(Unit)
            listOf(presentUser, departedUser)
        }
        coEvery { userRepository.getAll(listOf(USER_ID)) } returns listOf(presentUser)

        suspend fun assertListenerDropsItsLateOlderSnapshot(listenerIndex: Int) {
            val emissions = Channel<List<ParticipantLocation>>(Channel.UNLIMITED)
            val collection = launch(start = CoroutineStart.UNDISPATCHED) {
                repository.observeForActivity(ACTIVITY_ID).collect { emissions.send(it) }
            }
            withTimeout(1_000L) {
                while (listeners.size <= listenerIndex) yield()
            }

            listeners[listenerIndex].onEvent(olderSnapshot, null)
            olderLookupStarted[listenerIndex].await()
            listeners[listenerIndex].onEvent(newerSnapshot, null)

            val current = withTimeout(1_000L) { emissions.receive() }
            assertEquals(listOf(USER_ID), current.map { it.userId })
            releaseOlderLookup[listenerIndex].complete(Unit)
            olderLookupCompleted[listenerIndex].await()
            repeat(5) { yield() }
            assertTrue(emissions.tryReceive().isFailure)
            collection.cancelAndJoin()
        }

        assertListenerDropsItsLateOlderSnapshot(listenerIndex = 0)
        assertListenerDropsItsLateOlderSnapshot(listenerIndex = 1)

        assertEquals(2, olderLookupIndex.get())
        verify(exactly = 2) { registration.remove() }
    }

    // --- removeForActivity ---

    @Test
    fun `GIVEN matching locations WHEN removing them for an activity THEN each document is deleted`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val doc1 = mockk<DocumentSnapshot>()
        val doc2 = mockk<DocumentSnapshot>()
        val ref1 = mockk<DocumentReference>()
        val ref2 = mockk<DocumentReference>()
        every { doc1.reference } returns ref1
        every { doc2.reference } returns ref2
        every { ref1.delete() } returns successfulTask(null)
        every { ref2.delete() } returns successfulTask(null)
        val querySnapshot = mockk<QuerySnapshot> {
            every { documents } returns listOf(doc1, doc2)
            every { size() } returns 2
        }
        every { query.get() } returns successfulTask(querySnapshot)

        repository.removeForActivity(ACTIVITY_ID)

        verify(exactly = 1) { ref1.delete() }
        verify(exactly = 1) { ref2.delete() }
    }

    @Test
    fun `GIVEN no matching locations WHEN removing them for an activity THEN nothing is deleted`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        val querySnapshot = mockk<QuerySnapshot> {
            every { documents } returns emptyList()
            every { size() } returns 0
        }
        every { query.get() } returns successfulTask(querySnapshot)

        repository.removeForActivity(ACTIVITY_ID)
        // No exception, no deletions attempted -- nothing further to verify.
    }

    @Test
    fun `GIVEN Firestore throws WHEN removing locations for an activity THEN the exception propagates`() = runBlocking {
        val query = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns query
        every { query.get() } returns failedTask(RuntimeException("offline"))

        assertFailsWith<RuntimeException> { repository.removeForActivity(ACTIVITY_ID) }
        Unit
    }

    // --- removeForParticipant ---

    @Test
    fun `GIVEN a matching location WHEN removing it for a participant THEN only that document is deleted`() = runBlocking {
        val activityQuery = mockk<Query>()
        val fullQuery = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns activityQuery
        every { activityQuery.whereEqualTo("userId", USER_ID.value) } returns fullQuery
        val doc = mockk<DocumentSnapshot>()
        val ref = mockk<DocumentReference>()
        every { doc.reference } returns ref
        every { ref.delete() } returns successfulTask(null)
        val querySnapshot = mockk<QuerySnapshot> {
            every { documents } returns listOf(doc)
            every { size() } returns 1
        }
        every { fullQuery.get() } returns successfulTask(querySnapshot)

        repository.removeForParticipant(USER_ID, ACTIVITY_ID)

        verify(exactly = 1) { ref.delete() }
    }

    @Test
    fun `GIVEN no matching location WHEN removing it for a participant THEN nothing is deleted`() = runBlocking {
        val activityQuery = mockk<Query>()
        val fullQuery = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns activityQuery
        every { activityQuery.whereEqualTo("userId", USER_ID.value) } returns fullQuery
        val querySnapshot = mockk<QuerySnapshot> {
            every { documents } returns emptyList()
            every { size() } returns 0
        }
        every { fullQuery.get() } returns successfulTask(querySnapshot)

        repository.removeForParticipant(USER_ID, ACTIVITY_ID)
        // No exception, no deletions attempted -- nothing further to verify.
    }

    @Test
    fun `GIVEN Firestore throws WHEN removing a location for a participant THEN the exception propagates`() = runBlocking {
        val activityQuery = mockk<Query>()
        val fullQuery = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns activityQuery
        every { activityQuery.whereEqualTo("userId", USER_ID.value) } returns fullQuery
        every { fullQuery.get() } returns failedTask(RuntimeException("offline"))

        assertFailsWith<RuntimeException> { repository.removeForParticipant(USER_ID, ACTIVITY_ID) }
        Unit
    }

    // --- updateForParticipant ---

    @Test
    fun `GIVEN no existing record WHEN updating a participant's location THEN a new document is added`() = runBlocking {
        val activityQuery = mockk<Query>()
        val fullQuery = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns activityQuery
        every { activityQuery.whereEqualTo("userId", USER_ID.value) } returns fullQuery
        val empty = mockk<QuerySnapshot> { every { isEmpty } returns true }
        every { fullQuery.get() } returns successfulTask(empty)

        val newRecord = slot<ParticipantLocationDTO>()
        val newRef = mockk<DocumentReference>()
        every { locationsCollection.add(capture(newRecord)) } returns successfulTask(newRef)
        every { newRef.id } returns "new-doc-id"

        repository.updateForParticipant(USER_ID, ACTIVITY_ID, NEW_LOCATION)

        assertEquals(ACTIVITY_ID.value, newRecord.captured.activityId)
        assertEquals(USER_ID.value, newRecord.captured.userId)
        assertEquals(NEW_LOCATION.latitude, newRecord.captured.location.latitude)
        assertEquals(NEW_LOCATION.longitude, newRecord.captured.location.longitude)
        assertEquals(2, newRecord.captured.version)
        assertEquals(NEW_LOCATION.providerTimestampMillis, newRecord.captured.providerTimestampMillis)
        assertEquals(NEW_LOCATION.altitudeMeters, newRecord.captured.altitudeMeters)
        assertEquals(NEW_LOCATION.speedMetersPerSecond, newRecord.captured.speedMetersPerSecond)
        assertEquals(NEW_LOCATION.bearingDegrees, newRecord.captured.bearingDegrees)
        assertEquals(NEW_LOCATION.horizontalAccuracyMeters, newRecord.captured.horizontalAccuracyMeters)
        assertEquals(NEW_LOCATION.verticalAccuracyMeters, newRecord.captured.verticalAccuracyMeters)
        assertEquals(
            NEW_LOCATION.speedAccuracyMetersPerSecond,
            newRecord.captured.speedAccuracyMetersPerSecond,
        )
        assertEquals(NEW_LOCATION.bearingAccuracyDegrees, newRecord.captured.bearingAccuracyDegrees)
    }

    @Test
    fun `GIVEN an existing record WHEN updating a participant's location THEN the same document is updated`() = runBlocking {
        val activityQuery = mockk<Query>()
        val fullQuery = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns activityQuery
        every { activityQuery.whereEqualTo("userId", USER_ID.value) } returns fullQuery
        val existingDoc = mockk<DocumentSnapshot> { every { id } returns "existing-doc-id" }
        val existing = mockk<QuerySnapshot> {
            every { isEmpty } returns false
            every { documents } returns listOf(existingDoc)
        }
        every { fullQuery.get() } returns successfulTask(existing)

        val existingRef = mockk<DocumentReference>()
        every { locationsCollection.document("existing-doc-id") } returns existingRef
        val updates = slot<Map<String, Any>>()
        every { existingRef.update(capture(updates)) } returns successfulTask(null)

        repository.updateForParticipant(USER_ID, ACTIVITY_ID, NEW_LOCATION)

        assertEquals(
            setOf(
                "location",
                "updatedOn",
                "version",
                "providerTimestampMillis",
                "altitudeMeters",
                "speedMetersPerSecond",
                "bearingDegrees",
                "horizontalAccuracyMeters",
                "verticalAccuracyMeters",
                "speedAccuracyMetersPerSecond",
                "bearingAccuracyDegrees",
            ),
            updates.captured.keys,
        )
        val updatedGeoPoint = updates.captured["location"] as GeoPoint
        assertEquals(NEW_LOCATION.latitude, updatedGeoPoint.latitude)
        assertEquals(NEW_LOCATION.longitude, updatedGeoPoint.longitude)
        assertEquals(2, updates.captured["version"])
        assertEquals(NEW_LOCATION.providerTimestampMillis, updates.captured["providerTimestampMillis"])
        assertEquals(NEW_LOCATION.altitudeMeters, updates.captured["altitudeMeters"])
        assertEquals(NEW_LOCATION.speedMetersPerSecond, updates.captured["speedMetersPerSecond"])
        assertEquals(NEW_LOCATION.bearingDegrees, updates.captured["bearingDegrees"])
        assertEquals(NEW_LOCATION.horizontalAccuracyMeters, updates.captured["horizontalAccuracyMeters"])
        assertEquals(NEW_LOCATION.verticalAccuracyMeters, updates.captured["verticalAccuracyMeters"])
        assertEquals(
            NEW_LOCATION.speedAccuracyMetersPerSecond,
            updates.captured["speedAccuracyMetersPerSecond"],
        )
        assertEquals(NEW_LOCATION.bearingAccuracyDegrees, updates.captured["bearingAccuracyDegrees"])
        verify(exactly = 0) { locationsCollection.add(any<ParticipantLocationDTO>()) }
    }

    @Test
    fun `GIVEN Firestore throws WHEN updating a participant's location THEN the exception propagates`() = runBlocking {
        val activityQuery = mockk<Query>()
        val fullQuery = mockk<Query>()
        every { locationsCollection.whereEqualTo("activityId", ACTIVITY_ID.value) } returns activityQuery
        every { activityQuery.whereEqualTo("userId", USER_ID.value) } returns fullQuery
        every { fullQuery.get() } returns failedTask(RuntimeException("offline"))

        assertFailsWith<RuntimeException> {
            repository.updateForParticipant(USER_ID, ACTIVITY_ID, NEW_LOCATION)
        }
        Unit
    }
}
