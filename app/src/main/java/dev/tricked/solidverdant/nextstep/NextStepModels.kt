/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One part on the shop calendar, as much of it as the stop prompt needs.
 *
 * The shop calendar links each part to exactly one Solidtime project, so a stopped entry's project
 * names the part it was booked on.
 */
data class CalendarPart(
    val eventId: Long,
    val itemId: Long,
    val partNumber: String,
    val customer: String?,
    val purchaseOrder: String?,
    val labels: Set<String>,
    val isShipping: Boolean,
    /** A part with a planned route moves stage by stage; one without moves by its status labels. */
    val stages: List<PartStage>,
    val stageCompleted: List<Boolean>,
    val turningHours: Double,
    val millingHours: Double,
    /** The next unfinished outside step of a part without stages, when it has a route of them. */
    val nextOutsideProcess: String?,
)

data class PartStage(val id: String?, val type: String, val name: String?)

/** A change the calendar accepts from a visitor: its status labels or its current stage. */
@Serializable
sealed interface NextStepChange {
    /** `PUT …/status` with `{labels:{CODE:true}}`. */
    @Serializable
    @SerialName("label")
    data class SetLabel(val code: String) : NextStepChange

    /** `POST …/stages` completing the part's current stage, which moves it to the next one. */
    @Serializable
    @SerialName("stage")
    data class CompleteStage(val index: Int, val stageId: String?, val stageType: String) : NextStepChange
}

/** What the person picked when the timer stopped, worded from the part's own route. */
sealed interface NextStepChoice {
    val change: NextStepChange

    /** Turning is done, so the part is released to milling. */
    data object TurningDone : NextStepChoice {
        override val change = NextStepChange.SetLabel(LABEL_MILLING)
    }

    /** Ready to go out for outside work (OFC/SC), named after the process when the route says. */
    data class SendOut(val processName: String?) : NextStepChoice {
        override val change = NextStepChange.SetLabel(LABEL_OFC_SC)
    }

    /** Nothing is left on the part. */
    data object PartComplete : NextStepChoice {
        override val change = NextStepChange.SetLabel(LABEL_COMPLETED)
    }

    /** The [current] stage of a routed part is done; [next] is null when it was the last one. */
    data class StageDone(val index: Int, val current: PartStage, val next: PartStage?) : NextStepChoice {
        override val change = NextStepChange.CompleteStage(index, current.id, current.type)
    }
}

/** The question asked after a stop, with the likeliest answer first. */
data class NextStepPrompt(
    val entryId: String,
    /** The calendar the part was found on; the answer goes there even if the setting changes. */
    val baseUrl: String,
    val part: CalendarPart,
    val choices: List<NextStepChoice>,
    /** The stopped entry's project and task, so the question can be asked again from its notification. */
    val projectId: String? = null,
    val taskId: String? = null,
)

/** An answer the calendar did not take, kept for the app as well as the notification. */
data class NextStepFailure(val partNumber: String, val reason: String?, val baseUrl: String)

const val LABEL_MILLING = "MILLING"
const val LABEL_OFC_SC = "OFC_SC"
const val LABEL_COMPLETED = "COMPLETED"
const val LABEL_SHIPPING = "SHIPPING"
