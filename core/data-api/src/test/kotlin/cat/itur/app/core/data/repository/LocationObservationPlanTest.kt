/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.repository

import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.UserId
import kotlin.test.Test
import kotlin.test.assertEquals

class LocationObservationPlanTest {

    @Test
    fun `membership plan deduplicates organizer and establishes stable order`() {
        val organizer = UserId("organizer")
        val scope = LocationObservationScope(
            activityId = IturActivityId("PlanActivity00000001"),
            organizerId = organizer,
            participantIds = listOf(UserId("zulu"), organizer, UserId("alpha"), UserId("zulu")),
        )

        val plan = scope.prepareObservationPlan()

        assertEquals(listOf("alpha", "organizer", "zulu"), plan.memberIds.map { it.value })
        assertEquals(setOf("alpha", "organizer", "zulu"), plan.memberIdValues)
    }

    @Test
    fun `representative roster sizes retain every unique member`() {
        listOf(3, 25, 100).forEach { size ->
            val organizer = UserId("organizer-$size")
            val plan = LocationObservationScope(
                activityId = IturActivityId("PlanActivity${size.toString().padStart(8, '0')}"),
                organizerId = organizer,
                participantIds = (1 until size).map { UserId("member-$size-$it") },
            ).prepareObservationPlan()

            assertEquals(size, plan.memberIds.size)
            assertEquals(size, plan.memberIdValues.size)
            assertEquals(plan.memberIds.sortedBy { it.value }, plan.memberIds)
        }
    }
}
