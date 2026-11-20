/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cat.itur.app.core.domain.model.User
import cat.itur.app.feature.map.R
import cat.itur.app.feature.map.ui.components.map.ErrorState
import cat.itur.app.feature.map.ui.components.map.IdleState
import cat.itur.app.feature.map.ui.components.map.MapLibreView
import cat.itur.app.feature.map.ui.components.map.MapLibreViewCallbacks
import cat.itur.app.feature.map.ui.components.map.MapLibreViewInput
import cat.itur.app.feature.map.ui.components.map.NoMapView
import cat.itur.app.feature.map.ui.components.map.OngoingState
import cat.itur.app.feature.map.ui.components.map.OngoingStateActions
import cat.itur.app.feature.map.ui.components.map.ParticipantSignalStatus

@Composable
internal fun MapScaffold(
    viewModel: MapViewModel,
    environment: MapEnvironment,
    presentation: MapPresentation,
    interaction: MapInteractionState,
    snackbarHostState: SnackbarHostState,
) {
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(
                snackbarHostState,
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
            ) { data -> Snackbar(snackbarData = data) }
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            MapContent(viewModel, environment, presentation, interaction)
        }
    }
}

@Composable
private fun MapContent(
    viewModel: MapViewModel,
    environment: MapEnvironment,
    presentation: MapPresentation,
    interaction: MapInteractionState,
) {
    when {
        !environment.openGlEsSupport.isSupported && !environment.isInspection ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                ErrorState(
                    guidance = "This device does not provide the graphics support required by the map.",
                    message = "OpenGL ES 3.0 or newer is required; this device reports " +
                        "${environment.openGlEsSupport.reportedVersion}.",
                    modifier = environment.modifier,
                )
            }
        else -> MapReadyContent(viewModel, environment, presentation, interaction)
    }
}

@Composable
private fun MapReadyContent(
    viewModel: MapViewModel,
    environment: MapEnvironment,
    presentation: MapPresentation,
    interaction: MapInteractionState,
) {
    val mapSurfaceModifier = environment.modifier
        .fillMaxSize()
        .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
        .onGloballyPositioned { interaction.mapBounds = it.boundsInRoot() }
        .testTag("map_surface")

    if (environment.isInspection) {
        NoMapView(modifier = mapSurfaceModifier)
    } else {
        MapLibreView(
            input = MapLibreViewInput(
                styleUrl = viewModel.mapStyleConfig.styleUrl,
                isActivityOngoing = presentation.ongoingActivityId != null,
                activityId = presentation.ongoingActivityId,
                locationPermissionGranted = interaction.locationPermissionGranted,
                organizerId = presentation.organizerId,
                currentUserId = presentation.currentUser?.id,
                currentLocation = presentation.lastLocation,
                participantLocations = presentation.participantLocations,
                participantSignals = presentation.participantSignals,
                gpxTrack = presentation.gpxTrack,
                isDirectionOfTravel = presentation.ongoingActivityId != null &&
                    interaction.isDirectionOfTravel,
            ),
            modifier = mapSurfaceModifier,
            callbacks = MapLibreViewCallbacks(
                onMapReady = { interaction.mapLibreMap = it },
                onViewportHeightChanged = { interaction.mapViewportHeightPixels = it },
                onManualZoomChanged = interaction::stopCameraTrackingForManualZoom,
                onStyleLoadFailed = viewModel::reportMapStyleLoadFailed,
                onStyleLoadSucceeded = viewModel::reportMapStyleLoadSucceeded,
            ),
        )
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        MapStateControls(viewModel, environment, presentation, interaction)
        if (interaction.locationPermissionGranted) {
            LocationReportNotice(
                viewModel = viewModel,
                presentation = presentation,
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 80.dp, vertical = 16.dp),
            )
        } else {
            LocationPermissionNotice {
                interaction.locationPermissionRequests++
            }
        }
    }
}

@Composable
private fun LocationPermissionNotice(onEnableLocation: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 72.dp, vertical = 16.dp)
            .testTag("location_permission_notice"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Location access is off; self-location sharing is disabled.",
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            TextButton(
                onClick = onEnableLocation,
                modifier = Modifier.testTag("enable_location_button"),
            ) {
                Text("Enable location")
            }
        }
    }
}

@Composable
private fun MapStateControls(
    viewModel: MapViewModel,
    environment: MapEnvironment,
    presentation: MapPresentation,
    interaction: MapInteractionState,
) {
    when {
        presentation.currentUser == null -> MapPreparationIndicator(
            label = stringResource(R.string.feature_map_preparing_map),
            modifier = environment.modifier.testTag("map_state_loading"),
        )
        presentation.uiState is MapUiState.Loading ->
            MapPreparationIndicator(
                label = stringResource(R.string.feature_map_preparing_activity),
                modifier = environment.modifier.testTag("map_state_loading"),
            )
        presentation.uiState is MapUiState.Ongoing ->
            OngoingControls(
                viewModel,
                presentation,
                interaction,
                environment,
                "map_state_ongoing",
            )
        presentation.uiState is MapUiState.Error ->
            IdleControls(viewModel, presentation, interaction, environment, "map_state_error")
        presentation.uiState is MapUiState.RecoverableError ->
            IdleControls(
                viewModel,
                presentation,
                interaction,
                environment,
                "map_state_recoverable_error",
            )
        else -> IdleControls(viewModel, presentation, interaction, environment, "map_state_idle")
    }
}

@Composable
private fun MapPreparationIndicator(
    label: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
    ) {
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .testTag("map_preparation_container"),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = MaterialTheme.shapes.medium,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
            ) {
                Text(
                    text = label,
                    modifier = Modifier.testTag("map_preparation_status"),
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("map_preparation_progress"),
                )
            }
        }
    }
}

@Composable
private fun IdleControls(
    viewModel: MapViewModel,
    presentation: MapPresentation,
    interaction: MapInteractionState,
    environment: MapEnvironment,
    stateTag: String,
) {
    IdleState(
        onStartRequested = { viewModel.startActivity(environment.context) },
        onSignInRequested = { viewModel.signIn(environment.context) },
        onSignOutRequested = viewModel::signOut,
        onQRRequested = { interaction.showQrScanSheet = true },
        onHelpRequested = { interaction.showHelp = true },
        modifier = environment.modifier.testTag(stateTag),
        isSignedIn = presentation.currentUser is User.RegisteredUser,
        authenticationActionsEnabled = presentation.authenticationActionsEnabled,
        activityActionsEnabled = presentation.activityActionsEnabled,
    )
}

@Composable
private fun OngoingControls(
    viewModel: MapViewModel,
    presentation: MapPresentation,
    interaction: MapInteractionState,
    environment: MapEnvironment,
    stateTag: String,
) {
    val ongoingUiState = presentation.uiState as MapUiState.Ongoing
    val isOrganizer = ongoingUiState.organizer.id == presentation.currentUser?.id
    val participantNames = presentation.participantLocations.associate { it.userId to it.userName }
    val visibleParticipantSignals = ongoingUiState.participantIds.mapIndexedNotNull { index, userId ->
        presentation.participantSignals[userId]?.let { signal ->
            ParticipantSignalStatus(
                participantName = participantNames[userId] ?: "Participant ${index + 1}",
                signal = signal,
            )
        }
    }
    OngoingState(
        actions = OngoingStateActions(
            onStopRequested = {
                if (isOrganizer) {
                    interaction.requestStopActivityConfirmation()
                } else {
                    interaction.isDirectionOfTravel = false
                    interaction.stopCameraTracking()
                    viewModel.leaveActivity()
                }
            },
            onQrRequested = { interaction.showQrDisplaySheet = true },
            onTrackUserRequested = { toggleUserTracking(presentation, interaction) },
            onTrackGroupRequested = { toggleGroupTracking(presentation, interaction) },
            onOrientationToggleRequested = {
                interaction.isDirectionOfTravel = !interaction.isDirectionOfTravel
                interaction.hasManualZoomOverride = false
                centerOnUser(presentation, interaction)
            },
            onParticipantSignalRequested = viewModel::setParticipantSignal,
            onHelpRequested = { interaction.showHelp = true },
        ),
        presentation = OngoingState(
            isOrganizer = isOrganizer,
            selfSignal = presentation.participantSignalState.confirmed,
            participantSignals = visibleParticipantSignals,
            participantSignalUpdateInFlight = presentation.participantSignalState.inFlight != null,
            selfLocationAvailable = interaction.locationPermissionGranted,
            activityActionsEnabled = presentation.activityActionsEnabled,
            isDirectionOfTravel = interaction.isDirectionOfTravel,
            isUserTracking = interaction.cameraTrackingMode == CameraTrackingMode.USER,
            isGroupTracking = interaction.cameraTrackingMode == CameraTrackingMode.GROUP,
        ),
        modifier = environment.modifier.testTag(stateTag),
        onLeftControlBoundsChanged = { interaction.leftControlBounds = it },
        onRightControlBoundsChanged = { interaction.rightControlBounds = it },
    )
}

private fun toggleUserTracking(presentation: MapPresentation, interaction: MapInteractionState) {
    if (presentation.lastLocation == null) {
        interaction.localMessage = "Your location is not available yet."
        return
    }
    Log.d("MapScreen", "Toggled continuous user tracking")
    interaction.toggleCameraTracking(CameraTrackingMode.USER)
}

private fun centerOnUser(presentation: MapPresentation, interaction: MapInteractionState) {
    interaction.mapLibreMap?.let { map ->
        presentation.lastLocation?.let { location ->
            zoomOnUser(
                map = map,
                location = location,
                recentLocations = interaction.recentLocations,
                viewportHeightPixels = interaction.mapViewportHeightPixels,
                isDirectionOfTravel = interaction.isDirectionOfTravel,
            )
        }
    }
}

private fun toggleGroupTracking(presentation: MapPresentation, interaction: MapInteractionState) {
    Log.d("MapScreen", "Toggled continuous group tracking")
    if (interaction.cameraTrackingMode == CameraTrackingMode.GROUP) {
        interaction.toggleCameraTracking(CameraTrackingMode.GROUP)
        return
    }
    if (presentation.participantLocations.isEmpty()) {
        interaction.localMessage = "No group locations are available yet."
        return
    }
    interaction.toggleCameraTracking(CameraTrackingMode.GROUP)
}
