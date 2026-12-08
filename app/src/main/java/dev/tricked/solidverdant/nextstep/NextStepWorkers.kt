/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val BACKOFF_SECONDS = 30L
private val CONNECTED = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

/**
 * Looks up the part behind a stop made in the background or offline, then asks about it. A stop
 * whose part could not be found within [MAX_AGE_MS] is not asked about any more: by then the
 * person has moved on, and nothing on the calendar was changed.
 */
@HiltWorker
class NextStepLookupWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val prompter: NextStepPrompter,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val entryId = inputData.getString(KEY_ENTRY_ID) ?: return Result.failure()
        val projectId = inputData.getString(KEY_PROJECT_ID) ?: return Result.failure()
        val stoppedAtMs = inputData.getLong(KEY_STOPPED_AT_MS, 0L)
        if (System.currentTimeMillis() - stoppedAtMs > MAX_AGE_MS) return Result.success()
        val stopped = StoppedEntry(entryId, projectId, inputData.getString(KEY_TASK_ID), stoppedAtMs)
        return try {
            prompter.deliverIfSameAccount { prompter.buildPrompt(stopped, inputData.getString(KEY_CALENDAR_URL)) }
            Result.success()
        } catch (e: IOException) {
            Timber.d(e, "Shop calendar lookup failed")
            if (runAttemptCount + 1 >= MAX_ATTEMPTS) Result.success() else Result.retry()
        }
    }

    companion object {
        private const val KEY_ENTRY_ID = "entry_id"
        private const val KEY_PROJECT_ID = "project_id"
        private const val KEY_TASK_ID = "task_id"
        private const val KEY_STOPPED_AT_MS = "stopped_at_ms"
        private const val MAX_ATTEMPTS = 5
        private val MAX_AGE_MS = TimeUnit.HOURS.toMillis(2)
        private const val TAG = "next-step-lookup"

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
        }

        private const val KEY_CALENDAR_URL = "calendar_url"

        /** [calendarUrl] pins a reopened prompt to its calendar; null uses the setting at lookup time. */
        fun enqueue(context: Context, stopped: StoppedEntry, calendarUrl: String? = null) {
            val request = OneTimeWorkRequestBuilder<NextStepLookupWorker>()
                .addTag(TAG)
                .setConstraints(CONNECTED)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_ENTRY_ID to stopped.entryId,
                        KEY_PROJECT_ID to stopped.projectId,
                        KEY_TASK_ID to stopped.taskId,
                        KEY_STOPPED_AT_MS to stopped.stoppedAtMs,
                        KEY_CALENDAR_URL to calendarUrl,
                    ),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("next-step-lookup-${stopped.entryId}", ExistingWorkPolicy.KEEP, request)
        }
    }
}

/**
 * Sends one answer to the calendar. It waits for a connection, retries through server errors with
 * the same idempotency key so the change lands once, and reports a refusal (the part moved on, for
 * example) or a give-up as a notification, so a lost answer is never silent.
 */
@HiltWorker
class NextStepApplyWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted params: WorkerParameters,
    private val client: ShopCalendarClient,
    private val prompter: NextStepPrompter,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val baseUrl = inputData.getString(KEY_BASE_URL) ?: return Result.failure()
        val eventId = inputData.getLong(KEY_EVENT_ID, -1L)
        val itemId = inputData.getLong(KEY_ITEM_ID, -1L)
        val key = inputData.getString(KEY_IDEMPOTENCY) ?: return Result.failure()
        val partNumber = inputData.getString(KEY_PART_NUMBER).orEmpty()
        val change = inputData.getString(KEY_CHANGE)
            ?.let { runCatching { Json.decodeFromString(NextStepChange.serializer(), it) }.getOrNull() }
        if (eventId < 0 || itemId < 0 || change == null) return Result.failure()

        return when (val result = client.apply(baseUrl, eventId, itemId, change, key)) {
            ShopCalendarClient.ApplyResult.Done -> Result.success()
            ShopCalendarClient.ApplyResult.Retry -> if (runAttemptCount + 1 >= MAX_ATTEMPTS) {
                reportFailure(partNumber, reason = null, baseUrl = baseUrl)
                Result.failure()
            } else {
                Result.retry()
            }
            is ShopCalendarClient.ApplyResult.Refused -> {
                reportFailure(partNumber, result.message, baseUrl)
                Result.failure()
            }
        }
    }

    /** In the app and as a notification, so a refusal is seen even with notifications off. */
    private fun reportFailure(partNumber: String, reason: String?, baseUrl: String) {
        prompter.reportFailure(NextStepFailure(partNumber, reason, baseUrl))
        NextStepNotifications.showFailure(appContext, partNumber, reason, baseUrl)
    }

    companion object {
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_EVENT_ID = "event_id"
        private const val KEY_ITEM_ID = "item_id"
        private const val KEY_PART_NUMBER = "part_number"
        private const val KEY_CHANGE = "change"
        private const val KEY_IDEMPOTENCY = "idempotency_key"
        private const val MAX_ATTEMPTS = 8
        const val TAG = "next-step-apply"

        @Suppress("LongParameterList")
        fun enqueue(
            context: Context,
            baseUrl: String,
            eventId: Long,
            itemId: Long,
            partNumber: String,
            change: NextStepChange,
            idempotencyKey: String,
        ) {
            val request = OneTimeWorkRequestBuilder<NextStepApplyWorker>()
                .addTag(TAG)
                .setConstraints(CONNECTED)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_BASE_URL to baseUrl,
                        KEY_EVENT_ID to eventId,
                        KEY_ITEM_ID to itemId,
                        KEY_PART_NUMBER to partNumber,
                        KEY_CHANGE to Json.encodeToString(NextStepChange.serializer(), change),
                        KEY_IDEMPOTENCY to idempotencyKey,
                    ),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(idempotencyKey, ExistingWorkPolicy.KEEP, request)
        }
    }
}
