/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app

import cat.itur.app.core.location.LocationClient
import cat.itur.app.core.location.di.LocationModule
import dagger.Module
import dagger.Provides
import dagger.hilt.components.SingletonComponent
import dagger.hilt.testing.TestInstallIn
import javax.inject.Singleton

@Module
@TestInstallIn(components = [SingletonComponent::class], replaces = [LocationModule::class])
object ActorLocationModule {
    @Provides
    @Singleton
    fun provideActorLocationClient(): ActorLocationClient = ActorLocationClient()

    @Provides
    @Singleton
    fun provideLocationClient(client: ActorLocationClient): LocationClient = client
}
