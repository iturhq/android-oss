/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.health

import cat.itur.app.core.data.health.BackendDiagnosticEvidence
import cat.itur.app.core.data.health.BackendHealthObservation
import cat.itur.app.core.data.health.BackendHealthReporter
import cat.itur.app.core.data.health.BackendServiceIds
import dagger.Lazy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/** Rendering evidence for the map operation, independent of endpoint reachability. */
enum class MapOperationAvailability { Unobserved, Available, Unavailable }

/** Converts MapLibre renderer callbacks into stable map-style operation health. */
class MapStyleRendererHealthReporter @Inject constructor(
    private val backendHealthReporter: Lazy<BackendHealthReporter>,
) {
    private var lastOutcome: RendererOutcome? = null
    private var failedGeneration: Long? = null
    private val mutableAvailability = MutableStateFlow(MapOperationAvailability.Unobserved)
    private val mutableRenderGeneration = MutableStateFlow(0L)
    internal val availability = mutableAvailability.asStateFlow()
    internal val renderGeneration = mutableRenderGeneration.asStateFlow()

    fun styleLoadFailed() = styleLoadFailed(mutableRenderGeneration.value)

    fun styleLoadSucceeded() = styleLoadSucceeded(mutableRenderGeneration.value)

    @Synchronized
    internal fun requestRecovery(supersedeInFlight: Boolean = false) {
        val current = mutableRenderGeneration.value
        val unavailable = mutableAvailability.value == MapOperationAvailability.Unavailable
        val generationFailed = failedGeneration == current
        if (unavailable && (generationFailed || supersedeInFlight)) {
            mutableRenderGeneration.value++
        }
    }

    @Synchronized
    internal fun styleLoadFailed(generation: Long) {
        if (generation != mutableRenderGeneration.value) return
        failedGeneration = generation
        mutableAvailability.value = MapOperationAvailability.Unavailable
        reportIfChanged(
            RendererOutcome.FAILED,
            BackendHealthObservation.OperationFailed(
                BackendDiagnosticEvidence.sanitized("Map style renderer failed to load"),
            ),
        )
    }

    @Synchronized
    internal fun styleLoadSucceeded(generation: Long) {
        if (generation != mutableRenderGeneration.value) return
        mutableAvailability.value = MapOperationAvailability.Available
        reportIfChanged(
            RendererOutcome.SUCCEEDED,
            BackendHealthObservation.OperationSucceeded("Map style rendered"),
        )
    }

    private fun reportIfChanged(
        outcome: RendererOutcome,
        observation: BackendHealthObservation,
    ) {
        if (lastOutcome == outcome) return
        runCatching {
            backendHealthReporter.get().report(BackendServiceIds.MAP_STYLE, observation)
        }.onSuccess {
            lastOutcome = outcome
        }
    }

    private enum class RendererOutcome { SUCCEEDED, FAILED }
}
