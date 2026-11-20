/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.auth.repository

import android.content.Context
import android.content.SharedPreferences
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import cat.itur.app.core.auth.config.GoogleSignInConfig
import cat.itur.app.core.auth.health.reportAnonymousAuthFailed
import cat.itur.app.core.auth.health.reportFirebaseAuthFailed
import cat.itur.app.core.auth.health.reportFirebaseAuthSucceeded
import cat.itur.app.core.data.health.BackendHealthReporter
import cat.itur.app.core.data.repository.FirestoreCollections
import cat.itur.app.core.data.repository.SignInFailureReason
import cat.itur.app.core.data.repository.SignInResult
import cat.itur.app.core.data.repository.UserRepository
import cat.itur.app.core.domain.id.UserId
import cat.itur.app.core.domain.model.User
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** The Android credential chooser is the external identity-provider boundary. */
open class GoogleCredentialSource @Inject constructor() {
    open suspend fun getCredential(context: Context, request: GetCredentialRequest): GetCredentialResponse = CredentialManager.create(context).getCredential(context = context, request = request)
}

/** A [cat.itur.app.core.data.repository.UserRepository] that uses Firebase Authentication. */
@Singleton
class FirebaseUserRepository @Inject constructor(
    private val firebaseAuth: FirebaseAuth,
    @ApplicationContext private val context: Context,
    private val googleSignInConfig: GoogleSignInConfig,
    private val backendHealthReporter: Lazy<BackendHealthReporter>,
    private val credentialSource: GoogleCredentialSource,
) : UserRepository {
    private var credentialManagerFactory: ((Context) -> CredentialManager)? = null
    private var securePreferencesFactory: (Context) -> SharedPreferences = { secureContext ->
        val masterKey = MasterKey.Builder(secureContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            secureContext,
            "itur_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
    private val authMutex = Mutex()

    internal constructor(
        firebaseAuth: FirebaseAuth,
        context: Context,
        googleSignInConfig: GoogleSignInConfig,
        backendHealthReporter: Lazy<BackendHealthReporter>,
    ) : this(firebaseAuth, context, googleSignInConfig, backendHealthReporter, GoogleCredentialSource())

    internal constructor(
        firebaseAuth: FirebaseAuth,
        context: Context,
        googleSignInConfig: GoogleSignInConfig,
        backendHealthReporter: Lazy<BackendHealthReporter>,
        credentialManagerFactory: (Context) -> CredentialManager,
        securePreferencesFactory: ((Context) -> SharedPreferences)? = null,
    ) : this(firebaseAuth, context, googleSignInConfig, backendHealthReporter, GoogleCredentialSource()) {
        this.credentialManagerFactory = credentialManagerFactory
        securePreferencesFactory?.let { this.securePreferencesFactory = it }
    }

    override suspend fun getCurrentUser(): User = authMutex.withLock {
        // Firebase's initial callback establishes whether it restored a persisted session.
        val firebaseUser = awaitInitialAuthState()
        if (firebaseUser == null || firebaseUser.isAnonymous) {
            withContext(Dispatchers.IO) { preserveInstallationId() }
        }
        (firebaseUser ?: createAnonymousSession()).toUser()
    }

    private suspend fun createAnonymousSession(): FirebaseUser {
        try {
            // Cancelling await leaves the Firebase task running. Keep the lock until the task
            // finishes so a cancelled caller cannot race with later Firebase auth mutations.
            val result = withContext(NonCancellable) { firebaseAuth.signInAnonymously().await() }
            val user = checkNotNull(result.user) { "Firebase did not return an anonymous session" }
            check(user.isAnonymous) { "Firebase returned an unexpected session type" }
            backendHealthReporter.get().reportFirebaseAuthSucceeded("Anonymous authentication completed")
            return user
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            backendHealthReporter.get().reportAnonymousAuthFailed()
            throw failure
        }
    }

    private fun preserveInstallationId() {
        val securePrefs = securePreferencesFactory(context)
        if (securePrefs.getString(INSTALLATION_ID_KEY, null) != null) return

        val legacyPrefs = context.getSharedPreferences("itur_prefs", Context.MODE_PRIVATE)
        val legacyId = legacyPrefs.getString(INSTALLATION_ID_KEY, null)
        val id = legacyId ?: UUID.randomUUID().toString()
        // Only retire the plaintext value after its encrypted replacement is durable.
        if (securePrefs.edit().putString(INSTALLATION_ID_KEY, id).commit() && legacyId != null) {
            legacyPrefs.edit().remove(INSTALLATION_ID_KEY).apply()
        }
    }

    private fun FirebaseUser.toUser(): User = if (isAnonymous) {
        User.AnonymousUser(UserId(uid))
    } else {
        toRegisteredUser()
    }

    private fun FirebaseUser.toRegisteredUser() = User.RegisteredUser(UserId(uid), displayName, email)

    private suspend fun awaitInitialAuthState() = suspendCancellableCoroutine { continuation ->
        lateinit var listener: FirebaseAuth.AuthStateListener
        listener = FirebaseAuth.AuthStateListener { auth ->
            auth.removeAuthStateListener(listener)
            if (continuation.isActive) continuation.resume(auth.currentUser)
        }
        continuation.invokeOnCancellation {
            firebaseAuth.removeAuthStateListener(listener)
        }
        firebaseAuth.addAuthStateListener(listener)
    }

    override suspend fun signIn(context: Context): SignInResult {
        if (googleSignInConfig.webClientId.isBlank()) {
            backendHealthReporter.get().reportFirebaseAuthFailed(SignInFailureReason.NOT_CONFIGURED)
            return SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED)
        }
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false)
            .setServerClientId(googleSignInConfig.webClientId)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        return try {
            val result = credentialManagerFactory?.invoke(context)?.getCredential(context = context, request = request)
                ?: credentialSource.getCredential(context, request)
            val credential = result.credential

            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                val firebaseCredential =
                    GoogleAuthProvider.getCredential(googleIdTokenCredential.idToken, null)
                authMutex.withLock {
                    val authResult = withContext(NonCancellable) { authenticateGoogle(firebaseCredential) }
                    val firebaseUser = authResult.user
                    if (firebaseUser == null || firebaseUser.isAnonymous) {
                        SignInFailureReason.UNEXPECTED.asReportedFailure()
                    } else {
                        backendHealthReporter.get().reportFirebaseAuthSucceeded("Google sign-in completed")
                        SignInResult.Success(firebaseUser.toRegisteredUser())
                    }
                }
            } else {
                SignInFailureReason.UNEXPECTED.asReportedFailure()
            }
        } catch (_: GetCredentialCancellationException) {
            SignInResult.Cancelled
        } catch (_: NoCredentialException) {
            SignInResult.Failure(SignInFailureReason.NO_ACCOUNT)
        } catch (_: GetCredentialProviderConfigurationException) {
            SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED)
        } catch (_: GetCredentialUnsupportedException) {
            SignInResult.Failure(SignInFailureReason.NOT_CONFIGURED)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: FirebaseNetworkException) {
            SignInFailureReason.SERVICE_UNAVAILABLE.asReportedFailure()
        } catch (failure: FirebaseAuthException) {
            failure.toSignInFailureReason().asReportedFailure()
        } catch (_: Exception) {
            SignInFailureReason.UNEXPECTED.asReportedFailure()
        }
    }

    private suspend fun authenticateGoogle(credential: AuthCredential): AuthResult {
        val user = awaitInitialAuthState()
        if (user?.isAnonymous == true) {
            try {
                return user.linkWithCredential(credential).await()
            } catch (collision: FirebaseAuthUserCollisionException) {
                if (collision.errorCode != "ERROR_CREDENTIAL_ALREADY_IN_USE") throw collision
                // An existing Firebase account keeps its own UID and server records.
            }
        }
        return firebaseAuth.signInWithCredential(credential).await()
    }

    override suspend fun signOut(): Unit = authMutex.withLock {
        try {
            if (firebaseAuth.currentUser?.isAnonymous != true) {
                firebaseAuth.signOut()
            }
            backendHealthReporter.get().reportFirebaseAuthSucceeded("Sign-out completed")
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            backendHealthReporter.get().reportFirebaseAuthFailed(SignInFailureReason.UNEXPECTED)
            throw failure
        }
    }

    override suspend fun getAll(ids: List<UserId>): List<User> {
        val db = FirebaseFirestore.getInstance()
        val snapshot = db.collection(FirestoreCollections.USERS)
            .whereIn(FieldPath.documentId(), ids.map { it.value })
            .get()
            .await()

        return snapshot.documents.mapNotNull { doc ->
            val id = UserId(doc.id)
            val name = doc.getString("name")
            val email = doc.getString("email")

            // All users from Firebase are registered.
            User.RegisteredUser(id, name, email)
        }
    }

    private fun SignInFailureReason.asReportedFailure(): SignInResult.Failure {
        backendHealthReporter.get().reportFirebaseAuthFailed(this)
        return SignInResult.Failure(this)
    }
}

private fun FirebaseAuthException.toSignInFailureReason(): SignInFailureReason = if (errorCode in CONFIGURATION_ERROR_CODES) {
    SignInFailureReason.NOT_CONFIGURED
} else {
    SignInFailureReason.UNEXPECTED
}

private const val INSTALLATION_ID_KEY = "device_uuid"

private val CONFIGURATION_ERROR_CODES = setOf(
    "ERROR_APP_NOT_AUTHORIZED",
    "ERROR_API_NOT_AVAILABLE",
    "ERROR_INVALID_CREDENTIAL",
)
