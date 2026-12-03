/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.model

import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class GpxParserTest {
    @Test
    fun `parses GPX 10 tracks and GPX 11 routes`() {
        val gpx10 = gpx(
            "1/0",
            "<trk><trkseg><trkpt lat=\"1\" lon=\"2\"/><trkpt lat=\"3\" lon=\"4\"/></trkseg>" +
                "<trkseg><trkpt lat=\"5\" lon=\"6\"/></trkseg></trk>",
        )
        val gpx11 = gpx("1/1", "<rte><rtept lat=\"1\" lon=\"2\"/><rtept lat=\"3\" lon=\"4\"/></rte>")
        val tracks = listOf(gpx10, gpx11).map(::parse)
        assertEquals(listOf(2, 1), tracks.map { it.lines.size })
        assertEquals(2, tracks[1].lines.single().points.size)
    }

    @Test
    fun `rejects malformed unsafe and invalid coordinates`() {
        assertFailure("<gpx", GpxParseFailure.MALFORMED)
        assertFailure(
            "<!DOCTYPE gpx [<!ENTITY x SYSTEM 'file:///x'>]>" + gpx("1/1", ""),
            GpxParseFailure.UNSAFE_XML,
        )
        assertFailure(
            gpx("1/1", "<rte><rtept lat=\"91\" lon=\"0\"/></rte>"),
            GpxParseFailure.INVALID_COORDINATE,
        )
    }

    @Test
    fun `accepts an empty GPX file`() {
        assertEquals(0, parse(gpx("1/1", "")).lines.size)
    }

    @Test
    fun `rejects byte and point limits`() {
        assertFailure(" ".repeat(MAX_GPX_BYTES + 1), GpxParseFailure.TOO_LARGE)
        val points = "<trkpt lat=\"1\" lon=\"2\"/>".repeat(MAX_GPX_POINTS + 1)
        assertFailure(
            gpx("1/1", "<trk><trkseg>$points</trkseg></trk>"),
            GpxParseFailure.TOO_MANY_POINTS,
        )
    }

    @Test
    fun `accepts exact byte and point limits`() {
        val empty = gpx("1/1", "")
        assertEquals(0, parse(empty.dropLast(6) + " ".repeat(MAX_GPX_BYTES - empty.length) + "</gpx>").lines.size)
        val points = "<trkpt lat=\"1\" lon=\"2\"/>".repeat(MAX_GPX_POINTS)
        val parsedPoints = parse(gpx("1/1", "<trk><trkseg>$points</trkseg></trk>"))
            .lines.single().points.size
        assertEquals(MAX_GPX_POINTS, parsedPoints)
    }

    private fun parse(xml: String): GpxTrack {
        val result = GpxParser.parse(ByteArrayInputStream(xml.encodeToByteArray()))
        return assertIs<GpxParseResult.Success>(result).track
    }

    private fun gpx(version: String, content: String): String {
        val namespace = "http://www.topografix.com/GPX/$version"
        return "<gpx xmlns=\"$namespace\">$content</gpx>"
    }

    private fun assertFailure(xml: String, expected: GpxParseFailure) {
        assertEquals(
            expected,
            assertIs<GpxParseResult.Failure>(GpxParser.parse(ByteArrayInputStream(xml.encodeToByteArray()))).reason,
        )
    }
}
