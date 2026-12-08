/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

/**
 * The choices offered when a timer on a calendar part stops, mirroring how the calendar itself
 * moves a part (`partPlace` in the ERP's activeWorkStatus):
 *
 * - A part with stages moves one stage at a time, and only its current (first unfinished) stage can
 *   be completed. The prompt offers that stage when it is shop work; a part that is away at a
 *   supplier, or only waiting on delivery, has nothing for the person who stopped the timer.
 * - A part without stages moves by its labels: Milling says turning is finished, OFC/SC says it is
 *   ready to go out, Completed says nothing is left.
 *
 * The task the person was booked on (for example "Turning - Running") picks which choice comes
 * first. Nothing is chosen for them; "not yet" is always the dismiss.
 */
object NextStepRules {

    private val SHOP_STAGES = setOf("turning", "milling", "production")

    fun choicesFor(part: CalendarPart, taskName: String?): List<NextStepChoice> {
        if (LABEL_COMPLETED in part.labels || LABEL_SHIPPING in part.labels || part.isShipping) return emptyList()
        val choices = if (part.stages.isNotEmpty()) stagedChoices(part) else labelChoices(part)
        return recommendedFirst(choices, taskName)
    }

    private fun stagedChoices(part: CalendarPart): List<NextStepChoice> {
        val currentIndex = part.stages.indices.firstOrNull { part.stageCompleted.getOrNull(it) != true }
            ?: return emptyList()
        val current = part.stages[currentIndex]
        if (current.type !in SHOP_STAGES) return emptyList()
        // A reopened earlier stage can leave later ones done; completing it moves past them.
        val next = part.stages.indices
            .firstOrNull { it > currentIndex && part.stageCompleted.getOrNull(it) != true }
            ?.let(part.stages::get)
        return listOf(NextStepChoice.StageDone(currentIndex, current, next))
    }

    private fun labelChoices(part: CalendarPart): List<NextStepChoice> {
        val turningLeft = part.turningHours > 0 && LABEL_MILLING !in part.labels
        val millingLeft = part.millingHours > 0
        return buildList {
            // A part already out for outside work is not handed from turning to milling.
            if (turningLeft && millingLeft && LABEL_OFC_SC !in part.labels) add(NextStepChoice.TurningDone)
            if (LABEL_OFC_SC !in part.labels) add(NextStepChoice.SendOut(part.nextOutsideProcess))
            add(NextStepChoice.PartComplete)
        }
    }

    /**
     * Stopping a turning task most often means turning is done; stopping a milling task, that the
     * part goes out (when its route says where) or is finished. The rest keep their order.
     */
    private fun recommendedFirst(choices: List<NextStepChoice>, taskName: String?): List<NextStepChoice> {
        val task = taskName?.lowercase().orEmpty()
        val preferred = when {
            "turning" in task -> choices.firstOrNull { it is NextStepChoice.TurningDone }
            "milling" in task -> choices.firstOrNull { it is NextStepChoice.SendOut && it.processName != null }
                ?: choices.firstOrNull { it is NextStepChoice.PartComplete }
            else -> null
        } ?: return choices
        return listOf(preferred) + (choices - preferred)
    }
}
