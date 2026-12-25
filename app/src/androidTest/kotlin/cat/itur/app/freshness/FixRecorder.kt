/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.freshness

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.HandlerThread
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * Records when the device obtains each new position.
 *
 * A passive listener only sees fixes that something else requested, so it neither changes the
 * application's request nor makes the receiver run faster. The timestamp is the fix's own.
 */
@SuppressLint("MissingPermission")
internal class FixRecorder(context: Context, private val events: EventStream) : Closeable {
    private val thread = HandlerThread("freshness-fixes").apply { start() }
    private val locations = context.getSystemService(LocationManager::class.java)
    private val lastByProvider = mutableMapOf<String?, Pair<Double, Double>>()
    private val listener = LocationListener(::record)

    init {
        locations.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 0L, 0f, listener, thread.looper)
    }

    private fun record(location: Location) {
        val position = location.latitude to location.longitude
        if (lastByProvider.put(location.provider, position) == position) return
        events.send(
            "fix",
            "provider" to location.provider.orEmpty(),
            "latitude" to location.latitude,
            "longitude" to location.longitude,
            "obtained" to TimeUnit.NANOSECONDS.toMillis(location.elapsedRealtimeNanos),
        )
    }

    override fun close() {
        locations.removeUpdates(listener)
        thread.quitSafely()
    }
}
