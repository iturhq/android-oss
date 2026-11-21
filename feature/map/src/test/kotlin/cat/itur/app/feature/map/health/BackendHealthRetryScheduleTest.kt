/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.health

import cat.itur.app.core.data.health.BackendHealthCheck
import cat.itur.app.core.data.health.BackendService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class BackendHealthRetryScheduleTest {
    @Test
    fun `failure retries back off and cap while manual retry restarts the schedule`() = runTest {
        var probes = 0
        var available = false
        val check = object : BackendHealthCheck {
            override val service = BackendService("fixture", "Fixture")
            override suspend fun probe() {
                probes++
                check(available) { "offline" }
            }
        }
        val coordinator = BackendHealthRecoveryCoordinator(setOf(check))
        coordinator.start(this)
        runCurrent()
        assertEquals(1, probes)
        for (seconds in listOf(5, 10, 20, 40, 60, 60)) {
            assertEquals(seconds, coordinator.retryCountdown.value)
            val before = probes
            advanceTimeBy(seconds * 1_000L - 1)
            runCurrent()
            assertEquals(before, probes)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(before + 1, probes)
        }
        coordinator.retryNow()
        runCurrent()
        assertEquals(5, coordinator.retryCountdown.value)
        available = true
        advanceTimeBy(5_000)
        runCurrent()
        val recovered = probes
        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(recovered, probes)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(recovered + 1, probes)
        coordinator.stop()
    }
}
