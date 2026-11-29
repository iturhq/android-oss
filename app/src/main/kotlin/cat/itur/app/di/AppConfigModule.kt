/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.di

import cat.itur.app.BuildConfig
import cat.itur.app.core.auth.config.GoogleSignInConfig
import cat.itur.app.feature.map.config.LocationUpdateConfig
import cat.itur.app.feature.map.config.MapStyleConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Application-owned configuration for reusable modules that deliberately do not embed it
 * themselves (map style/tile-provider key, Google Sign-In web client ID, ...). Values come from
 * this app's own `local.properties`, via [BuildConfig].
 */
@Module
@InstallIn(SingletonComponent::class)
object AppConfigModule {

    @Provides
    fun provideMapStyleConfig(): MapStyleConfig = MapStyleConfig(
        styleUrl = mapStyleUrl(BuildConfig.MAPTILER_API_KEY),
    )

    @Provides
    fun provideGoogleSignInConfig(): GoogleSignInConfig = GoogleSignInConfig(
        webClientId = BuildConfig.GOOGLE_WEB_CLIENT_ID,
    )

    /**
     * 2 seconds: the interval this app used before it became configurable. Unlike the other
     * values in this module, this one isn't a per-deployment secret or brand value -- it's a
     * battery-versus-precision tuning knob a consuming application may want to change outright.
     */
    @Provides
    fun provideLocationUpdateConfig(): LocationUpdateConfig = LocationUpdateConfig(
        updateIntervalMillis = 2_000L,
        movingReportIntervalMillis = 2_000L,
        stoppedReportIntervalMillis = 10_000L,
        movingSpeedThresholdMetersPerSecond = 2.0f,
        stoppedDwellMillis = 10_000L,
        staleMarkerAfterMillis = 30_000L,
    )
}

internal fun mapStyleUrl(
    mapTilerApiKey: String,
): String = "https://api.maptiler.com/maps/topo-v4/style.json?key=$mapTilerApiKey"
