/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.ui.review

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.tricked.solidverdant.data.local.AuthDataStore
import dev.tricked.solidverdant.data.local.SettingsDataStore
import dev.tricked.solidverdant.data.local.db.InboxDismissalDao
import dev.tricked.solidverdant.data.local.db.InboxDismissalEntity
import dev.tricked.solidverdant.data.model.Project
import dev.tricked.solidverdant.data.model.Tag
import dev.tricked.solidverdant.data.model.Task
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.repository.TimeEntryRepository
import dev.tricked.solidverdant.domain.inbox.InboxAnalyzer
import dev.tricked.solidverdant.domain.inbox.InboxIssue
import dev.tricked.solidverdant.domain.inbox.InboxSettings
import dev.tricked.solidverdant.domain.inbox.InboxSettingsDataStore
import dev.tricked.solidverdant.domain.inbox.resolveHorizonStartMs
import dev.tricked.solidverdant.domain.time.TemporalPolicy
import dev.tricked.solidverdant.domain.time.TemporalPolicyProvider
import dev.tricked.solidverdant.domain.time.resolveTimeEntryInterval
import dev.tricked.solidverdant.domain.time.startOfDayIn
import dev.tricked.solidverdant.domain.time.todayIn
import dev.tricked.solidverdant.sync.SyncTrigger
import dev.tricked.solidverdant.util.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.time.DayOfWeek
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Drives the Time Inbox pane (gap analysis #16/#17). It projects the Room-backed time entries plus
 * the local inbox configuration through [InboxAnalyzer] into an ordered list of checks, tracks
 * transient action/refresh state, and applies quick-fixes back through the same repository the rest
 * of the app uses (so writes are optimistic + outbox-backed where the underlying method supports it).
 *
 * The organization is resolved from the reactive current-membership id plus the cached auth snapshot
 * rather than a caller-supplied parameter, because the Review panes are hosted parameterless.
 */
@HiltViewModel
class InboxViewModel @Inject constructor(
    private val timeEntryRepository: TimeEntryRepository,
    private val authDataStore: AuthDataStore,
    private val settingsDataStore: SettingsDataStore,
    private val inboxSettingsDataStore: InboxSettingsDataStore,
    private val dismissalDao: InboxDismissalDao,
    private val syncTrigger: SyncTrigger,
    private val clock: Clock,
    private val temporalPolicyProvider: TemporalPolicyProvider,
) : ViewModel() {

    private data class OrgContext(val organizationId: String, val memberId: String, val userId: String, val preventOverlap: Boolean)

    private data class InboxData(
        val entries: List<TimeEntry>,
        val conflicts: List<TimeEntryRepository.SyncConflict>,
        val projects: List<Project>,
        val tasks: List<Task>,
        val tags: List<Tag>,
        val settings: InboxSettings,
        val longTimerHours: Int,
        val dismissals: List<InboxDismissalEntity>,
    )

    // Account temporal-policy zone, used for gap-analysis day/window boundaries and shown-in-zone
    // formatting downstream. Seeded synchronously from the provider's cached read (first-frame
    // correct), then kept current by the collector in init. Provider owns the device-zone fallback.
    @Volatile
    private var currentPolicy: TemporalPolicy = runBlocking { temporalPolicyProvider.current() }
    private val zone: ZoneId get() = currentPolicy.zone
    private val retentionMs = TimeUnit.DAYS.toMillis(InboxAnalyzer.DISMISSAL_RETENTION_DAYS)

    private val _uiState = MutableStateFlow(InboxUiState(zone = currentPolicy.zone))
    val uiState: StateFlow<InboxUiState> = _uiState.asStateFlow()

    @Volatile
    private var context: OrgContext? = null
    private var contextGeneration = 0L
    private var initialRefreshContext: Pair<String, String>? = null

    private val orgContext = authDataStore.currentMembershipId.map { selectedId ->
        val cached = settingsDataStore.getCachedAuth() ?: return@map null
        val membership = cached.memberships.firstOrNull { it.id == (selectedId ?: cached.currentMembershipId) }
            ?: cached.memberships.firstOrNull()
            ?: return@map null
        OrgContext(
            organizationId = membership.organizationId,
            memberId = membership.id,
            userId = cached.user.id,
            preventOverlap = membership.organization.preventOverlappingTimeEntries,
        )
    }.distinctUntilChanged()

    init {
        viewModelScope.launch {
            temporalPolicyProvider.policy.collect { policy ->
                currentPolicy = policy
                _uiState.update { it.copy(zone = policy.zone) }
            }
        }
        viewModelScope.launch { observeInbox() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observeInbox() {
        orgContext.flatMapLatest { ctx ->
            val generation = ++contextGeneration
            context = ctx
            if (ctx == null) {
                flowOf<Pair<OrgContext?, InboxData?>>(null to null)
            } else {
                maybeInitialRefresh(ctx, generation)
                combine(
                    combine(
                        timeEntryRepository.observeTimeEntries(ctx.organizationId),
                        timeEntryRepository.observeConflicts(ctx.organizationId),
                    ) { entries, conflicts -> entries to conflicts },
                    timeEntryRepository.observeProjects(ctx.organizationId),
                    timeEntryRepository.observeTasks(ctx.organizationId),
                    timeEntryRepository.observeTags(ctx.organizationId),
                    combine(
                        inboxSettingsDataStore.settings,
                        settingsDataStore.longTimerHours,
                        dismissalDao.observeDismissals(ctx.organizationId),
                    ) { settings, longTimerHours, dismissals ->
                        Triple(settings, longTimerHours, dismissals)
                    },
                ) { entryData, projects, tasks, tags, config ->
                    val (entries, conflicts) = entryData
                    val (settings, longTimerHours, dismissals) = config
                    ctx to InboxData(
                        entries = entries,
                        conflicts = conflicts,
                        projects = projects.filterNot { it.isArchived },
                        tasks = tasks.filterNot { it.isDone },
                        tags = tags,
                        settings = settings,
                        longTimerHours = longTimerHours,
                        dismissals = dismissals,
                    )
                }
            }
        }.collect { (ctx, data) ->
            if (ctx == null || data == null) {
                _uiState.update {
                    it.copy(isLoading = false, organizationId = null, issues = emptyList(), hasEntries = false)
                }
                return@collect
            }
            val (now, config, issues) = withContext(Dispatchers.Default) {
                val now = clock.nowMs()
                val config = data.settings.toConfig(data.longTimerHours)
                val activeDismissed = data.dismissals
                    .filter { now - it.dismissedAtMs <= retentionMs }
                    .map { it.issueKey }
                    .toSet()
                val horizonStartMs =
                    resolveHorizonStartMs(data.settings.horizonChosen, data.settings.horizonStartMs, now, zone)
                // Conflicts below are DB-derived and always surfaced (not subject to the horizon).
                val analyzerIssues = InboxAnalyzer.analyze(data.entries, config, activeDismissed, now, zone, horizonStartMs)
                val conflictIssues = data.conflicts.map { conflict ->
                    val interval = resolveTimeEntryInterval(conflict.local, java.time.Instant.ofEpochMilli(now))
                    val startMs = interval?.first?.toEpochMilli() ?: parseEpochMillis(conflict.local.start) ?: now
                    val endMs = interval?.second?.toEpochMilli() ?: now
                    InboxIssue(
                        key = "conflict:${conflict.local.id}",
                        type = dev.tricked.solidverdant.domain.inbox.InboxIssueType.CONFLICT,
                        startMs = startMs,
                        endMs = maxOf(startMs, endMs),
                        primaryEntry = conflict.local,
                        conflictServer = conflict.server,
                        conflictServerDeleted = conflict.serverDeleted,
                        conflictLocalDeleted = conflict.localDeleted,
                    )
                }
                Triple(now, config, conflictIssues + analyzerIssues)
            }
            pruneExpiredDismissals(data.dismissals, now)
            _uiState.update {
                it.copy(
                    isLoading = false,
                    organizationId = ctx.organizationId,
                    issues = issues,
                    hasEntries = data.entries.isNotEmpty() || data.conflicts.isNotEmpty(),
                    config = config,
                    preventOverlap = ctx.preventOverlap,
                    projects = data.projects,
                    tasks = data.tasks,
                    tags = data.tags,
                    horizonChosen = data.settings.horizonChosen,
                    horizonStartMs = data.settings.horizonStartMs,
                )
            }
        }
    }

    private fun maybeInitialRefresh(ctx: OrgContext, generation: Long) {
        val key = ctx.organizationId to ctx.memberId
        if (initialRefreshContext == key) return
        initialRefreshContext = key
        refresh(ctx, generation)
    }

    /** Best-effort background refresh; failure keeps cached results and shows the stale banner. */
    fun refresh() {
        val ctx = context ?: return
        refresh(ctx, contextGeneration)
    }

    private fun refresh(ctx: OrgContext, generation: Long) {
        viewModelScope.launch {
            if (!isCurrentContext(ctx, generation)) return@launch
            _uiState.update { it.copy(isRefreshing = true, refreshError = false) }
            val result = timeEntryRepository.refreshAll(ctx.organizationId, ctx.memberId)
            if (isCurrentContext(ctx, generation)) {
                _uiState.update { it.copy(isRefreshing = false, refreshError = result.isFailure) }
            }
        }
    }

    private fun isCurrentContext(ctx: OrgContext, generation: Long): Boolean = generation == contextGeneration && context == ctx

    /** Persist a dismissal for [issue]; the analyzer immediately drops it from the list. */
    fun dismiss(issue: InboxIssue) {
        if (issue.type == dev.tricked.solidverdant.domain.inbox.InboxIssueType.CONFLICT) return
        val ctx = context ?: return
        viewModelScope.launch {
            dismissalDao.upsert(
                InboxDismissalEntity(
                    issueKey = issue.key,
                    organizationId = ctx.organizationId,
                    dismissedAtMs = clock.nowMs(),
                ),
            )
            _uiState.update { it.copy(pendingUndoKey = issue.key) }
        }
    }

    /**
     * SV-005 T4.3: batch-dismiss every dismissible issue in [issues] (a day group) in one write.
     * CONFLICT issues are skipped — they are pinned and never dismissed. No single [pendingUndoKey]
     * is set for a batch; bulk undo is out of scope (individual undo still applies per card).
     */
    fun dismissDay(issues: List<InboxIssue>) {
        val ctx = context ?: return
        val now = clock.nowMs()
        val dismissals = issues
            .filterNot { it.type == dev.tricked.solidverdant.domain.inbox.InboxIssueType.CONFLICT }
            .map { issue ->
                InboxDismissalEntity(
                    issueKey = issue.key,
                    organizationId = ctx.organizationId,
                    dismissedAtMs = now,
                )
            }
        if (dismissals.isEmpty()) return
        viewModelScope.launch { dismissalDao.upsertAll(dismissals) }
    }

    /**
     * SV-005 T4.3: durable "clear everything before this day" — moves the horizon forward to
     * [dayStartMs] (start-of-day in the account zone, computed by the pane). Unlike dismissals this
     * does not create per-issue rows and is not subject to the 45-day dismissal-retention pruning, so
     * the older issues stay gone; it is reversible from the settings horizon picker.
     */
    fun dismissBefore(dayStartMs: Long) {
        context ?: return
        viewModelScope.launch { inboxSettingsDataStore.setHorizonStart(dayStartMs) }
    }

    /** Undo the most recent dismissal (before its retention silently expires). */
    fun undoDismiss(key: String) {
        viewModelScope.launch {
            dismissalDao.deleteByKey(key)
            _uiState.update { if (it.pendingUndoKey == key) it.copy(pendingUndoKey = null) else it }
        }
    }

    fun consumeUndo() {
        _uiState.update { it.copy(pendingUndoKey = null) }
    }

    fun consumeActionError() {
        _uiState.update { it.copy(actionError = null) }
    }

    fun consumeRefreshError() {
        _uiState.update { it.copy(refreshError = false) }
    }

    fun keepMine(issue: InboxIssue) {
        if (issue.type != dev.tricked.solidverdant.domain.inbox.InboxIssueType.CONFLICT) return
        context?.let { ctx ->
            issue.primaryEntry?.id?.let { entryId ->
                viewModelScope.launch {
                    runCatching { timeEntryRepository.resolveKeepMine(entryId, ctx.memberId) }
                        .onSuccess { resolved ->
                            if (resolved) {
                                syncTrigger.requestSync()
                            } else {
                                _uiState.update { it.copy(actionError = InboxActionError.RESOLVE_FAILED) }
                            }
                        }
                        .onFailure {
                            Timber.w(it, "Failed to keep local conflict version")
                            _uiState.update { it.copy(actionError = InboxActionError.RESOLVE_FAILED) }
                        }
                }
            }
        }
    }

    fun keepTheirs(issue: InboxIssue) {
        if (issue.type != dev.tricked.solidverdant.domain.inbox.InboxIssueType.CONFLICT) return
        val entryId = issue.primaryEntry?.id ?: return
        viewModelScope.launch {
            runCatching { timeEntryRepository.resolveKeepTheirs(entryId) }
                .onSuccess { resolved ->
                    if (!resolved) _uiState.update { it.copy(actionError = InboxActionError.RESOLVE_FAILED) }
                }
                .onFailure {
                    Timber.w(it, "Failed to keep server conflict version")
                    _uiState.update { it.copy(actionError = InboxActionError.RESOLVE_FAILED) }
                }
        }
    }

    /**
     * Apply an edit to an existing entry (missing metadata / long / overlap quick-fix). Optimistic
     * local write + outbox enqueue via the shared repository, so it works offline.
     */
    fun resolveEntryEdit(
        entry: TimeEntry,
        description: String?,
        projectId: String?,
        taskId: String?,
        tags: List<String>,
        billable: Boolean,
        start: String,
        end: String?,
    ) {
        viewModelScope.launch {
            val updated = entry.copy(
                description = description,
                projectId = projectId,
                taskId = taskId,
                billable = billable,
                start = start,
                end = end,
                tags = tags.map { Tag(it) },
            )
            runCatching {
                timeEntryRepository.updateEntry(updated, tags)
                syncTrigger.requestSync()
            }.onFailure {
                Timber.w(it, "Failed to resolve inbox entry edit")
                _uiState.update { s -> s.copy(actionError = InboxActionError.RESOLVE_FAILED) }
            }
        }
    }

    /** Create a completed entry to fill a gap through the offline Room/outbox path. */
    fun fillGap(
        description: String?,
        projectId: String?,
        taskId: String?,
        tags: List<String>,
        billable: Boolean,
        start: String,
        end: String,
    ) {
        val ctx = context ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true, actionError = null) }
            runCatching {
                timeEntryRepository.createCompletedEntry(
                    organizationId = ctx.organizationId,
                    memberId = ctx.memberId,
                    userId = ctx.userId,
                    description = description ?: "",
                    projectId = projectId,
                    taskId = taskId,
                    tagIds = tags,
                    billable = billable,
                    start = start,
                    end = end,
                )
                syncTrigger.requestSync()
            }.onSuccess {
                _uiState.update { it.copy(isRefreshing = false) }
            }.onFailure {
                Timber.w(it, "Failed to fill gap")
                _uiState.update { s -> s.copy(isRefreshing = false, actionError = InboxActionError.CREATE_FAILED) }
            }
        }
    }

    /** A blank, completed entry seeded with the gap window for the reused edit dialog. */
    fun blankEntryFor(startIso: String, endIso: String): TimeEntry? {
        val ctx = context ?: return null
        return TimeEntry(
            id = "local-inbox-${java.util.UUID.randomUUID()}",
            description = null,
            userId = ctx.userId,
            start = startIso,
            end = endIso,
            taskId = null,
            projectId = null,
            tags = emptyList(),
            billable = false,
            organizationId = ctx.organizationId,
        )
    }

    // ---- Config editing ----

    /**
     * SV-005: record the user's horizon choice, computing the lower bound in the account zone and
     * week-start. Called from the first-run picker and the settings sheet. Reuses the same [clock]
     * "now" the analyze pipeline uses; EVERYTHING clears the bound (persisted null).
     */
    fun chooseHorizon(option: HorizonOption) {
        val policy = currentPolicy
        val startMs: Long? = when (option) {
            HorizonOption.TODAY ->
                todayIn(policy.zone).startOfDayIn(policy.zone).toInstant().toEpochMilli()
            HorizonOption.THIS_WEEK -> {
                val today = todayIn(policy.zone)
                val daysBack = ((today.dayOfWeek.value - policy.firstDayOfWeek.value) + DAYS_PER_WEEK) % DAYS_PER_WEEK
                today.minusDays(daysBack.toLong()).startOfDayIn(policy.zone).toInstant().toEpochMilli()
            }
            HorizonOption.LAST_30_DAYS -> clock.nowMs() - TimeUnit.DAYS.toMillis(LAST_N_DAYS.toLong())
            HorizonOption.EVERYTHING -> null
        }
        viewModelScope.launch { inboxSettingsDataStore.setHorizonStart(startMs) }
    }

    fun setCheckEnabled(check: InboxSettingsDataStore.InboxCheck, enabled: Boolean) {
        viewModelScope.launch { inboxSettingsDataStore.setCheckEnabled(check, enabled) }
    }

    fun setWorkDays(days: Set<DayOfWeek>) {
        viewModelScope.launch { inboxSettingsDataStore.setWorkDays(days) }
    }

    fun setWorkWindow(startMinute: Int, endMinute: Int) {
        viewModelScope.launch {
            if (startMinute in MINUTE_OF_DAY_START..MINUTE_OF_DAY_END &&
                endMinute in MINUTE_OF_DAY_START..MINUTE_OF_DAY_END &&
                endMinute > startMinute
            ) {
                inboxSettingsDataStore.setWorkWindow(startMinute, endMinute)
            }
        }
    }

    fun setMinGapMinutes(minutes: Int) {
        viewModelScope.launch {
            if (minutes in MIN_GAP_MINUTES..MAX_GAP_MINUTES) inboxSettingsDataStore.setMinGapMinutes(minutes)
        }
    }

    fun setMaxDurationHours(hours: Int) {
        viewModelScope.launch {
            if (hours in MIN_DURATION_HOURS..MAX_DURATION_HOURS) settingsDataStore.setLongTimerHours(hours)
        }
    }

    private fun pruneExpiredDismissals(dismissals: List<InboxDismissalEntity>, now: Long) {
        val expired = dismissals.filter { now - it.dismissedAtMs > retentionMs }
        if (expired.isEmpty()) return
        viewModelScope.launch {
            expired.forEach { runCatching { dismissalDao.deleteByKey(it.issueKey) } }
        }
    }

    private fun parseEpochMillis(value: String): Long? = runCatching {
        java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli()
    }.getOrNull()
}

private const val MINUTE_OF_DAY_START = 0
private const val MINUTE_OF_DAY_END = 1440
private const val MIN_GAP_MINUTES = 1
private const val MAX_GAP_MINUTES = 24 * 60
private const val MIN_DURATION_HOURS = 1
private const val MAX_DURATION_HOURS = 24
private const val DAYS_PER_WEEK = 7
private const val LAST_N_DAYS = 30
