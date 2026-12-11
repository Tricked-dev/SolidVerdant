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
import dev.tricked.solidverdant.domain.time.isRunningTimeEntry
import dev.tricked.solidverdant.domain.time.parseTimeEntryInstant
import dev.tricked.solidverdant.domain.time.startOfDayIn
import dev.tricked.solidverdant.nextstep.StoppedEntries
import dev.tricked.solidverdant.sync.ConflictSnapshot
import dev.tricked.solidverdant.sync.CreatePayload
import dev.tricked.solidverdant.sync.StartPayload
import dev.tricked.solidverdant.sync.StopPayload
import dev.tricked.solidverdant.sync.UpdatePayload
import dev.tricked.solidverdant.util.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.time.Duration
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

private const val MONTH_PAGE_SIZE = 250
private const val MAX_MONTH_ENTRIES = 15_000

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

    override fun observeTimeEntries(organizationId: String): Flow<List<TimeEntry>> = combine(
        timeEntryDao.observeVisibleEntries(organizationId),
        catalogDao.observeTags(organizationId),
        timeEntryDao.observeTagRefs(organizationId),
    ) { entities, tagEntities, tagRefs ->
        val tagsById = tagEntities.associate { it.id to it.toModel() }
        val tagIdsByEntry = tagRefs.groupBy({ it.timeEntryId }, { it.tagId })
        entities.map { entity ->
            val tags = tagIdsByEntry[entity.id].orEmpty().mapNotNull { tagsById[it] }
            entity.toModel(tags)
        }
    }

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
        val queryEnd = month.plusMonths(1).atDay(1).startOfDayIn(zone).toInstant().toString()
        // Tombstoning (SV-020) must be scoped to exactly what was fetched: the union of every
        // returned id, bounded by the tightest [minStart, maxStart] actually observed across all
        // pages of this call. Widening either bound risks deleting a local row the fetch never
        // covered; narrowing risks leaving a server-side deletion stuck locally.
        val allServerIds = mutableListOf<String>()
        var minStart: String? = null
        var maxStart: String? = null
        while (offset < MAX_MONTH_ENTRIES) {
            val response = remote.getTimeEntries(
                TimeEntriesQuery(
                    organizationId = organizationId,
                    memberId = memberId,
                    limit = pageSize,
                    offset = offset,
                    onlyFullDates = false,
                    // Solidtime filters both bounds by the entry's start timestamp. Omitting the
                    // lower bound is required to retain a long entry that carries into this month.
                    start = null,
                    end = queryEnd,
                ),
            ).getOrElse {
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

    fun observeActiveEntry(orgId: String): Flow<TimeEntry?> = timeEntryDao.observeActive(orgId).map { entity ->
        entity?.toModel(timeEntryDao.tagIdsFor(entity.id).map { Tag(it) })
    }

    suspend fun hasPendingActiveWrite(orgId: String): Boolean = timeEntryDao.hasPendingActiveWrite(orgId)

    /** Room's view of whether [entryId] is still running: false when it was stopped, deleted, or never cached. */
    suspend fun isEntryRunning(entryId: String): Boolean =
        timeEntryDao.getById(entryId)?.let { it.end == null && !it.pendingDelete } ?: false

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

    /** Pull the full first frame for an org and upsert into Room (last-write-wins). */
    suspend fun refreshAll(organizationId: String, memberId: String): Result<Unit> = try {
        val pullStartedAtMs = clock.nowMs()
        val projects = remote.getProjects(organizationId).getOrThrow()
        val clients = remote.getClients(organizationId).getOrThrow()
        val tasks = remote.getTasks(organizationId).getOrThrow()
        val tags = remote.getTags(organizationId).getOrThrow()
        val entries = remote.getTimeEntries(
            TimeEntriesQuery(organizationId, memberId, limit = 250, offset = 0, onlyFullDates = false),
        )
            .getOrThrow().data

        catalogDao.upsertProjects(projects.map { it.toEntity(organizationId) })
        catalogDao.upsertClients(clients.map { it.toEntity(organizationId) })
        catalogDao.upsertTasks(tasks.map { it.toEntity(organizationId) })
        catalogDao.upsertTags(tags.map { it.toEntity(organizationId) })

        // Memberships/organizations cache so auth-adjacent screens can read offline.
        remote.getMyMemberships().getOrElse { error ->
            if (error is CancellationException) throw error
            null
        }?.let { memberships ->
            catalogDao.upsertMemberships(memberships.map { it.toEntity() })
            catalogDao.upsertOrganizations(memberships.map { it.organization.toEntity() })
        }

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
    ): TimeEntry {
        val now = clock.nowMs()
        val localId = "local-" + java.util.UUID.randomUUID().toString()
        val start = nowIso()
        val entry = TimeEntry(
            id = localId, description = description, userId = userId, start = start,
            end = null, duration = null, taskId = taskId, projectId = projectId,
            billable = false, organizationId = organizationId,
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
                        StartPayload(memberId, userId, projectId, taskId, description, tagIds, start = start),
                    ),
                ),
            )
            null
        }
        return existingActive ?: entry
    }

    /** [askNextStep] is false for Pause: the part is not done, so the shop calendar is not asked. */
    suspend fun stopEntry(entry: TimeEntry, userId: String, askNextStep: Boolean = true) {
        stopEntryInternal(entry, userId, editedEntry = null, editedTagIds = null, askNextStep = askNextStep)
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

    private suspend fun stopEntryInternal(
        entry: TimeEntry,
        userId: String,
        editedEntry: TimeEntry?,
        editedTagIds: List<String>?,
        askNextStep: Boolean = true,
    ) {
        val now = clock.nowMs()
        val end = nowIso()
        val stoppedRow = database.withTransaction {
            // A stale UI callback may arrive after the first stop already committed. Stopping a
            // completed row again must be a no-op: re-enqueuing STOP would overwrite the captured
            // end time and make one user action look like multiple adjacent entries remotely.
            if (entry.end != null) return@withTransaction null

            // START reconciliation replaces a local id with the server id. The UI can still hold
            // the retired local snapshot for one frame and hand it back here. Resolve that narrow
            // race to the matching active row so Stop cannot create an orphaned completed local
            // row while leaving the server-owned row running.
            val current = timeEntryDao.getById(entry.id)
                ?: timeEntryDao.getActive(entry.organizationId)?.takeIf {
                    it.userId == entry.userId && it.start == entry.start
                }
            val targetId = current?.id ?: entry.id
            val targetOrganizationId = current?.organizationId ?: entry.organizationId
            val targetStart = current?.start ?: entry.start
            if (current?.end != null) return@withTransaction null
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
                return@withTransaction current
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
            stopped
        }
        // After the commit, so the "what's next" prompt never asks about a stop that rolled back.
        if (askNextStep) stoppedRow?.let { StoppedEntries.publish(it.toModel(emptyList())) }
    }

    private suspend fun resolveCurrentId(entry: TimeEntry, forEdit: Boolean = false): String? {
        timeEntryDao.getById(entry.id)?.let { return it.id }
        if (!isLocalTimeEntryId(entry.id)) return null
        // START can adopt an existing timer with a different start, and the editor can
        // change it again. Never use the timestamp to identify a retired running timer.
        if (forEdit && isRunningTimeEntry(entry)) {
            val serverId = database.lastStartRekey?.takeIf { it.first == entry.id }?.second ?: return null
            return timeEntryDao.getById(serverId)?.takeIf {
                it.organizationId == entry.organizationId && it.userId == entry.userId && it.end == null && !it.pendingDelete
            }?.id
        }
        return timeEntryDao.findByIdentity(entry.organizationId, entry.userId, entry.start)?.id
    }

    suspend fun updateEntry(entry: TimeEntry, tagIds: List<String>) {
        val now = clock.nowMs()
        database.withTransaction {
            val targetId = checkNotNull(resolveCurrentId(entry, forEdit = true)) {
                "This entry no longer exists locally; refresh before editing it"
            }
            val normalizedEntry = entry.copy(id = targetId).withDerivedCompletedDuration()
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
        val entry = TimeEntry(
            id = localId,
            description = description,
            userId = userId,
            start = start,
            end = end,
            duration = completedDurationSeconds(start, end),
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
                            start,
                            end,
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
            val atInstant = java.time.OffsetDateTime.parse(atIso).toInstant()
            require(atInstant.isAfter(startInstant) && atInstant.isBefore(endInstant)) {
                "Split time must be strictly between the entry's start and end"
            }
            val tagIds = timeEntryDao.tagIdsFor(entryId)
            val now = clock.nowMs()
            val base = captureBaseSnapshot(entryId)
            val firstHalf = source.toModel(tagIds.map { Tag(it) })
                .copy(end = atIso)
                .withDerivedCompletedDuration()
            val secondHalf = TimeEntry(
                id = secondHalfId,
                description = source.description,
                userId = source.userId,
                start = atIso,
                end = end,
                duration = completedDurationSeconds(atIso, end),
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
                            atIso,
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
        val now = clock.nowMs()
        database.withTransaction {
            // The undo window is long enough for a START/CREATE to reconcile, so the snapshot's
            // local id may now belong to a server-owned row that needs a real DELETE.
            val targetId = resolveCurrentId(entry) ?: entry.id
            if (timeEntryDao.getById(targetId)?.syncState == SyncState.CONFLICT) return@withTransaction
            if (isLocalTimeEntryId(targetId)) {
                timeEntryDao.deleteById(targetId)
                outboxDao.deleteByTimeEntryId(targetId)
            } else {
                // softDeleteLocal has already flipped this row to PENDING by the time we get here,
                // but the content fields are still the last server-acked ones - captureBaseSnapshot
                // reads them from the entity, not from `entry`, so the PENDING flag flip is
                // irrelevant to what gets snapshotted (SV-027 rule 3).
                val base = captureBaseSnapshot(targetId)
                outboxDao.insert(
                    OutboxEntity(
                        opType = OutboxOpType.DELETE,
                        organizationId = entry.organizationId,
                        timeEntryId = targetId,
                        createdAtMs = now,
                        clientId = newClientId(),
                        payloadJson = "{}",
                        baseSnapshotJson = base,
                    ),
                )
            }
        }
    }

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
                val state = if (isLocalTimeEntryId(targetId)) SyncState.PENDING else SyncState.SYNCED
                timeEntryDao.restoreDeleted(targetId, state)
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
        // SV-024: restore to the entry's real sync state - SYNCED for a server-id row (mirroring
        // the window-still-open branch above), regardless of what a stale local snapshot's
        // syncState column says - never leave a synced entry stuck PENDING with no outbox op.
        val state = if (isLocalTimeEntryId(targetId)) SyncState.PENDING else SyncState.SYNCED
        database.withTransaction {
            if (current == null) {
                timeEntryDao.upsert(entry.copy(id = targetId).toEntity(updatedAt = clock.nowMs(), syncState = state))
                timeEntryDao.replaceTagRefs(targetId, entry.tags.map { it.id })
            } else {
                timeEntryDao.restoreDeleted(targetId, state)
            }
        }
        return true
    }

    suspend fun prepareRetry(entryId: String): Boolean = outboxDao.resetForRetry(entryId) > 0

    suspend fun prepareRetryAll(organizationId: String): Boolean = outboxDao.resetFailedForRetry(organizationId) > 0

    /**
     * SV-029: discard a dead-lettered (permanently failed) outbox operation without retrying it.
     * Used when the user acknowledges a failed-sync review item as intentional ("keep as is") -
     * otherwise the op keeps surfacing in Track's Sync center forever with only a re-failing Retry.
     */
    suspend fun discardFailedSync(entryId: String): Boolean = outboxDao.deleteDeadLetteredByEntryId(entryId) > 0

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
            timeEntryDao.clearTagRefs(current.id)
            timeEntryDao.deleteById(current.id)
            true
        } else {
            val now = clock.nowMs()
            database.withTransaction {
                timeEntryDao.upsert(server.toEntity(updatedAt = now, syncState = SyncState.SYNCED))
                timeEntryDao.replaceTagRefs(server.id, server.tags.map { it.id })
                outboxDao.deleteByTimeEntryId(current.id)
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
            // Pull-side conflicts no longer have a meaningful queued write. Clear them in the
            // same transaction so Review immediately becomes the sole recovery surface.
            entries.forEach { entity ->
                if (timeEntryDao.getById(entity.id)?.syncState == SyncState.CONFLICT) {
                    outboxDao.deleteByTimeEntryId(entity.id)
                }
            }
        }
    }

    /**
     * SV-027 base-snapshot capture for a STOP/UPDATE/DELETE enqueue, applied inside the same
     * transaction that enqueues the op, before the local mutation is written. Rules, in order:
     * 1. a queued op for this entry already carries a base -> reuse the oldest such base (an
     *    offline STOP->UPDATE chain shares the pre-stop base);
     * 2. else a queued START/CREATE exists for the entry -> null (born locally, nothing on the
     *    server to diverge from);
     * 3. else -> snapshot the entity's pre-mutation content (the last server-acked content).
     */
    private suspend fun captureBaseSnapshot(entryId: String): String? = outboxDao.oldestBaseSnapshot(entryId)
        ?: if (outboxDao.hasPendingCreateOrStart(entryId)) {
            null
        } else {
            timeEntryDao.getById(entryId)?.let { current ->
                json.encodeToString(
                    ConflictSnapshot.of(
                        start = current.start,
                        end = current.end,
                        description = current.description,
                        projectId = current.projectId,
                        taskId = current.taskId,
                        billable = current.billable,
                        tagIds = timeEntryDao.tagIdsFor(entryId),
                        type = current.type,
                    ),
                )
            }
        }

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
