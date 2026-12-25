/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.freshness

import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Records where the other participant's marker is on the composited screen.
 *
 * Reading the screen instead of the map or its sources shows what a person could see, and keeps
 * the work off the application's main thread.
 */
internal class MarkerRecorder(
    private val automation: UiAutomation,
    private val events: EventStream,
    map: Rect,
) {
    // The map stays centred on the viewer, whose own pointer has the same colour.
    private val centreX = map.centerX()
    private val centreY = map.centerY()
    private var pixels = IntArray(0)

    fun recordUntil(stopRequested: () -> Boolean) {
        var shown: Marker? = null
        var previousCapture = SystemClock.elapsedRealtime()
        var nextReport = previousCapture + REPORT_INTERVAL_MILLIS
        var captures = 0
        var longestGap = 0L
        while (true) {
            val before = SystemClock.elapsedRealtime()
            val marker = automation.takeScreenshot()?.let(::findMarker)
            val after = SystemClock.elapsedRealtime()
            captures++
            longestGap = maxOf(longestGap, after - previousCapture)
            previousCapture = after

            if (hasMoved(shown, marker)) {
                if (marker == null) {
                    events.send("marker-gone", "before" to before, "after" to after)
                } else {
                    events.send(
                        "marker",
                        "before" to before,
                        "after" to after,
                        "x" to marker.x,
                        "y" to marker.y,
                        "spread" to marker.spread,
                    )
                }
                shown = marker
            }
            if (after >= nextReport) {
                events.send("captures", "count" to captures, "longestGap" to longestGap)
                captures = 0
                longestGap = 0L
                nextReport = after + REPORT_INTERVAL_MILLIS
                if (stopRequested()) return
            }
        }
    }

    private fun hasMoved(from: Marker?, to: Marker?): Boolean = when {
        from == null || to == null -> from !== to
        else -> hypot(to.x - from.x, to.y - from.y) > MOVEMENT_PIXELS
    }

    private fun findMarker(screenshot: Bitmap): Marker? {
        val width = screenshot.width
        val height = screenshot.height
        if (pixels.size != width * height) pixels = IntArray(width * height)
        screenshot.getPixels(pixels, 0, width, 0, 0, width, height)
        screenshot.recycle()

        var count = 0
        var sumX = 0L
        var sumY = 0L
        var left = width
        var right = 0
        var top = height
        var bottom = 0
        val columns = (width * SIDE_MARGIN).toInt() until (width * (1 - SIDE_MARGIN)).toInt()
        for (y in (height * TOP_MARGIN).toInt() until (height * (1 - TOP_MARGIN)).toInt() step PIXEL_STEP) {
            for (x in columns step PIXEL_STEP) {
                if (isOwnPointer(x, y) || !isMarkerColour(pixels[y * width + x])) continue
                count++
                sumX += x
                sumY += y
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
        }
        if (count < MINIMUM_PIXELS) return null
        return Marker(
            x = sumX.toDouble() / count,
            y = sumY.toDouble() / count,
            spread = maxOf(right - left, bottom - top),
        )
    }

    private fun isOwnPointer(x: Int, y: Int): Boolean = abs(x - centreX) < OWN_POINTER_PIXELS && abs(y - centreY) < OWN_POINTER_PIXELS

    /**
     * The marker is one translucent colour on white, and its opacity falls with age. Opacity
     * scales the distance from white equally in all channels, so the ratios identify the marker.
     */
    private fun isMarkerColour(pixel: Int): Boolean {
        val red = WHITE - Color.red(pixel)
        val green = WHITE - Color.green(pixel)
        val blue = WHITE - Color.blue(pixel)
        return red >= MINIMUM_CONTRAST &&
            abs(green.toDouble() / red - MARKER_GREEN_RATIO) < RATIO_TOLERANCE &&
            abs(blue.toDouble() / red - MARKER_BLUE_RATIO) < RATIO_TOLERANCE
    }

    private data class Marker(val x: Double, val y: Double, val spread: Int)

    private companion object {
        const val WHITE = 255

        // Marker fill #214478 as distances from white: 222, 187, 135.
        const val MARKER_GREEN_RATIO = 187.0 / 222.0
        const val MARKER_BLUE_RATIO = 135.0 / 222.0
        const val RATIO_TOLERANCE = 0.06
        const val MINIMUM_CONTRAST = 35
        const val MINIMUM_PIXELS = 60
        const val MOVEMENT_PIXELS = 3.0
        const val PIXEL_STEP = 2
        const val OWN_POINTER_PIXELS = 60

        // Leaves out the control lanes and system bars.
        const val SIDE_MARGIN = 0.09
        const val TOP_MARGIN = 0.06
        const val REPORT_INTERVAL_MILLIS = 1_000L
    }
}
