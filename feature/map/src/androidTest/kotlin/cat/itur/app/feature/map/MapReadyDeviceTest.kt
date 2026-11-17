/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map

import android.Manifest
import android.content.Context
import android.graphics.RectF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.UserId
import cat.itur.app.core.model.GpxLine
import cat.itur.app.core.model.GpxPoint
import cat.itur.app.core.model.GpxTrack
import cat.itur.app.core.model.Location
import cat.itur.app.core.model.ParticipantLocation
import cat.itur.app.core.ui.theme.IturTheme
import cat.itur.app.feature.map.ui.components.map.LocationRecencyThresholds
import cat.itur.app.feature.map.ui.components.map.MapLibreView
import cat.itur.app.feature.map.ui.components.map.MapLibreViewCallbacks
import cat.itur.app.feature.map.ui.components.map.MapLibreViewInput
import cat.itur.app.feature.map.ui.components.map.RemotePointerInput
import cat.itur.app.feature.map.ui.components.map.RemotePointerStore
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.sources.GeoJsonSource
import kotlin.time.Duration.Companion.seconds
import android.location.Location as AndroidLocation

// Mirrors the private source IDs `MapLibreView` publishes its GeoJSON features under; not part
// of its public API, so duplicated here rather than exported just for this test.
private const val ORGANIZER_SOURCE = "organizer-source"
private const val PARTICIPANT_SOURCE = "participants-source"
private const val GPX_TRACK_SOURCE = "gpx-track-source"
private const val GPX_TRACK_LAYER = "gpx-track-layer"
private const val PARTICIPANT_LAYER = "participants-layer"

/**
 * Renders [MapLibreView] in isolation -- no full [cat.itur.app.feature.map.ui.MapScreen], no
 * organiser/join flow -- against a real, reachable style, and asserts the map-ready callback and
 * every expected participant marker arrive within budget on whatever device runs the test. On an
 * AVD this is fast and incidental; it exists to catch the physical-device lifecycle gap
 * [WakeDeviceRule] fixes, which does not reproduce on an emulator.
 */
@HiltAndroidTest
class MapReadyDeviceTest {

    @get:Rule(order = -2)
    val wakeDeviceRule = WakeDeviceRule()

    @get:Rule(order = -1)
    val hiltRule = HiltAndroidRule(this)

    // MapLibreView unconditionally activates its LocationComponent once the style loads
    // (disabled, but activation itself touches the location engine), so grant these even though
    // this test never enables it.
    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<HiltTestActivity>()

    private val organizerId = UserId("mapReadyDeviceTestOrganizer")
    private val activityId = IturActivityId("mapReadyDeviceTest01")

    private fun participants(count: Int): List<ParticipantLocation> = (0 until count).map { index ->
        ParticipantLocation(
            activityId = activityId,
            userId = if (index == 0) organizerId else UserId("mapReadyDeviceTestParticipant$index"),
            userName = "Participant $index",
            location = Location(
                latitude = 41.38 + index * 0.0001,
                longitude = 2.17 + index * 0.0001,
            ),
        )
    }

    private fun assertMapReadyAndMarkersLoad(participantCount: Int) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MapLibre.getInstance(
                ApplicationProvider.getApplicationContext<Context>(),
                "",
                WellKnownTileServer.MapLibre,
            )
        }

        var readyMap: MapLibreMap? = null
        composeRule.setContent {
            IturTheme {
                MapLibreView(
                    input = MapLibreViewInput(
                        styleUrl = mapStyleUrl(),
                        isActivityOngoing = false,
                        activityId = participants(1).single().activityId,
                        locationPermissionGranted = true,
                        currentUserId = null,
                        organizerId = organizerId,
                        participantLocations = participants(participantCount),
                    ),
                    callbacks = MapLibreViewCallbacks(onMapReady = { readyMap = it }),
                )
            }
        }

        // TIER-DB8E's acceptance budget: the map-ready callback must arrive within 30 seconds.
        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) {
            readyMap != null
        }
        val map = requireNotNull(readyMap)

        fun sourceFeatureCount(sourceId: String): Int {
            var count = -1
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                count = map.style?.getSourceAs<GeoJsonSource>(sourceId)?.querySourceFeatures(null)?.size ?: -1
            }
            return count
        }

        // One organiser feature plus one participant feature per non-organiser participant --
        // TIER-DB8E's "feature-count assertions" against the actual GeoJSON sources, not just an
        // accessibility label.
        composeRule.waitUntil(timeoutMillis = 15.seconds.inWholeMilliseconds) {
            sourceFeatureCount(ORGANIZER_SOURCE) == 1 &&
                sourceFeatureCount(PARTICIPANT_SOURCE) == participantCount - 1
        }
    }

    // MapLibre's own public demo style: real, reachable, and keyless, so this device harness
    // doesn't depend on a MAPTILER_API_KEY secret this module has no other reason to hold.
    private fun mapStyleUrl(): String = "https://demotiles.maplibre.org/style.json"

    @Test
    fun mapReadyAndMarkersLoadAt25Participants() {
        assertMapReadyAndMarkersLoad(participantCount = 25)
    }

    @Test
    fun mapReadyAndMarkersLoadAt100Participants() {
        assertMapReadyAndMarkersLoad(participantCount = 100)
    }

    @Test
    fun mapReadyAndMarkersLoadAt125Participants() {
        assertMapReadyAndMarkersLoad(participantCount = 125)
    }

    @Test
    fun activeJourneyReplaysBothPointerSourcesAfterStyleRecreation() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MapLibre.getInstance(
                ApplicationProvider.getApplicationContext<Context>(),
                "",
                WellKnownTileServer.MapLibre,
            )
        }
        val locations = participants(20)
        val currentUserId = locations.last().userId
        var styleUrl by androidx.compose.runtime.mutableStateOf(mapStyleUrl())
        var readyMap: MapLibreMap? = null
        var readyGeneration by androidx.compose.runtime.mutableIntStateOf(0)
        composeRule.setContent {
            IturTheme {
                MapLibreView(
                    input = MapLibreViewInput(
                        styleUrl = styleUrl,
                        isActivityOngoing = true,
                        activityId = activityId,
                        locationPermissionGranted = true,
                        currentUserId = currentUserId,
                        organizerId = organizerId,
                        participantLocations = locations,
                    ),
                    callbacks = MapLibreViewCallbacks(
                        onMapReady = {
                            readyMap = it
                            readyGeneration++
                        },
                    ),
                )
            }
        }

        fun sourceCounts(): Pair<Int, Int> {
            var counts = -1 to -1
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val style = readyMap?.style
                counts = (
                    style?.getSourceAs<GeoJsonSource>(ORGANIZER_SOURCE)
                        ?.querySourceFeatures(null)?.size ?: -1
                    ) to
                    (
                        style?.getSourceAs<GeoJsonSource>(PARTICIPANT_SOURCE)
                            ?.querySourceFeatures(null)?.size ?: -1
                        )
            }
            return counts
        }

        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) {
            readyGeneration >= 1 && sourceCounts() == (1 to 18)
        }
        composeRule.runOnIdle { styleUrl = "${mapStyleUrl()}?psig-a17c-reload=1" }
        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) {
            readyGeneration >= 2 && sourceCounts() == (1 to 18)
        }
    }

    @Test
    fun snapshotDeliveryOrdersPopulateExactPointerIdsAtFixedCamera() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MapLibre.getInstance(
                ApplicationProvider.getApplicationContext<Context>(),
                "",
                WellKnownTileServer.MapLibre,
            )
        }
        val locations = participants(20)
        val currentUserId = locations.last().userId
        val boundaryUpdate = RemotePointerStore().update(
            RemotePointerInput(
                activityId = activityId,
                currentUserId = currentUserId,
                organizerId = organizerId,
                locations = locations,
                signals = emptyMap(),
                styleGeneration = 1L,
                nowMillis = 0L,
                recencyThresholds = LocationRecencyThresholds(),
            ),
        )
        assertEquals(1, boundaryUpdate.organizerFeatures?.size)
        assertEquals(18, boundaryUpdate.participantFeatures?.size)
        val expectedOrganizerIds = setOf(organizerId.value)
        val expectedParticipantIds = locations
            .map { it.userId.value }
            .filterNot { it == organizerId.value || it == currentUserId.value }
            .toSet()

        var deliveredLocations by mutableStateOf(emptyList<ParticipantLocation>())
        var styleUrl by mutableStateOf(mapStyleUrl())
        var readyMap: MapLibreMap? = null
        var readyGeneration = 0
        var fullyRendered = false
        val fixedCamera = LatLng(41.381, 2.171)

        composeRule.setContent {
            IturTheme {
                MapLibreView(
                    input = MapLibreViewInput(
                        styleUrl = styleUrl,
                        isActivityOngoing = true,
                        activityId = activityId,
                        locationPermissionGranted = true,
                        currentUserId = currentUserId,
                        organizerId = organizerId,
                        participantLocations = deliveredLocations,
                    ),
                    callbacks = MapLibreViewCallbacks(
                        onMapReady = { map ->
                            assertSame(readyMap ?: map, map)
                            readyMap = map
                            readyGeneration++
                        },
                        onStyleLoadSucceeded = { fullyRendered = true },
                    ),
                )
            }
        }

        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) {
            readyGeneration == 1 && fullyRendered
        }
        val map = requireNotNull(readyMap)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(fixedCamera, 14.0))
        }
        composeRule.waitForIdle()

        fun sourceIds(sourceId: String): Set<String> {
            var ids: Set<String> = emptySet()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ids = map.style?.getSourceAs<GeoJsonSource>(sourceId)
                    ?.querySourceFeatures(null)
                    ?.mapNotNull { it.getStringProperty("id") }
                    ?.toSet().orEmpty()
            }
            return ids
        }

        fun pointerSourceIds(): Pair<Set<String>, Set<String>> = sourceIds(ORGANIZER_SOURCE) to sourceIds(PARTICIPANT_SOURCE)

        fun awaitExpectedSourceIds() {
            val expected = expectedOrganizerIds to expectedParticipantIds
            val deadline = android.os.SystemClock.elapsedRealtime() + 15.seconds.inWholeMilliseconds
            var actual: Pair<Set<String>, Set<String>>
            do {
                android.os.SystemClock.sleep(250)
                actual = pointerSourceIds()
            } while (actual != expected && android.os.SystemClock.elapsedRealtime() < deadline)
            assertEquals(expected, actual)
        }

        composeRule.runOnIdle { deliveredLocations = locations }
        composeRule.waitForIdle()
        awaitExpectedSourceIds()
        composeRule.runOnIdle { deliveredLocations = emptyList() }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 15.seconds.inWholeMilliseconds) {
            pointerSourceIds() == (emptySet<String>() to emptySet<String>())
        }

        composeRule.runOnIdle {
            fullyRendered = false
            deliveredLocations = locations
            styleUrl = "${mapStyleUrl()}?psig-a17c-pre-ready=1"
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) {
            readyGeneration == 2 && fullyRendered
        }
        awaitExpectedSourceIds()
        assertSame(map, readyMap)
        val finalCameraTarget = requireNotNull(map.cameraPosition.target)
        assertEquals(fixedCamera.latitude, finalCameraTarget.latitude, 1e-9)
        assertEquals(fixedCamera.longitude, finalCameraTarget.longitude, 1e-9)
        assertEquals(14.0, map.cameraPosition.zoom, 0.0)
    }

    @Test
    fun gpxOverlaySurvivesStyleReloadAndStaysBelowParticipantMarkers() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MapLibre.getInstance(
                ApplicationProvider.getApplicationContext<Context>(),
                "",
                WellKnownTileServer.MapLibre,
            )
        }
        val track = GpxTrack(
            listOf(GpxLine(listOf(GpxPoint(41.38, 2.17), GpxPoint(41.39, 2.18)))),
        )
        var styleUrl by androidx.compose.runtime.mutableStateOf(mapStyleUrl())
        var readyMap: MapLibreMap? = null
        composeRule.setContent {
            IturTheme {
                MapLibreView(
                    input = MapLibreViewInput(
                        styleUrl = styleUrl,
                        isActivityOngoing = false,
                        activityId = activityId,
                        locationPermissionGranted = true,
                        currentUserId = null,
                        organizerId = organizerId,
                        participantLocations = participants(2),
                        gpxTrack = track,
                    ),
                    callbacks = MapLibreViewCallbacks(onMapReady = { readyMap = it }),
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) { readyMap != null }
        val map = requireNotNull(readyMap)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(41.385, 2.175), 12.0))
        }
        var overlayDiagnostic = "not queried"

        fun overlayIsReady(): Boolean {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val style = map.style
                val point = map.projection.toScreenLocation(LatLng(41.385, 2.175))
                val renderedTrackFeatures = map.queryRenderedFeatures(
                    RectF(point.x - 12, point.y - 12, point.x + 12, point.y + 12),
                    GPX_TRACK_LAYER,
                )
                val layers = style?.layers.orEmpty()
                val trackLayerIndex = layers.indexOfFirst { it.id == GPX_TRACK_LAYER }
                val participantLayerIndex = layers.indexOfFirst { it.id == PARTICIPANT_LAYER }
                overlayDiagnostic = "renderedFeatures=${renderedTrackFeatures.size}, trackLayer=$trackLayerIndex, " +
                    "participantLayer=$participantLayerIndex"
                ready = renderedTrackFeatures.size == 1 && trackLayerIndex < participantLayerIndex
            }
            return ready
        }

        try {
            composeRule.waitUntil(timeoutMillis = 15.seconds.inWholeMilliseconds) { overlayIsReady() }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("GPX overlay was not ready: $overlayDiagnostic", error)
        }
        composeRule.runOnIdle { styleUrl = "https://demotiles.maplibre.org/style.json?reload=1" }
        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) { overlayIsReady() }
    }

    @Test
    fun appOwnedCompleteFixFeedsSelfMarkerWithoutMapLibreEngine() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MapLibre.getInstance(
                ApplicationProvider.getApplicationContext<Context>(),
                "",
                WellKnownTileServer.MapLibre,
            )
        }
        val fix = AndroidLocation("gps").apply {
            latitude = 41.3874
            longitude = 2.1686
            time = 1_787_558_400_123L
            altitude = 37.5
            speed = 4.25f
            bearing = 123.5f
            accuracy = 2.75f
        }
        var readyMap: MapLibreMap? = null
        composeRule.setContent {
            IturTheme {
                MapLibreView(
                    input = MapLibreViewInput(
                        styleUrl = mapStyleUrl(),
                        isActivityOngoing = true,
                        activityId = participants(1).single().activityId,
                        locationPermissionGranted = true,
                        currentUserId = organizerId,
                        organizerId = organizerId,
                        currentLocation = fix,
                        participantLocations = participants(1),
                    ),
                    callbacks = MapLibreViewCallbacks(onMapReady = { readyMap = it }),
                )
            }
        }

        composeRule.waitUntil(timeoutMillis = 30.seconds.inWholeMilliseconds) {
            runCatching {
                readyMap?.locationComponent?.lastKnownLocation?.latitude == fix.latitude
            }.getOrDefault(false)
        }
        val component = requireNotNull(readyMap).locationComponent
        val displayedFix = requireNotNull(component.lastKnownLocation)
        assertNull(component.locationEngine)
        assertEquals(fix.latitude, displayedFix.latitude, 0.0)
        assertEquals(fix.longitude, displayedFix.longitude, 0.0)
        assertEquals(fix.time, displayedFix.time)
        assertEquals(fix.altitude, displayedFix.altitude, 0.0)
        assertEquals(fix.speed, displayedFix.speed, 0f)
        assertEquals(fix.bearing, displayedFix.bearing, 0f)
        assertEquals(fix.accuracy, displayedFix.accuracy, 0f)
    }
}
