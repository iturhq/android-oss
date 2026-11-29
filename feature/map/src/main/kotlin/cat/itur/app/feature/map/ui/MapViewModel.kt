/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cat.itur.app.core.data.health.BackendHealthCheck
import cat.itur.app.core.data.health.BackendHealthStatus
import cat.itur.app.core.data.health.BackendService
import cat.itur.app.core.data.repository.ActivityFilter
import cat.itur.app.core.data.repository.ActivityRepository
import cat.itur.app.core.data.repository.DataErrorCode
import cat.itur.app.core.data.repository.DataResult
import cat.itur.app.core.data.repository.GpxTrackRepository
import cat.itur.app.core.data.repository.InMemoryGpxTrackRepository
import cat.itur.app.core.data.repository.LocationObservationScope
import cat.itur.app.core.data.repository.LocationReportOutcome
import cat.itur.app.core.data.repository.LocationRepository
import cat.itur.app.core.data.repository.ParticipantSignalRepository
import cat.itur.app.core.data.repository.SignInFailureReason
import cat.itur.app.core.data.repository.SignInResult
import cat.itur.app.core.data.repository.UserRepository
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.UserId
import cat.itur.app.core.domain.model.User
import cat.itur.app.core.domain.model.User.AnonymousUser
import cat.itur.app.core.location.LocationClient
import cat.itur.app.core.model.Broadcast
import cat.itur.app.core.model.IturActivity
import cat.itur.app.core.model.IturActivityStatus
import cat.itur.app.core.model.ParticipantLocation
import cat.itur.app.core.model.ParticipantSignal
import cat.itur.app.feature.map.config.LocationUpdateConfig
import cat.itur.app.feature.map.config.MapStyleConfig
import cat.itur.app.feature.map.health.BackendHealthRecoveryCoordinator
import cat.itur.app.feature.map.health.MapStyleRendererHealthReporter
import cat.itur.app.feature.map.notifications.BroadcastNotifier
import cat.itur.app.feature.map.ui.MapUiState.Ongoing
import cat.itur.app.feature.map.ui.components.map.LocationRecencyThresholds
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Date
import javax.inject.Inject
@HiltViewModel
@Suppress("LargeClass", "LongParameterList")
class MapViewModel @Inject
constructor(
    private val activityRepository: ActivityRepository,
    participantSignalRepository: ParticipantSignalRepository,
    private val userRepository: UserRepository,
    private val locationsRepository: LocationRepository,
    private val gpxTrackRepository: GpxTrackRepository = InMemoryGpxTrackRepository(),
    private val locationClient: LocationClient,
    private val broadcastNotifier: BroadcastNotifier,
    val mapStyleConfig: MapStyleConfig,
    private val locationUpdateConfig: LocationUpdateConfig,
    backendHealthChecks: Set<@JvmSuppressWildcards BackendHealthCheck>,
    private val backendHealthCoordinator: BackendHealthRecoveryCoordinator =
        BackendHealthRecoveryCoordinator(backendHealthChecks),
    private val mapStyleRendererHealthReporter: MapStyleRendererHealthReporter =
        MapStyleRendererHealthReporter(dagger.Lazy { backendHealthCoordinator }),
) : ViewModel() {
    private val _uiState = MutableStateFlow<MapUiState>(MapUiState.Idle())
    val uiState = _uiState.asStateFlow()

    private val mutableActivityAdmissionIssue = MutableStateFlow<ActivityAdmissionIssue?>(null)
    val activityAdmissionIssue: StateFlow<ActivityAdmissionIssue?> = mutableActivityAdmissionIssue.asStateFlow()

    fun clearActivityAdmissionIssue() {
        mutableActivityAdmissionIssue.value = null
    }

    // The current user.
    private val _currentUser = MutableStateFlow<User?>(null)
    val currentUser = _currentUser.asStateFlow()

    private val _signInPresentation = MutableStateFlow<SignInFailurePresentation?>(null)
    val signInPresentation = _signInPresentation.asStateFlow()

    // The current activity.
    private val _ongoingActivityId = MutableStateFlow<IturActivityId?>(null)
    val ongoingActivityId: StateFlow<IturActivityId?> = _ongoingActivityId.asStateFlow()
    private val mutableLocationReportRecovery = MutableStateFlow<LocationReportRecovery?>(null)
    internal val locationReportRecovery = mutableLocationReportRecovery.asStateFlow()

    // The current activity's organiser ID.
    private val _organizerId = MutableStateFlow<UserId?>(null)
    val organizerId = _organizerId.asStateFlow()

    // A MapLibre feature collection representing the participants' locations.
    private val _participantLocations = MutableStateFlow<List<ParticipantLocation>>(emptyList())
    val participantLocations = _participantLocations.asStateFlow()
    val gpxTrack = gpxTrackRepository.track
    val hasGpxTrack = gpxTrack
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, gpxTrack.value != null)

    // The last know location, as collected by the location service.
    private val _lastLocation = MutableLiveData<Location?>()
    val lastLocation: LiveData<Location?> = _lastLocation

    private val _backendAvailability = MutableStateFlow(BackendAvailabilityUiState())
    val backendAvailability = _backendAvailability.asStateFlow()
    private val participantSignals = ParticipantSignalController(
        repository = participantSignalRepository,
        scope = viewModelScope,
        callbacks = ParticipantSignalCallbacks(
            currentContext = ::participantSignalContext,
            onActivityUpdated = ::updateOngoingActivity,
            onSignalSent = { locationReports.reportLatestNow() },
            onFailure = { activityId, failure ->
                Log.e("MapViewModel", "Failed to update safety signal for activity $activityId", failure)
                reportBackendFailure(failure)
            },
        ),
    )
    val participantSignalState = participantSignals.state
    val participantSignalMessage = participantSignals.message
    val participantSignalMap = participantSignals.participantMap
    val backendHealthServices = backendHealthCoordinator.services
    val backendHealthRetryCountdown = backendHealthCoordinator.retryCountdown
    private var participantLocationMonitoring: ParticipantLocationMonitoring? = null
    private var latestLocationSnapshot: List<ParticipantLocation> = emptyList()
    private var initialRestorePending = true
    private var initialRestoreRunning = false
    private val initialRestoreSettled = MutableStateFlow(false)

    // Identity changes must not race admission or another identity transition.
    private val actorTransition = Mutex()
    private val actorOperations = SupervisorJob(viewModelScope.coroutineContext[Job])
    private var identityRecoveryPending = false
    private var identityRecoveryTransitionRunning = false
    private var providerSignOutRunning = false
    private var resolvingIdentity = false
    private var identityGeneration = 0L
    private val shouldRestoreInitialSession: Boolean
        get() = initialRestorePending && !identityRecoveryPending
    private val locationReports = LocationReportController(
        LocationReportDependencies(
            locationsRepository = locationsRepository,
            locationClient = locationClient,
            locationUpdateConfig = locationUpdateConfig,
            scope = viewModelScope,
        ),
        LocationReportCallbacks(
            ongoingActivityId = { _ongoingActivityId.value },
            currentUser = { _currentUser.value },
            onLocationReceived = _lastLocation::postValue,
            writeReport = ::writeLocationReport,
        ),
    )
    internal val locationRecencyThresholds = LocationRecencyThresholds(
        staleAfterMillis = locationUpdateConfig.staleMarkerAfterMillis,
    )

    fun reportMapStyleLoadFailed() = mapStyleRendererHealthReporter.styleLoadFailed()

    fun reportMapStyleLoadSucceeded() = mapStyleRendererHealthReporter.styleLoadSucceeded()

    /** The renderer's own outcome, including while independent backend probes are pending. */
    val mapOperationAvailability = mapStyleRendererHealthReporter.availability
    internal val mapRenderGeneration = mapStyleRendererHealthReporter.renderGeneration

    /** Recreates the failed renderer in the current map screen while retaining activity state. */
    fun requestMapOperationRecovery() = mapStyleRendererHealthReporter.requestRecovery(supersedeInFlight = true)

    internal fun onRenderFailed(generation: Long) = mapStyleRendererHealthReporter.styleLoadFailed(generation)

    internal fun onRenderSucceeded(generation: Long) = mapStyleRendererHealthReporter.styleLoadSucceeded(generation)

    fun clearGpxTrack() = viewModelScope.launch {
        gpxTrackRepository.setTrack(null)
    }

    // The most recent operator broadcast (UC-ACTIVITY-007), for an in-app banner alongside
    // the system notification posted by [broadcastNotifier]. Polling itself is driven by the UI
    // (a Compose LaunchedEffect tied to the ongoing activity, see MapScreen), not by the
    // ViewModel, so it naturally stops when the screen isn't showing an ongoing activity and
    // doesn't require an unbounded viewModelScope loop that's awkward to unit test.
    private val _latestBroadcast = MutableStateFlow<Broadcast?>(null)
    val latestBroadcast: StateFlow<Broadcast?> = _latestBroadcast.asStateFlow()
    private var lastBroadcastSeen: Date? = null

    init {
        viewModelScope.launch {
            combine(
                backendHealthCoordinator.services,
                backendHealthCoordinator.retryCountdown,
                backendHealthCoordinator.checkGeneration,
            ) { services, countdown, generation ->
                BackendAvailabilityUiState(
                    failingServices = if (generation == 0L) {
                        emptyList()
                    } else {
                        services
                            .filter { it.status != BackendHealthStatus.WORKING }
                            .map { BackendService(it.id, it.name) }
                    },
                    retryCountdown = countdown,
                )
            }.collect { availability ->
                _backendAvailability.value = availability
            }
        }
        viewModelScope.launch {
            backendHealthCoordinator.checkGeneration.collect { generation ->
                if (
                    generation > 0L &&
                    shouldRestoreInitialSession &&
                    !initialRestoreRunning
                ) {
                    initialRestoreRunning = true
                    try {
                        actorTransition.withLock {
                            if (shouldRestoreInitialSession) restoreInitialState()
                        }
                        if (!initialRestorePending) initialRestoreSettled.value = true
                    } finally {
                        initialRestoreRunning = false
                    }
                }
            }
        }
        backendHealthCoordinator.checkOnce(viewModelScope)
    }

    /**
     * Restores any in-progress state after all required services are known to be healthy.
     */
    private suspend fun restoreInitialState() {
        val generation = identityGeneration
        try {
            val user = userRepository.getCurrentUser()
            if (generation != identityGeneration) return
            _currentUser.value = user
            val ongoing = findOngoingActivity(user)
            if (generation != identityGeneration) return
            _ongoingActivityId.value = ongoing?.id

            initialRestorePending = false
            // Location startup can fail while this asynchronous initial restore is still
            // resolving backend state. Do not hide its actor-facing recovery action.
            if (_uiState.value !is MapUiState.RecoverableError) {
                _uiState.value = MapUiState.Idle()
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            if (generation == identityGeneration) {
                Log.e("MapViewModel", "Backend unavailable: ${e.message}", e)
                reportBackendFailure(e, assumeAllServices = true)
                showIdentityRecovery()
            }
        }
    }

    private suspend fun resolveSession(): ResolvedSession? {
        val generation = identityGeneration
        val user = userRepository.getCurrentUser()
        currentCoroutineContext().ensureActive()
        if (generation != identityGeneration) return null
        resolvingIdentity = true
        try {
            val active = findOngoingActivity(user)
            currentCoroutineContext().ensureActive()
            return ResolvedSession(user, active).takeIf { generation == identityGeneration }
        } finally {
            resolvingIdentity = false
        }
    }

    private data class ResolvedSession(val user: User, val activity: IturActivity?)

    private suspend fun findOngoingActivity(user: User): IturActivity? {
        // Current admission writes the caller's canonical active reservation and participant
        // membership to separate documents, leaving the legacy participantIds array frozen.
        // Resolve that exact activity first; the queries below remain as compatibility fallback
        // for pre-reservation installs and legacy activity records.
        val reserved = activityRepository.getActiveActivityId(user.id)
            .dataOrNullOrThrow()
            ?.let { activityRepository.getActivity(it).dataOrNullOrThrow() }
            ?.takeIf { it.status == IturActivityStatus.ONGOING }
        return reserved
            ?: activityRepository.getActivities(ActivityFilter.OngoingByOrganizer(user.id))
                .dataOrNullOrThrow()
                ?.firstOrNull()
            ?: activityRepository.getActivities(ActivityFilter.OngoingByParticipant(user.id))
                .dataOrNullOrThrow()
                ?.firstOrNull()
    }

    private fun <T> DataResult<T>.dataOrNullOrThrow(): T? = when (this) {
        is DataResult.Success -> data
        is DataResult.Error -> throw BackendInitializationException(message)
        is DataResult.NotFound -> null
    }

    /**
     * Starts lifecycle-aware periodic monitoring. The Compose screen calls this on `ON_START`.
     */
    fun startBackendMonitoring() {
        backendHealthCoordinator.start(viewModelScope) { mapStyleRendererHealthReporter.requestRecovery() }
    }

    /**
     * Stops cadence, retries, and in-flight probes while the screen is inactive or exiting.
     */
    fun stopBackendMonitoring() {
        backendHealthCoordinator.stop()
    }

    /** Keeps participant membership and transport observation current while the map is visible. */
    fun startParticipantLocationMonitoring(
        refreshIntervalMillis: Long = PARTICIPANT_LOCATION_REFRESH_INTERVAL_MILLIS,
    ) {
        if (participantLocationMonitoring?.isActive == true) return
        participantLocationMonitoring?.cancel()
        participantLocationMonitoring = viewModelScope.launchParticipantLocationMonitoring(
            _ongoingActivityId,
            locationsRepository,
            refreshIntervalMillis,
            ParticipantLocationMonitoringCallbacks(
                onFailure = { cause ->
                    Log.e("MapViewModel", "Participant location listener failed", cause)
                    reportBackendFailure(cause)
                },
                onSnapshot = { activityId, locations ->
                    if (_ongoingActivityId.value == activityId) {
                        latestLocationSnapshot = locations
                        publishParticipantLocations(activityId)
                    }
                },
                refreshMembership = ::refreshParticipantMembership,
            ),
        )
    }

    /** Stops participant observation and membership reconciliation while the map is not visible. */
    fun stopParticipantLocationMonitoring() {
        participantLocationMonitoring?.cancel()
        participantLocationMonitoring = null
    }

    /**
     * Cancels the pending countdown and probes every service immediately.
     */
    fun retryNow() {
        requestMapOperationRecovery()
        backendHealthCoordinator.retryNow(viewModelScope)
    }

    /** Refreshes the shared registry used by both the map controls and host diagnostics. */
    suspend fun refreshBackendHealth() {
        backendHealthCoordinator.refresh()
    }

    private fun reportBackendFailure(
        cause: Throwable,
        assumeAllServices: Boolean = false,
    ): Boolean = backendHealthCoordinator.reportFailure(
        cause,
        assumeAllServices,
        fallbackScope = viewModelScope,
    )

    /**
     * The current user starts an activity, signing in first if they are anonymous.
     */
    fun startActivity(context: Context) {
        viewModelScope.launch(actorOperations) {
            val waitForIdentityRecovery = identityRecoveryTransitionRunning
            if (identityRecoveryPending && !waitForIdentityRecovery) return@launch
            initialRestoreSettled.first { it }
            if (waitForIdentityRecovery) {
                actorTransition.withLock { startActivityIfEligible(context) }
                return@launch
            }
            if (!actorTransition.tryLock()) return@launch
            try {
                startActivityIfEligible(context)
            } finally {
                actorTransition.unlock()
            }
        }
    }

    private suspend fun startActivityIfEligible(context: Context) {
        if (!canBeginActivityTransition()) return
        clearActivityAdmissionIssue()
        val previousState = _uiState.value
        _uiState.value = MapUiState.Loading
        runCatchingRecoverable { startActivityTransition(context, previousState) }
            .exceptionOrNull()
            ?.let { handleStartActivityFailure(it, previousState) }
    }

    private suspend fun startActivityTransition(context: Context, previousState: MapUiState) {
        val organizer = registeredOrganizerForStart(context, previousState) ?: return

        // MEMB-4B18/MEMB-7A05: starting a second activity while already an active member
        // of one is rejected server-side; check first so the message is specific rather
        // than a generic write failure.
        if (isAlreadyActiveElsewhere(organizer.id, targetActivityId = null)) return
        currentCoroutineContext().ensureActive()

        val result = activityRepository.createActivity(organizerId = organizer.id)
        currentCoroutineContext().ensureActive()
        when (result) {
            is DataResult.Success -> triggerOngoingState(result.data)
            is DataResult.Error -> {
                if (!isAlreadyActiveElsewhere(organizer.id, targetActivityId = null)) {
                    currentCoroutineContext().ensureActive()
                    backendHealthCoordinator.recheckNow(viewModelScope)
                    _uiState.value = MapUiState.Error(
                        result.admissionMessage("Couldn't start the activity. Try again."),
                    )
                    if (result.code == DataErrorCode.ACTIVITY_START_UNAVAILABLE) {
                        mutableActivityAdmissionIssue.value = ActivityAdmissionIssue.START_UNAVAILABLE
                    }
                }
            }
            is DataResult.NotFound -> _uiState.value = MapUiState.Error("Activity not found")
        }
    }

    private suspend fun registeredOrganizerForStart(
        context: Context,
        previousState: MapUiState,
    ): User.RegisteredUser? = (_currentUser.value as? User.RegisteredUser) ?: if (!confirmNoActiveReservation()) {
        null
    } else {
        val signedIn = performSignIn(context) { startActivity(context) }
        if (!signedIn) {
            _uiState.value = previousState
        }
        (_currentUser.value as? User.RegisteredUser)?.takeIf { signedIn && _ongoingActivityId.value == null }
    }

    private suspend fun handleStartActivityFailure(failure: Throwable, previousState: MapUiState) {
        val message = "Couldn't start the activity. Try again."
        Log.w("MapViewModel", "Start activity failed: ${failure::class.simpleName}")
        val organizerId = (_currentUser.value as? User.RegisteredUser)?.id
        if (organizerId != null && isAlreadyActiveElsewhere(organizerId, targetActivityId = null)) return
        _uiState.value = if (reportBackendFailure(failure)) previousState else MapUiState.Error(message)
    }

    /**
     * MEMB-4B18/MEMB-7A05: true (and, as a side effect, shows the "already in an activity"
     * message) if [userId] is an active member of an `ONGOING` activity other than
     * [targetActivityId] (`null` when starting a brand-new one, so any active membership blocks
     * it). Used both pre-emptively, before attempting a write the backend would reject anyway,
     * and after a write failure, to recognise that specific rejection (backend-agnostic --
     * re-checks the same repository call rather than inspecting a Firebase-specific exception
     * type) instead of showing a generic error.
     */
    private suspend fun isAlreadyActiveElsewhere(userId: UserId, targetActivityId: IturActivityId?): Boolean {
        val activeElsewhere = when (val result = activityRepository.getActiveActivityId(userId)) {
            is DataResult.Success -> result.data != null && result.data != targetActivityId
            else -> false
        }
        currentCoroutineContext().ensureActive()
        if (activeElsewhere) {
            triggerIdleState("You're already in an activity -- leave it first")
        }
        return activeElsewhere
    }

    /**
     * Explicitly signs in via Google.
     */
    fun signIn(context: Context) {
        viewModelScope.launch(actorOperations) {
            if (identityRecoveryPending) return@launch
            initialRestoreSettled.first { it }
            if (!actorTransition.tryLock()) return@launch
            try {
                val failure = runCatchingRecoverable {
                    if (!canBeginIdleTransition()) return@runCatchingRecoverable
                    val previousState = _uiState.value
                    _uiState.value = MapUiState.Loading
                    if (!confirmNoActiveReservation()) return@runCatchingRecoverable
                    if (!performSignIn(context) { signIn(context) }) _uiState.value = previousState
                }.exceptionOrNull()
                if (failure != null) {
                    Log.e("MapViewModel", "Could not restore the signed-in session", failure)
                    reportBackendFailure(failure)
                    showIdentityRecovery()
                }
            } finally {
                actorTransition.unlock()
            }
        }
    }

    private suspend fun performSignIn(
        context: Context,
        retry: () -> Unit,
    ): Boolean {
        val result = userRepository.signIn(context)
        currentCoroutineContext().ensureActive()
        return applySignInResult(result, retry)
    }

    private suspend fun applySignInResult(result: SignInResult, retry: () -> Unit): Boolean = when (result) {
        is SignInResult.Success -> {
            if (_currentUser.value?.id != result.user.id) {
                identityGeneration++
                clearActivityAdmissionIssue()
            }
            _currentUser.value = result.user
            _signInPresentation.value = null
            val active = findOngoingActivity(result.user)
            currentCoroutineContext().ensureActive()
            if (active == null) triggerIdleState() else triggerOngoingState(active)
            true
        }

        SignInResult.Cancelled -> {
            _signInPresentation.value = null
            false
        }

        is SignInResult.Failure -> {
            _signInPresentation.value = SignInFailurePresentation(
                reason = result.reason,
                onRetry = {
                    _signInPresentation.value = null
                    retry()
                },
                onDismiss = { _signInPresentation.value = null },
            )
            false
        }
    }

    /**
     * Signs out the current user, returning to an anonymous session.
     */
    fun signOut() {
        viewModelScope.launch(actorOperations) {
            if (identityRecoveryPending) return@launch
            initialRestoreSettled.first { it }
            if (!actorTransition.tryLock()) return@launch
            try {
                val failure = runCatchingRecoverable {
                    signOutTransition()
                }.exceptionOrNull()
                if (failure != null) {
                    clearLocalIdentity(currentCoroutineContext().job).joinAll()
                    Log.e("MapViewModel", "Sign-out failed", failure)
                    reportBackendFailure(failure)
                    showIdentityRecovery()
                }
            } finally {
                actorTransition.unlock()
            }
        }
    }

    private suspend fun signOutTransition() {
        if (!canBeginIdleTransition()) return
        _uiState.value = MapUiState.Loading
        val reservation = runCatchingRecoverable {
            activityRepository.getActiveActivityId(requireNotNull(_currentUser.value).id)
        }.getOrElse { failure ->
            Log.w("MapViewModel", "Could not check activity before sign-out", failure)
            DataResult.Error("Activity status unavailable")
        }
        currentCoroutineContext().ensureActive()
        if (reservation is DataResult.Success && reservation.data != null) {
            restoreReservedActivity(requireNotNull(reservation.data))
            return
        }
        val remoteStatusUnknown = reservation !is DataResult.Success
        runCatchingRecoverable { locationReports.invalidateAndJoin() }
            .onFailure { Log.w("MapViewModel", "Local location cleanup failed during sign-out", it) }
        providerSignOutRunning = true
        try {
            userRepository.signOut()
        } finally {
            providerSignOutRunning = false
        }
        clearLocalIdentity(currentCoroutineContext().job).joinAll()
        restoreIdentity()
        if (remoteStatusUnknown && _ongoingActivityId.value == null) {
            _uiState.value = MapUiState.Error("Signed out, but your previous activity could not be checked.")
        }
    }

    private fun canBeginIdleTransition(): Boolean = !initialRestorePending &&
        _currentUser.value != null &&
        _ongoingActivityId.value == null &&
        (_uiState.value is MapUiState.Idle || _uiState.value is MapUiState.Error)

    private fun canBeginActivityTransition(): Boolean = !initialRestorePending &&
        _currentUser.value != null &&
        (_uiState.value is MapUiState.Idle || _uiState.value is MapUiState.Error)

    private suspend fun confirmNoActiveReservation(): Boolean {
        val user = requireNotNull(_currentUser.value)
        val reservation = activityRepository.getActiveActivityId(user.id)
        currentCoroutineContext().ensureActive()
        return when (reservation) {
            is DataResult.Success -> if (reservation.data == null) {
                true
            } else {
                restoreReservedActivity(requireNotNull(reservation.data))
                false
            }
            is DataResult.Error, is DataResult.NotFound -> {
                _uiState.value = MapUiState.Error("Couldn't check your current activity. Try again.")
                false
            }
        }
    }

    private suspend fun restoreReservedActivity(activityId: IturActivityId) {
        val result = activityRepository.getActivity(activityId)
        currentCoroutineContext().ensureActive()
        when (result) {
            is DataResult.Success -> triggerOngoingState(result.data)
            is DataResult.Error, is DataResult.NotFound ->
                _uiState.value = MapUiState.Error("Couldn't restore your current activity. Try again.")
        }
    }

    /** Call on the main thread when the authentication provider loses the current session. */
    fun onExternalIdentityLoss() {
        val hasIdentity = _currentUser.value != null || resolvingIdentity
        if (!hasIdentity || providerSignOutRunning) return
        val invalidatedWork = clearLocalIdentity()
        identityRecoveryTransitionRunning = true
        viewModelScope.launch {
            try {
                invalidatedWork.joinAll()
                actorTransition.withLock { restoreIdentityOrOfferRetry() }
            } finally {
                identityRecoveryTransitionRunning = false
            }
        }
    }

    private fun clearLocalIdentity(exempt: Job? = null): List<Job> {
        identityRecoveryPending = true
        resolvingIdentity = false
        identityGeneration++
        initialRestorePending = true
        initialRestoreSettled.value = false
        clearActivityAdmissionIssue()
        _currentUser.value = null
        _signInPresentation.value = null
        val operations = actorOperations.children.filter { it !== exempt }.toList()
        operations.forEach { it.cancel() }
        val writers = locationReports.cancelPending()
        triggerIdleState()
        _uiState.value = MapUiState.Loading
        return operations + writers
    }

    private suspend fun restoreIdentity() {
        val generation = identityGeneration
        val (user, active) = resolveSession() ?: return
        _currentUser.value = user
        if (active == null) triggerIdleState() else triggerOngoingState(active)
        if (generation != identityGeneration) return
        identityRecoveryPending = false
        initialRestorePending = false
        initialRestoreSettled.value = true
    }

    private suspend fun restoreIdentityOrOfferRetry() {
        val generation = identityGeneration
        runCatchingRecoverable { restoreIdentity() }.onFailure {
            if (generation == identityGeneration) {
                clearLocalIdentity().joinAll()
                reportBackendFailure(it)
                showIdentityRecovery()
            }
        }
    }

    private fun showIdentityRecovery() {
        initialRestorePending = true
        initialRestoreSettled.value = false
        _uiState.value = MapUiState.RecoverableError(
            message = "Couldn't restore your session. Try again.",
            onRetry = {
                viewModelScope.launch {
                    if (!actorTransition.tryLock()) return@launch
                    try {
                        if (initialRestorePending) restoreIdentityOrOfferRetry()
                    } finally {
                        actorTransition.unlock()
                    }
                }
            },
            onCancel = {},
            isIdentityRecovery = true,
        )
    }

    private suspend inline fun <T> runCatchingRecoverable(
        crossinline block: suspend () -> T,
    ): Result<T> = runCatching { block() }.onFailure { failure ->
        if (failure is CancellationException || failure !is Exception) throw failure
        currentCoroutineContext().ensureActive()
    }

    /**
     * The current user joins an ongoing activity.
     *
     * [context] remains in this published API for source and binary compatibility; location
     * acquisition is now owned exclusively by the screen lifecycle.
     */
    @Suppress("UnusedParameter")
    fun joinActivity(activityId: IturActivityId, context: Context) {
        viewModelScope.launch(actorOperations) {
            if (identityRecoveryPending) return@launch
            initialRestoreSettled.first { it }
            if (!actorTransition.tryLock()) return@launch
            if (!canBeginActivityTransition()) {
                actorTransition.unlock()
                return@launch
            }
            val previousState = _uiState.value
            _uiState.value = MapUiState.Loading
            try {
                val user = requireNotNull(currentUser.value)

                // MEMB-4B18/MEMB-7A05: joining a second, different ONGOING activity is rejected
                // server-side; check first for a specific message. Already being a member of
                // *this* activity is not a conflict.
                if (isAlreadyActiveElsewhere(user.id, targetActivityId = activityId)) return@launch

                // Join the activity.
                val result = activityRepository.addParticipant(activityId, user.id)
                currentCoroutineContext().ensureActive()
                // Change the UI state.
                when (result) {
                    is DataResult.Success -> triggerOngoingState(result.data)
                    is DataResult.Error -> {
                        if (!isAlreadyActiveElsewhere(user.id, targetActivityId = activityId)) {
                            backendHealthCoordinator.recheckNow(viewModelScope)
                            _uiState.value = MapUiState.Error(
                                result.admissionMessage("Couldn't join the activity. Try again."),
                            )
                        }
                    }
                    is DataResult.NotFound -> _uiState.value = MapUiState.Error("Activity not found")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val message = "Failed to join activity $activityId"
                Log.e("MapViewModel", message, e)
                val userId = _currentUser.value?.id
                if (userId != null && isAlreadyActiveElsewhere(userId, targetActivityId = activityId)) {
                    return@launch
                }
                _uiState.value = if (reportBackendFailure(e)) {
                    previousState
                } else {
                    MapUiState.Error(message)
                }
            } finally {
                actorTransition.unlock()
            }
        }
    }

    /**
     * Stop participating in the current activity.
     */
    fun leaveActivity() {
        viewModelScope.launch(actorOperations) {
            if (identityRecoveryPending) return@launch
            // If there is an ongoing activity...
            _ongoingActivityId.value?.let { activityId ->
                val previousState = _uiState.value
                try {
                    mutableLocationReportRecovery.value = null
                    locationReports.invalidateAndJoin()
                    currentUser.value?.let {
                        if (_organizerId.value == it.id) {
                            // If it's the organiser, finish the activity for everyone and clean
                            // up every participant's location data.
                            // CAUTION: it needs to happen before removing the participant,
                            // thus revoking write access.
                            locationsRepository.removeForActivity(activityId)
                            currentCoroutineContext().ensureActive()
                            requireSuccessfulBackendWrite(
                                activityRepository.updateActivityStatus(
                                    activityId,
                                    IturActivityStatus.FINISHED,
                                ),
                            )
                        } else {
                            // Otherwise, only clean up this participant's own location data.
                            // CAUTION: it needs to happen before removing the participant,
                            // thus revoking write access.
                            locationsRepository.removeForParticipant(it.id, activityId)
                        }
                        currentCoroutineContext().ensureActive()
                        // Remove the participants from the activity.
                        requireSuccessfulBackendWrite(
                            activityRepository.removeParticipant(activityId, it.id),
                        )
                        currentCoroutineContext().ensureActive()
                    }

                    // Set the next state.
                    triggerIdleState("You are no longer participating in an activity")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    val message = "Failed to leave activity $activityId"
                    Log.e("MapViewModel", message, e)
                    reportBackendFailure(e)
                    _uiState.value = MapUiState.RecoverableError(
                        message = message,
                        onRetry = ::leaveActivity,
                        onCancel = { _uiState.value = previousState },
                    )
                }
            }
        }
    }

    fun triggerIdleState(message: String? = null) {
        locationReports.invalidate()
        mutableLocationReportRecovery.value = null
        _ongoingActivityId.value = null
        _organizerId.value = null
        latestLocationSnapshot = emptyList()
        _participantLocations.value = emptyList()
        participantSignals.clear()
        _uiState.value = MapUiState.Idle(message)
        lastBroadcastSeen = null
        _latestBroadcast.value = null
    }

    private fun requireSuccessfulBackendWrite(result: DataResult<*>) {
        when (result) {
            is DataResult.Success -> Unit
            is DataResult.Error -> throw BackendOperationException(result.message)
            is DataResult.NotFound -> throw BackendOperationException(
                "Backend record ${result.id} was not found",
            )
        }
    }

    suspend fun triggerOngoingState(activityId: IturActivityId, context: Context) {
        if (identityRecoveryPending) return
        val generation = identityGeneration
        val result = activityRepository.getActivity(activityId)
        if (generation != identityGeneration) return
        when (result) {
            is DataResult.Success ->
                triggerOngoingState(activity = result.data)

            is DataResult.NotFound -> {
                Log.e(
                    "MapViewModel",
                    "Could not trigger the ongoing state, activity ${result.id} not found",
                )
                _uiState.value = MapUiState.RecoverableError(
                    message = "The ongoing activity could not be resumed.",
                    onRetry = { viewModelScope.launch { triggerOngoingState(activityId, context) } },
                    onCancel = { triggerIdleState() },
                )
            }

            is DataResult.Error -> {
                Log.e("MapViewModel", "Could not trigger the ongoing state: ${result.message}")
                backendHealthCoordinator.recheckNow(viewModelScope)
                _uiState.value = MapUiState.RecoverableError(
                    message = "The ongoing activity could not be resumed.",
                    onRetry = { viewModelScope.launch { triggerOngoingState(activityId, context) } },
                    onCancel = { triggerIdleState() },
                )
            }
        }
    }

    private suspend fun triggerOngoingState(activity: IturActivity) {
        val generation = identityGeneration
        currentCoroutineContext().ensureActive()
        val activityChanged = _ongoingActivityId.value != activity.id
        if (activityChanged) {
            locationReports.invalidate()
            mutableLocationReportRecovery.value = null
        }
        // Keep a record of activity's organiser ID.
        _organizerId.value = activity.organizerId
        // Select the joined activity as the current one.
        _ongoingActivityId.value = activity.id
        val locations = reconcileCurrentLocations(activity, generation) ?: return
        latestLocationSnapshot = locations
        participantSignals.restore(activity, currentUser.value?.id)
        // Show the ongoing activity state.
        _participantLocations.value = locations
        val organizer = runCatchingRecoverable {
            userRepository.getAll(listOf(activity.organizerId))
                .firstOrNull() ?: AnonymousUser(activity.organizerId)
        }.getOrElse { failure ->
            // User profiles are not required to restore the activity. In particular, a
            // participant can read their activity without being allowed to read the organizer's
            // private profile; preserve the backend-derived ongoing state with an ID-only label.
            Log.w("MapViewModel", "Organizer profile unavailable; using its activity ID", failure)
            AnonymousUser(activity.organizerId)
        }
        if (generation != identityGeneration) return
        _uiState.value = Ongoing(
            activity = activity,
            organizer = organizer,
            participantIds = activity.participantIds,
            locations = locations,
        )
        // Reset broadcast tracking for the new activity; the UI drives the actual polling
        // (see pollBroadcastsOnce and MapScreen's LaunchedEffect).
        lastBroadcastSeen = null
        _latestBroadcast.value = null

        Log.d(
            "MapViewModel",
            "User ${currentUser.value} joined activity ${activity.id}",
        )
        if (activityChanged) locationReports.reportLatestNow(resetMovement = true)
    }

    private suspend fun reconcileCurrentLocations(
        activity: IturActivity,
        generation: Long,
    ): List<ParticipantLocation>? {
        locationsRepository.reconcileObservation(activity.locationObservationScope())
        if (generation != identityGeneration) return null
        val locations = activity.activeLocations(locationsRepository.getForActivity(activity.id))
        return locations.takeIf { generation == identityGeneration }
    }

    /**
     * One polling tick for operator broadcasts on the current ongoing activity (UC-ACTIVITY-007):
     * notifies (system notification plus in-app banner via [latestBroadcast]) for each broadcast
     * not yet seen. No-ops if there is no ongoing activity. Call this repeatedly at an interval
     * from the UI while an activity is ongoing -- polling, not a real-time listener, to match this
     * app's existing backend-access pattern (see e.g. [initialize], which also polls rather than
     * subscribing).
     */
    suspend fun pollBroadcastsOnce() {
        val activityId = _ongoingActivityId.value ?: return
        val generation = identityGeneration
        try {
            val broadcasts = activityRepository.getBroadcastsSince(activityId, lastBroadcastSeen)
            if (generation == identityGeneration) {
                broadcasts.forEach { broadcast ->
                    broadcastNotifier.notify(broadcast)
                    _latestBroadcast.value = broadcast
                    lastBroadcastSeen = broadcast.sentOn
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation == identityGeneration) {
                Log.e("MapViewModel", "Failed to poll broadcasts for $activityId", e)
                reportBackendFailure(e)
            }
        }
    }

    private suspend fun refreshParticipantMembership() {
        val activityId = _ongoingActivityId.value ?: return
        val generation = identityGeneration
        val signalVersion = participantSignals.mutationVersion
        try {
            val activity = activityRepository.getActivity(activityId).dataOrNullOrThrow() ?: return
            if (generation == identityGeneration) {
                locationsRepository.reconcileObservation(activity.locationObservationScope())
                if (generation == identityGeneration && _ongoingActivityId.value == activityId) {
                    publishRefreshedMembership(activity, signalVersion)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation == identityGeneration) {
                Log.e("MapViewModel", "Failed to refresh participant locations for $activityId", e)
                reportBackendFailure(e)
            }
        }
    }

    private fun publishRefreshedMembership(activity: IturActivity, signalVersion: Long) {
        val locations = activity.activeLocations(latestLocationSnapshot)
        _participantLocations.value = locations
        val freshActivity = participantSignals.refresh(activity, currentUser.value?.id, signalVersion)
        val current = _uiState.value as? Ongoing
        if (current?.activity?.id == activity.id) {
            _organizerId.value = activity.organizerId
            _uiState.value = current.copy(
                activity = freshActivity,
                participantIds = activity.participantIds,
                locations = locations,
            )
        }
    }

    private fun publishParticipantLocations(activityId: IturActivityId) {
        val current = _uiState.value as? Ongoing ?: return
        if (current.activity.id != activityId) return
        val locations = current.activity.activeLocations(latestLocationSnapshot)
        _participantLocations.value = locations
        _uiState.value = current.copy(locations = locations)
    }

    private fun handleLocationUpdateFailure(
        cause: Exception,
        report: QueuedLocationReport,
    ) {
        Log.e(
            "MapViewModel",
            "Failed to update the location of user ${report.userId.value} in activity ${report.activityId.value}",
            cause,
        )
        reportBackendFailure(cause)
        mutableLocationReportRecovery.value = LocationReportRecovery(
            report = report,
            onRetry = {
                locationReports.enqueue(
                    report.copy(measurement = locationsRepository.newReportMeasurement()),
                )
            },
        )
    }

    private suspend fun writeLocationReport(report: QueuedLocationReport) {
        val failure = try {
            locationsRepository.updateForParticipant(
                report.userId,
                report.activityId,
                report.location,
                report.measurement,
            )
            null
        } catch (e: CancellationException) {
            report.measurement.complete(LocationReportOutcome.CANCELLED)
            throw e
        } catch (e: Exception) {
            e
        }
        val outcome = try {
            publishLocationWriteOutcome(report, failure)
        } catch (cancellation: CancellationException) {
            report.measurement.complete(LocationReportOutcome.CANCELLED)
            throw cancellation
        }
        report.measurement.complete(outcome)
    }

    private suspend fun publishLocationWriteOutcome(
        report: QueuedLocationReport,
        failure: Exception?,
    ): LocationReportOutcome = withContext(Dispatchers.Main.immediate) {
        currentCoroutineContext().ensureActive()
        if (_currentUser.value?.id != report.userId || _ongoingActivityId.value != report.activityId) {
            return@withContext LocationReportOutcome.CANCELLED
        }
        if (failure != null) {
            handleLocationUpdateFailure(failure, report)
            return@withContext LocationReportOutcome.FAILED
        }
        val failed = mutableLocationReportRecovery.value?.report
        if (failed != null && failed.generation == report.generation && failed.sequence <= report.sequence) {
            mutableLocationReportRecovery.value = null
        }
        LocationReportOutcome.SUCCESS
    }

    private fun startLocationReports() {
        val previousState = _uiState.value
        try {
            locationReports.start()
        } catch (e: Exception) {
            Log.e("MapScreen", "Location provider is unavailable", e)
            _uiState.value = MapUiState.RecoverableError(
                message = "Location provider is unavailable.",
                onRetry = ::startLocationReports,
                onCancel = { _uiState.value = previousState },
            )
        }
    }

    /**
     * Changes the current participant's safety signal. Absence is the canonical okay state;
     * the backend remains authoritative for membership and terminal-state checks.
     */
    fun setParticipantSignal(signal: ParticipantSignal?) {
        participantSignals.update(signal)
    }

    fun acknowledgeParticipantSignalMessage() {
        participantSignals.acknowledgeMessage()
    }

    private fun participantSignalContext(): ParticipantSignalContext? {
        val activityId = _ongoingActivityId.value
        val userId = currentUser.value?.id
        val ongoing = _uiState.value as? Ongoing
        return if (activityId != null && userId != null && ongoing?.activity?.id == activityId) {
            ParticipantSignalContext(
                activityId = activityId,
                userId = userId,
                isOrganizer = ongoing.organizer.id == userId,
            )
        } else {
            null
        }
    }

    /** Compatibility entry point for callers that only expose the historic hail action. */
    fun requestAttention() = setParticipantSignal(ParticipantSignal.NEEDS_HELP)

    private fun updateOngoingActivity(activity: IturActivity) {
        val current = _uiState.value as? Ongoing ?: return
        if (current.activity.id != activity.id) return
        _organizerId.value = activity.organizerId
        _uiState.value = current.copy(
            activity = activity,
            participantIds = activity.participantIds,
        )
    }

    /**
     * Starts collecting the device's location.
     */
    fun startLocationUpdates(context: Context) {
        if (locationReports.isActive) return
        Log.d("MapScreen", "Checking location permissions")
        if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED &&
            !locationReports.isActive
        ) {
            startLocationReports()
        } else {
            Log.d("MapScreen", "No location permission...")
        }
    }

    /**
     * Stops collecting the device's location.
     */
    fun stopLocationUpdates() {
        locationReports.stop()
        mutableLocationReportRecovery.value = null
    }

    override fun onCleared() {
        locationReports.invalidate()
        super.onCleared()
    }

    /** Applies a runtime permission change without recreating the map or activity shell. */
    fun onLocationPermissionChanged(granted: Boolean) {
        if (granted && _ongoingActivityId.value != null) {
            startLocationReports()
        } else if (!granted) {
            stopLocationUpdates()
        }
    }
}

private fun IturActivity.activeLocations(
    locations: List<ParticipantLocation>,
): List<ParticipantLocation> {
    val activeUserIds = participantIds.toSet() + organizerId
    return locations.filter { it.userId in activeUserIds }
}

private fun IturActivity.locationObservationScope() = LocationObservationScope(
    activityId = id,
    organizerId = organizerId,
    participantIds = participantIds,
)

sealed interface MapUiState {
    data object Loading : MapUiState

    data class Idle(
        val message: String? = null,
    ) : MapUiState

    data class Ongoing(
        val activity: IturActivity,
        val organizer: User,
        val participantIds: List<UserId>,
        val locations: List<ParticipantLocation>,
    ) : MapUiState

    data class Error(
        val message: String,
    ) : MapUiState

    class RecoverableError internal constructor(
        val message: String,
        val onRetry: () -> Unit,
        val onCancel: () -> Unit,
        internal val isIdentityRecovery: Boolean,
    ) : MapUiState {
        constructor(message: String, onRetry: () -> Unit, onCancel: () -> Unit) :
            this(message, onRetry, onCancel, isIdentityRecovery = false)
    }
}

private fun DataResult.Error.admissionMessage(fallback: String): String = code?.activityMessage ?: fallback

class SignInFailurePresentation(
    val reason: SignInFailureReason,
    val onRetry: () -> Unit,
    val onDismiss: () -> Unit,
) {
    val message: String
        get() = when (reason) {
            SignInFailureReason.NO_ACCOUNT ->
                "No Google account is available. Add an account and try again."
            SignInFailureReason.NOT_CONFIGURED ->
                "Sign-in isn't configured for this app."
            SignInFailureReason.SERVICE_UNAVAILABLE ->
                "Sign-in is temporarily unavailable. Check your connection and try again."
            SignInFailureReason.UNEXPECTED ->
                "Sign-in couldn't be completed. Try again."
        }

    val retryable: Boolean
        get() = reason != SignInFailureReason.NOT_CONFIGURED
}

internal data class LocationReportRecovery(
    val report: QueuedLocationReport,
    val onRetry: () -> Unit,
)

data class BackendAvailabilityUiState(
    val failingServices: List<BackendService> = emptyList(),
    val retryCountdown: Int? = null,
)

private class BackendInitializationException(message: String) : Exception(message)
private class BackendOperationException(message: String) : Exception(message)

private data class ParticipantLocationMonitoringCallbacks(
    val onFailure: (Throwable) -> Unit,
    val onSnapshot: (IturActivityId, List<ParticipantLocation>) -> Unit,
    val refreshMembership: suspend () -> Unit,
)

private data class ParticipantLocationMonitoring(
    val cadence: Job,
    val observation: Job,
) {
    val isActive: Boolean
        get() = cadence.isActive && observation.isActive

    fun cancel() {
        cadence.cancel()
        observation.cancel()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun CoroutineScope.launchParticipantLocationMonitoring(
    activityIds: Flow<IturActivityId?>,
    locationsRepository: LocationRepository,
    refreshIntervalMillis: Long,
    callbacks: ParticipantLocationMonitoringCallbacks,
): ParticipantLocationMonitoring {
    val observation = launch {
        activityIds.flatMapLatest { activityId ->
            if (activityId == null) {
                emptyFlow()
            } else {
                locationsRepository.observeForActivity(activityId)
                    .map { activityId to it }
                    .retryWhen { cause, _ ->
                        if (cause is CancellationException) throw cause
                        callbacks.onFailure(cause)
                        delay(refreshIntervalMillis)
                        true
                    }
            }
        }.collect { (activityId, locations) -> callbacks.onSnapshot(activityId, locations) }
    }
    val cadence = launch {
        while (true) {
            delay(refreshIntervalMillis)
            callbacks.refreshMembership()
        }
    }
    return ParticipantLocationMonitoring(cadence, observation)
}

private const val PARTICIPANT_LOCATION_REFRESH_INTERVAL_MILLIS = 15_000L
