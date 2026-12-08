/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dagger.hilt.android.AndroidEntryPoint
import dev.tricked.solidverdant.R
import dev.tricked.solidverdant.data.local.SettingsDataStore
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.remote.ApiClientFactory
import dev.tricked.solidverdant.data.repository.AuthRepository
import dev.tricked.solidverdant.data.repository.TimeEntryRepository
import dev.tricked.solidverdant.nextstep.StoppedEntries
import dev.tricked.solidverdant.ui.tile.ProjectSelectionActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Quick Settings Tile for time tracking
 *
 * Optimistic UX approach:
 * - Happy path is instant (tile updates immediately, activity closes immediately)
 * - API calls happen in background in TileService (survives activity close)
 * - Failures shown via notifications
 * - Optimistic state persisted in SharedPreferences (survives service recreation)
 */
@AndroidEntryPoint
class TimeTrackingTileService : TileService() {

    @Inject
    lateinit var authRepository: AuthRepository

    @Inject
    lateinit var apiClientFactory: ApiClientFactory

    @Inject
    lateinit var timeEntryRepository: TimeEntryRepository

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isProcessing = AtomicBoolean(false)
    private val isUpdating = AtomicBoolean(false)
    private val updateGeneration = AtomicLong()
    private var lastUpdateTime = 0L

    private val prefs by lazy {
        getSharedPreferences("tile_state", MODE_PRIVATE)
    }

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "time_tracking_errors"
        private const val NOTIFICATION_ID = 1001

        // Actions
        const val ACTION_START_TRACKING = "dev.tricked.solidverdant.ACTION_START_TRACKING"
        const val ACTION_REFRESH_TILE = "dev.tricked.solidverdant.ACTION_REFRESH_TILE"

        // Extras for start tracking
        const val EXTRA_PROJECT_ID = "project_id"
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_DESCRIPTION = "description"
        const val EXTRA_PROJECT_NAME = "project_name"
        const val EXTRA_TASK_NAME = "task_name"

        // Prefs keys
        private const val PREF_OPTIMISTIC_STATE = "optimistic_state"
        private const val PREF_OPTIMISTIC_PROJECT = "optimistic_project"
        private const val PREF_OPTIMISTIC_TASK = "optimistic_task"
        private const val PREF_OPTIMISTIC_TIMESTAMP = "optimistic_timestamp"
        private const val PREF_LAST_ENTRY_ID = "last_entry_id"
        private const val PREF_LAST_PROJECT_NAME = "last_project_name"
        private const val PREF_LAST_TASK_NAME = "last_task_name"
        private const val PREF_LAST_PROJECT_ID = "last_project_id"
        private const val PREF_LAST_TASK_ID = "last_task_id"
        private const val PREF_LAST_ORG_ID = "last_org_id"
        private const val PREF_LAST_USER_ID = "last_user_id"
        private const val PREF_LAST_START_TIME = "last_start_time"

        private const val OPTIMISTIC_TIMEOUT_MS = 30_000L
        private const val NETWORK_TIMEOUT_MS = 3_000L
        private const val TILE_UPDATE_DEBOUNCE_MS = 500L
        private const val NETWORK_FETCH_TIMEOUT_MS = 5_000L
    }

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Timber.d("TileService BroadcastReceiver.onReceive called - action=${intent?.action}, context=$context")
            when (intent?.action) {
                ACTION_START_TRACKING -> {
                    val projectId = intent.getStringExtra(EXTRA_PROJECT_ID)
                    val taskId = intent.getStringExtra(EXTRA_TASK_ID)
                    val description = intent.getStringExtra(EXTRA_DESCRIPTION) ?: ""
                    val projectName = intent.getStringExtra(EXTRA_PROJECT_NAME)
                    val taskName = intent.getStringExtra(EXTRA_TASK_NAME)

                    Timber.d("Received start tracking broadcast from tile")

                    // Optimistic update immediately
                    setOptimisticStarting(projectName, taskName)
                    updateTileImmediate()

                    // API call in background
                    doStartTracking(projectId, taskId, description, projectName, taskName)
                }

                ACTION_REFRESH_TILE -> {
                    Timber.d("Received refresh request")
                    refreshTile()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Timber.d("TileService onCreate called")
        createNotificationChannel()

        val filter = IntentFilter().apply {
            addAction(ACTION_START_TRACKING)
            addAction(ACTION_REFRESH_TILE)
        }

        Timber.d("TileService registering broadcast receiver with actions: ${filter.actionsIterator().asSequence().toList()}")
        // Context.RECEIVER_NOT_EXPORTED requires API 33; minSdk is 29. ContextCompat resolves the
        // right registration flags on all supported API levels without an SDK_INT guard.
        ContextCompat.registerReceiver(
            this,
            broadcastReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartListening() {
        super.onStartListening()
        Timber.d("onStartListening")
        checkExpiredOptimisticState()
        updateTileState()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        Timber.d("Tile added")
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        Timber.d("onClick")

        if (isProcessing.getAndSet(true)) {
            Timber.d("Already processing, ignoring click")
            return
        }

        serviceScope.launch {
            try {
                val isLoggedIn = authRepository.isLoggedIn.first()
                if (!isLoggedIn) {
                    Timber.w("Not logged in")
                    updateTileImmediate()
                    return@launch
                }

                // Try to get active entry from network
                val activeEntry = try {
                    withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                        authRepository.getActiveTimeEntry().getOrNull()
                    }
                } catch (e: Exception) {
                    Timber.w(e, "Network failed, checking cache")
                    null
                }

                when {
                    activeEntry != null -> {
                        // Network success - stop using real entry
                        stopTracking(activeEntry)
                    }

                    else -> {
                        // Network failed or no active entry. The cache is written only by this
                        // tile, so a stop made in the app leaves a stale id behind; Room already
                        // knows that entry ended, and stopping it again would only fail.
                        val cachedEntry = getCachedEntryForStop()?.takeIf { cached ->
                            timeEntryRepository.isEntryRunning(cached.entryId).also { running ->
                                if (!running) {
                                    Timber.d("Dropping cached entry that is no longer running")
                                    clearCachedEntry()
                                }
                            }
                        }
                        if (cachedEntry != null) {
                            // We have cached entry data - try to stop using it
                            Timber.d("Using cached entry for stop")
                            stopTrackingWithCache(cachedEntry)
                        } else {
                            // No active entry and no cache - show project selection
                            showProjectSelection()
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to handle tile click")
            } finally {
                isProcessing.set(false)
            }
        }
    }

    private fun doStartTracking(projectId: String?, taskId: String?, description: String, projectName: String?, taskName: String?) {
        Timber.d("Starting time entry from tile")
        serviceScope.launch {
            try {
                Timber.d("Fetching memberships and user info...")
                val membership = authRepository.getCurrentMembership()
                val user = authRepository.getCurrentUser().getOrNull()

                if (membership == null || user == null) {
                    Timber.e("Missing membership or user - membership=$membership, user=$user")
                    clearOptimisticState()
                    showNotification("Failed to start tracking", "Missing user data")
                    refreshTile()
                    return@launch
                }

                Timber.d("Starting time entry with orgId=${membership.organizationId}, memberId=${membership.id}, userId=${user.id}")

                val result = authRepository.startTimeEntry(
                    organizationId = membership.organizationId,
                    memberId = membership.id,
                    userId = user.id,
                    projectId = projectId,
                    taskId = taskId,
                    description = description,
                )

                result.onSuccess { entry ->
                    Timber.d("Tracking started: ${entry.id}")
                    clearOptimisticState()
                    cacheActiveEntry(entry, projectName, taskName)

                    // Start persistent notification
                    TimeTrackingNotificationService.startTracking(
                        context = this@TimeTrackingTileService,
                        startTime = Instant.parse(entry.start),
                        projectName = projectName,
                        taskName = taskName,
                        description = description.takeIf { it.isNotBlank() },
                        projectId = entry.projectId,
                        taskId = entry.taskId,
                        organizationId = entry.organizationId,
                    )

                    refreshTile()
                }.onFailure { error ->
                    Timber.e(error, "Failed to start tracking")
                    clearOptimisticState()
                    showNotification("Failed to start tracking", error.message ?: "Unknown error")
                    refreshTile()
                }
            } catch (e: Exception) {
                Timber.e(e, "Error starting tracking")
                clearOptimisticState()
                showNotification("Failed to start tracking", e.message ?: "Unknown error")
                refreshTile()
            }
        }
    }

    private suspend fun stopTracking(activeEntry: TimeEntry) {
        // Optimistic update
        setOptimisticStopping()
        updateTileImmediate()

        try {
            val result = authRepository.stopTimeEntry(
                organizationId = activeEntry.organizationId,
                timeEntryId = activeEntry.id,
                userId = activeEntry.userId,
                startTime = activeEntry.start,
            )

            result.onSuccess { stopped ->
                Timber.d("Tracking stopped")
                // The tile stops on the server directly, outside TimeEntryRepository.
                StoppedEntries.publish(stopped)
                clearOptimisticState()
                clearCachedEntry()

                // Update notification state based on settings
                val alwaysShow = settingsDataStore.alwaysShowNotification.first()
                if (alwaysShow) {
                    TimeTrackingNotificationService.showIdle(this@TimeTrackingTileService)
                } else {
                    TimeTrackingNotificationService.hide(this@TimeTrackingTileService)
                }

                refreshTile()
            }.onFailure { error ->
                Timber.e(error, "Failed to stop tracking")
                clearOptimisticState()
                showNotification("Failed to stop tracking", error.message ?: "Unknown error")
                refreshTile()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error stopping tracking")
            clearOptimisticState()
            showNotification("Failed to stop tracking", e.message ?: "Unknown error")
            refreshTile()
        }
    }

    /**
     * Stop tracking using cached entry data (for when network check failed but we have cache)
     */
    private suspend fun stopTrackingWithCache(cached: CachedEntry) {
        // Optimistic update
        setOptimisticStopping()
        updateTileImmediate()

        try {
            val result = authRepository.stopTimeEntry(
                organizationId = cached.organizationId,
                timeEntryId = cached.entryId,
                userId = cached.userId,
                startTime = cached.startTime,
            )

            result.onSuccess { stopped ->
                Timber.d("Tracking stopped (from cache)")
                // The tile stops on the server directly, outside TimeEntryRepository.
                StoppedEntries.publish(stopped)
                clearOptimisticState()
                clearCachedEntry()

                // Update notification state based on settings
                val alwaysShow = settingsDataStore.alwaysShowNotification.first()
                if (alwaysShow) {
                    TimeTrackingNotificationService.showIdle(this@TimeTrackingTileService)
                } else {
                    TimeTrackingNotificationService.hide(this@TimeTrackingTileService)
                }

                refreshTile()
            }.onFailure { error ->
                Timber.e(error, "Failed to stop tracking (from cache)")
                clearOptimisticState()
                // Don't clear cache on failure - entry might still be active
                showNotification("Failed to stop tracking", error.message ?: "Unknown error")
                refreshTile()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error stopping tracking (from cache)")
            clearOptimisticState()
            showNotification("Failed to stop tracking", e.message ?: "Unknown error")
            refreshTile()
        }
    }

    @VisibleForTesting
    internal fun isProcessingForTest(): Boolean = isProcessing.get()

    /**
     * Update tile state with debouncing and cache-first approach.
     * Shows cached state immediately, then refreshes from network to catch external changes.
     */
    private fun updateTileState(forceNetwork: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!forceNetwork && now - lastUpdateTime < TILE_UPDATE_DEBOUNCE_MS) {
            Timber.d("Debouncing updateTileState")
            return
        }
        lastUpdateTime = now

        val alreadyUpdating = !isUpdating.compareAndSet(false, true)
        if (alreadyUpdating && !forceNetwork) {
            Timber.d("Update already in progress, skipping")
            return
        }
        val requestGeneration = updateGeneration.incrementAndGet()

        serviceScope.launch {
            try {
                val tile = qsTile ?: return@launch

                val optimistic = getOptimisticState()
                if (optimistic != null) {
                    applyState(tile, optimistic, requestGeneration)
                    return@launch
                }

                val isLoggedIn = authRepository.isLoggedIn.first()
                if (!isLoggedIn) {
                    applyState(tile, TileState.NotLoggedIn, requestGeneration)
                    return@launch
                }

                val cachedId = prefs.getString(PREF_LAST_ENTRY_ID, null)
                if (cachedId != null) {
                    val cachedProject = prefs.getString(PREF_LAST_PROJECT_NAME, null)
                    val cachedTask = prefs.getString(PREF_LAST_TASK_NAME, null)
                    applyState(tile, TileState.Active(cachedProject, cachedTask, null), requestGeneration)
                }

                // Fetch from network - Result.success(null) means no entry, Result.failure means network failed
                val result = try {
                    withTimeoutOrNull(NETWORK_FETCH_TIMEOUT_MS) {
                        authRepository.getActiveTimeEntry()
                    }
                } catch (e: Exception) {
                    Timber.w(e, "Network fetch failed")
                    null
                }

                if (updateGeneration.get() != requestGeneration) return@launch

                when {
                    result == null -> {
                        // Timeout or exception - keep cached state
                        Timber.d("Network timeout, keeping cached state")
                    }

                    result.isSuccess -> {
                        val activeEntry = result.getOrNull()
                        if (activeEntry != null) {
                            val entryChanged = activeEntry.id != cachedId ||
                                activeEntry.projectId != prefs.getString(
                                    PREF_LAST_PROJECT_ID,
                                    null,
                                ) ||
                                activeEntry.taskId != prefs.getString(PREF_LAST_TASK_ID, null)

                            val (projectName, taskName) = if (entryChanged) {
                                loadNames(activeEntry)
                            } else {
                                Pair(
                                    prefs.getString(PREF_LAST_PROJECT_NAME, null),
                                    prefs.getString(PREF_LAST_TASK_NAME, null),
                                )
                            }

                            if (updateGeneration.get() != requestGeneration) return@launch
                            if (entryChanged) cacheActiveEntry(activeEntry, projectName, taskName)

                            applyState(
                                tile,
                                TileState.Active(projectName, taskName, activeEntry.description),
                                requestGeneration,
                            )

                            if (updateGeneration.get() != requestGeneration) return@launch

                            // (Re)assert the tracking notification whenever an entry is
                            // active - not only when it changed. The notification may have
                            // been dismissed, killed by the system, or lost across a process
                            // restart while the same entry is still running. startTracking is
                            // idempotent (silent channel + setOnlyAlertOnce + stable start
                            // time), so re-posting a visible notification is a no-op.
                            TimeTrackingNotificationService.startTracking(
                                context = this@TimeTrackingTileService,
                                startTime = Instant.parse(activeEntry.start),
                                projectName = projectName,
                                taskName = taskName,
                                description = activeEntry.description,
                                projectId = activeEntry.projectId,
                                taskId = activeEntry.taskId,
                                organizationId = activeEntry.organizationId,
                            )
                        } else if (cachedId != null) {
                            // Network succeeded, no active entry - stopped externally
                            Timber.d("Entry stopped externally, clearing cache")
                            if (updateGeneration.get() != requestGeneration) return@launch
                            clearCachedEntry()
                            applyState(tile, TileState.Inactive, requestGeneration)

                            // Update notification state based on settings
                            val alwaysShow = settingsDataStore.alwaysShowNotification.first()
                            if (updateGeneration.get() != requestGeneration) return@launch
                            if (alwaysShow) {
                                TimeTrackingNotificationService.showIdle(this@TimeTrackingTileService)
                            } else {
                                TimeTrackingNotificationService.hide(this@TimeTrackingTileService)
                            }
                        } else {
                            applyState(tile, TileState.Inactive, requestGeneration)
                        }
                    }

                    result.isFailure -> {
                        // Network failed - keep cached state
                        Timber.d("Network failed: ${result.exceptionOrNull()?.message}, keeping cached state")
                    }
                }
            } catch (e: Exception) {
                if (updateGeneration.get() != requestGeneration) return@launch
                Timber.e(e, "Failed to update tile")
                applyFallbackState(requestGeneration)
            } finally {
                if (updateGeneration.get() == requestGeneration) isUpdating.set(false)
            }
        }
    }

    private fun updateTileImmediate() {
        val tile = qsTile ?: return
        val optimistic = getOptimisticState()
        if (optimistic != null) {
            applyStateSync(tile, optimistic)
        } else {
            // Show cached state immediately
            applyFallbackStateSync(tile)
        }
    }

    /**
     * Force a tile refresh with network call
     */
    private fun refreshTile() {
        try {
            requestListeningState(this, ComponentName(this, TimeTrackingTileService::class.java))
        } catch (e: Exception) {
            Timber.w(e, "requestListeningState failed")
        }
        // Force network refresh
        lastUpdateTime = 0 // Reset debounce
        updateTileState(forceNetwork = true)
    }

    private sealed class TileState {
        object NotLoggedIn : TileState()
        object Inactive : TileState()
        data class Active(val projectName: String?, val taskName: String?, val description: String?) : TileState()

        data class Starting(val projectName: String?, val taskName: String?) : TileState()
        object Stopping : TileState()
    }

    private fun applyState(tile: Tile, state: TileState, requestGeneration: Long? = null) {
        serviceScope.launch(Dispatchers.Main) {
            if (requestGeneration != null && updateGeneration.get() != requestGeneration) return@launch
            applyStateSync(tile, state)
        }
    }

    private fun applyStateSync(tile: Tile, state: TileState) {
        when (state) {
            is TileState.NotLoggedIn -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "Time Tracking"
                tile.subtitle = "Not logged in"
                tile.icon = Icon.createWithResource(this, R.drawable.ic_timer)
            }

            is TileState.Inactive -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "Time Tracking"
                tile.subtitle = "Tap to start"
                tile.icon = Icon.createWithResource(this, R.drawable.ic_timer)
            }

            is TileState.Active -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = state.projectName ?: "Tracking"
                tile.subtitle = state.taskName
                    ?: state.description?.takeIf { it.isNotEmpty() }
                    ?: "Tap to stop"
                tile.icon = Icon.createWithResource(this, R.drawable.ic_stop)
            }

            is TileState.Starting -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = state.projectName ?: "Starting..."
                tile.subtitle = state.taskName ?: "Starting..."
                tile.icon = Icon.createWithResource(this, R.drawable.ic_stop)
            }

            is TileState.Stopping -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "Time Tracking"
                tile.subtitle = "Stopping..."
                tile.icon = Icon.createWithResource(this, R.drawable.ic_timer)
            }
        }
        tile.updateTile()
    }

    private fun applyFallbackState(requestGeneration: Long? = null) {
        val tile = qsTile ?: return
        serviceScope.launch(Dispatchers.Main) {
            if (requestGeneration != null && updateGeneration.get() != requestGeneration) return@launch
            applyFallbackStateSync(tile)
        }
    }

    private fun applyFallbackStateSync(tile: Tile) {
        val cachedId = prefs.getString(PREF_LAST_ENTRY_ID, null)
        if (cachedId != null) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = prefs.getString(PREF_LAST_PROJECT_NAME, null) ?: "Tracking"
            tile.subtitle = prefs.getString(PREF_LAST_TASK_NAME, null) ?: "Tap to stop"
            tile.icon = Icon.createWithResource(this, R.drawable.ic_stop)
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "Time Tracking"
            tile.subtitle = "Tap to start"
            tile.icon = Icon.createWithResource(this, R.drawable.ic_timer)
        }
        tile.updateTile()
    }

    private fun setOptimisticStarting(projectName: String?, taskName: String?) {
        prefs.edit {
            putString(PREF_OPTIMISTIC_STATE, "starting")
            putString(PREF_OPTIMISTIC_PROJECT, projectName)
            putString(PREF_OPTIMISTIC_TASK, taskName)
            putLong(PREF_OPTIMISTIC_TIMESTAMP, System.currentTimeMillis())
        }
    }

    private fun setOptimisticStopping() {
        prefs.edit {
            putString(PREF_OPTIMISTIC_STATE, "stopping")
            putLong(PREF_OPTIMISTIC_TIMESTAMP, System.currentTimeMillis())
        }
    }

    private fun getOptimisticState(): TileState? = when (prefs.getString(PREF_OPTIMISTIC_STATE, null)) {
        "starting" -> TileState.Starting(
            prefs.getString(PREF_OPTIMISTIC_PROJECT, null),
            prefs.getString(PREF_OPTIMISTIC_TASK, null),
        )

        "stopping" -> TileState.Stopping
        else -> null
    }

    private fun clearOptimisticState() {
        prefs.edit {
            remove(PREF_OPTIMISTIC_STATE)
            remove(PREF_OPTIMISTIC_PROJECT)
            remove(PREF_OPTIMISTIC_TASK)
            remove(PREF_OPTIMISTIC_TIMESTAMP)
        }
    }

    private fun checkExpiredOptimisticState() {
        val timestamp = prefs.getLong(PREF_OPTIMISTIC_TIMESTAMP, 0)
        if (timestamp > 0 && System.currentTimeMillis() - timestamp > OPTIMISTIC_TIMEOUT_MS) {
            Timber.d("Clearing expired optimistic state")
            clearOptimisticState()
        }
    }

    private fun cacheActiveEntry(entry: TimeEntry, projectName: String?, taskName: String?) {
        prefs.edit {
            putString(PREF_LAST_ENTRY_ID, entry.id)
            putString(PREF_LAST_PROJECT_NAME, projectName)
            putString(PREF_LAST_TASK_NAME, taskName)
            putString(PREF_LAST_PROJECT_ID, entry.projectId)
            putString(PREF_LAST_TASK_ID, entry.taskId)
            putString(PREF_LAST_ORG_ID, entry.organizationId)
            putString(PREF_LAST_USER_ID, entry.userId)
            putString(PREF_LAST_START_TIME, entry.start)
        }
    }

    private fun clearCachedEntry() {
        prefs.edit {
            remove(PREF_LAST_ENTRY_ID)
            remove(PREF_LAST_PROJECT_NAME)
            remove(PREF_LAST_TASK_NAME)
            remove(PREF_LAST_PROJECT_ID)
            remove(PREF_LAST_TASK_ID)
            remove(PREF_LAST_ORG_ID)
            remove(PREF_LAST_USER_ID)
            remove(PREF_LAST_START_TIME)
        }
    }

    /**
     * Get cached entry for offline stop. Returns null if cache is incomplete.
     */
    private fun getCachedEntryForStop(): CachedEntry? {
        val entryId = prefs.getString(PREF_LAST_ENTRY_ID, null) ?: return null
        val orgId = prefs.getString(PREF_LAST_ORG_ID, null) ?: return null
        val userId = prefs.getString(PREF_LAST_USER_ID, null) ?: return null
        val startTime = prefs.getString(PREF_LAST_START_TIME, null) ?: return null
        return CachedEntry(entryId, orgId, userId, startTime)
    }

    private data class CachedEntry(val entryId: String, val organizationId: String, val userId: String, val startTime: String)

    private suspend fun loadNames(entry: TimeEntry): Pair<String?, String?> {
        val cachedProject = prefs.getString(PREF_LAST_PROJECT_NAME, null)
        val cachedTask = prefs.getString(PREF_LAST_TASK_NAME, null)
        val cachedId = prefs.getString(PREF_LAST_ENTRY_ID, null)
        val cachedProjectId = prefs.getString(PREF_LAST_PROJECT_ID, null)
        val cachedTaskId = prefs.getString(PREF_LAST_TASK_ID, null)

        // Use cache only if same entry AND same project/task
        val sameEntry = cachedId == entry.id
        val sameProject = cachedProjectId == entry.projectId
        val sameTask = cachedTaskId == entry.taskId

        if (sameEntry && sameProject && sameTask && (cachedProject != null || entry.projectId == null)) {
            return Pair(cachedProject, cachedTask)
        }

        // Read the Room cache first; fall back to the network when it is empty.
        var projects = timeEntryRepository.observeProjects(entry.organizationId).first()
            .takeIf { it.isNotEmpty() }
        var tasks = timeEntryRepository.observeTasks(entry.organizationId).first()
            .takeIf { it.isNotEmpty() }

        if ((entry.projectId != null && projects == null) || (entry.taskId != null && tasks == null)) {
            try {
                val orgId = entry.organizationId
                val endpoint = authRepository.endpoint.first()
                val api = apiClientFactory.createApi(endpoint)

                if (projects == null) {
                    projects = api.getProjects(orgId).data
                }
                if (tasks == null) {
                    tasks = api.getTasks(orgId).data
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to load projects/tasks")
                return Pair(null, null)
            }
        }

        val projectName = entry.projectId?.let { pid -> projects?.find { it.id == pid }?.name }
        val taskName = entry.taskId?.let { tid -> tasks?.find { it.id == tid }?.name }
        return Pair(projectName, taskName)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun showProjectSelection() {
        val intent = Intent(this, ProjectSelectionActivity::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivityAndCollapse(intent)
        }
    }

    private fun showNotification(title: String, message: String) {
        val notificationManager = getSystemService(NotificationManager::class.java)
        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Time Tracking Errors",
            NotificationManager.IMPORTANCE_HIGH,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onDestroy() {
        super.onDestroy()
        updateGeneration.incrementAndGet()
        isUpdating.set(false)
        try {
            unregisterReceiver(broadcastReceiver)
        } catch (e: Exception) {
            Timber.w(e, "Failed to unregister receiver")
        }
        serviceScope.cancel()
    }
}
