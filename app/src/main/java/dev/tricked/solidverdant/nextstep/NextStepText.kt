/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import android.content.res.Resources
import dev.tricked.solidverdant.R

/** The words for a prompt, shared by the in-app sheet and the notification so they never differ. */
object NextStepText {

    fun title(resources: Resources, part: CalendarPart): String = if (part.partNumber.isBlank()) {
        resources.getString(R.string.next_step_title_unnamed)
    } else {
        resources.getString(R.string.next_step_title, part.partNumber)
    }

    /** Customer and PO, the way the shop names a job. Null when the calendar has neither. */
    fun jobLine(resources: Resources, part: CalendarPart): String? {
        val po = part.purchaseOrder?.let { resources.getString(R.string.next_step_po, it) }
        return listOfNotNull(part.customer, po).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    fun choice(resources: Resources, choice: NextStepChoice): String = when (choice) {
        NextStepChoice.TurningDone -> resources.getString(R.string.next_step_turning_done)
        is NextStepChoice.SendOut ->
            choice.processName
                ?.let { resources.getString(R.string.next_step_send_out_to, it) }
                ?: resources.getString(R.string.next_step_send_out)
        NextStepChoice.PartComplete -> resources.getString(R.string.next_step_part_complete)
        is NextStepChoice.StageDone ->
            choice.next
                ?.let { resources.getString(R.string.next_step_stage_done_next, stage(resources, choice.current), stage(resources, it)) }
                ?: resources.getString(R.string.next_step_stage_done_last, stage(resources, choice.current))
    }

    /** The name under a stop on the route map. */
    fun stop(resources: Resources, label: RouteStopLabel): String = when (label) {
        is RouteStopLabel.Stage -> stage(resources, label.stage)
        RouteStopLabel.Turning -> resources.getString(R.string.next_step_stage_turning)
        RouteStopLabel.Milling -> resources.getString(R.string.next_step_stage_milling)
        RouteStopLabel.Production -> resources.getString(R.string.next_step_stage_production)
        is RouteStopLabel.Outside -> label.processName ?: resources.getString(R.string.next_step_stage_outside)
        RouteStopLabel.Done -> resources.getString(R.string.next_step_stop_done)
    }

    /** The send button for the picked stop, saying what will happen to the part. */
    fun send(resources: Resources, part: CalendarPart, choice: NextStepChoice): String = when (choice) {
        NextStepChoice.TurningDone ->
            resources.getString(R.string.next_step_cta_send_to, resources.getString(R.string.next_step_stage_milling))
        is NextStepChoice.SendOut ->
            choice.processName
                ?.let { resources.getString(R.string.next_step_cta_send_out_to, it) }
                ?: resources.getString(R.string.next_step_cta_send_out)
        NextStepChoice.PartComplete ->
            part.partNumber.takeIf { it.isNotBlank() }
                ?.let { resources.getString(R.string.next_step_cta_complete, it) }
                ?: resources.getString(R.string.next_step_cta_complete_unnamed)
        is NextStepChoice.StageDone ->
            choice.next
                ?.let { resources.getString(R.string.next_step_cta_send_to, stage(resources, it)) }
                ?: resources.getString(R.string.next_step_cta_stage_done, stage(resources, choice.current))
    }

    /** A stage's own name when the route gave it one, otherwise its kind of work. */
    fun stage(resources: Resources, stage: PartStage): String = stage.name ?: when (stage.type) {
        "turning" -> resources.getString(R.string.next_step_stage_turning)
        "milling" -> resources.getString(R.string.next_step_stage_milling)
        "production" -> resources.getString(R.string.next_step_stage_production)
        "external" -> resources.getString(R.string.next_step_stage_outside)
        "delivery" -> resources.getString(R.string.next_step_stage_delivery)
        else -> resources.getString(R.string.next_step_stage_other)
    }
}
