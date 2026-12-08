/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.tricked.solidverdant.BuildConfig
import dev.tricked.solidverdant.data.model.Membership
import dev.tricked.solidverdant.data.model.Project
import dev.tricked.solidverdant.data.model.Tag
import dev.tricked.solidverdant.data.model.Task
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.model.User
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

enum class AppThemeMode {
    SYSTEM,
    LIGHT,
    NEO,
}

/**
 * DataStore for app settings
 */
@Singleton
class SettingsDataStore @Inject constructor(@ApplicationContext private val context: Context) {
    private val dataStore = context.settingsDataStore
    private val immediateCache = context.getSharedPreferences("immediate_ui_cache", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Change token for the synchronous [immediateCache] auth entries. The immediate cache has no
     * built-in change-notification path, so [cacheAuth]/[clearCachedData] bump this counter to let
     * [observeCachedAuth] re-read and re-emit. The synchronous read is intentional (first-frame
     * pattern); we only need a signal that something changed.
     */
    private val authCacheChanges = MutableStateFlow(0)

    init {
        // Warm the SharedPreferences file on a background thread so the synchronous
        // getCachedAppTheme() read during MainActivity.onCreate (first frame) is served from the
        // in-memory map instead of blocking the main thread on the initial disk load.
        Thread {
            @Suppress("UNUSED_VARIABLE")
            val warm = immediateCache.all
        }.apply {
            name = "settings-cache-warmup"
            priority = Thread.MIN_PRIORITY
            isDaemon = true
            start()
        }
    }

    companion object {
        private const val CONTINUE_ENTRY_JSON = "continue_entry_json"
        private const val USER_JSON = "user_json"
        private const val MEMBERSHIPS_JSON = "memberships_json"
        private const val CURRENT_MEMBERSHIP_ID = "current_membership_id"
        private const val CACHED_APP_THEME = "app_theme"
        private const val CACHED_AUTO_CLEAR_ENTRY_FIELDS_AFTER_STOP = "auto_clear_entry_fields_after_stop"
        private const val CACHED_CLEAR_DESCRIPTION_AFTER_STOP = "clear_description_after_stop"
        private const val LEGACY_CACHED_KEEP_ENTRY_FIELDS_AFTER_STOP = "keep_entry_fields_after_stop"
        private const val TRACKING_STATE_JSON = "tracking_state_json"
        private const val TRACKING_DRAFT_JSON = "tracking_draft_json"
        private const val REVIEW_BADGE_COUNT_PREFIX = "review_badge_count_"
        private val ALWAYS_SHOW_NOTIFICATION = booleanPreferencesKey("always_show_notification")
        private val APP_THEME = stringPreferencesKey("app_theme")
        private val OPTIMISTIC_REFRESH = booleanPreferencesKey("optimistic_refresh")
        private val NEXT_STEP_ENABLED = booleanPreferencesKey("next_step_enabled")
        private val SHOP_CALENDAR_URL = stringPreferencesKey("shop_calendar_url")
        private val LIVE_UPDATE_ENABLED = booleanPreferencesKey("live_update_enabled")
        private val AUTO_CLEAR_ENTRY_FIELDS_AFTER_STOP = booleanPreferencesKey("auto_clear_entry_fields_after_stop")
        private val CLEAR_DESCRIPTION_AFTER_STOP = booleanPreferencesKey("clear_description_after_stop")
        private val LEGACY_KEEP_ENTRY_FIELDS_AFTER_STOP = booleanPreferencesKey("keep_entry_fields_after_stop")
        private val LONG_TIMER_HOURS = intPreferencesKey("long_timer_hours")
        private val LONG_TIMER_WARNING_DEADLINE_EPOCH_MS = longPreferencesKey("long_timer_warning_deadline_epoch_ms")
        private val LONG_TIMER_WARNING_ENTRY_START_EPOCH_MS = longPreferencesKey("long_timer_warning_entry_start_epoch_ms")
        private val WIDGET_IS_TRACKING = booleanPreferencesKey("widget_is_tracking")
        private val WIDGET_START_TIME = longPreferencesKey("widget_start_time")
        private val WIDGET_PROJECT_NAME = stringPreferencesKey("widget_project_name")
        private val WIDGET_TASK_NAME = stringPreferencesKey("widget_task_name")
        private val WIDGET_DESCRIPTION = stringPreferencesKey("widget_description")

        // --- Phase 2 review-loop preferences (local only; survive logout like other prefs) ---
        private val REMINDER_ENABLED = booleanPreferencesKey("reminder_enabled")
        private val REMINDER_MINUTE_OF_DAY = intPreferencesKey("reminder_minute_of_day")
        private val END_OF_DAY_REVIEW_ENABLED = booleanPreferencesKey("end_of_day_review_enabled")
        private val CALENDAR_OVERLAY_ENABLED = booleanPreferencesKey("calendar_overlay_enabled")
        private val SELECTED_CALENDAR_IDS = stringSetPreferencesKey("selected_calendar_ids")
        private val CALENDAR_SNAP_MINUTES = intPreferencesKey("calendar_snap_minutes")
        private val CALENDAR_START_HOUR = intPreferencesKey("calendar_start_hour")
        private val CALENDAR_END_HOUR = intPreferencesKey("calendar_end_hour")
        private val CALENDAR_DENSITY = stringPreferencesKey("calendar_density")

        /** Default reminder time: 17:00 local, expressed as minutes since midnight. */
        const val DEFAULT_REMINDER_MINUTE_OF_DAY: Int = 17 * 60
        const val DEFAULT_LONG_TIMER_HOURS = 4
        const val MIN_LONG_TIMER_HOURS = 1
        const val MAX_LONG_TIMER_HOURS = 24
        const val MINUTE_OF_DAY_START = 0
        const val MAX_MINUTE_OF_DAY = 1439

        @Volatile
        private var instance: SettingsDataStore? = null

        /**
         * Get singleton instance (for use in widgets where Hilt injection is not available)
         */
        fun getInstance(context: Context): SettingsDataStore = instance ?: synchronized(this) {
            instance ?: SettingsDataStore(context.applicationContext).also { instance = it }
        }
    }

    /** Read synchronously so the continue card can exist on the first rendered frame. */
    fun getCachedContinueEntry(): TimeEntry? = immediateCache.getString(CONTINUE_ENTRY_JSON, null)?.let { encoded ->
        runCatching { json.decodeFromString<TimeEntry>(encoded) }.getOrNull()
    }

    fun cacheContinueEntry(entry: TimeEntry?) {
        immediateCache.edit().apply {
            if (entry == null) {
                remove(CONTINUE_ENTRY_JSON)
            } else {
                putString(CONTINUE_ENTRY_JSON, json.encodeToString(entry))
            }
        }.apply()
    }

    data class CachedAuth(val user: User, val memberships: List<Membership>, val currentMembershipId: String?)

    fun getCachedAuth(): CachedAuth? = runCatching {
        val user = json.decodeFromString<User>(immediateCache.getString(USER_JSON, null) ?: return null)
        val memberships = json.decodeFromString<List<Membership>>(
            immediateCache.getString(MEMBERSHIPS_JSON, null) ?: return null,
        )
        CachedAuth(user, memberships, immediateCache.getString(CURRENT_MEMBERSHIP_ID, null))
    }.getOrNull()

    fun cacheAuth(user: User, memberships: List<Membership>, currentMembershipId: String?) {
        immediateCache.edit()
            .putString(USER_JSON, json.encodeToString(user))
            .putString(MEMBERSHIPS_JSON, json.encodeToString(memberships))
            .apply {
                if (currentMembershipId == null) {
                    remove(CURRENT_MEMBERSHIP_ID)
                } else {
                    putString(CURRENT_MEMBERSHIP_ID, currentMembershipId)
                }
            }
            .apply()
        authCacheChanges.value += 1
    }

    /**
     * Emits the current [getCachedAuth] immediately and re-emits whenever the cached auth changes
     * (via [cacheAuth]/[clearCachedData]). The read is synchronous by design (first-frame pattern).
     */
    fun observeCachedAuth(): Flow<CachedAuth?> = authCacheChanges.map { getCachedAuth() }

    fun cacheCurrentMembership(id: String) {
        immediateCache.edit().putString(CURRENT_MEMBERSHIP_ID, id).apply()
    }

    fun getCachedAppTheme(): AppThemeMode = immediateCache.getString(CACHED_APP_THEME, null)
        ?.let { stored -> AppThemeMode.entries.find { it.name == stored } }
        ?: AppThemeMode.SYSTEM

    @Serializable
    data class CachedTrackingState(
        val organizationId: String,
        val timeEntries: List<TimeEntry>,
        val projects: List<Project>,
        val clients: List<dev.tricked.solidverdant.data.model.Client> = emptyList(),
        val tasks: List<Task>,
        val tags: List<Tag>,
        val activeEntry: TimeEntry?,
        val overlapCount: Int = 0,
    )

    @Serializable
    data class CachedTrackingDraft(
        val organizationId: String,
        val description: String = "",
        val projectId: String? = null,
        val taskId: String? = null,
    )

    fun getCachedTrackingState(): CachedTrackingState? = immediateCache.getString(TRACKING_STATE_JSON, null)?.let { encoded ->
        runCatching { json.decodeFromString<CachedTrackingState>(encoded) }.getOrNull()
    }

    fun cacheTrackingState(state: CachedTrackingState) {
        immediateCache.edit()
            .putString(TRACKING_STATE_JSON, json.encodeToString(state))
            .apply()
    }

    fun getCachedTrackingDraft(): CachedTrackingDraft? = immediateCache.getString(TRACKING_DRAFT_JSON, null)?.let { encoded ->
        runCatching { json.decodeFromString<CachedTrackingDraft>(encoded) }.getOrNull()
    }

    fun cacheTrackingDraft(draft: CachedTrackingDraft?) {
        immediateCache.edit().apply {
            if (draft == null) {
                remove(TRACKING_DRAFT_JSON)
            } else {
                putString(TRACKING_DRAFT_JSON, json.encodeToString(draft))
            }
        }.apply()
    }

    fun getCachedReviewBadgeCount(organizationId: String): Int = immediateCache.getInt(REVIEW_BADGE_COUNT_PREFIX + organizationId, 0)

    fun cacheReviewBadgeCount(organizationId: String, count: Int) {
        immediateCache.edit()
            .putInt(REVIEW_BADGE_COUNT_PREFIX + organizationId, count.coerceAtLeast(0))
            .apply()
    }

    /** Clear cached account data while preserving the user's app preferences. */
    suspend fun clearCachedData() {
        immediateCache.edit().clear().apply()
        authCacheChanges.value += 1
        dataStore.edit(::clearWidgetState)
    }

    private fun clearWidgetState(preferences: MutablePreferences) {
        preferences.remove(WIDGET_IS_TRACKING)
        preferences.remove(WIDGET_START_TIME)
        preferences.remove(WIDGET_PROJECT_NAME)
        preferences.remove(WIDGET_TASK_NAME)
        preferences.remove(WIDGET_DESCRIPTION)
    }

    /**
     * Flow that emits whether to always show notifications
     */
    val alwaysShowNotification: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[ALWAYS_SHOW_NOTIFICATION] ?: false // Default to false
    }.distinctUntilChanged()

    val appTheme: Flow<AppThemeMode> = dataStore.data.map { preferences ->
        preferences[APP_THEME]
            ?.let { stored -> AppThemeMode.entries.find { it.name == stored } }
            ?: AppThemeMode.SYSTEM
    }.distinctUntilChanged()

    val optimisticRefresh: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[OPTIMISTIC_REFRESH] ?: true
    }.distinctUntilChanged()

    /** Ask what happens to a shop calendar part after its timer stops. On where the build names a calendar. */
    val nextStepEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[NEXT_STEP_ENABLED] ?: BuildConfig.DEFAULT_SHOP_CALENDAR_URL.isNotBlank()
    }.distinctUntilChanged()

    /** The NovaPro ERP address whose calendar the next-step prompt reads and updates. */
    val shopCalendarUrl: Flow<String> = dataStore.data.map { preferences ->
        preferences[SHOP_CALENDAR_URL] ?: BuildConfig.DEFAULT_SHOP_CALENDAR_URL
    }.distinctUntilChanged()

    /** Whether active timer notifications may request Android 16+ Live Update promotion. */
    val liveUpdateEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[LIVE_UPDATE_ENABLED] ?: false
    }.distinctUntilChanged()

    /** Clear description, project, and task after stopping. Defaults on. */
    val autoClearEntryFieldsAfterStop: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[AUTO_CLEAR_ENTRY_FIELDS_AFTER_STOP]
            ?: preferences[LEGACY_KEEP_ENTRY_FIELDS_AFTER_STOP]?.not()
            ?: true
    }.distinctUntilChanged()

    fun getCachedAutoClearEntryFieldsAfterStop(): Boolean = when {
        immediateCache.contains(CACHED_AUTO_CLEAR_ENTRY_FIELDS_AFTER_STOP) ->
            immediateCache.getBoolean(CACHED_AUTO_CLEAR_ENTRY_FIELDS_AFTER_STOP, true)
        immediateCache.contains(LEGACY_CACHED_KEEP_ENTRY_FIELDS_AFTER_STOP) ->
            !immediateCache.getBoolean(LEGACY_CACHED_KEEP_ENTRY_FIELDS_AFTER_STOP, false)
        else -> true
    }

    /** Clear only the description after stopping when full auto-clear is disabled. Defaults off. */
    val clearDescriptionAfterStop: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[CLEAR_DESCRIPTION_AFTER_STOP] ?: false
    }.distinctUntilChanged()

    fun getCachedClearDescriptionAfterStop(): Boolean = immediateCache.getBoolean(CACHED_CLEAR_DESCRIPTION_AFTER_STOP, false)

    val longTimerHours: Flow<Int> = dataStore.data.map { it[LONG_TIMER_HOURS] ?: DEFAULT_LONG_TIMER_HOURS }.distinctUntilChanged()

    /**
     * Deadline (epoch millis) at which the forgotten-timer warning should next fire, plus the
     * start time (epoch millis) of the running entry it was scheduled for. Persisting this lets a
     * [dev.tricked.solidverdant.service.LongTimerWarningWorker] restore the warning after process
     * death instead of relying on an in-memory `delay()` inside the service.
     */
    data class LongTimerWarningDeadline(val deadlineEpochMs: Long, val entryStartEpochMs: Long)

    val longTimerWarningDeadline: Flow<LongTimerWarningDeadline?> = dataStore.data.map { preferences ->
        val deadline = preferences[LONG_TIMER_WARNING_DEADLINE_EPOCH_MS] ?: return@map null
        val entryStart = preferences[LONG_TIMER_WARNING_ENTRY_START_EPOCH_MS] ?: return@map null
        LongTimerWarningDeadline(deadline, entryStart)
    }.distinctUntilChanged()

    /** Persist the next warning deadline for the entry that started at [entryStartEpochMs]. */
    suspend fun setLongTimerWarningDeadline(deadlineEpochMs: Long, entryStartEpochMs: Long) {
        dataStore.edit { preferences ->
            preferences[LONG_TIMER_WARNING_DEADLINE_EPOCH_MS] = deadlineEpochMs
            preferences[LONG_TIMER_WARNING_ENTRY_START_EPOCH_MS] = entryStartEpochMs
        }
    }

    /** Clear the persisted deadline, e.g. when the timer stops or is paused. */
    suspend fun clearLongTimerWarningDeadline() {
        dataStore.edit { preferences ->
            preferences.remove(LONG_TIMER_WARNING_DEADLINE_EPOCH_MS)
            preferences.remove(LONG_TIMER_WARNING_ENTRY_START_EPOCH_MS)
        }
    }

    suspend fun getAppTheme(): AppThemeMode = appTheme.first()

    /**
     * Set whether to always show notifications
     */
    suspend fun setAlwaysShowNotification(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[ALWAYS_SHOW_NOTIFICATION] = enabled
        }
    }

    suspend fun setAppTheme(theme: AppThemeMode) {
        immediateCache.edit().putString(CACHED_APP_THEME, theme.name).apply()
        dataStore.edit { preferences -> preferences[APP_THEME] = theme.name }
    }

    suspend fun setOptimisticRefresh(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[OPTIMISTIC_REFRESH] = enabled }
    }

    suspend fun setNextStepEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[NEXT_STEP_ENABLED] = enabled }
    }

    suspend fun setShopCalendarUrl(url: String) {
        dataStore.edit { preferences -> preferences[SHOP_CALENDAR_URL] = url.trim() }
    }

    suspend fun setLiveUpdateEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[LIVE_UPDATE_ENABLED] = enabled }
    }

    suspend fun setAutoClearEntryFieldsAfterStop(enabled: Boolean) {
        immediateCache.edit()
            .putBoolean(CACHED_AUTO_CLEAR_ENTRY_FIELDS_AFTER_STOP, enabled)
            .remove(LEGACY_CACHED_KEEP_ENTRY_FIELDS_AFTER_STOP)
            .apply()
        dataStore.edit { preferences ->
            preferences[AUTO_CLEAR_ENTRY_FIELDS_AFTER_STOP] = enabled
            preferences.remove(LEGACY_KEEP_ENTRY_FIELDS_AFTER_STOP)
        }
    }

    suspend fun setClearDescriptionAfterStop(enabled: Boolean) {
        immediateCache.edit().putBoolean(CACHED_CLEAR_DESCRIPTION_AFTER_STOP, enabled).apply()
        dataStore.edit { preferences -> preferences[CLEAR_DESCRIPTION_AFTER_STOP] = enabled }
    }

    suspend fun setLongTimerHours(hours: Int) {
        require(hours in MIN_LONG_TIMER_HOURS..MAX_LONG_TIMER_HOURS)
        dataStore.edit { it[LONG_TIMER_HOURS] = hours }
    }

    // --- Phase 2 review-loop preferences ---

    /** Whether tracking reminders are enabled. Defaults to false (opt-in). */
    val reminderEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[REMINDER_ENABLED] ?: false
    }.distinctUntilChanged()

    /** Reminder time expressed as minutes since local midnight (0..1439). */
    val reminderMinuteOfDay: Flow<Int> = dataStore.data.map { preferences ->
        preferences[REMINDER_MINUTE_OF_DAY] ?: DEFAULT_REMINDER_MINUTE_OF_DAY
    }.distinctUntilChanged()

    /** Whether the optional end-of-day review notification is enabled. Defaults to false. */
    val endOfDayReviewEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[END_OF_DAY_REVIEW_ENABLED] ?: false
    }.distinctUntilChanged()

    /** Whether the device-calendar overlay is enabled. Defaults to false (requires permission). */
    val calendarOverlayEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[CALENDAR_OVERLAY_ENABLED] ?: false
    }.distinctUntilChanged()

    /** IDs of the device calendars the user selected for the overlay. Defaults to empty. */
    val selectedCalendarIds: Flow<Set<String>> = dataStore.data.map { preferences ->
        preferences[SELECTED_CALENDAR_IDS] ?: emptySet()
    }.distinctUntilChanged()

    val calendarSnapMinutes: Flow<Int> = dataStore.data.map { preferences ->
        preferences[CALENDAR_SNAP_MINUTES] ?: 15
    }.distinctUntilChanged()

    val calendarStartHour: Flow<Int> = dataStore.data.map { preferences ->
        preferences[CALENDAR_START_HOUR] ?: 0
    }.distinctUntilChanged()

    val calendarEndHour: Flow<Int> = dataStore.data.map { preferences ->
        preferences[CALENDAR_END_HOUR] ?: 24
    }.distinctUntilChanged()

    val calendarDensity: Flow<String> = dataStore.data.map { preferences ->
        preferences[CALENDAR_DENSITY] ?: "COMFORTABLE"
    }.distinctUntilChanged()

    suspend fun setReminderEnabled(enabled: Boolean) {
        dataStore.edit { it[REMINDER_ENABLED] = enabled }
    }

    suspend fun setReminderMinuteOfDay(minuteOfDay: Int) {
        require(minuteOfDay in MINUTE_OF_DAY_START..MAX_MINUTE_OF_DAY)
        dataStore.edit { it[REMINDER_MINUTE_OF_DAY] = minuteOfDay }
    }

    suspend fun setEndOfDayReviewEnabled(enabled: Boolean) {
        dataStore.edit { it[END_OF_DAY_REVIEW_ENABLED] = enabled }
    }

    suspend fun setCalendarOverlayEnabled(enabled: Boolean) {
        dataStore.edit { it[CALENDAR_OVERLAY_ENABLED] = enabled }
    }

    suspend fun setSelectedCalendarIds(ids: Set<String>) {
        dataStore.edit { it[SELECTED_CALENDAR_IDS] = ids }
    }

    suspend fun setCalendarSnapMinutes(minutes: Int) {
        require(minutes in setOf(1, 5, 10, 15, 30, 60))
        dataStore.edit { it[CALENDAR_SNAP_MINUTES] = minutes }
    }

    suspend fun setCalendarHours(startHour: Int, endHour: Int) {
        require(startHour in 0..23 && endHour in 1..24 && startHour < endHour)
        dataStore.edit {
            it[CALENDAR_START_HOUR] = startHour
            it[CALENDAR_END_HOUR] = endHour
        }
    }

    suspend fun setCalendarDensity(density: String) {
        require(density in setOf("COMPACT", "COMFORTABLE", "SPACIOUS"))
        dataStore.edit { it[CALENDAR_DENSITY] = density }
    }

    /** Persist the calendar grid as one snapshot so its combined observer never sees a partial update. */
    suspend fun setCalendarGridSettings(snapMinutes: Int, startHour: Int, endHour: Int, density: String) {
        require(snapMinutes in setOf(1, 5, 10, 15, 30, 60))
        require(startHour in 0..23 && endHour in 1..24 && startHour < endHour)
        require(density in setOf("COMPACT", "COMFORTABLE", "SPACIOUS"))
        dataStore.edit {
            it[CALENDAR_SNAP_MINUTES] = snapMinutes
            it[CALENDAR_START_HOUR] = startHour
            it[CALENDAR_END_HOUR] = endHour
            it[CALENDAR_DENSITY] = density
        }
    }

    /**
     * Widget state data class
     */
    data class WidgetState(
        val isTracking: Boolean = false,
        val startTimeEpochMillis: Long = 0,
        val projectName: String? = null,
        val taskName: String? = null,
        val description: String? = null,
    )

    /**
     * Flow that emits the current widget state
     */
    val widgetState: Flow<WidgetState> = dataStore.data.map { preferences ->
        WidgetState(
            isTracking = preferences[WIDGET_IS_TRACKING] ?: false,
            startTimeEpochMillis = preferences[WIDGET_START_TIME] ?: 0,
            projectName = preferences[WIDGET_PROJECT_NAME],
            taskName = preferences[WIDGET_TASK_NAME],
            description = preferences[WIDGET_DESCRIPTION],
        )
    }

    /**
     * Update widget state when tracking starts
     */
    suspend fun setWidgetTrackingState(
        isTracking: Boolean,
        startTimeEpochMillis: Long = 0,
        projectName: String? = null,
        taskName: String? = null,
        description: String? = null,
    ) {
        dataStore.edit { preferences ->
            preferences[WIDGET_IS_TRACKING] = isTracking
            preferences[WIDGET_START_TIME] = startTimeEpochMillis
            if (projectName != null) {
                preferences[WIDGET_PROJECT_NAME] = projectName
            } else {
                preferences.remove(WIDGET_PROJECT_NAME)
            }
            if (taskName != null) {
                preferences[WIDGET_TASK_NAME] = taskName
            } else {
                preferences.remove(WIDGET_TASK_NAME)
            }
            if (description != null) {
                preferences[WIDGET_DESCRIPTION] = description
            } else {
                preferences.remove(WIDGET_DESCRIPTION)
            }
        }
    }
}
