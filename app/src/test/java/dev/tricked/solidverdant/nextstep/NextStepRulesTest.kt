/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NextStepRulesTest {

    private fun part(
        labels: Set<String> = emptySet(),
        stages: List<PartStage> = emptyList(),
        stageCompleted: List<Boolean> = emptyList(),
        turningHours: Double = 2.0,
        millingHours: Double = 1.5,
        nextOutsideProcess: String? = null,
        isShipping: Boolean = false,
    ) = CalendarPart(
        eventId = 485,
        itemId = 9001,
        partNumber = "M5753",
        customer = "Acme Oilfield",
        purchaseOrder = "4410",
        labels = labels,
        isShipping = isShipping,
        stages = stages,
        stageCompleted = stageCompleted,
        turningHours = turningHours,
        millingHours = millingHours,
        nextOutsideProcess = nextOutsideProcess,
    )

    @Test
    fun `a part with turning and milling left offers turning done, sending out and complete`() {
        val choices = NextStepRules.choicesFor(part(nextOutsideProcess = "Phosphate"), taskName = null)

        assertEquals(
            listOf(NextStepChoice.TurningDone, NextStepChoice.SendOut("Phosphate"), NextStepChoice.PartComplete),
            choices,
        )
        assertEquals(NextStepChange.SetLabel(LABEL_MILLING), choices[0].change)
        assertEquals(NextStepChange.SetLabel(LABEL_OFC_SC), choices[1].change)
        assertEquals(NextStepChange.SetLabel(LABEL_COMPLETED), choices[2].change)
    }

    @Test
    fun `turning done is not offered once turning has handed over or when there is no milling`() {
        val handedOver = NextStepRules.choicesFor(part(labels = setOf(LABEL_MILLING)), taskName = null)
        val turningOnly = NextStepRules.choicesFor(part(millingHours = 0.0), taskName = null)

        assertTrue(NextStepChoice.TurningDone !in handedOver)
        assertTrue(NextStepChoice.TurningDone !in turningOnly)
    }

    @Test
    fun `a part already out for OFC_SC is not offered sending out again`() {
        val choices = NextStepRules.choicesFor(part(labels = setOf(LABEL_OFC_SC)), taskName = null)

        assertTrue(choices.none { it is NextStepChoice.SendOut })
    }

    @Test
    fun `completed or shipping parts ask nothing`() {
        assertTrue(NextStepRules.choicesFor(part(labels = setOf(LABEL_COMPLETED)), null).isEmpty())
        assertTrue(NextStepRules.choicesFor(part(isShipping = true), null).isEmpty())
        // The job read marks shipping with a label, not a field.
        assertTrue(NextStepRules.choicesFor(part(labels = setOf(LABEL_SHIPPING)), null).isEmpty())
    }

    @Test
    fun `the task booked on puts its likeliest answer first`() {
        val milling = NextStepRules.choicesFor(part(nextOutsideProcess = "Phosphate"), "Milling - Running")
        val millingNoRoute = NextStepRules.choicesFor(part(), "Milling - Programming, Setup and F/O")
        val turning = NextStepRules.choicesFor(part(), "Turning - Running")

        assertEquals(NextStepChoice.SendOut("Phosphate"), milling.first())
        assertEquals(NextStepChoice.PartComplete, millingNoRoute.first())
        assertEquals(NextStepChoice.TurningDone, turning.first())
        // Reordering never drops or duplicates a choice.
        assertEquals(3, milling.size)
        assertEquals(milling.toSet().size, milling.size)
    }

    @Test
    fun `a staged part offers only its current shop stage, naming the next one`() {
        val stages = listOf(
            PartStage("s1", "turning", null),
            PartStage("s2", "milling", null),
            PartStage("s3", "external", "Phosphate"),
            PartStage("s4", "delivery", null),
        )

        val choices = NextStepRules.choicesFor(part(stages = stages, stageCompleted = listOf(true, false)), null)

        assertEquals(listOf(NextStepChoice.StageDone(1, stages[1], stages[2])), choices)
        assertEquals(NextStepChange.CompleteStage(1, "s2", "milling"), choices.single().change)
    }

    @Test
    fun `a staged part away at a supplier or done asks nothing`() {
        val stages = listOf(PartStage("s1", "turning", null), PartStage("s2", "external", "Anodize"))

        assertTrue(NextStepRules.choicesFor(part(stages = stages, stageCompleted = listOf(true, false)), null).isEmpty())
        assertTrue(NextStepRules.choicesFor(part(stages = stages, stageCompleted = listOf(true, true)), null).isEmpty())
    }

    @Test
    fun `the last shop stage has no next stage`() {
        val stages = listOf(PartStage(null, "production", null))

        val choice = NextStepRules.choicesFor(part(stages = stages), null).single() as NextStepChoice.StageDone

        assertEquals(null, choice.next)
        assertEquals(NextStepChange.CompleteStage(0, null, "production"), choice.change)
    }

    @Test
    fun `the route map shows where the part is and where it can go, in shop order`() {
        val choices = NextStepRules.choicesFor(part(nextOutsideProcess = "Phosphate"), "Milling - Running")

        val stops = NextStepRoute.stops(NextStepPrompt("e", "https://erp.example.test", part(), choices))

        assertEquals(
            listOf(
                RouteStop(RouteStopLabel.Turning, RouteStopState.CURRENT),
                RouteStop(RouteStopLabel.Milling, RouteStopState.CHOICE, NextStepChoice.TurningDone),
                RouteStop(RouteStopLabel.Outside("Phosphate"), RouteStopState.CHOICE, NextStepChoice.SendOut("Phosphate")),
                RouteStop(RouteStopLabel.Done, RouteStopState.CHOICE, NextStepChoice.PartComplete),
            ),
            stops,
        )
    }

    @Test
    fun `a staged part's map runs from its current stage, with only the next one pickable`() {
        val stages = listOf(
            PartStage("s1", "turning", null),
            PartStage("s2", "milling", null),
            PartStage("s3", "external", "Phosphate"),
            PartStage("s4", "delivery", null),
        )
        val staged = part(stages = stages, stageCompleted = listOf(true, false))
        val choices = NextStepRules.choicesFor(staged, null)

        val stops = NextStepRoute.stops(NextStepPrompt("e", "https://erp.example.test", staged, choices))

        assertEquals(
            listOf(RouteStopState.CURRENT, RouteStopState.CHOICE, RouteStopState.LATER),
            stops.map { it.state },
        )
        assertEquals(RouteStopLabel.Stage(stages[2]), stops[1].label)
        assertEquals(choices.single(), stops[1].choice)
    }

    @Test
    fun `a reopened stage names the next unfinished stage, skipping ones already done`() {
        val stages = listOf(
            PartStage("s1", "turning", null),
            PartStage("s2", "milling", null),
            PartStage("s3", "external", "Phosphate"),
            PartStage("s4", "delivery", null),
        )
        val reopened = part(stages = stages, stageCompleted = listOf(false, true, false))

        val choice = NextStepRules.choicesFor(reopened, null).single() as NextStepChoice.StageDone
        val stops = NextStepRoute.stops(NextStepPrompt("e", "https://erp.example.test", reopened, listOf(choice)))

        assertEquals(stages[2], choice.next)
        assertEquals(
            listOf(RouteStopLabel.Stage(stages[0]), RouteStopLabel.Stage(stages[2]), RouteStopLabel.Stage(stages[3])),
            stops.map {
                it.label
            },
        )
    }

    @Test
    fun `a part out for OFC_SC shows as out and is not handed to milling`() {
        val out = part(labels = setOf(LABEL_OFC_SC), nextOutsideProcess = "Phosphate")
        val choices = NextStepRules.choicesFor(out, "Turning - Running")

        val stops = NextStepRoute.stops(NextStepPrompt("e", "https://erp.example.test", out, choices))

        assertEquals(listOf(NextStepChoice.PartComplete), choices)
        assertEquals(RouteStop(RouteStopLabel.Outside("Phosphate"), RouteStopState.CURRENT), stops.first())
    }

    @Test
    fun `one idempotency key per stop, within the calendar's key rules`() {
        val key = NextStepPrompter.idempotencyKey("paused:1765130000000")

        assertEquals(key, NextStepPrompter.idempotencyKey("paused:1765130000000"))
        assertTrue(Regex("^[a-zA-Z0-9:_-]{16,128}$").matches(key))
        assertTrue(Regex("^[a-zA-Z0-9:_-]{16,128}$").matches(NextStepPrompter.idempotencyKey("id with/odd.chars")))
    }
}
