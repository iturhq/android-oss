/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.di

import org.junit.Assert.assertEquals
import org.junit.Test

class AppConfigModuleTest {

    @Test
    fun configuredMapTilerKeyUsesTopoStyle() {
        assertEquals(
            "https://api.maptiler.com/maps/topo-v4/style.json?key=test-key",
            mapStyleUrl("test-key"),
        )
    }
}
