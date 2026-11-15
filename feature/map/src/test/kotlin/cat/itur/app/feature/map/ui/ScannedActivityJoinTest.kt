/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import cat.itur.app.core.domain.id.IturActivityId
import kotlin.test.Test
import kotlin.test.assertEquals

class ScannedActivityJoinTest {
    @Test
    fun `GIVEN another tenant link WHEN scanning THEN it shows unsupported result without a join`() {
        val result = scannedActivityJoinResult("https://itur.cat/t/trail-club/a/abcdefghij0123456789")

        assertEquals(ScannedActivityJoinResult.UnsupportedTenant, result)
    }

    @Test
    fun `GIVEN a default tenant link WHEN scanning THEN it is eligible to join`() {
        assertEquals(
            ScannedActivityJoinResult.Join(IturActivityId("abcdefghij0123456789")),
            scannedActivityJoinResult("https://itur.cat/t/itur/a/abcdefghij0123456789"),
        )
    }
}
