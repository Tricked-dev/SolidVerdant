/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.tricked.solidverdant.data.local.SettingsDataStore
import dev.tricked.solidverdant.data.local.db.CatalogDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val RECENT_ENTRY_LIMIT = 32

/**
 * Asks, after a timer on a shop calendar part stops, what happens to the part next.
 *
 * With the app on screen the question is the in-app sheet ([prompts]); otherwise, as after a stop
 * from the tile or the notification, it is a notification with the choices as actions. Looking the
 * part up needs the calendar, so a stop made offline or in the background is looked up by
 * [NextStepLookupWorker] once the network is there. An answer is sent by [NextStepApplyWorker],
 * which keeps retrying through a lost connection and reports a refusal.
 *
 * Nothing is changed on the calendar without a tap, and dismissing leaves the part as it was.
 */
@Singleton
class NextStepPrompter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsDataStore,
    private val catalogDao: CatalogDao,
    private val client: ShopCalendarClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _prompts = MutableStateFlow<List<NextStepPrompt>>(emptyList())
    private val _failures = MutableStateFlow<List<NextStepFailure>>(emptyList())
    private val recentEntryIds = LinkedHashSet<String>()

    /** Bumped by sign-out, so a lookup still running when the account left is not delivered. */
    @Volatile
    private var accountGeneration = 0

    /**
     * Questions not answered yet, oldest first. The app shows the first as the sheet. A prompt also
     * posted as a notification stays here, so it is still asked in the app when notifications are
     * off or the notification was missed; answering either way clears both.
     */
    val prompts: StateFlow<List<NextStepPrompt>> = _prompts.asStateFlow()

    /** Answers the calendar refused, shown in the app so they are seen with notifications off too. */
    val failures: StateFlow<List<NextStepFailure>> = _failures.asStateFlow()

    @Volatile
    var isUiVisible: Boolean = false
        private set

    init {
        // Created from Application.onCreate, before any receiver, service or tile can stop a timer.
        StoppedEntries.listener = ::onStopped
        StoppedEntries.signedOutListener = ::clearForSignOut
    }

    /** Sign-out: a prompt names the part the previous account worked on, so none outlive it. */
    private fun clearForSignOut() {
        accountGeneration++
        _prompts.value = emptyList()
        _failures.value = emptyList()
        synchronized(recentEntryIds) { recentEntryIds.clear() }
        NextStepLookupWorker.cancelAll(context)
        NextStepNotifications.cancelAllPrompts(context)
    }

    fun setUiVisible(visible: Boolean) {
        isUiVisible = visible
    }

    internal fun onStopped(stopped: StoppedEntry) {
        // A stop can be reported twice, for example when the UI resolves a retired local id.
        synchronized(recentEntryIds) {
            if (!recentEntryIds.add(stopped.entryId)) return
            if (recentEntryIds.size > RECENT_ENTRY_LIMIT) recentEntryIds.remove(recentEntryIds.first())
        }
        if (!isUiVisible) {
            NextStepLookupWorker.enqueue(context, stopped)
            return
        }
        val generation = accountGeneration
        scope.launch {
            val prompt = try {
                buildPrompt(stopped)
            } catch (e: IOException) {
                Timber.d(e, "Shop calendar unreachable after a stop; looking the part up later")
                // Not for an account that signed out while this lookup ran.
                if (generation == accountGeneration) NextStepLookupWorker.enqueue(context, stopped)
                return@launch
            }
            if (generation == accountGeneration) prompt?.let(::deliver)
        }
    }

    /**
     * The question for a stopped entry, or null when the prompt is off, the project is on no
     * calendar part, or the part has nothing left to decide. Throws [IOException] when the calendar
     * cannot be reached.
     */
    suspend fun buildPrompt(stopped: StoppedEntry, calendarUrl: String? = null): NextStepPrompt? {
        if (!settings.nextStepEnabled.first()) return null
        // A reopened prompt stays on the calendar it came from, even if the setting changed since.
        val baseUrl = calendarUrl ?: settings.shopCalendarUrl.first()
        if (ShopCalendarClient.parseBaseUrl(baseUrl) == null) return null
        val part = client.findPart(baseUrl, stopped.projectId) ?: return null
        val taskName = stopped.taskId?.let { catalogDao.getTaskName(it) }
        val choices = NextStepRules.choicesFor(part, taskName)
        if (choices.isEmpty()) return null
        return NextStepPrompt(stopped.entryId, baseUrl, part, choices, stopped.projectId, stopped.taskId)
    }

    /**
     * Asks again about a stop whose notification was opened. After process death the in-app queue
     * is empty, so the part is looked up again rather than leaving the tap with nothing to show.
     */
    fun reask(entryId: String, projectId: String, taskId: String?, calendarUrl: String) {
        val stopped = StoppedEntry(entryId, projectId, taskId, System.currentTimeMillis())
        val generation = accountGeneration
        scope.launch {
            try {
                deliverIfSameAccount { buildPrompt(stopped, calendarUrl) }
            } catch (e: IOException) {
                Timber.d(e, "Shop calendar unreachable when reopening a prompt; looking the part up later")
                if (generation == accountGeneration) NextStepLookupWorker.enqueue(context, stopped, calendarUrl)
            }
        }
    }

    fun reportFailure(failure: NextStepFailure) {
        _failures.update { it + failure }
    }

    fun dismissFailure(failure: NextStepFailure) {
        _failures.update { it - failure }
    }

    /** Builds a prompt and delivers it unless a sign-out happened while it was being built. */
    suspend fun deliverIfSameAccount(build: suspend () -> NextStepPrompt?) {
        val generation = accountGeneration
        val prompt = build() ?: return
        if (generation == accountGeneration) deliver(prompt)
    }

    /** Queues [prompt] for the app, and posts it as a notification while the app is away. */
    fun deliver(prompt: NextStepPrompt) {
        _prompts.update { queued -> if (queued.any { it.entryId == prompt.entryId }) queued else queued + prompt }
        if (!isUiVisible) NextStepNotifications.showPrompt(context, prompt)
    }

    /** Sends [choice] once: a repeated or stale tap on an answered prompt sends nothing. */
    fun choose(prompt: NextStepPrompt, choice: NextStepChoice) {
        if (!claim(prompt.entryId)) return
        NextStepApplyWorker.enqueue(
            context = context,
            // The calendar the part was found on, even if the setting has changed since.
            baseUrl = prompt.baseUrl,
            eventId = prompt.part.eventId,
            itemId = prompt.part.itemId,
            partNumber = prompt.part.partNumber,
            change = choice.change,
            idempotencyKey = idempotencyKey(prompt.entryId),
        )
    }

    fun dismiss(prompt: NextStepPrompt) {
        claim(prompt.entryId)
    }

    /** Takes the prompt for [entryId] off the queue and its notification; false when already gone. */
    fun claim(entryId: String): Boolean {
        var claimed = false
        _prompts.update { queued ->
            claimed = queued.any { it.entryId == entryId }
            queued.filterNot { it.entryId == entryId }
        }
        NextStepNotifications.cancelPrompt(context, entryId)
        return claimed
    }

    companion object {
        private val KEY_UNSAFE = Regex("[^a-zA-Z0-9:_-]")
        private const val KEY_MAX = 128

        /**
         * One key per prompt, kept across retries and shared by the sheet and the notification, so
         * the calendar takes one answer for a stop: a second, different answer is refused as a
         * reused key instead of also being applied.
         */
        fun idempotencyKey(entryId: String): String = "solidverdant:${entryId.replace(KEY_UNSAFE, "_")}".take(KEY_MAX)
    }
}
