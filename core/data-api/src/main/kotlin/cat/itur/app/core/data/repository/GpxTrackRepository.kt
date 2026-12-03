/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Trace
import cat.itur.app.core.model.GpxLine
import cat.itur.app.core.model.GpxParseResult
import cat.itur.app.core.model.GpxPoint
import cat.itur.app.core.model.GpxTrack
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Process-local track state. Persistence is intentionally owned by the import slice. */
interface GpxTrackRepository {
    val track: StateFlow<GpxTrack?>
    suspend fun restore()
    suspend fun importTrack(parse: (() -> GpxParseResult?)?): GpxImportResult
    suspend fun setTrack(track: GpxTrack?)
}

open class InMemoryGpxTrackRepository(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : GpxTrackRepository {
    private val state = MutableStateFlow<GpxTrack?>(null)
    private val operations = Mutex()
    override val track: StateFlow<GpxTrack?> = state.asStateFlow()

    override suspend fun restore() = Unit

    override suspend fun importTrack(parse: (() -> GpxParseResult?)?): GpxImportResult = operations.withLock {
        val parsed = parse ?: return@withLock GpxImportResult.Ignored
        when (val result = withContext(ioDispatcher) { runCatching(parsed).getOrNull() }) {
            is GpxParseResult.Success -> {
                state.value = result.track
                GpxImportResult.Imported
            }
            else -> GpxImportResult.Rejected
        }
    }

    override suspend fun setTrack(track: GpxTrack?) = operations.withLock {
        state.value = track
    }
}

/** Private on-device storage for the one locally imported track. */
class PersistedGpxTrackRepository(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : GpxTrackRepository {
    private val applicationContext = context.applicationContext
    private val state = MutableStateFlow<GpxTrack?>(null)
    private val operations = Mutex()
    private var restored = false

    override val track: StateFlow<GpxTrack?> = state.asStateFlow()

    override suspend fun restore() = operations.withLock {
        restoreLocked()
    }

    override suspend fun importTrack(parse: (() -> GpxParseResult?)?): GpxImportResult = operations.withLock {
        restoreLocked()
        val parser = parse ?: return@withLock GpxImportResult.Ignored
        val parsed = withContext(ioDispatcher) {
            traced(TRACE_FILE_PARSE) { runCatching(parser).getOrNull() }
        }
        when (parsed) {
            is GpxParseResult.Success -> {
                persistLocked(parsed.track)
                GpxImportResult.Imported
            }
            else -> GpxImportResult.Rejected
        }
    }

    override suspend fun setTrack(track: GpxTrack?) = operations.withLock {
        restoreLocked()
        persistLocked(track)
    }

    private suspend fun restoreLocked() {
        if (restored) return
        state.value = withContext(ioDispatcher) {
            traced(TRACE_RESTORE) { preferences().getString(TRACK, null)?.toTrack() }
        }
        restored = true
    }

    private suspend fun persistLocked(track: GpxTrack?) {
        withContext(ioDispatcher) {
            traced(TRACE_PERSIST) { preferences().edit().putString(TRACK, track?.encode()).commit() }
        }
        state.value = track
    }

    @Suppress("MaxLineLength")
    private fun preferences(): SharedPreferences = applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun GpxTrack.encode() = lines.joinToString(";") { line ->
        line.points.joinToString("|") { point -> "${point.latitude},${point.longitude}" }
    }

    private fun String.toTrack(): GpxTrack? = runCatching {
        GpxTrack(
            split(';').filter(String::isNotBlank).map { line ->
                GpxLine(
                    line.split('|').map { point ->
                        val (latitude, longitude) = point.split(',', limit = 2)
                        GpxPoint(latitude.toDouble(), longitude.toDouble())
                    },
                )
            },
        )
    }.getOrNull()

    private companion object {
        const val PREFERENCES = "gpx_track"
        const val TRACK = "track"
        const val TRACE_RESTORE = "PERF_A280_restore"
        const val TRACE_FILE_PARSE = "PERF_A280_file_parse"
        const val TRACE_PERSIST = "PERF_A280_persist"
    }
}

private inline fun <T> traced(name: String, block: () -> T): T {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) return block()
    Trace.beginSection(name)
    return try {
        block()
    } finally {
        Trace.endSection()
    }
}
