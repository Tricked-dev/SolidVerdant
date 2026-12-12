/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.data.repository

import androidx.room.withTransaction
import dev.tricked.solidverdant.data.local.db.AppDatabase
import dev.tricked.solidverdant.data.local.db.CatalogDao
import dev.tricked.solidverdant.data.local.db.OutboxDao
import dev.tricked.solidverdant.data.local.db.OutboxEntity
import dev.tricked.solidverdant.data.local.db.OutboxOpType
import dev.tricked.solidverdant.data.local.db.RateLimitMarker
import dev.tricked.solidverdant.data.local.db.SyncMetaDao
import dev.tricked.solidverdant.data.local.db.SyncMetaEntity
import dev.tricked.solidverdant.data.local.db.SyncState
import dev.tricked.solidverdant.data.local.db.TimeEntryDao
import dev.tricked.solidverdant.data.local.db.TimeEntryEntity
import dev.tricked.solidverdant.data.local.db.toEntity
import dev.tricked.solidverdant.data.local.db.toModel
import dev.tricked.solidverdant.data.model.Client
import dev.tricked.solidverdant.data.model.Project
import dev.tricked.solidverdant.data.model.Tag
import dev.tricked.solidverdant.data.model.Task
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.model.TimeEntryType
import dev.tricked.solidverdant.data.model.isLocalTimeEntryId
import dev.tricked.solidverdant.data.remote.RemoteDataSource
import dev.tricked.solidverdant.data.remote.TimeEntriesQuery
import dev.tricked.solidverdant.domain.time.formatTimeEntryInstant
import dev.tricked.solidverdant.domain.time.isRunningTimeEntry
import dev.tricked.solidverdant.domain.time.parseTimeEntryInstant
import dev.tricked.solidverdant.domain.time.startOfDayIn
import dev.tricked.solidverdant.sync.ConflictSnapshot
import dev.tricked.solidverdant.sync.CreatePayload
import dev.tricked.solidverdant.sync.StartPayload
import dev.tricked.solidverdant.sync.StopPayload
import dev.tricked.solidverdant.sync.UpdatePayload
import dev.tricked.solidverdant.util.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import timber.log.Timber
import java.time.Duration
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

private const val MONTH_PAGE_SIZE = 250
private const val MAX_MONTH_ENTRIES = 15_000

/**
 * How far before a month its query reaches for entries that start earlier and run into it. The
 * server filters both bounds by start time, so an unbounded lower edge re-downloaded the whole
 * history for every month. Two days cover entries that cross midnight into the month (and a
 * weekend-long one). A month of carry-in doubled every calendar download while the calendar
 * already loads the adjacent months, whose own load brings any longer entry into Room.
 */
private const val MONTH_CARRY_IN_DAYS = 2L

/** Cached history kept offline: a bit over a year, covering the calendar's and statistics' usual reach. */
private const val CACHE_RETENTION_DAYS = 400L

/** A prune candidate must also not have been written (pulled or edited) for this long. */
private const val CACHE_UNTOUCHED_DAYS = 30L

/** A foreground refresh within this long of the last catalogue fetch reuses the cached catalogue. */
private const val CATALOG_TTL_MS = 5 * 60 * 1_000L

// A rate-limited month page waits for the server's Retry-After (clamped) before trying again.
private const val RATE_LIMIT_ATTEMPTS = 3
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val MIN_RETRY_AFTER_SECONDS = 1L
private const val MAX_RETRY_AFTER_SECONDS = 60L
private const val DEFAULT_RETRY_AFTER_SECONDS = 5L
private const val MILLIS_PER_SECOND = 1_000L

@Singleton
@Suppress("LargeClass")
class TimeEntryRepository @Inject constructor(
    private val timeEntryDao: TimeEntryDao,
    private val catalogDao: CatalogDao,
    private val outboxDao: OutboxDao,
    private val syncMetaDao: SyncMetaDao,
    private val remote: RemoteDataSource,
    private val clock: Clock,
    private val json: Json,
    private val database: AppDatabase,
) : TimeEntryReader {
    private val softDeleteCommitter = SoftDeleteCommitter(timeEntryDao, outboxDao, database, json, clock)

    /** When each organization's catalogue was last fetched in this process (see [refreshAll]). */
    private val catalogFetchedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private class RefreshFetch(
        val projects: List<Project>?,
        val clients: List<Client>?,
        val tasks: List<Task>?,
        val tags: List<Tag>?,
        val entries: List<TimeEntry>,
        val memberships: List<dev.tricked.solidverdant.data.model.Membership>?,
    )

    /** Upsert [fetched] only when some row is new or differs from [existing]. */
    private suspend fun <T> upsertIfChanged(existing: List<T>, fetched: List<T>, upsert: suspend (List<T>) -> Unit) {
        val known = existing.toHashSet()
        if (fetched.any { it !in known }) upsert(fetched)
    }

    /** The earliest month-query start loaded in this process; the cache prune never goes past it. */
    private val earliestLoadedStart = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val cachePrunedThisProcess = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Drop cached server copies far older than anything the app shows by default, so the
     * unbounded per-organization history query stays small. Conservative: only SYNCED rows with
     * nothing queued, started more than [CACHE_RETENTION_DAYS] ago, not written for
     * [CACHE_UNTOUCHED_DAYS], and never inside a month the calendar loaded in this process.
     * Pruned entries come back with the next month load or pull that covers them.
     */
    suspend fun pruneOldCache(): Int {
        val now = clock.nowMs()
        val retentionFloor = formatTimeEntryInstant(
            java.time.Instant.ofEpochMilli(now).minus(Duration.ofDays(CACHE_RETENTION_DAYS)).atZone(ZoneOffset.UTC),
        )
        val floor = earliestLoadedStart.get()?.let { minOf(it, retentionFloor) } ?: retentionFloor
        val pruned = timeEntryDao.pruneSyncedEntries(
            startBefore = floor,
            untouchedSinceMs = now - Duration.ofDays(CACHE_UNTOUCHED_DAYS).toMillis(),
        )
        if (pruned > 0) Timber.i("Pruned %d old cached entries", pruned)
        return pruned
    }

    enum class EntrySyncStatus { SYNCED, PENDING, RETRYING, FAILED, CONFLICT }

    data class SyncConflict(val local: TimeEntry, val server: TimeEntry?, val serverDeleted: Boolean, val localDeleted: Boolean)

    data class SyncOperation(
        val entryId: String,
        val type: OutboxOpType,
        val status: EntrySyncStatus,
        val attemptCount: Int,
        val error: String?,
    )
    fun observeProjects(orgId: String): Flow<List<Project>> = catalogDao.observeProjects(orgId).map { list -> list.map { it.toModel() } }

    fun observeClients(orgId: String): Flow<List<Client>> = catalogDao.observeClients(orgId).map { list -> list.map { it.toModel() } }

    fun observeTasks(orgId: String): Flow<List<Task>> = catalogDao.observeTasks(orgId).map { list -> list.map { it.toModel() } }

    fun observeTags(orgId: String): Flow<List<Tag>> = catalogDao.observeTags(orgId).map { list -> list.map { it.toModel() } }

    suspend fun createProject(organizationId: String, name: String, clientId: String? = null): Result<Project> =
        remote.createProject(organizationId, name, clientId).onSuccess { catalogDao.upsertProjects(listOf(it.toEntity(organizationId))) }

    suspend fun createClient(organizationId: String, name: String): Result<Client> =
        remote.createClient(organizationId, name).onSuccess { catalogDao.upsertClients(listOf(it.toEntity(organizationId))) }

    suspend fun createTask(organizationId: String, name: String, projectId: String): Result<Task> =
        remote.createTask(organizationId, name, projectId).onSuccess { catalogDao.upsertTasks(listOf(it.toEntity(organizationId))) }

    suspend fun createTag(organizationId: String, name: String): Result<Tag> =
        remote.createTag(organizationId, name).onSuccess { catalogDao.upsertTags(listOf(it.toEntity(organizationId))) }

    /**
     * The organization's visible entries (newest start first) with their catalogue tags. One
     * joined query instead of three combined flows, so a write produces one emission, and an
     * emission equal to the previous one (a write that changed nothing visible, e.g. another
     * organization's rows) is not re-delivered to every screen.
     */
    override fun observeTimeEntries(organizationId: String): Flow<List<TimeEntry>> =
        timeEntryDao.observeVisibleEntriesWithTags(organizationId)
            .map { rows ->
                val entities = LinkedHashMap<String, TimeEntryEntity>()
                val tagsByEntry = HashMap<String, MutableList<Tag>>()
                rows.forEach { row ->
                    entities.putIfAbsent(row.entry.id, row.entry)
                    if (row.tagId != null) {
                        tagsByEntry.getOrPut(row.entry.id, ::mutableListOf) += Tag(row.tagId, row.tagName.orEmpty())
                    }
                }
                entities.values.map { entity -> entity.toModel(tagsByEntry[entity.id].orEmpty()) }
            }
            .distinctUntilChanged()

    fun observeConflicts(organizationId: String): Flow<List<SyncConflict>> = combine(
        timeEntryDao.observeConflicts(organizationId),
        catalogDao.observeTags(organizationId),
        timeEntryDao.observeTagRefs(organizationId),
    ) { entities, tagEntities, tagRefs ->
        val tagsById = tagEntities.associate { it.id to it.toModel() }
        val tagIdsByEntry = tagRefs.groupBy({ it.timeEntryId }, { it.tagId })
        entities.mapNotNull { entity ->
            val localTags = tagIdsByEntry[entity.id].orEmpty().mapNotNull { tagsById[it] }
            val serverJson = entity.conflictServerJson
            val serverDeleted = serverJson == ConflictSnapshot.DELETED_MARKER
            val server = if (serverDeleted || serverJson == null) {
                null
            } else {
                runCatching { json.decodeFromString<TimeEntry>(serverJson) }.getOrNull()
            }
            SyncConflict(
                local = entity.toModel(localTags),
                server = server,
                serverDeleted = serverDeleted,
                localDeleted = entity.pendingDelete,
            )
        }
    }

    @Suppress("LoopWithTooManyJumpStatements")
    override suspend fun loadMonth(organizationId: String, memberId: String, month: YearMonth, zone: ZoneId) {
        val pullStartedAtMs = clock.nowMs()
        val pageSize = MONTH_PAGE_SIZE
        var offset = 0
        val queryStart = month.atDay(1).minusDays(MONTH_CARRY_IN_DAYS).startOfDayIn(zone).toInstant().toString()
        val queryEnd = month.plusMonths(1).atDay(1).startOfDayIn(zone).toInstant().toString()
        earliestLoadedStart.accumulateAndGet(canonicalTimestamp(queryStart)) { current, loaded ->
            if (current == null || (loaded != null && loaded < current)) loaded else current
        }
        // Tombstoning (SV-020) must be scoped to exactly what was fetched: the union of every
        // returned id, bounded by the tightest [minStart, maxStart] actually observed across all
        // pages of this call. Widening either bound risks deleting a local row the fetch never
        // covered; narrowing risks leaving a server-side deletion stuck locally.
        val allServerIds = mutableListOf<String>()
        var minStart: String? = null
        var maxStart: String? = null
        while (offset < MAX_MONTH_ENTRIES) {
            val response = waitingOutRateLimits {
                remote.getTimeEntries(
                    TimeEntriesQuery(
                        organizationId = organizationId,
                        memberId = memberId,
                        limit = pageSize,
                        offset = offset,
                        onlyFullDates = false,
                        // Solidtime filters both bounds by the entry's start timestamp, so the lower
                        // bound reaches back far enough to keep a long entry that carries into the month.
                        start = queryStart,
                        end = queryEnd,
                    ),
                )
            }.getOrElse {
                if (it is CancellationException) throw it
                Timber.e(it, "Failed loading calendar month %s", month)
                throw it
            }
            val now = clock.nowMs()
            applyServerEntries(
                response.data.map { it.toEntity(updatedAt = now, syncState = SyncState.SYNCED) },
                response.data.associate { entry -> entry.id to entry.tags.map { it.id } },
                pullStartedAtMs = pullStartedAtMs,
            )
            allServerIds += response.data.map { it.id }
            response.data.forEach { entry ->
                if (minStart == null || entry.start < minStart.orEmpty()) minStart = entry.start
                if (maxStart == null || entry.start > maxStart.orEmpty()) maxStart = entry.start
            }
            if (response.data.isEmpty()) break
            offset += response.data.size
            if (response.data.size < pageSize || offset >= (response.meta?.total ?: Int.MAX_VALUE)) break
        }
        val rangeStart = minStart
        val rangeEnd = maxStart
        if (rangeStart != null && rangeEnd != null) {
            timeEntryDao.tombstoneMissing(
                organizationId,
                rangeStart,
                rangeEnd,
                allServerIds,
                pullStartedAtMs = pullStartedAtMs,
            )
        }
    }

    /** Run [request], waiting out up to [RATE_LIMIT_ATTEMPTS] HTTP 429 replies as the server asks. */
    private suspend fun <T> waitingOutRateLimits(request: suspend () -> Result<T>): Result<T> {
        repeat(RATE_LIMIT_ATTEMPTS) {
            val result = request()
            val error = result.exceptionOrNull()
            if (error !is HttpException || error.code() != HTTP_TOO_MANY_REQUESTS) return result
            val waitSeconds = error.response()?.headers()?.get("Retry-After")?.trim()?.toLongOrNull()
                ?.coerceIn(MIN_RETRY_AFTER_SECONDS, MAX_RETRY_AFTER_SECONDS)
                ?: DEFAULT_RETRY_AFTER_SECONDS
            Timber.w("Rate limited while loading calendar entries; retrying in %d s", waitSeconds)
            delay(waitSeconds * MILLIS_PER_SECOND)
        }
        return request()
    }

    suspend fun hasPendingActiveWrite(orgId: String): Boolean = timeEntryDao.hasPendingActiveWrite(orgId)

    fun observeActiveEntry(orgId: String): Flow<TimeEntry?> = timeEntryDao.observeActive(orgId).map { entity ->
        entity?.toModel(timeEntryDao.tagIdsFor(entity.id).map { Tag(it) })
    }

    /**
     * This user's running timer in Room for [orgId], or null. Surfaces outside the app use it to
     * act on the same timer Track shows, including one whose START has not synced yet.
     */
    suspend fun localActiveEntry(orgId: String, userId: String): TimeEntry? =
        timeEntryDao.getActive(orgId)?.takeIf { it.userId == userId }?.let { it.toModel(timeEntryDao.tagIdsFor(it.id).map(::Tag)) }

    /** Whether any operation for [entryId] is still queued or parked in the outbox. */
    suspend fun hasPendingSync(entryId: String): Boolean = outboxDao.hasAnyForEntry(entryId)

    /** Stopped or deleted on this device while the server has not received it yet. */
    suspend fun isStoppingLocally(entryId: String): Boolean {
        val row = timeEntryDao.getById(entryId) ?: return false
        return (row.end != null || row.pendingDelete) && outboxDao.hasAnyForEntry(entryId)
    }

    /**
     * Cache one authoritative server entry (e.g. the account's active timer found by a system
     * surface) with the same guards as a pull: a pending edit or conflict keeps the local row.
     * Returns the Room row afterwards.
     */
    suspend fun adoptServerEntry(entry: TimeEntry): TimeEntry? {
        val now = clock.nowMs()
        applyServerEntries(
            listOf(entry.toEntity(updatedAt = now, syncState = SyncState.SYNCED)),
            mapOf(entry.id to entry.tags.map { it.id }),
            pullStartedAtMs = now,
        )
        return timeEntryDao.getById(entry.id)?.let { it.toModel(timeEntryDao.tagIdsFor(it.id).map(::Tag)) }
    }

    fun observeOutboxCount(): Flow<Int> = outboxDao.observeCount()

    /** Terminal failures queued for organizations other than [organizationId]; [observeSyncOperations] hides them. */
    fun observeFailedOperationCountOutsideOrganization(organizationId: String): Flow<Int> =
        outboxDao.observeDeadLetteredOutsideOrganization(organizationId)

    /**
     * Reactive sync freshness for an org (last full pull + last successful push), for the dedicated
     * Sync Center screen (#33). Delegates to [SyncMetaDao.observe] so the UI never touches the DAO
     * directly. Emits NULL until the first sync stamps a row.
     */
    fun observeSyncMeta(orgId: String): Flow<SyncMetaEntity?> = syncMetaDao.observe(orgId)

    override fun observeSyncOperations(organizationId: String): Flow<List<SyncOperation>> = combine(
        outboxDao.observeAll(),
        timeEntryDao.observeConflicts(organizationId),
    ) { operations, conflicts ->
        val organizationOps = operations.filter { it.organizationId == organizationId }
        val queuedIds = organizationOps.map { it.timeEntryId }.toSet()
        val queued = organizationOps.map { op ->
            SyncOperation(
                entryId = op.timeEntryId,
                type = op.opType,
                status = when {
                    op.deadLettered -> EntrySyncStatus.FAILED
                    op.attemptCount > 0 || RateLimitMarker.matches(op.lastError) -> EntrySyncStatus.RETRYING
                    else -> EntrySyncStatus.PENDING
                },
                attemptCount = op.attemptCount,
                error = op.lastError,
            )
        }
        queued + conflicts.filterNot { it.id in queuedIds }.map { conflict ->
            SyncOperation(
                entryId = conflict.id,
                // The outbox operation is removed when a conflict is captured, but a pending
                // local delete remains encoded on the Room row. Preserve that intent so Sync &
                // recovery does not mislabel a guarded deletion as an ordinary edit.
                type = if (conflict.pendingDelete) OutboxOpType.DELETE else OutboxOpType.UPDATE,
                status = EntrySyncStatus.CONFLICT,
                attemptCount = 0,
                error = null,
            )
        }
    }

    /**
     * Pull the full first frame for an org and upsert into Room (last-write-wins).
     *
     * The catalogue (projects, clients, tasks, tags: all pages) is skipped when it was fetched
     * less than [CATALOG_TTL_MS] ago, unless [forceCatalog] (an explicit user refresh) asks for
     * it. Independent requests run concurrently, and rows that did not change are not rewritten,
     * so an unchanged refresh does not wake every Room observer.
     */
    suspend fun refreshAll(organizationId: String, memberId: String, forceCatalog: Boolean = false): Result<Unit> = try {
        // A delete whose undo window died with its ViewModel is still hidden locally; commit it
        // before pulling, so the refresh does not keep skipping a row nothing will ever delete.
        runCatching { commitOrphanedSoftDeletes() }.onFailure { error ->
            if (error is CancellationException) throw error
            Timber.w(error, "Could not commit orphaned soft deletes")
        }
        val pullStartedAtMs = clock.nowMs()
        // The in-memory TTL only counts while Room still holds that pull: a logout or account
        // switch wipes sync_meta together with the catalogue.
        val catalogFresh = catalogFetchedAtMs[organizationId]?.let { pullStartedAtMs - it in 0 until CATALOG_TTL_MS } == true &&
            syncMetaDao.get(organizationId) != null
        val refreshCatalog = forceCatalog || !catalogFresh
        val fetched = coroutineScope {
            val projects = if (refreshCatalog) async { remote.getProjects(organizationId).getOrThrow() } else null
            val clients = if (refreshCatalog) async { remote.getClients(organizationId).getOrThrow() } else null
            val tasks = if (refreshCatalog) async { remote.getTasks(organizationId).getOrThrow() } else null
            val tags = if (refreshCatalog) async { remote.getTags(organizationId).getOrThrow() } else null
            val entries = async {
                remote.getTimeEntries(
                    TimeEntriesQuery(organizationId, memberId, limit = 250, offset = 0, onlyFullDates = false),
                ).getOrThrow().data
            }
            // Memberships/organizations cache so auth-adjacent screens can read offline. Optional.
            val memberships = async {
                remote.getMyMemberships().getOrElse { error ->
                    if (error is CancellationException) throw error
                    null
                }
            }
            RefreshFetch(
                projects = projects?.await(),
                clients = clients?.await(),
                tasks = tasks?.await(),
                tags = tags?.await(),
                entries = entries.await(),
                memberships = memberships.await(),
            )
        }

        fetched.projects?.let {
            upsertIfChanged(catalogDao.getProjects(organizationId), it.map { p -> p.toEntity(organizationId) }, catalogDao::upsertProjects)
        }
        fetched.clients?.let {
            upsertIfChanged(catalogDao.getClients(organizationId), it.map { c -> c.toEntity(organizationId) }, catalogDao::upsertClients)
        }
        fetched.tasks?.let {
            upsertIfChanged(catalogDao.getTasks(organizationId), it.map { t -> t.toEntity(organizationId) }, catalogDao::upsertTasks)
        }
        fetched.tags?.let {
            upsertIfChanged(catalogDao.getTags(organizationId), it.map { t -> t.toEntity(organizationId) }, catalogDao::upsertTags)
        }
        if (refreshCatalog) catalogFetchedAtMs[organizationId] = pullStartedAtMs
        fetched.memberships?.let { memberships ->
            upsertIfChanged(catalogDao.getMemberships(), memberships.map { it.toEntity() }, catalogDao::upsertMemberships)
            upsertIfChanged(catalogDao.getOrganizations(), memberships.map { it.organization.toEntity() }, catalogDao::upsertOrganizations)
        }

        val entries = fetched.entries
        val now = clock.nowMs()
        // Single transaction; the pending-edit/soft-delete and in-flight-pull guards live in
        // applyServerEntries. The pull-start timestamp prevents a response that was already in
        // flight from overwriting a newer successful local sync.
        applyServerEntries(
            entries.map { it.toEntity(updatedAt = now, syncState = SyncState.SYNCED) },
            entries.associate { entry -> entry.id to entry.tags.map { it.id } },
            pullStartedAtMs = pullStartedAtMs,
        )
        // SV-020: propagate server-side deletions. This page's sort order isn't guaranteed, so
        // scope the tombstone strictly to the observed [minStart, maxStart] of what actually came
        // back rather than "0 to now" — that keeps it a safe subset of the real fetch no matter
        // how the server orders results, at the cost of not catching a deletion outside this
        // single page on orgs with more than one page of entries.
        val starts = entries.map { it.start }
        if (starts.isNotEmpty()) {
            timeEntryDao.tombstoneMissing(
                organizationId,
                starts.min(),
                starts.max(),
                entries.map { it.id },
                pullStartedAtMs = pullStartedAtMs,
            )
        }
        // Stamp the pull-refresh moment without clobbering the push timestamp (a concurrent
        // SyncWorker flush may have written lastPushAtMs); stampFullSync updates that column alone.
        syncMetaDao.stampFullSync(organizationId, now)
        if (cachePrunedThisProcess.compareAndSet(false, true)) {
            runCatching { pruneOldCache() }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "Could not prune the entry cache")
            }
        }
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "refreshAll failed")
        Result.failure(e)
    }

    // ---- Optimistic writes + outbox enqueue ----

    suspend fun startEntry(
        organizationId: String,
        memberId: String,
        userId: String,
        projectId: String?,
        taskId: String?,
        description: String,
        tagIds: List<String>,
        billable: Boolean = false,
    ): TimeEntry {
        val now = clock.nowMs()
        val localId = "local-" + java.util.UUID.randomUUID().toString()
        val start = nowIso()
        val entry = TimeEntry(
            id = localId, description = description, userId = userId, start = start,
            end = null, duration = null, taskId = taskId, projectId = projectId,
            tags = tagIds.map(::Tag), billable = billable, organizationId = organizationId,
        )
        // SV-026: the optimistic Room write and its outbox enqueue must commit atomically, or a
        // crash between them yields an entry Room shows but the outbox never learns to sync (or
        // vice versa).
        val existingActive = database.withTransaction<TimeEntry?> {
            // Start is account-wide on the server. Keep the local source of truth equally strict:
            // a repeated tap, a stale callback, or two app surfaces racing must not create a
            // second local active row. A different user's entry can exist in the same organization
            // when the server exposes organization-wide history, so only adopt this user's row.
            val active = timeEntryDao.getActive(organizationId)?.takeIf { it.userId == userId }
            if (active != null) {
                return@withTransaction active.toModel(
                    timeEntryDao.tagIdsFor(active.id).map(::Tag),
                )
            }

            timeEntryDao.upsert(entry.toEntity(updatedAt = now, syncState = SyncState.PENDING))
            timeEntryDao.replaceTagRefs(localId, tagIds)
            outboxDao.insert(
                OutboxEntity(
                    opType = OutboxOpType.START,
                    organizationId = organizationId,
                    timeEntryId = localId,
                    createdAtMs = now,
                    clientId = newClientId(),
                    payloadJson = json.encodeToString(
                        StartPayload(memberId, userId, projectId, taskId, description, tagIds, start = start, billable = billable),
                    ),
                ),
            )
            null
        }
        return existingActive ?: entry
    }

    /**
     * Stop [running] with the metadata in [editedRunning] and start a new entry, in one transaction:
     * the play button on another entry moves the timer onto that job without a moment where
     * neither or both run. Returns the running entry afterwards, as [startEntry] does.
     */
    @Suppress("LongParameterList")
    suspend fun switchEntry(
        running: TimeEntry,
        editedRunning: TimeEntry,
        runningTagIds: List<String>,
        organizationId: String,
        memberId: String,
        userId: String,
        projectId: String?,
        taskId: String?,
        description: String,
        tagIds: List<String>,
        billable: Boolean,
    ): TimeEntry = database.withTransaction {
        stopEntryInternal(running, running.userId, editedRunning, runningTagIds)
        startEntry(organizationId, memberId, userId, projectId, taskId, description, tagIds, billable)
    }

    suspend fun stopEntry(entry: TimeEntry, userId: String) {
        stopEntryInternal(entry, userId, editedEntry = null, editedTagIds = null)
    }

    /**
     * Stop a running entry while committing the metadata currently visible in Track.
     *
     * A STOP request carries only timestamps, so edits need their own UPDATE operation. The Room
     * write and both ordered outbox operations stay in one transaction so refresh or process death
     * cannot expose a stopped row whose metadata existed only in Compose.
     */
    suspend fun stopEntryWithEdits(entry: TimeEntry, userId: String, editedEntry: TimeEntry, tagIds: List<String>) {
        stopEntryInternal(entry, userId, editedEntry, tagIds)
    }

    private suspend fun stopEntryInternal(entry: TimeEntry, userId: String, editedEntry: TimeEntry?, editedTagIds: List<String>?) {
        val now = clock.nowMs()
        val end = nowIso()
        database.withTransaction {
            // A stale UI callback may arrive after the first stop already committed. Stopping a
            // completed row again must be a no-op: re-enqueuing STOP would overwrite the captured
            // end time and make one user action look like multiple adjacent entries remotely.
            if (entry.end != null) return@withTransaction

            // START reconciliation replaces a local id with the server id. The UI can still hold
            // the retired local snapshot for one frame and hand it back here. Resolve that narrow
            // race to the matching active row so Stop cannot create an orphaned completed local
            // row while leaving the server-owned row running.
            val current = timeEntryDao.getById(entry.id)
                ?: timeEntryDao.getActive(entry.organizationId)?.takeIf {
                    it.userId == entry.userId && sameInstant(it.start, entry.start)
                }
            val targetId = current?.id ?: entry.id
            val targetOrganizationId = current?.organizationId ?: entry.organizationId
            val targetStart = current?.start ?: entry.start
            if (current?.end != null) return@withTransaction
            if (current?.syncState == SyncState.CONFLICT) {
                // Stopping is the one mutation allowed on a conflicted row: time capture must not
                // be blocked. Keep the row conflicted and preserve the server recovery copy, but
                // still enqueue the narrow end-only STOP so the server timer actually ends.
                timeEntryDao.upsert(
                    current.copy(
                        end = end,
                        duration = completedDurationSeconds(targetStart, end),
                        updatedAt = now,
                        pendingDelete = false,
                    ),
                )
                outboxDao.insert(
                    OutboxEntity(
                        opType = OutboxOpType.STOP,
                        organizationId = targetOrganizationId,
                        timeEntryId = targetId,
                        createdAtMs = now,
                        clientId = newClientId(),
                        payloadJson = json.encodeToString(StopPayload(userId, targetStart, end = end)),
                    ),
                )
                return@withTransaction
            }
            val base = captureBaseSnapshot(targetId)
            val currentTagIds = timeEntryDao.tagIdsFor(targetId)
            val contentChanged = editedEntry != null &&
                (
                    current == null ||
                        current.description.orEmpty() != editedEntry.description.orEmpty() ||
                        current.projectId != editedEntry.projectId ||
                        current.taskId != editedEntry.taskId ||
                        current.billable != editedEntry.billable ||
                        current.type != editedEntry.type ||
                        currentTagIds.toSet() != editedTagIds.orEmpty().toSet()
                    )
            val content = if (contentChanged) {
                val updated = (current ?: entry.toEntity(updatedAt = now, syncState = SyncState.PENDING)).copy(
                    id = targetId,
                    description = editedEntry.description,
                    projectId = editedEntry.projectId,
                    taskId = editedEntry.taskId,
                    billable = editedEntry.billable,
                    type = editedEntry.type,
                    updatedAt = now,
                    syncState = SyncState.PENDING,
                )
                timeEntryDao.upsert(updated)
                timeEntryDao.replaceTagRefs(targetId, editedTagIds.orEmpty())
                outboxDao.insert(
                    OutboxEntity(
                        opType = OutboxOpType.UPDATE,
                        organizationId = targetOrganizationId,
                        timeEntryId = targetId,
                        createdAtMs = now,
                        clientId = newClientId(),
                        payloadJson = json.encodeToString(
                            UpdatePayload(
                                updated.userId,
                                targetStart,
                                end = null,
                                updated.description,
                                updated.projectId,
                                updated.taskId,
                                updated.billable,
                                editedTagIds.orEmpty(),
                                type = updated.type,
                            ),
                        ),
                        baseSnapshotJson = base,
                    ),
                )
                updated
            } else {
                current
            }
            val duration = completedDurationSeconds(targetStart, end)
            val stopped = content?.copy(end = end, duration = duration, updatedAt = now, syncState = SyncState.PENDING)
                ?: entry.copy(end = end, duration = duration).toEntity(updatedAt = now, syncState = SyncState.PENDING)
            timeEntryDao.upsert(stopped)
            outboxDao.insert(
                OutboxEntity(
                    opType = OutboxOpType.STOP,
                    organizationId = targetOrganizationId,
                    timeEntryId = targetId,
                    createdAtMs = now,
                    clientId = newClientId(),
                    payloadJson = json.encodeToString(StopPayload(userId, targetStart, end = end)),
                    baseSnapshotJson = base,
                ),
            )
        }
    }

    /**
     * The Room row an entry snapshot refers to now. UI surfaces hold a [TimeEntry] captured
     * before START/CREATE reconciliation rekeyed the row to its server id, so [entry].id can be
     * retired. Rule: the exact id when that row exists; otherwise, for a `local-` id only, the row
     * with the same organization, user and start (the identity a reconcile preserves); otherwise
     * null. Callers must never write under a retired id: that resurrects a ghost row plus an
     * outbox op that can only 404.
     */
    private suspend fun resolveCurrentId(entry: TimeEntry): String? = timeEntryDao.getById(entry.id)?.id
        ?: entry.id.takeIf(::isLocalTimeEntryId)?.let { findByIdentity(entry)?.id }

    /**
     * Identity lookups compare strings in SQL, but callers hand in the same instant in different
     * shapes (`+02:00` from the calendar, `Z` from the server). Look up the canonical form Room
     * stores for every write, then the caller's raw form for rows written before normalisation.
     */
    private suspend fun findByIdentity(entry: TimeEntry): TimeEntryEntity? {
        val canonical = canonicalTimestamp(entry.start)
        return timeEntryDao.findByIdentity(entry.organizationId, entry.userId, canonical)
            ?: entry.start.takeIf { it != canonical }?.let { timeEntryDao.findByIdentity(entry.organizationId, entry.userId, it) }
    }

    class TimerStartAfterEndException : IllegalArgumentException()

    // A running editor can outlive both START reconciliation and a stop from another surface.
    // Follow the exact id change and preserve the recorded end in the same transaction as UPDATE.
    private suspend fun resolveTimerEdit(entry: TimeEntry): TimeEntry {
        val row = timeEntryDao.getById(entry.id) ?: database.lastStartRekey
            ?.takeIf { it.first == entry.id }?.let { timeEntryDao.getById(it.second) }
        check(row != null && !row.pendingDelete && row.organizationId == entry.organizationId && row.userId == entry.userId)
        val end = completedEndIso(row)
        if (end != null) {
            val startInstant = parseTimeEntryInstant(entry.start)
            val endInstant = parseTimeEntryInstant(end)
            if (startInstant == null || endInstant == null || startInstant >= endInstant) throw TimerStartAfterEndException()
        }
        return entry.copy(id = row.id, end = end)
    }

    suspend fun updateEntry(entry: TimeEntry, tagIds: List<String>): TimeEntry {
        val now = clock.nowMs()
        return database.withTransaction {
            val resolved = if (isRunningTimeEntry(entry)) {
                resolveTimerEdit(entry)
            } else {
                entry.copy(
                    id = checkNotNull(resolveCurrentId(entry)) {
                        "This entry no longer exists locally; refresh before editing it"
                    },
                )
            }
            val targetId = resolved.id
            val normalizedEntry = resolved.copy(
                start = canonicalTimestamp(resolved.start),
                end = resolved.end?.let(::canonicalTimestamp),
            ).withDerivedCompletedDuration()
            check(timeEntryDao.getById(targetId)?.syncState != SyncState.CONFLICT) {
                "Resolve the sync conflict in Review before editing this entry"
            }
            val base = captureBaseSnapshot(targetId)
            timeEntryDao.upsert(normalizedEntry.toEntity(updatedAt = now, syncState = SyncState.PENDING))
            timeEntryDao.replaceTagRefs(targetId, tagIds)
            outboxDao.insert(
                OutboxEntity(
                    opType = OutboxOpType.UPDATE,
                    organizationId = entry.organizationId,
                    timeEntryId = targetId,
                    createdAtMs = now,
                    clientId = newClientId(),
                    payloadJson = json.encodeToString(
                        UpdatePayload(
                            normalizedEntry.userId,
                            normalizedEntry.start,
                            normalizedEntry.end,
                            normalizedEntry.description,
                            normalizedEntry.projectId,
                            normalizedEntry.taskId,
                            normalizedEntry.billable,
                            tagIds,
                            type = normalizedEntry.type,
                        ),
                    ),
                    baseSnapshotJson = base,
                ),
            )
            normalizedEntry
        }
    }

    suspend fun createCompletedEntry(
        organizationId: String,
        memberId: String,
        userId: String,
        description: String,
        projectId: String?,
        taskId: String?,
        tagIds: List<String>,
        billable: Boolean,
        start: String,
        end: String,
        type: TimeEntryType = TimeEntryType.WORK,
    ): TimeEntry {
        val now = clock.nowMs()
        val localId = "local-create-${java.util.UUID.randomUUID()}"
        val startAt = canonicalTimestamp(start)
        val endAt = canonicalTimestamp(end)
        val entry = TimeEntry(
            id = localId,
            description = description,
            userId = userId,
            start = startAt,
            end = endAt,
            duration = completedDurationSeconds(startAt, endAt),
            taskId = taskId,
            projectId = projectId,
            tags = tagIds.map { Tag(it) },
            billable = billable,
            organizationId = organizationId,
            type = type,
        )
        database.withTransaction {
            timeEntryDao.upsert(entry.toEntity(updatedAt = now, syncState = SyncState.PENDING))
            timeEntryDao.replaceTagRefs(localId, tagIds)
            outboxDao.insert(
                OutboxEntity(
                    opType = OutboxOpType.CREATE,
                    organizationId = organizationId,
                    timeEntryId = localId,
                    createdAtMs = now,
                    clientId = newClientId(),
                    payloadJson = json.encodeToString(
                        CreatePayload(
                            memberId,
                            userId,
                            startAt,
                            endAt,
                            description,
                            projectId,
                            taskId,
                            billable,
                            tagIds,
                            type = type,
                        ),
                    ),
                ),
            )
        }
        return entry
    }

    /**
     * Roadmap #13: create a straight duplicate of a completed entry, reusing [createCompletedEntry]
     * so the copy goes through the outbox exactly like any manual entry. The duplicate keeps the
     * same start/end and all metadata (description/project/task/tags/billable).
     *
     * Only completed, non-conflicted entries can be duplicated: a running entry has no `end` to copy
     * (duplicating an open timer would create a second running timer), and a CONFLICT entry is
     * edit-locked (SV-027) until resolved in Review.
     */
    suspend fun duplicateEntry(entryId: String, memberId: String): Result<TimeEntry> = try {
        val source = timeEntryDao.getById(entryId)
            ?: error("Entry not found")
        check(source.syncState != SyncState.CONFLICT) {
            "Resolve the sync conflict in Review before duplicating this entry"
        }
        val end = completedEndIso(source) ?: error("Cannot duplicate a running entry")
        Result.success(
            createCompletedEntry(
                organizationId = source.organizationId,
                memberId = memberId,
                userId = source.userId,
                description = source.description ?: "",
                projectId = source.projectId,
                taskId = source.taskId,
                tagIds = timeEntryDao.tagIdsFor(entryId),
                billable = source.billable,
                start = source.start,
                end = end,
                type = source.type,
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * Roadmap #13/#64: split a completed entry at [atIso] into two adjacent halves. Both Room
     * rows and both outbox operations are committed in one transaction, so a failed split cannot
     * leave only the shortened first half behind. Metadata (description/project/task/tags/billable)
     * is preserved on both halves.
     *
     * `at` must fall strictly inside the entry (`start < at < end`) — a half-open interval, so
     * `at == start` or `at == end` is rejected. Running and CONFLICT (SV-027) entries cannot split.
     * Returns the new second-half entry id so the caller can open it for immediate editing.
     */
    suspend fun splitEntry(entryId: String, atIso: String, memberId: String): Result<String> = try {
        val splitAt = canonicalTimestamp(atIso)
        val secondHalfId = "local-create-${java.util.UUID.randomUUID()}"
        database.withTransaction {
            val source = timeEntryDao.getById(entryId)
                ?: error("Entry not found")
            check(source.syncState != SyncState.CONFLICT) {
                "Resolve the sync conflict in Review before splitting this entry"
            }
            val end = completedEndIso(source) ?: error("Cannot split a running entry")
            // Parse as OffsetDateTime->Instant so mixed "Z"/"+02:00" offsets compare correctly.
            val startInstant = java.time.OffsetDateTime.parse(source.start).toInstant()
            val endInstant = java.time.OffsetDateTime.parse(end).toInstant()
            val atInstant = java.time.OffsetDateTime.parse(splitAt).toInstant()
            require(atInstant.isAfter(startInstant) && atInstant.isBefore(endInstant)) {
                "Split time must be strictly between the entry's start and end"
            }
            val tagIds = timeEntryDao.tagIdsFor(entryId)
            val now = clock.nowMs()
            val base = captureBaseSnapshot(entryId)
            val firstHalf = source.toModel(tagIds.map { Tag(it) })
                .copy(end = splitAt)
                .withDerivedCompletedDuration()
            val secondHalf = TimeEntry(
                id = secondHalfId,
                description = source.description,
                userId = source.userId,
                start = splitAt,
                end = end,
                duration = completedDurationSeconds(splitAt, end),
                taskId = source.taskId,
                projectId = source.projectId,
                tags = tagIds.map { Tag(it) },
                billable = source.billable,
                organizationId = source.organizationId,
                type = source.type,
            )

            // First half: shorten the original while retaining its server identity and base.
            timeEntryDao.upsert(firstHalf.toEntity(updatedAt = now, syncState = SyncState.PENDING))
            timeEntryDao.replaceTagRefs(entryId, tagIds)
            outboxDao.insert(
                OutboxEntity(
                    opType = OutboxOpType.UPDATE,
                    organizationId = source.organizationId,
                    timeEntryId = entryId,
                    createdAtMs = now,
                    clientId = newClientId(),
                    payloadJson = json.encodeToString(
                        UpdatePayload(
                            firstHalf.userId,
                            firstHalf.start,
                            firstHalf.end,
                            firstHalf.description,
                            firstHalf.projectId,
                            firstHalf.taskId,
                            firstHalf.billable,
                            tagIds,
                            type = firstHalf.type,
                        ),
                    ),
                    baseSnapshotJson = base,
                ),
            )

            // Second half: create a new local row and its matching server mutation atomically.
            timeEntryDao.upsert(secondHalf.toEntity(updatedAt = now, syncState = SyncState.PENDING))
            timeEntryDao.replaceTagRefs(secondHalfId, tagIds)
            outboxDao.insert(
                OutboxEntity(
                    opType = OutboxOpType.CREATE,
                    organizationId = source.organizationId,
                    timeEntryId = secondHalfId,
                    createdAtMs = now,
                    clientId = newClientId(),
                    payloadJson = json.encodeToString(
                        CreatePayload(
                            memberId,
                            source.userId,
                            splitAt,
                            end,
                            source.description.orEmpty(),
                            source.projectId,
                            source.taskId,
                            source.billable,
                            tagIds,
                            type = source.type,
                        ),
                    ),
                ),
            )
        }
        Result.success(secondHalfId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * SV-019 step 1 of 2: hide the entry locally right away, without telling the server anything
     * yet. No outbox op is created here, so a caller's undo window (see [TrackingViewModel]) can
     * still cancel the delete for free — there is nothing queued to race against the sync worker.
     * Safe to call for both server-synced and never-synced (`local-`) entries; [commitDelete] (or
     * [undoDelete]) decides what happens once the window closes.
     */
    suspend fun softDeleteLocal(entry: TimeEntry) {
        val now = clock.nowMs()
        val current = resolveCurrentId(entry)?.let { timeEntryDao.getById(it) }
        if (current?.syncState == SyncState.CONFLICT) return
        val hidden = current?.copy(updatedAt = now, syncState = SyncState.PENDING, pendingDelete = true)
            ?: entry.toEntity(updatedAt = now, syncState = SyncState.PENDING, pendingDelete = true)
        timeEntryDao.upsert(hidden)
    }

    /**
     * SV-019 step 2 of 2: commit the delete once the undo window has elapsed without an undo.
     *
     * SV-008: for an entry that never reached the server (`local-` id) there is nothing to tell
     * the server to delete — instead, cancel the entry's own queued START/CREATE and any dependent
     * STOP/UPDATE outbox ops (all keyed by the same local id) and drop the Room row outright. If a
     * server DELETE were enqueued here instead, the still-queued START/CREATE would upload first
     * and resurrect the "deleted" entry on the server.
     *
     * For an already-synced entry (server id), the Room row stays soft-deleted (from
     * [softDeleteLocal]) and a DELETE op is enqueued for the sync worker to apply.
     */
    suspend fun commitDelete(entry: TimeEntry) {
        softDeleteCommitter.commit(entry) { resolveCurrentId(it) }
    }

    /**
     * Commit soft deletes whose undo window was lost (the ViewModel job died with the process or
     * the screen before [commitDelete] ran). Runs before every full refresh; the sync worker runs
     * the same sweep before draining. Returns how many deletes were committed.
     */
    suspend fun commitOrphanedSoftDeletes(): Int = softDeleteCommitter.commitOrphans()

    /**
     * Convenience wrapper combining [softDeleteLocal] and an immediate [commitDelete], for
     * non-interactive callers (e.g. [ReviewDayViewModel]) that have no undo affordance and want
     * the previous one-shot delete behaviour.
     */
    suspend fun deleteEntry(entry: TimeEntry) {
        softDeleteLocal(entry)
        commitDelete(entry)
    }

    suspend fun undoDelete(entry: TimeEntry, memberId: String?): Boolean {
        val targetId = resolveCurrentId(entry) ?: entry.id
        val current = timeEntryDao.getById(targetId)
        // Window still open: softDeleteLocal ran but commitDelete never enqueued anything (no
        // DELETE op exists for this id yet), so a plain local restore is enough - there is nothing
        // server-facing to cancel. (A never-synced local- entry whose window already closed has no
        // Room row left at all - commitDelete hard-deletes it - so `current` alone rules that out.)
        if (current != null && current.pendingDelete && !outboxDao.hasPendingDelete(targetId)) {
            database.withTransaction {
                // SV-024: restore to the entry's real sync state, not the PENDING the soft-delete
                // stamped it with - a synced (server-id) row must go back to SYNCED so it isn't
                // silently skipped by applyServerEntries forever with no outbox op to fix it.
                timeEntryDao.restoreDeleted(targetId, restoredSyncState(targetId))
            }
            return true
        }
        if (outboxDao.cancelLatestDelete(targetId) == 0) {
            val end = entry.end ?: return false
            val membership = memberId ?: return false
            val now = clock.nowMs()
            val restored = entry.copy(id = "local-restore-${java.util.UUID.randomUUID()}")
            database.withTransaction {
                timeEntryDao.upsert(restored.toEntity(updatedAt = now, syncState = SyncState.PENDING))
                timeEntryDao.replaceTagRefs(restored.id, entry.tags.map { it.id })
                outboxDao.insert(
                    OutboxEntity(
                        opType = OutboxOpType.CREATE,
                        organizationId = entry.organizationId,
                        timeEntryId = restored.id,
                        createdAtMs = now,
                        clientId = newClientId(),
                        payloadJson = json.encodeToString(
                            CreatePayload(
                                membership, entry.userId, entry.start, end, entry.description.orEmpty(),
                                entry.projectId, entry.taskId, entry.billable, entry.tags.map { it.id },
                            ),
                        ),
                    ),
                )
            }
            return true
        }
        // SV-024: restore to the entry's real sync state (mirroring the window-still-open branch
        // above), regardless of what a stale local snapshot's syncState column says - never leave
        // a synced entry stuck PENDING with no outbox op.
        database.withTransaction {
            val state = restoredSyncState(targetId)
            if (current == null) {
                timeEntryDao.upsert(entry.copy(id = targetId).toEntity(updatedAt = clock.nowMs(), syncState = state))
                timeEntryDao.replaceTagRefs(targetId, entry.tags.map { it.id })
            } else {
                timeEntryDao.restoreDeleted(targetId, state)
            }
        }
        return true
    }

    /**
     * The state a restored row returns to. SYNCED only when nothing is queued for it: an UPDATE
     * made before the delete must keep the row PENDING, or the next pull overwrites the edit and
     * the worker later drops the operation against a row that looks up to date.
     */
    private suspend fun restoredSyncState(entryId: String): SyncState =
        if (isLocalTimeEntryId(entryId) || outboxDao.hasAnyForEntry(entryId)) SyncState.PENDING else SyncState.SYNCED

    suspend fun prepareRetry(entryId: String): Boolean = outboxDao.resetForRetry(entryId) > 0

    suspend fun prepareRetryAll(organizationId: String): Boolean = outboxDao.resetFailedForRetry(organizationId) > 0

    /**
     * SV-029: discard a dead-lettered (permanently failed) outbox operation without retrying it.
     * Used when the user acknowledges a failed-sync review item as intentional ("keep as is") -
     * otherwise the op keeps surfacing in Track's Sync center forever with only a re-failing Retry.
     */
    suspend fun discardFailedSync(entryId: String): Boolean = database.withTransaction {
        val discarded = outboxDao.deleteDeadLetteredByEntryId(entryId) > 0
        val row = timeEntryDao.getById(entryId)
        if (discarded && row != null && row.syncState == SyncState.PENDING && !outboxDao.hasAnyForEntry(entryId)) {
            if (isLocalTimeEntryId(entryId)) {
                // The discarded START/CREATE was the only way this entry could exist anywhere.
                timeEntryDao.clearTagRefs(entryId)
                timeEntryDao.deleteById(entryId)
            } else {
                // The server kept its version. Hand the row back to pulls (the next refresh
                // replaces the rejected local content) instead of leaving it PENDING forever,
                // which every pull skips.
                timeEntryDao.upsert(row.copy(syncState = SyncState.SYNCED, pendingDelete = false, updatedAt = clock.nowMs()))
            }
        }
        discarded
    }

    suspend fun resolveKeepMine(conflict: SyncConflict, memberId: String?): Boolean {
        val current = timeEntryDao.getById(conflict.local.id)
        val canResolve = current?.syncState == SyncState.CONFLICT &&
            current.conflictServerJson != null &&
            (!conflict.serverDeleted || memberId != null) &&
            (conflict.serverDeleted || conflict.server != null)
        if (!canResolve) return false
        val serverBaseSnapshot = conflict.server?.let { server ->
            json.encodeToString(
                ConflictSnapshot.of(
                    server.start,
                    server.end,
                    server.description,
                    server.projectId,
                    server.taskId,
                    server.billable,
                    server.tags.map { it.id },
                    type = server.type,
                ),
            )
        }
        val now = clock.nowMs()
        database.withTransaction {
            outboxDao.deleteByTimeEntryId(current.id)
            when {
                conflict.serverDeleted -> enqueueRecreate(current, conflict, requireNotNull(memberId), now)
                current.pendingDelete -> enqueueDelete(current, serverBaseSnapshot, now)
                else -> enqueueUpdate(current, conflict, serverBaseSnapshot, now)
            }
        }
        return true
    }

    private suspend fun enqueueRecreate(current: TimeEntryEntity, conflict: SyncConflict, memberId: String, now: Long) {
        timeEntryDao.upsert(
            current.copy(
                syncState = SyncState.PENDING,
                pendingDelete = false,
                conflictServerJson = null,
                updatedAt = now,
            ),
        )
        timeEntryDao.replaceTagRefs(current.id, conflict.local.tags.map { it.id })
        outboxDao.insert(
            OutboxEntity(
                opType = OutboxOpType.CREATE,
                organizationId = current.organizationId,
                timeEntryId = current.id,
                createdAtMs = now,
                clientId = newClientId(),
                payloadJson = json.encodeToString(
                    CreatePayload(
                        memberId,
                        current.userId,
                        current.start,
                        current.end ?: nowIso(),
                        current.description.orEmpty(),
                        current.projectId,
                        current.taskId,
                        current.billable,
                        conflict.local.tags.map { it.id },
                        type = current.type,
                    ),
                ),
            ),
        )
    }

    private suspend fun enqueueDelete(current: TimeEntryEntity, baseSnapshot: String?, now: Long) {
        timeEntryDao.upsert(
            current.copy(syncState = SyncState.PENDING, conflictServerJson = null, updatedAt = now),
        )
        outboxDao.insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = current.organizationId,
                timeEntryId = current.id,
                createdAtMs = now,
                clientId = newClientId(),
                payloadJson = "{}",
                baseSnapshotJson = baseSnapshot,
            ),
        )
    }

    private suspend fun enqueueUpdate(current: TimeEntryEntity, conflict: SyncConflict, baseSnapshot: String?, now: Long) {
        timeEntryDao.upsert(
            current.copy(syncState = SyncState.PENDING, conflictServerJson = null, updatedAt = now),
        )
        timeEntryDao.replaceTagRefs(current.id, conflict.local.tags.map { it.id })
        outboxDao.insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = current.organizationId,
                timeEntryId = current.id,
                createdAtMs = now,
                clientId = newClientId(),
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        current.userId,
                        current.start,
                        current.end,
                        current.description,
                        current.projectId,
                        current.taskId,
                        current.billable,
                        conflict.local.tags.map { it.id },
                        type = current.type,
                    ),
                ),
                baseSnapshotJson = baseSnapshot,
            ),
        )
    }

    suspend fun resolveKeepMine(entryId: String, memberId: String?): Boolean {
        return resolveKeepMine(conflictFor(entryId) ?: return false, memberId)
    }

    suspend fun resolveKeepTheirs(conflict: SyncConflict): Boolean {
        val current = timeEntryDao.getById(conflict.local.id)
        val canResolve = current?.syncState == SyncState.CONFLICT &&
            (conflict.server != null || current.conflictServerJson == ConflictSnapshot.DELETED_MARKER)
        if (!canResolve) return false
        val server = conflict.server
        return if (server == null) {
            database.withTransaction {
                timeEntryDao.clearTagRefs(current.id)
                timeEntryDao.deleteById(current.id)
                outboxDao.deleteByTimeEntryId(current.id)
            }
            true
        } else {
            val now = clock.nowMs()
            database.withTransaction {
                // Choosing the server's metadata never cancels a stop the user already made: a
                // still-queued STOP keeps the local end and stays queued so the timer really ends.
                val stopQueued = server.end == null && current.end != null && outboxDao.hasStopForEntry(current.id)
                val adopted = if (stopQueued) {
                    server.toEntity(updatedAt = now, syncState = SyncState.PENDING).copy(end = current.end, duration = current.duration)
                } else {
                    server.toEntity(updatedAt = now, syncState = SyncState.SYNCED)
                }
                timeEntryDao.upsert(adopted)
                timeEntryDao.replaceTagRefs(server.id, server.tags.map { it.id })
                if (stopQueued) outboxDao.deleteNonStopByTimeEntryId(current.id) else outboxDao.deleteByTimeEntryId(current.id)
            }
            true
        }
    }

    suspend fun resolveKeepTheirs(entryId: String): Boolean {
        return resolveKeepTheirs(conflictFor(entryId) ?: return false)
    }

    private suspend fun conflictFor(entryId: String): SyncConflict? {
        val entity = timeEntryDao.getById(entryId)
        return if (entity == null || entity.syncState != SyncState.CONFLICT) {
            null
        } else {
            buildConflict(entity, entryId)
        }
    }

    private suspend fun buildConflict(entity: TimeEntryEntity, entryId: String): SyncConflict? {
        val serverJson = entity.conflictServerJson ?: return null
        val localTags = timeEntryDao.tagIdsFor(entryId).map { Tag(it) }
        val serverDeleted = serverJson == ConflictSnapshot.DELETED_MARKER
        val server = if (serverDeleted) {
            null
        } else {
            runCatching { json.decodeFromString<TimeEntry>(serverJson) }.getOrNull()
        }
        return SyncConflict(
            local = entity.toModel(localTags),
            server = server,
            serverDeleted = serverDeleted,
            localDeleted = entity.pendingDelete,
        )
    }

    private suspend fun applyServerEntries(
        entries: List<TimeEntryEntity>,
        tagIdsByEntry: Map<String, List<String>>,
        pullStartedAtMs: Long,
    ) {
        val bases = outboxDao.peekAll()
            .filter { it.baseSnapshotJson != null }
            .groupBy { it.timeEntryId }
            .mapValues { (_, ops) -> ops.minBy { it.id }.baseSnapshotJson!! }
        val serverJsonByEntry = entries.associate { entity ->
            val tags = tagIdsByEntry[entity.id].orEmpty().map { Tag(it) }
            entity.id to json.encodeToString(
                TimeEntry(
                    entity.id,
                    entity.description,
                    entity.userId,
                    entity.start,
                    entity.end,
                    entity.duration,
                    entity.taskId,
                    entity.projectId,
                    tags,
                    entity.billable,
                    entity.organizationId,
                    entity.type,
                ),
            )
        }
        database.withTransaction {
            timeEntryDao.applyServerEntries(
                entries = entries,
                tagIdsByEntry = tagIdsByEntry,
                baseSnapshotsByEntry = bases,
                serverJsonByEntry = serverJsonByEntry,
                pullStartedAtMs = pullStartedAtMs,
            )
            // Pull-side conflicts no longer have a meaningful queued content write. Clear them in
            // the same transaction so Review immediately becomes the sole recovery surface. A
            // queued STOP survives: dropping it would leave the server timer running.
            entries.forEach { entity ->
                if (timeEntryDao.getById(entity.id)?.syncState == SyncState.CONFLICT) {
                    outboxDao.deleteNonStopByTimeEntryId(entity.id)
                }
            }
        }
    }

    /** See the shared [captureBaseSnapshot] rules (SV-027). */
    private suspend fun captureBaseSnapshot(entryId: String): String? = captureBaseSnapshot(timeEntryDao, outboxDao, json, entryId)

    private fun TimeEntry.withDerivedCompletedDuration(): TimeEntry = if (end == null) {
        this
    } else {
        completedDurationSeconds(start, end)?.let { copy(duration = it) } ?: this
    }

    private fun completedDurationSeconds(start: String, end: String): Int? = runCatching {
        Duration.between(
            ZonedDateTime.parse(start, DateTimeFormatter.ISO_DATE_TIME).toInstant(),
            ZonedDateTime.parse(end, DateTimeFormatter.ISO_DATE_TIME).toInstant(),
        ).seconds.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }.getOrNull()

    /** Resolves both Solidtime completed-entry response shapes without treating duration=0 as done. */
    private fun completedEndIso(entry: TimeEntryEntity): String? = entry.end
        ?: entry.duration?.takeIf { it > 0 }?.let { seconds ->
            parseTimeEntryInstant(entry.start)?.plusSeconds(seconds.toLong())?.toString()
        }

    private fun nowIso(): String = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"))
}

/** Stable idempotency key for a new outbox operation; persisted on the row (see OutboxEntity). */
private fun newClientId(): String = java.util.UUID.randomUUID().toString()

/**
 * The Solidtime shape (UTC, whole seconds, `Z`) for every timestamp this repository writes, so
 * Room's lexicographic `start` ordering, range queries and identity lookups agree with server
 * echoes. Unparseable input is kept verbatim.
 */
internal fun canonicalTimestamp(value: String): String =
    parseTimeEntryInstant(value)?.let { formatTimeEntryInstant(it.atZone(ZoneOffset.UTC)) } ?: value

private fun sameInstant(a: String, b: String): Boolean {
    val first = parseTimeEntryInstant(a) ?: return a == b
    val second = parseTimeEntryInstant(b) ?: return false
    return first.epochSecond == second.epochSecond
}
