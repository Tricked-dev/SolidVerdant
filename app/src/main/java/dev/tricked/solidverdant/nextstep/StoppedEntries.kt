/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.model.TimeEntryType

/** A work entry that just stopped on a project, the only kind a calendar part can be linked to. */
data class StoppedEntry(val entryId: String, val projectId: String, val taskId: String?, val stoppedAtMs: Long)

/**
 * Where every stop path reports a stopped entry: Track, Review and the widget stop through
 * `TimeEntryRepository`, which publishes after its Room commit; the Quick Settings tile and the
 * tracking notification stop on the server directly and publish once it answers. The sync upload
 * of a queued stop does not publish, so a stop made offline is asked about once, not again later.
 * Pause ends the entry too but never asks; Stop from the paused state asks instead.
 *
 * It is a process-wide hook rather than an injected collaborator because those stops also run in
 * receivers and services started without any UI. [NextStepPrompter] installs the listener from
 * `Application.onCreate`, which runs before any of them, and synchronously, so no stop is missed
 * the way an early emission into a not-yet-collected flow would be.
 */
object StoppedEntries {
    @Volatile
    var listener: ((StoppedEntry) -> Unit)? = null

    @Volatile
    var signedOutListener: (() -> Unit)? = null

    /** Called by the sign-out cleanup, so prompts about the previous account's parts are dropped. */
    fun signedOut() {
        signedOutListener?.invoke()
    }

    fun publish(entry: TimeEntry, nowMs: Long = System.currentTimeMillis()) {
        if (entry.type != TimeEntryType.WORK) return
        publish(entry.id, entry.projectId, entry.taskId, nowMs)
    }

    /**
     * For Stop from a paused timer: Pause already ended the entry without asking, so the stop
     * reports the part the timer was on. [stopId] only has to be unique for that stop.
     */
    fun publish(stopId: String, projectId: String?, taskId: String?, nowMs: Long = System.currentTimeMillis()) {
        val project = projectId?.takeIf { it.isNotBlank() } ?: return
        listener?.invoke(StoppedEntry(stopId, project, taskId?.takeIf { it.isNotBlank() }, nowMs))
    }
}
