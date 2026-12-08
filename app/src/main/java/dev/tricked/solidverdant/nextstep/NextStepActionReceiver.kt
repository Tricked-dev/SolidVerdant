/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.serialization.json.Json
import javax.inject.Inject

/** Sends the choice tapped on a prompt notification, then clears that prompt everywhere. */
@AndroidEntryPoint
class NextStepActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var prompter: NextStepPrompter

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CHOOSE) return
        val entryId = intent.getStringExtra(EXTRA_ENTRY_ID) ?: return
        // Clears the notification and the in-app copy. Not gated on the result: after a process
        // restart the in-app queue is empty, but the tapped answer still has to be sent.
        prompter.claim(entryId)
        val baseUrl = intent.getStringExtra(EXTRA_BASE_URL)
        val eventId = intent.getLongExtra(EXTRA_EVENT_ID, -1L)
        val itemId = intent.getLongExtra(EXTRA_ITEM_ID, -1L)
        val key = intent.getStringExtra(EXTRA_IDEMPOTENCY_KEY)
        val change = intent.getStringExtra(EXTRA_CHANGE)
            ?.let { runCatching { Json.decodeFromString(NextStepChange.serializer(), it) }.getOrNull() }
        if (baseUrl == null || eventId < 0 || itemId < 0 || key == null || change == null) return

        NextStepApplyWorker.enqueue(
            context = context,
            baseUrl = baseUrl,
            eventId = eventId,
            itemId = itemId,
            partNumber = intent.getStringExtra(EXTRA_PART_NUMBER).orEmpty(),
            change = change,
            idempotencyKey = key,
        )
    }

    companion object {
        const val ACTION_CHOOSE = "dev.tricked.solidverdant.nextstep.CHOOSE"
        const val EXTRA_ENTRY_ID = "entry_id"
        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_EVENT_ID = "event_id"
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_PART_NUMBER = "part_number"
        const val EXTRA_CHANGE = "change"
        const val EXTRA_IDEMPOTENCY_KEY = "idempotency_key"
    }
}
