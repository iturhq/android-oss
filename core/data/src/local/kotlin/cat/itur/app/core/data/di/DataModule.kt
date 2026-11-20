/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.di

import android.content.Context
import cat.itur.app.core.data.BuildConfig
import cat.itur.app.core.data.health.BackendHealthCheck
import cat.itur.app.core.data.health.FirestoreBackendHealthCheck
import cat.itur.app.core.data.repository.ActivityRepository
import cat.itur.app.core.data.repository.FirebaseActivityRepository
import cat.itur.app.core.data.repository.FirebaseLocationRepository
import cat.itur.app.core.data.repository.GpxTrackRepository
import cat.itur.app.core.data.repository.LocationRepository
import cat.itur.app.core.data.repository.ParticipantSignalRepository
import cat.itur.app.core.data.repository.PersistedGpxTrackRepository
import cat.itur.app.core.data.repository.UserRepository
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.functions.FirebaseFunctions
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DataModule {

    @Provides
    @Singleton
    fun provideFirestore(): FirebaseFirestore = FirebaseFirestore.getInstance().also {
        it.useEmulator(
            BuildConfig.FIREBASE_EMULATOR_HOST,
            BuildConfig.FIREBASE_FIRESTORE_EMULATOR_PORT.toInt(),
        )
    }

    @Provides
    @Singleton
    fun provideFunctions(): FirebaseFunctions = FirebaseFunctions.getInstance().also {
        it.useEmulator(
            BuildConfig.FIREBASE_EMULATOR_HOST,
            BuildConfig.FIREBASE_FUNCTIONS_EMULATOR_PORT.toInt(),
        )
    }

    @Provides
    @IntoSet
    fun provideFirestoreHealthCheck(
        healthCheck: FirestoreBackendHealthCheck,
    ): BackendHealthCheck = healthCheck

    @Provides
    @Singleton
    fun provideFirebaseActivityRepository(
        firestore: FirebaseFirestore,
        functions: FirebaseFunctions,
    ): FirebaseActivityRepository = FirebaseActivityRepository(firestore, functions)

    @Provides
    fun provideActivityRepository(repository: FirebaseActivityRepository): ActivityRepository = repository

    @Provides
    fun provideParticipantSignalRepository(
        repository: FirebaseActivityRepository,
    ): ParticipantSignalRepository = repository.participantSignalRepository

    @Provides
    fun provideLocationRepository(
        firestore: FirebaseFirestore,
        userRepository: UserRepository,
    ): LocationRepository = FirebaseLocationRepository(firestore, userRepository)

    @Provides
    @Singleton
    fun provideGpxTrackRepository(@ApplicationContext context: Context): GpxTrackRepository = PersistedGpxTrackRepository(context)
}
