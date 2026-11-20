/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.auth.repository

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import cat.itur.app.core.auth.config.GoogleSignInConfig
import cat.itur.app.core.data.health.BackendHealthReporter
import cat.itur.app.core.data.repository.FirestoreCollections
import cat.itur.app.core.data.repository.SignInFailureReason
import cat.itur.app.core.data.repository.SignInResult
import cat.itur.app.core.domain.id.UserId
import cat.itur.app.core.domain.model.User
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QuerySnapshot
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Tests authentication and migration at the Firebase and Android credential boundaries. */
class FirebaseUserRepositoryTest {
    private val firebaseAuth = mockk<FirebaseAuth>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private val googleSignInConfig = GoogleSignInConfig(webClientId = "test-client-id")
    private val backendHealthReporter = mockk<BackendHealthReporter>(relaxed = true)
    private val repository = FirebaseUserRepository(
        firebaseAuth,
        context,
        googleSignInConfig,
        Lazy { backendHealthReporter },
    )

    @BeforeTest
    fun setUp() {
        mockkStatic(FirebaseFirestore::class)
        every { firebaseAuth.currentUser } returns null
        every { firebaseAuth.addAuthStateListener(any()) } answers {
            firstArg<FirebaseAuth.AuthStateListener>().onAuthStateChanged(firebaseAuth)
        }
    }

    @AfterTest
    fun tearDown() {
        unmockkStatic(FirebaseFirestore::class)
    }

    // --- getCurrentUser ---

    @Test
    fun `GIVEN a signed-in Firebase Auth user WHEN getting the current user THEN returns a mapped RegisteredUser`() = runBlocking {
        val firebaseUser = mockk<FirebaseUser> {
            every { uid } returns "uid-1"
            every { isAnonymous } returns false
            every { displayName } returns "Jane Doe"
            every { email } returns "jane@example.com"
        }
        every { firebaseAuth.currentUser } returns firebaseUser

        val user = repository.getCurrentUser()

        assertIs<User.RegisteredUser>(user)
        assertEquals(UserId("uid-1"), user.id)
        assertEquals("Jane Doe", user.name)
        assertEquals("jane@example.com", user.email)
    }

    @Test
    fun `GIVEN Firebase is rehydrating a persisted session WHEN getting the current user THEN waits for auth state`() = runBlocking {
        val listener = slot<FirebaseAuth.AuthStateListener>()
        every { firebaseAuth.addAuthStateListener(capture(listener)) } returns Unit
        val firebaseUser = mockk<FirebaseUser> {
            every { uid } returns "restored-uid"
            every { isAnonymous } returns false
            every { displayName } returns "Restored User"
            every { email } returns "restored@example.com"
        }
        every { firebaseAuth.currentUser } returns firebaseUser

        val result = async(start = CoroutineStart.UNDISPATCHED) { repository.getCurrentUser() }

        assertFalse(result.isCompleted)
        listener.captured.onAuthStateChanged(firebaseAuth)

        val user = assertIs<User.RegisteredUser>(result.await())
        assertEquals(UserId("restored-uid"), user.id)
        verify(exactly = 1) { firebaseAuth.removeAuthStateListener(listener.captured) }
    }

    @Test
    fun `GIVEN current-user lookup is cancelled before Firebase responds THEN unregisters auth listener`() = runBlocking {
        val listener = slot<FirebaseAuth.AuthStateListener>()
        every { firebaseAuth.addAuthStateListener(capture(listener)) } returns Unit

        val result = async(start = CoroutineStart.UNDISPATCHED) { repository.getCurrentUser() }
        result.cancel()

        assertFailsWith<CancellationException> { result.await() }
        verify(exactly = 1) { firebaseAuth.removeAuthStateListener(listener.captured) }
    }

    @Test
    fun `GIVEN a persisted Firebase anonymous session WHEN restoring THEN returns its authenticated UID`() = runBlocking {
        val firebaseUser = anonymousFirebaseUser()
        every { firebaseAuth.currentUser } returns firebaseUser
        val securePrefs = mockk<SharedPreferences> {
            every { getString("device_uuid", null) } returns "secure-device-id"
        }

        val user = repositoryWithSecurePreferences(securePrefs).getCurrentUser()

        assertEquals(User.AnonymousUser(UserId("firebase-anonymous")), user)
        verify(exactly = 0) { firebaseAuth.signInAnonymously() }
        verify(exactly = 0) { context.getSharedPreferences(any(), any()) }
    }

    @Test
    fun `GIVEN a legacy device ID WHEN bootstrapping THEN migrates it and returns the Firebase UID`() = runBlocking {
        val (securePrefs, encryptedEditor, legacyPrefs) = installationStores("legacy-device-id")
        val legacyEditor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { legacyPrefs.edit() } returns legacyEditor
        every { firebaseAuth.signInAnonymously() } returns successfulTask(authResult(anonymousFirebaseUser()))

        val user = repositoryWithSecurePreferences(securePrefs).getCurrentUser()

        assertEquals(User.AnonymousUser(UserId("firebase-anonymous")), user)
        verify(exactly = 1) { encryptedEditor.putString("device_uuid", "legacy-device-id") }
        verify(exactly = 1) { legacyEditor.remove("device_uuid") }
    }

    @Test
    fun `GIVEN encrypted write failure WHEN bootstrapping THEN preserves the legacy ID`() = runBlocking {
        val (securePrefs, encryptedEditor, legacyPrefs) = installationStores("legacy-device-id")
        every { encryptedEditor.commit() } returns false
        every { firebaseAuth.signInAnonymously() } returns successfulTask(authResult(anonymousFirebaseUser()))

        assertEquals(
            User.AnonymousUser(UserId("firebase-anonymous")),
            repositoryWithSecurePreferences(securePrefs).getCurrentUser(),
        )
        verify(exactly = 0) { legacyPrefs.edit() }
    }

    @Test
    fun `GIVEN no stored installation ID WHEN bootstrapping THEN persists an independent UUID`() = runBlocking {
        val (securePrefs, encryptedEditor) = installationStores(null)
        every { firebaseAuth.signInAnonymously() } returns successfulTask(authResult(anonymousFirebaseUser()))
        val deviceId = slot<String>()
        every { encryptedEditor.putString("device_uuid", capture(deviceId)) } returns encryptedEditor

        assertEquals(
            User.AnonymousUser(UserId("firebase-anonymous")),
            repositoryWithSecurePreferences(securePrefs).getCurrentUser(),
        )
        assertEquals(java.util.UUID.fromString(deviceId.captured).toString(), deviceId.captured)
        verify(exactly = 1) { encryptedEditor.commit() }
    }

    @Test
    fun `GIVEN concurrent restores WHEN Firebase has no session THEN one anonymous session serves both callers`() = runBlocking {
        val securePrefs = installationStores(null).first
        var current: FirebaseUser? = null
        val firebaseUser = anonymousFirebaseUser()
        every { firebaseAuth.currentUser } answers { current }
        every { firebaseAuth.signInAnonymously() } answers {
            current = firebaseUser
            successfulTask(authResult(firebaseUser))
        }
        val repo = repositoryWithSecurePreferences(securePrefs)

        val first = async(start = CoroutineStart.UNDISPATCHED) { repo.getCurrentUser() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { repo.getCurrentUser() }

        assertEquals(User.AnonymousUser(UserId("firebase-anonymous")), first.await())
        assertEquals(first.await(), second.await())
        verify(exactly = 1) { firebaseAuth.signInAnonymously() }
    }

    @Test
    fun `GIVEN offline anonymous bootstrap WHEN recovering THEN retries without emitting a synthetic user`() = runBlocking {
        val securePrefs = installationStores(null).first
        val failure = FirebaseNetworkException("offline")
        val result = authResult(anonymousFirebaseUser())
        every { firebaseAuth.signInAnonymously() } returnsMany
            listOf(failedTask(failure), successfulTask(result))
        val repo = repositoryWithSecurePreferences(securePrefs)

        assertFailsWith<FirebaseNetworkException> { repo.getCurrentUser() }
        assertEquals(User.AnonymousUser(UserId("firebase-anonymous")), repo.getCurrentUser())
        verify(exactly = 2) { firebaseAuth.signInAnonymously() }
    }

    // --- signOut ---

    @Test
    fun `GIVEN an absent OAuth client ID WHEN signing in THEN exposes configuration failure without invoking credentials`() = runBlocking {
        val unconfiguredRepository = FirebaseUserRepository(
            firebaseAuth,
            context,
            GoogleSignInConfig(webClientId = ""),
            Lazy { backendHealthReporter },
        )

        val result = unconfiguredRepository.signIn(context)

        assertEquals(SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED), result)
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN account selection is cancelled WHEN signing in THEN returns Cancelled without reporting a backend failure`() = runBlocking {
        val repository = repositoryWithCredentialFailure(GetCredentialCancellationException())

        assertEquals(SignInResult.Cancelled, repository.signIn(context))
        verify(exactly = 0) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN no credential exists WHEN signing in THEN returns NO_ACCOUNT`() = runBlocking {
        val repository = repositoryWithCredentialFailure(NoCredentialException())

        assertEquals(SignInResult.Failure(SignInFailureReason.NO_ACCOUNT), repository.signIn(context))
        verify(exactly = 0) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN credential provider is misconfigured WHEN signing in THEN returns NOT_CONFIGURED`() = runBlocking {
        val repository = repositoryWithCredentialFailure(GetCredentialProviderConfigurationException())

        assertEquals(SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED), repository.signIn(context))
        verify(exactly = 0) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN credential provider is unsupported WHEN signing in THEN returns NOT_CONFIGURED`() = runBlocking {
        val repository = repositoryWithCredentialFailure(GetCredentialUnsupportedException())

        assertEquals(SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED), repository.signIn(context))
        verify(exactly = 0) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN credential retrieval throws unexpectedly WHEN signing in THEN exposes sanitised failure`() = runBlocking {
        val repository = repositoryWithCredentialFailure(IllegalStateException("provider failed"))

        assertEquals(SignInResult.Failure(SignInFailureReason.UNEXPECTED), repository.signIn(context))
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN a non-Google credential result WHEN signing in THEN exposes sanitised failure`() = runBlocking {
        val credentialManager = mockk<CredentialManager>()
        val response = mockk<GetCredentialResponse>()
        every { response.credential } returns CustomCredential("unsupported", mockk<Bundle>(relaxed = true))
        coEvery { credentialManager.getCredential(any<Context>(), any<GetCredentialRequest>()) } returns response
        val repository = FirebaseUserRepository(
            firebaseAuth,
            context,
            googleSignInConfig,
            Lazy { backendHealthReporter },
            credentialManagerFactory = { credentialManager },
        )

        assertEquals(SignInResult.Failure(SignInFailureReason.UNEXPECTED), repository.signIn(context))
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN a Google credential and Firebase user WHEN signing in THEN returns the mapped registered user`() = runBlocking {
        mockkObject(GoogleIdTokenCredential.Companion)
        mockkStatic(GoogleAuthProvider::class)
        try {
            val credentialManager = mockk<CredentialManager>()
            val response = mockk<GetCredentialResponse>()
            every { response.credential } returns googleCustomCredential()
            coEvery { credentialManager.getCredential(any<Context>(), any<GetCredentialRequest>()) } returns response
            val googleCredential = mockk<GoogleIdTokenCredential> { every { idToken } returns "id-token" }
            every { GoogleIdTokenCredential.createFrom(any()) } returns googleCredential
            val firebaseCredential = mockk<AuthCredential>()
            every { GoogleAuthProvider.getCredential("id-token", null) } returns firebaseCredential
            val firebaseUser = mockk<FirebaseUser> {
                every { uid } returns "signed-in-id"
                every { isAnonymous } returns false
                every { displayName } returns "Signed In"
                every { email } returns "signed-in@example.com"
            }
            val authResult = mockk<AuthResult> { every { user } returns firebaseUser }
            every { firebaseAuth.signInWithCredential(firebaseCredential) } returns successfulTask(authResult)
            val repository = repositoryWithCredentialManager(credentialManager)

            assertEquals(
                SignInResult.Success(User.RegisteredUser(UserId("signed-in-id"), "Signed In", "signed-in@example.com")),
                repository.signIn(context),
            )
            verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
        } finally {
            unmockkStatic(GoogleAuthProvider::class)
            unmockkObject(GoogleIdTokenCredential.Companion)
        }
    }

    @Test
    fun `GIVEN a new Google account WHEN upgrading THEN links the authenticated anonymous UID`() = runBlocking {
        withGoogleCredential { credential, repo ->
            val anonymous = anonymousFirebaseUser()
            every { firebaseAuth.currentUser } returns anonymous
            every { anonymous.linkWithCredential(credential) } returns successfulTask(
                authResult(registeredFirebaseUser(anonymous.uid)),
            )

            val result = assertIs<SignInResult.Success>(repo.signIn(context))

            assertEquals(UserId(anonymous.uid), assertIs<User.RegisteredUser>(result.user).id)
            verify(exactly = 0) { firebaseAuth.signInWithCredential(any()) }
        }
    }

    @Test
    fun `GIVEN a credential belonging to an existing Firebase account WHEN upgrading THEN signs into that account`() = runBlocking {
        withGoogleCredential { credential, repo ->
            val anonymous = anonymousFirebaseUser()
            every { firebaseAuth.currentUser } returns anonymous
            every { anonymous.linkWithCredential(credential) } returns failedTask(
                FirebaseAuthUserCollisionException("ERROR_CREDENTIAL_ALREADY_IN_USE", "already linked"),
            )
            every { firebaseAuth.signInWithCredential(credential) } returns successfulTask(
                authResult(registeredFirebaseUser("existing-google-uid")),
            )

            val result = assertIs<SignInResult.Success>(repo.signIn(context))

            assertEquals(UserId("existing-google-uid"), result.user.id)
            verify(exactly = 1) { firebaseAuth.signInWithCredential(credential) }
            verify(exactly = 0) { firebaseAuth.signOut() }
        }
    }

    @Test
    fun `GIVEN another Firebase collision WHEN upgrading THEN retains the anonymous principal`() = runBlocking {
        withGoogleCredential { credential, repo ->
            val anonymous = anonymousFirebaseUser()
            every { firebaseAuth.currentUser } returns anonymous
            every { anonymous.linkWithCredential(credential) } returns failedTask(
                FirebaseAuthUserCollisionException("ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL", "existing email"),
            )

            assertEquals(SignInResult.Failure(SignInFailureReason.UNEXPECTED), repo.signIn(context))
            verify(exactly = 0) { firebaseAuth.signInWithCredential(any()) }
            verify(exactly = 0) { firebaseAuth.signOut() }
        }
    }

    @Test
    fun `GIVEN Firebase returns no user after a Google credential WHEN signing in THEN exposes an unexpected failure`() = runBlocking {
        mockkObject(GoogleIdTokenCredential.Companion)
        mockkStatic(GoogleAuthProvider::class)
        try {
            val credentialManager = mockk<CredentialManager>()
            val response = mockk<GetCredentialResponse>()
            every { response.credential } returns googleCustomCredential()
            coEvery { credentialManager.getCredential(any<Context>(), any<GetCredentialRequest>()) } returns response
            every { GoogleIdTokenCredential.createFrom(any()) } returns mockk { every { idToken } returns "id-token" }
            val firebaseCredential = mockk<AuthCredential>()
            every { GoogleAuthProvider.getCredential("id-token", null) } returns firebaseCredential
            val authResult = mockk<AuthResult> { every { user } returns null }
            every { firebaseAuth.signInWithCredential(firebaseCredential) } returns successfulTask(authResult)

            assertEquals(SignInResult.Failure(SignInFailureReason.UNEXPECTED), repositoryWithCredentialManager(credentialManager).signIn(context))
            verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
        } finally {
            unmockkStatic(GoogleAuthProvider::class)
            unmockkObject(GoogleIdTokenCredential.Companion)
        }
    }

    @Test
    fun `GIVEN Firebase network authentication failure WHEN signing in THEN exposes service unavailable`() = runBlocking {
        val repository = repositoryWithCredentialFailure(com.google.firebase.FirebaseNetworkException("offline"))

        assertEquals(SignInResult.Failure(SignInFailureReason.SERVICE_UNAVAILABLE), repository.signIn(context))
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN Firebase reports an invalid credential WHEN signing in THEN exposes configuration failure`() = runBlocking {
        val repository = repositoryWithCredentialFailure(FirebaseAuthException("ERROR_INVALID_CREDENTIAL", "invalid"))

        assertEquals(SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED), repository.signIn(context))
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN Firebase reports an unknown auth failure WHEN signing in THEN exposes unexpected failure`() = runBlocking {
        val repository = repositoryWithCredentialFailure(FirebaseAuthException("ERROR_USER_DISABLED", "disabled"))

        assertEquals(SignInResult.Failure(SignInFailureReason.UNEXPECTED), repository.signIn(context))
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN sign-in is cancelled by its caller WHEN signing in THEN propagates cancellation`() = runBlocking {
        val cancellation = CancellationException("caller cancelled")

        assertFailsWith<CancellationException> { repositoryWithCredentialFailure(cancellation).signIn(context) }
        verify(exactly = 0) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `WHEN signing out THEN Firebase Auth's own sign-out is invoked`() = runBlocking {
        repository.signOut()

        verify(exactly = 1) { firebaseAuth.signOut() }
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN registered sign-out WHEN restoring THEN creates an authenticated anonymous session`() = runBlocking {
        var current: FirebaseUser? = registeredFirebaseUser("registered-uid")
        val anonymous = anonymousFirebaseUser()
        every { firebaseAuth.currentUser } answers { current }
        every { firebaseAuth.signOut() } answers { current = null }
        every { firebaseAuth.signInAnonymously() } answers {
            current = anonymous
            successfulTask(authResult(anonymous))
        }
        val repo = repositoryWithSecurePreferences(installationStores(null).first)
        assertEquals(UserId("registered-uid"), assertIs<User.RegisteredUser>(repo.getCurrentUser()).id)

        repo.signOut()

        assertEquals(User.AnonymousUser(UserId("firebase-anonymous")), repo.getCurrentUser())
        verify(exactly = 1) { firebaseAuth.signOut() }
        verify(exactly = 1) { firebaseAuth.signInAnonymously() }
    }

    @Test
    fun `GIVEN an anonymous session WHEN signing out THEN leaves that session intact`() = runBlocking {
        every { firebaseAuth.currentUser } returns anonymousFirebaseUser()

        repository.signOut()

        verify(exactly = 0) { firebaseAuth.signOut() }
    }

    @Test
    fun `GIVEN Firebase sign-out fails WHEN signing out THEN reports failure and preserves provider exception`() = runBlocking {
        val failure = IllegalStateException("sign-out unavailable")
        every { firebaseAuth.signOut() } throws failure

        val thrown = assertFailsWith<IllegalStateException> { repository.signOut() }

        assertEquals(failure, thrown)
        verify(exactly = 1) { backendHealthReporter.report(any(), any()) }
    }

    @Test
    fun `GIVEN sign-out is cancelled WHEN signing out THEN propagates cancellation without reporting failure`() = runBlocking {
        every { firebaseAuth.signOut() } throws CancellationException("caller cancelled")

        assertFailsWith<CancellationException> { repository.signOut() }
        verify(exactly = 0) { backendHealthReporter.report(any(), any()) }
    }

    // --- getAll ---

    @Test
    fun `GIVEN matching user documents WHEN getting all by ID THEN returns mapped RegisteredUsers`() = runBlocking {
        val firestore = mockk<FirebaseFirestore>()
        every { FirebaseFirestore.getInstance() } returns firestore
        val usersCollection = mockk<CollectionReference>()
        every { firestore.collection(FirestoreCollections.USERS) } returns usersCollection
        val query = mockk<Query>()
        every { usersCollection.whereIn(FieldPath.documentId(), listOf("id-1", "id-2")) } returns query

        val doc1 = mockk<DocumentSnapshot> {
            every { id } returns "id-1"
            every { getString("name") } returns "Alice"
            every { getString("email") } returns "alice@example.com"
        }
        val doc2 = mockk<DocumentSnapshot> {
            every { id } returns "id-2"
            every { getString("name") } returns "Bob"
            every { getString("email") } returns null
        }
        val querySnapshot = mockk<QuerySnapshot> { every { documents } returns listOf(doc1, doc2) }
        every { query.get() } returns successfulTask(querySnapshot)

        val result = repository.getAll(listOf(UserId("id-1"), UserId("id-2")))

        assertEquals(2, result.size)
        assertTrue(result.all { it is User.RegisteredUser })
        assertEquals(UserId("id-1"), result[0].id)
        assertEquals("Alice", result[0].name)
        assertEquals("alice@example.com", result[0].email)
        assertEquals(UserId("id-2"), result[1].id)
        assertEquals(null, result[1].email)
    }

    @Test
    fun `GIVEN Firestore throws WHEN getting all users by ID THEN the exception propagates`() = runBlocking {
        val firestore = mockk<FirebaseFirestore>()
        every { FirebaseFirestore.getInstance() } returns firestore
        val usersCollection = mockk<CollectionReference>()
        every { firestore.collection(FirestoreCollections.USERS) } returns usersCollection
        val query = mockk<Query>()
        every { usersCollection.whereIn(FieldPath.documentId(), listOf("id-1")) } returns query
        every { query.get() } returns failedTask(RuntimeException("offline"))

        assertFailsWith<RuntimeException> { repository.getAll(listOf(UserId("id-1"))) }
        Unit
    }

    private fun installationStores(legacyId: String?): Triple<SharedPreferences, SharedPreferences.Editor, SharedPreferences> {
        val encryptedEditor = mockk<SharedPreferences.Editor>()
        val securePrefs = mockk<SharedPreferences>()
        val legacyPrefs = mockk<SharedPreferences>()
        every { securePrefs.getString("device_uuid", null) } returns null
        every { securePrefs.edit() } returns encryptedEditor
        every { encryptedEditor.putString("device_uuid", any()) } returns encryptedEditor
        every { encryptedEditor.commit() } returns true
        every { context.getSharedPreferences("itur_prefs", Context.MODE_PRIVATE) } returns legacyPrefs
        every { legacyPrefs.getString("device_uuid", null) } returns legacyId
        return Triple(securePrefs, encryptedEditor, legacyPrefs)
    }

    private fun anonymousFirebaseUser(): FirebaseUser = mockk {
        every { uid } returns "firebase-anonymous"
        every { isAnonymous } returns true
    }

    private fun registeredFirebaseUser(userId: String): FirebaseUser = mockk {
        every { uid } returns userId
        every { isAnonymous } returns false
        every { displayName } returns "Organiser"
        every { email } returns "organiser@example.com"
    }

    private fun authResult(firebaseUser: FirebaseUser): AuthResult = mockk {
        every { user } returns firebaseUser
    }

    private suspend fun withGoogleCredential(test: suspend (AuthCredential, FirebaseUserRepository) -> Unit) {
        mockkObject(GoogleIdTokenCredential.Companion)
        mockkStatic(GoogleAuthProvider::class)
        try {
            val credentialManager = mockk<CredentialManager>()
            val response = mockk<GetCredentialResponse>()
            every { response.credential } returns googleCustomCredential()
            coEvery { credentialManager.getCredential(any<Context>(), any<GetCredentialRequest>()) } returns response
            every { GoogleIdTokenCredential.createFrom(any()) } returns mockk { every { idToken } returns "id-token" }
            val firebaseCredential = mockk<AuthCredential>()
            every { GoogleAuthProvider.getCredential("id-token", null) } returns firebaseCredential
            test(firebaseCredential, repositoryWithCredentialManager(credentialManager))
        } finally {
            unmockkStatic(GoogleAuthProvider::class)
            unmockkObject(GoogleIdTokenCredential.Companion)
        }
    }

    private fun repositoryWithCredentialFailure(failure: Throwable): FirebaseUserRepository {
        val credentialManager = mockk<CredentialManager>()
        coEvery {
            credentialManager.getCredential(any<Context>(), any<GetCredentialRequest>())
        } throws failure
        return FirebaseUserRepository(
            firebaseAuth,
            context,
            googleSignInConfig,
            Lazy { backendHealthReporter },
            credentialManagerFactory = { credentialManager },
        )
    }

    private fun repositoryWithCredentialManager(credentialManager: CredentialManager): FirebaseUserRepository = FirebaseUserRepository(
        firebaseAuth,
        context,
        googleSignInConfig,
        Lazy { backendHealthReporter },
        credentialManagerFactory = { credentialManager },
    )

    private fun googleCustomCredential(): CustomCredential = CustomCredential(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL, mockk<Bundle>(relaxed = true))

    private fun repositoryWithSecurePreferences(securePrefs: SharedPreferences): FirebaseUserRepository = FirebaseUserRepository(
        firebaseAuth,
        context,
        googleSignInConfig,
        Lazy { backendHealthReporter },
        credentialManagerFactory = CredentialManager::create,
        securePreferencesFactory = { securePrefs },
    )
}
