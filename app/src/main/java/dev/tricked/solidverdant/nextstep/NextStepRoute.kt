/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

/** What a stop on the route map is called. */
sealed interface RouteStopLabel {
    data class Stage(val stage: PartStage) : RouteStopLabel
    data object Turning : RouteStopLabel
    data object Milling : RouteStopLabel
    data object Production : RouteStopLabel
    data class Outside(val processName: String?) : RouteStopLabel
    data object Done : RouteStopLabel
}

enum class RouteStopState {
    /** Where the part is now. */
    CURRENT,

    /** Where it can go from here; tapping it picks [RouteStop.choice]. */
    CHOICE,

    /** Further along its route, not reachable in one step. */
    LATER,
}

data class RouteStop(val label: RouteStopLabel, val state: RouteStopState, val choice: NextStepChoice? = null)

/**
 * The prompt's choices laid out as the part's route: where it is now, then where it can go. A part
 * with stages shows its own stages from the current one on, and only the next one can be picked,
 * as the calendar only completes the current stage. A part without stages shows the stops its
 * labels allow: milling, outside work, done.
 */
object NextStepRoute {

    fun stops(prompt: NextStepPrompt): List<RouteStop> {
        val part = prompt.part
        val staged = prompt.choices.filterIsInstance<NextStepChoice.StageDone>().firstOrNull()
        if (staged != null) {
            val current = RouteStop(RouteStopLabel.Stage(staged.current), RouteStopState.CURRENT)
            val next = staged.next
                ?.let { RouteStop(RouteStopLabel.Stage(it), RouteStopState.CHOICE, staged) }
                ?: RouteStop(RouteStopLabel.Done, RouteStopState.CHOICE, staged)
            val later = part.stages.indices
                .filter { it > staged.index && part.stageCompleted.getOrNull(it) != true }
                .drop(1)
                .map { RouteStop(RouteStopLabel.Stage(part.stages[it]), RouteStopState.LATER) }
            return listOf(current, next) + later
        }

        val currentLabel = when {
            // Labelled OFC/SC: the calendar has it out for outside work, whatever hours are left.
            LABEL_OFC_SC in part.labels -> RouteStopLabel.Outside(part.nextOutsideProcess)
            part.turningHours > 0 && LABEL_MILLING !in part.labels -> RouteStopLabel.Turning
            part.millingHours > 0 -> RouteStopLabel.Milling
            else -> RouteStopLabel.Production
        }
        val choiceStops = CANONICAL_ORDER.mapNotNull { pick ->
            prompt.choices.firstOrNull(pick)?.let { choice ->
                val label = when (choice) {
                    NextStepChoice.TurningDone -> RouteStopLabel.Milling
                    is NextStepChoice.SendOut -> RouteStopLabel.Outside(choice.processName)
                    else -> RouteStopLabel.Done
                }
                RouteStop(label, RouteStopState.CHOICE, choice)
            }
        }
        return listOf(RouteStop(currentLabel, RouteStopState.CURRENT)) + choiceStops
    }

    /** Milling, then outside work, then done: the order a part moves through the shop. */
    private val CANONICAL_ORDER: List<(NextStepChoice) -> Boolean> = listOf(
        { it == NextStepChoice.TurningDone },
        { it is NextStepChoice.SendOut },
        { it == NextStepChoice.PartComplete },
    )
}
