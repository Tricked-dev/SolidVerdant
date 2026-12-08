/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import dev.tricked.solidverdant.MainActivity
import dev.tricked.solidverdant.R
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * The prompt as a notification, for a stop made away from the app, and the report of an answer the
 * calendar did not take. Android shows at most three actions, which is as many choices as a part
 * ever has; swiping the prompt away is "not yet".
 */
object NextStepNotifications {
    private const val CHANNEL_ID = "next_step"
    private const val FAILURE_NOTIFICATION_ID = 3002

    /** Every prompt uses this id; its tag is the stopped entry's id, so prompts never collide. */
    private const val PROMPT_NOTIFICATION_ID = 3001
    private const val MAX_ACTIONS = 3
    private const val REQ_OPEN_APP = 30
    private const val REQ_OPEN_CALENDAR = 31
    const val ACTION_OPEN_PROMPT = "dev.tricked.solidverdant.nextstep.OPEN_PROMPT"
    const val EXTRA_ENTRY_ID = "next_step_entry_id"
    const val EXTRA_PROJECT_ID = "next_step_project_id"
    const val EXTRA_TASK_ID = "next_step_task_id"
    const val EXTRA_BASE_URL = "next_step_base_url"

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.next_step_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply { description = context.getString(R.string.next_step_channel_description) }
        manager.createNotificationChannel(channel)
    }

    fun showPrompt(context: Context, prompt: NextStepPrompt) {
        ensureChannel(context)
        val resources = context.resources
        val part = prompt.part
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(NextStepText.title(resources, part))
            .setContentText(NextStepText.jobLine(resources, part))
            .setContentIntent(openPromptIntent(context, prompt) ?: openAppIntent(context))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            // Part numbers and customers are work data; keep them off the lock screen.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_timer)
                    .setContentTitle(resources.getString(R.string.next_step_title_unnamed))
                    .build(),
            )
        prompt.choices.take(MAX_ACTIONS).forEachIndexed { index, choice ->
            builder.addAction(R.drawable.ic_timer, NextStepText.choice(resources, choice), choiceIntent(context, prompt, choice, index))
        }
        try {
            NotificationManagerCompat.from(context).notify(prompt.entryId, PROMPT_NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            Timber.w(e, "Next-step prompt notification suppressed: notification permission missing")
        }
    }

    fun showFailure(context: Context, partNumber: String, reason: String?, baseUrl: String) {
        ensureChannel(context)
        val title = if (partNumber.isBlank()) {
            context.getString(R.string.next_step_failed_title_unnamed)
        } else {
            context.getString(R.string.next_step_failed_title, partNumber)
        }
        val body = reason?.takeIf { it.isNotBlank() } ?: context.getString(R.string.next_step_failed_text)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openCalendarIntent(context, baseUrl) ?: openAppIntent(context))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        notify(context, FAILURE_NOTIFICATION_ID, builder)
    }

    fun cancelPrompt(context: Context, entryId: String) {
        NotificationManagerCompat.from(context).cancel(entryId, PROMPT_NOTIFICATION_ID)
    }

    /** Clears every prompt notification, for sign-out. */
    fun cancelAllPrompts(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.activeNotifications
            .filter { it.id == PROMPT_NOTIFICATION_ID }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    private fun notify(context: Context, id: Int, builder: NotificationCompat.Builder) {
        try {
            NotificationManagerCompat.from(context).notify(id, builder.build())
        } catch (e: SecurityException) {
            Timber.w(e, "Next-step notification suppressed: notification permission missing")
        }
    }

    private fun choiceIntent(context: Context, prompt: NextStepPrompt, choice: NextStepChoice, index: Int): PendingIntent {
        val part = prompt.part
        val intent = Intent(context, NextStepActionReceiver::class.java).apply {
            action = NextStepActionReceiver.ACTION_CHOOSE
            // The data makes each prompt's and choice's PendingIntent distinct, so posting one
            // prompt never rewrites the actions of another.
            data = Uri.Builder().scheme("solidverdant-next-step").authority("prompt")
                .appendPath(prompt.entryId).appendPath(index.toString()).build()
            putExtra(NextStepActionReceiver.EXTRA_ENTRY_ID, prompt.entryId)
            putExtra(NextStepActionReceiver.EXTRA_BASE_URL, prompt.baseUrl)
            putExtra(NextStepActionReceiver.EXTRA_EVENT_ID, part.eventId)
            putExtra(NextStepActionReceiver.EXTRA_ITEM_ID, part.itemId)
            putExtra(NextStepActionReceiver.EXTRA_PART_NUMBER, part.partNumber)
            putExtra(NextStepActionReceiver.EXTRA_CHANGE, Json.encodeToString(NextStepChange.serializer(), choice.change))
            // One key per prompt, shared with the in-app sheet: the calendar takes one answer.
            putExtra(NextStepActionReceiver.EXTRA_IDEMPOTENCY_KEY, NextStepPrompter.idempotencyKey(prompt.entryId))
        }
        return PendingIntent.getBroadcast(
            context,
            index,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Opens the app on this prompt, asking again even if the process has died since it was posted. */
    private fun openPromptIntent(context: Context, prompt: NextStepPrompt): PendingIntent? {
        val projectId = prompt.projectId ?: return null
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_PROMPT
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Makes each prompt's PendingIntent distinct without a data URI the app reads as a deep link.
            identifier = prompt.entryId
            putExtra(EXTRA_ENTRY_ID, prompt.entryId)
            putExtra(EXTRA_PROJECT_ID, projectId)
            putExtra(EXTRA_TASK_ID, prompt.taskId)
            putExtra(EXTRA_BASE_URL, prompt.baseUrl)
        }
        return PendingIntent.getActivity(context, REQ_OPEN_APP, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        REQ_OPEN_APP,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun openCalendarIntent(context: Context, baseUrl: String): PendingIntent? {
        val base = ShopCalendarClient.parseBaseUrl(baseUrl) ?: return null
        val calendar = base.newBuilder().addPathSegment("calendar").build().toString().toUri()
        return PendingIntent.getActivity(
            context,
            REQ_OPEN_CALENDAR,
            Intent(Intent.ACTION_VIEW, calendar).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
