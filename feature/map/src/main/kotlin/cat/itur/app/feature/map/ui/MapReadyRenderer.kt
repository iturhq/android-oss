/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import cat.itur.app.feature.map.ui.components.map.LocalLocationRecencyThresholds
import cat.itur.app.feature.map.ui.components.map.MapLibreView
import cat.itur.app.feature.map.ui.components.map.MapLibreViewCallbacks
import cat.itur.app.feature.map.ui.components.map.MapLibreViewInput

@Composable
internal fun ReadyMapRenderer(
    viewModel: MapViewModel,
    presentation: MapPresentation,
    interaction: MapInteractionState,
    modifier: Modifier,
) {
    val generation = viewModel.mapRenderGeneration.collectAsState().value
    key(generation) {
        val active = remember(interaction) { mutableStateOf(true) }
        fun isCurrent() = active.value && generation == viewModel.mapRenderGeneration.value
        DisposableEffect(interaction) {
            onDispose {
                active.value = false
                interaction.mapLibreMap = null
            }
        }
        CompositionLocalProvider(LocalLocationRecencyThresholds provides viewModel.locationRecencyThresholds) {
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
                modifier = modifier,
                callbacks = MapLibreViewCallbacks(
                    onMapReady = {
                        if (isCurrent()) {
                            interaction.mapLibreMap = it
                        }
                    },
                    onViewportHeightChanged = { if (isCurrent()) interaction.mapViewportHeightPixels = it },
                    onManualZoomChanged = { if (isCurrent()) interaction.stopCameraTrackingForManualZoom() },
                    onStyleLoadFailed = { if (isCurrent()) viewModel.onRenderFailed(generation) },
                    onStyleLoadSucceeded = { if (isCurrent()) viewModel.onRenderSucceeded(generation) },
                ),
            )
        }
    }
}
