/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.tricked.solidverdant.data.local.db.AppDatabase
import dev.tricked.solidverdant.data.local.db.OutboxDao
import dev.tricked.solidverdant.data.local.db.OutboxEntity
import dev.tricked.solidverdant.data.local.db.OutboxOpType
import dev.tricked.solidverdant.data.local.db.RateLimitMarker
import dev.tricked.solidverdant.data.local.db.SyncMetaDao
import dev.tricked.solidverdant.data.local.db.SyncState
import dev.tricked.solidverdant.data.local.db.TimeEntryDao
import dev.tricked.solidverdant.data.local.db.toEntity
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.remote.RemoteDataSource
import dev.tricked.solidverdant.data.remote.SolidtimeTimestamps
import dev.tricked.solidverdant.data.remote.TimeEntriesQuery
import dev.tricked.solidverdant.domain.time.parseTimeEntryInstant
import dev.tricked.solidverdant.util.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import timber.log.Timber
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

@HiltWorker
@Suppress("LongParameterList", "TooManyFunctions")
class SyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val outboxDao: OutboxDao,
    private val timeEntryDao: TimeEntryDao,
    private val syncMetaDao: SyncMetaDao,
    private val database: AppDatabase,
    private val remote: RemoteDataSource,
    private val json: Json,
    private val clock: Clock,
    private val syncStatus: SyncStatusReporter,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = drainMutex.withLock {
        doWorkLocked()
    }

    private suspend fun doWorkLocked(): Result {
        syncStatus.set(SyncStatus.Syncing)
        // Drain across all organizations: a single background worker is responsible for flushing
        // the whole outbox, and each op already carries its own organizationId for the API call.
        // (The per-org filtering in observeSyncOperations is only for scoping the UI display.)
        // Dead-lettered ops are excluded so permanently-failed work is never re-attempted.
        val ops = outboxDao.peekPending() // id ASC
        val conflictIndexes = loadConflictIndexes(ops)
        // Entries whose creating op has been dead-lettered in this run; their dependent ops
        // (still referencing the local- id) can never succeed and are skipped/cascaded.
        val failedEntryIds = mutableSetOf<String>()
        // A transiently failed START/CREATE is a prerequisite for every later operation carrying
        // the same local id. Keep those dependants untouched for the next worker run instead of
        // attempting STOP/UPDATE/DELETE against an id the server has never received.
        val deferredEntryIds = mutableSetOf<String>()
        // A previous op in this same drain may rekey an entry's id (local- id -> server id) after a
        // successful START/CREATE. The `ops` list above is a snapshot taken once at the top of the
        // run, so later entries in that list still hold the dead local id in memory even though
        // `rekeyReferences` already rewrote the DB rows. Track the mapping here and apply it to each
        // op immediately before it is processed (and again before any write-back), so a STOP/UPDATE
        // in the same drain targets the real server id instead of 404ing on the retired local one.
        val rekeyed = mutableMapOf<String, String>()
        // Organizations that had at least one op genuinely flushed to the server this run. Only
        // these get a fresh push timestamp; Superseded (never hit the server) and dead-letters
        // (failed) do not count as a push moment.
        val pushedOrgs = mutableSetOf<String>()
        // Server ids whose Room rows were written by an earlier operation in this same drain.
        // Their fresh updatedAt is not evidence that a later queued operation is stale: an
        // offline START -> STOP -> UPDATE chain must apply all three in order.
        val writtenEntryIds = mutableSetOf<String>()
        var retryResult: Result? = null
        ops.forEach { rawOp ->
            // A conflict can delete every queued operation for the entry. Re-read before acting
            // so a stale snapshot from the initial drain cannot write after the conflict was saved.
            val stored = outboxDao.getById(rawOp.id) ?: return@forEach
            val op = stored.rekeyedWith(rekeyed)
            if (op.timeEntryId in failedEntryIds || op.timeEntryId in deferredEntryIds) return@forEach
            when (val outcome = process(op, conflictIndexes, writtenEntryIds)) {
                is Outcome.Success -> {
                    outboxDao.delete(op)
                    pushedOrgs += op.organizationId
                    // Record the rekey so every remaining op for this entry in this same drain
                    // (still holding the old id in its in-memory snapshot) is remapped before use.
                    outcome.rekeyedTo?.let { rekeyed[op.timeEntryId] = it }
                    writtenEntryIds += outcome.rekeyedTo ?: op.timeEntryId
                }
                Outcome.Retry -> {
                    val attempts = op.attemptCount + 1
                    if (attempts >= MAX_ATTEMPTS) {
                        // Transient retries exhausted -> move to dead-letter and keep draining.
                        deadLetter(op, "Sync failed after $MAX_ATTEMPTS attempts", failedEntryIds)
                    } else {
                        outboxDao.update(
                            op.copy(
                                attemptCount = attempts,
                                lastError = "Temporary server or network error; retry scheduled",
                            ),
                        )
                        // Don't abort the whole drain on one transient failure: keep flushing the
                        // remaining independent ops and only ask WorkManager to retry this run
                        // (which will re-attempt the failed op) once the rest have been tried.
                        retryResult = Result.retry()
                        if (op.opType == OutboxOpType.START || op.opType == OutboxOpType.CREATE) {
                            deferredEntryIds += op.timeEntryId
                        }
                    }
                }
                is Outcome.RateLimited -> {
                    // Solidtime's per-user API limit is a temporary one-minute window. Do not
                    // consume the operation's terminal retry budget: a healthy queued change must
                    // not become a permanent sync failure merely because the window stayed closed.
                    outboxDao.update(
                        op.copy(lastError = RateLimitMarker.encode(outcome.retryAfterSeconds)),
                    )
                    retryResult = Result.retry()
                    if (op.opType == OutboxOpType.START || op.opType == OutboxOpType.CREATE) {
                        deferredEntryIds += op.timeEntryId
                    }
                }
                Outcome.Fail -> {
                    // Server rejected the change: this will never succeed, so dead-letter it now.
                    deadLetter(op, "Server rejected this change", failedEntryIds)
                    syncStatus.set(SyncStatus.Error("A change could not be synced"))
                }
                Outcome.Superseded -> {
                    // A revived dead-lettered op that a later, already-applied write has made
                    // stale; drop it rather than reverting the entry to older state.
                    outboxDao.delete(op)
                }
            }
        }
        // Stamp the push moment for every org that had at least one op reach the server, even when
        // another op still needs a retry: the successful ops genuinely flushed. stampPush touches
        // only lastPushAtMs, never the pull timestamp a concurrent refresh may have written.
        val pushedAt = clock.nowMs()
        pushedOrgs.forEach { orgId -> syncMetaDao.stampPush(orgId, pushedAt) }
        // A dead-letter raised earlier in this drain must stay visible even when another op
        // still needs a retry; only a clean drain returns the banner to idle.
        if (syncStatus.status.value !is SyncStatus.Error) syncStatus.set(SyncStatus.Idle)
        return retryResult ?: Result.success()
    }

    /** Rewrite [OutboxEntity.timeEntryId] through the in-run rekey map, following chained hops. */
    private fun OutboxEntity.rekeyedWith(rekeyed: Map<String, String>): OutboxEntity {
        var id = timeEntryId
        var next = rekeyed[id]
        while (next != null && next != id) {
            id = next
            next = rekeyed[id]
        }
        return if (id == timeEntryId) this else copy(timeEntryId = id)
    }

    /**
     * Move [op] to the terminal dead-letter state. When a CREATE/START that never obtained a
     * server id fails permanently, its dependent ops (STOP/UPDATE/DELETE still keyed by the
     * `local-` id) can never succeed either, so the whole chain is dead-lettered together.
     */
    private suspend fun deadLetter(op: OutboxEntity, error: String, failedEntryIds: MutableSet<String>) {
        val isUnresolvedCreate =
            (op.opType == OutboxOpType.START || op.opType == OutboxOpType.CREATE) &&
                op.timeEntryId.startsWith("local-")
        if (isUnresolvedCreate) {
            failedEntryIds += op.timeEntryId
            outboxDao.deadLetterByEntryId(op.timeEntryId, error)
        } else {
            // op.timeEntryId already reflects any in-run rekey (see rekeyedWith above), so this
            // write-back can't clobber a rekeyed id back to a retired local- id.
            outboxDao.update(op.copy(attemptCount = op.attemptCount + 1, lastError = error, deadLettered = true))
        }
    }

    private sealed class Outcome {
        /** [rekeyedTo] is set only when this op reconciled a local- id to a new server id. */
        data class Success(val rekeyedTo: String? = null) : Outcome()
        data object Retry : Outcome()
        data class RateLimited(val retryAfterSeconds: Long?) : Outcome()
        data object Fail : Outcome()

        /** A revived dead-lettered op superseded by a later write; drop without touching the server. */
        data object Superseded : Outcome()
    }

    private suspend fun process(op: OutboxEntity, conflictIndexes: Map<String, ConflictIndex>, writtenEntryIds: Set<String>): Outcome =
        try {
            if (timeEntryDao.getById(op.timeEntryId)?.syncState == SyncState.CONFLICT && op.opType != OutboxOpType.STOP) {
                outboxDao.deleteByTimeEntryId(op.timeEntryId)
                Outcome.Superseded
            } else {
                checkConflict(op, conflictIndexes) ?: processOperation(op, writtenEntryIds)
            }
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND && op.opType in CONFLICT_CHECK_OPS && op.baseSnapshotJson != null) {
                markConflict(op.timeEntryId, ConflictSnapshot.DELETED_MARKER)
                Outcome.Success()
            } else {
                classify(e)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Outbox op ${op.id} failed")
            classify(e)
        }

    private suspend fun checkConflict(op: OutboxEntity, conflictIndexes: Map<String, ConflictIndex>): Outcome? {
        if (op.opType !in CONFLICT_CHECK_OPS || op.baseSnapshotJson == null) return null
        val baseSnapshotJson = op.baseSnapshotJson
        return when (val index = conflictIndexes[op.organizationId]) {
            is ConflictIndex.Failed ->
                if (index.rateLimited) Outcome.RateLimited(index.retryAfterSeconds) else Outcome.Retry
            null -> Outcome.Retry
            is ConflictIndex.Ready -> {
                val server = index.entries[op.timeEntryId]
                if (server == null) {
                    markConflict(op.timeEntryId, ConflictSnapshot.DELETED_MARKER)
                    Outcome.Success()
                } else {
                    val base = json.decodeFromString<ConflictSnapshot>(baseSnapshotJson)
                    if (base.matches(server.toConflictSnapshot())) {
                        null
                    } else {
                        markConflict(op.timeEntryId, json.encodeToString(server))
                        Outcome.Success()
                    }
                }
            }
        }
    }

    private suspend fun processOperation(op: OutboxEntity, writtenEntryIds: Set<String>): Outcome = when (op.opType) {
        OutboxOpType.START -> processStart(op)
        OutboxOpType.CREATE -> processCreate(op)
        OutboxOpType.STOP -> processStop(op)
        OutboxOpType.UPDATE -> processUpdate(op, writtenEntryIds)
        OutboxOpType.DELETE -> processDelete(op)
    }

    private suspend fun processStart(op: OutboxEntity): Outcome.Success {
        val payload = json.decodeFromString<StartPayload>(op.payloadJson)
        // Adopt an active entry if a prior request committed but its response was lost.
        // A failed lookup is not evidence that the account is idle: posting in that window can
        // duplicate a timer whose first response was lost. Also keep adoption scoped to the
        // queued organization; the active endpoint is account-wide and may report another org.
        val adopted = remote.getActiveTimeEntry().getOrThrow()?.takeIf {
            it.userId == payload.userId && it.organizationId == op.organizationId
        }
        val server = adopted ?: remote.startTimeEntry(
            op.organizationId,
            payload.memberId,
            payload.userId,
            payload.projectId,
            payload.taskId,
            payload.description,
            startTime = payload.start,
        ).getOrThrow()
        return reconcile(op, server, fallbackTagIds = payload.tagIds)
    }

    private suspend fun processCreate(op: OutboxEntity): Outcome.Success {
        val queuedPayload = json.decodeFromString<CreatePayload>(op.payloadJson)
        val matchingBeforeWrite = matchingCreatedEntries(op.organizationId, queuedPayload)
        val payload = if (queuedPayload.recoveryBaselineEntryIds == null) {
            queuedPayload.copy(recoveryBaselineEntryIds = matchingBeforeWrite.map { it.id }).also { prepared ->
                // Persist the baseline before the POST. If the server commits but the response is
                // lost (or the process dies), the next worker can distinguish that new entry from
                // identical entries that predated this operation, including Duplicate's source.
                outboxDao.update(op.copy(payloadJson = json.encodeToString(prepared)))
            }
        } else {
            queuedPayload
        }
        val adopted = queuedPayload.recoveryBaselineEntryIds?.let { baseline ->
            matchingBeforeWrite.firstOrNull { it.id !in baseline }
        }
        val server = adopted ?: run {
            val local = TimeEntry(
                id = op.timeEntryId,
                userId = payload.userId,
                organizationId = op.organizationId,
                start = payload.start,
                end = payload.end,
                description = payload.description,
                projectId = payload.projectId,
                taskId = payload.taskId,
                billable = payload.billable,
                type = payload.type,
            )
            remote.createTimeEntry(
                op.organizationId,
                payload.memberId,
                payload.userId,
                local,
                payload.tagIds,
            ).getOrThrow()
        }
        return reconcile(op, server, fallbackTagIds = payload.tagIds)
    }

    private suspend fun processStop(op: OutboxEntity): Outcome.Success {
        val payload = json.decodeFromString<StopPayload>(op.payloadJson)
        val server = remote.stopTimeEntry(
            op.organizationId,
            op.timeEntryId,
            payload.userId,
            payload.start,
            endTime = payload.end,
        ).getOrThrow()
        val current = timeEntryDao.getById(op.timeEntryId)
        if (current?.syncState == SyncState.CONFLICT) {
            // The user-confirmed stop must reach the server without silently choosing either side
            // of an unrelated metadata conflict. Preserve the local side and refresh the server
            // recovery copy with its now-completed state for the later conflict decision.
            timeEntryDao.upsert(
                current.copy(
                    end = server.end,
                    duration = server.duration,
                    updatedAt = clock.nowMs(),
                    conflictServerJson = json.encodeToString(server),
                ),
            )
        } else {
            val unresolvedMetadata = outboxDao.getUpdatesBeforeStop(op.timeEntryId, op.id)
            if (current != null && unresolvedMetadata.isNotEmpty()) {
                // A failed metadata UPDATE remains authoritative locally even if STOP succeeds.
                // Advance its interval/base so retry cannot restart the timer and a pull cannot
                // erase the user's description or catalogue selections.
                val stoppedBase = json.encodeToString(server.toConflictSnapshot())
                database.withTransaction {
                    unresolvedMetadata.forEach { updateOperation ->
                        val updatePayload = json.decodeFromString<UpdatePayload>(updateOperation.payloadJson)
                        outboxDao.update(
                            updateOperation.copy(
                                payloadJson = json.encodeToString(
                                    updatePayload.copy(start = server.start, end = server.end),
                                ),
                                baseSnapshotJson = stoppedBase,
                            ),
                        )
                    }
                    timeEntryDao.upsert(
                        current.copy(
                            start = server.start,
                            end = server.end,
                            duration = server.duration,
                            updatedAt = clock.nowMs(),
                            syncState = SyncState.PENDING,
                        ),
                    )
                }
            } else {
                persistSynced(server)
            }
        }
        return Outcome.Success()
    }

    private suspend fun processUpdate(op: OutboxEntity, writtenEntryIds: Set<String>): Outcome {
        // A newer queued or already-synced write supersedes this stale operation.
        val newerQueued = outboxDao.countNewerContentMutations(op.timeEntryId, op.id) > 0
        val current = timeEntryDao.getById(op.timeEntryId)
        val newerSynced = op.timeEntryId !in writtenEntryIds &&
            current != null &&
            current.syncState == SyncState.SYNCED &&
            current.updatedAt > op.createdAtMs
        if (newerQueued || newerSynced) return Outcome.Superseded
        val payload = json.decodeFromString<UpdatePayload>(op.payloadJson)
        val entry = TimeEntry(
            id = op.timeEntryId,
            description = payload.description,
            userId = payload.userId,
            start = payload.start,
            end = payload.end,
            projectId = payload.projectId,
            taskId = payload.taskId,
            billable = payload.billable,
            organizationId = op.organizationId,
            type = payload.type,
        )
        val server = remote.updateTimeEntry(op.organizationId, entry, payload.tagIds).getOrThrow()
        persistSynced(server, payload.tagIds)
        return Outcome.Success()
    }

    private suspend fun processDelete(op: OutboxEntity): Outcome.Success {
        if (!op.timeEntryId.startsWith("local-")) {
            remote.deleteTimeEntry(op.organizationId, op.timeEntryId).getOrThrow()
            timeEntryDao.deleteById(op.timeEntryId)
        }
        return Outcome.Success()
    }

    private suspend fun markConflict(entryId: String, serverJson: String) {
        database.withTransaction {
            val local = timeEntryDao.getById(entryId) ?: return@withTransaction
            timeEntryDao.upsert(local.copy(syncState = SyncState.CONFLICT, conflictServerJson = serverJson))
            outboxDao.deleteByTimeEntryId(entryId)
        }
    }

    private suspend fun loadConflictIndexes(ops: List<OutboxEntity>): Map<String, ConflictIndex> {
        val byOrganization = ops
            .filter { it.opType in CONFLICT_CHECK_OPS && it.baseSnapshotJson != null }
            .groupBy { it.organizationId }
        return byOrganization.mapValues { (organizationId, organizationOps) ->
            runCatching {
                val memberId = memberIdFor(organizationId, organizationOps)
                val bounds = conflictWindow(organizationOps)
                val entries = mutableListOf<TimeEntry>()
                var offset = 0
                while (offset < MAX_PAGE_SCAN) {
                    val response = remote.getTimeEntries(
                        TimeEntriesQuery(
                            organizationId = organizationId,
                            memberId = memberId,
                            limit = PAGE_SIZE,
                            offset = offset,
                            onlyFullDates = false,
                            start = bounds.first,
                            end = bounds.second,
                        ),
                    ).getOrThrow()
                    entries += response.data
                    if (response.data.isEmpty() ||
                        response.data.size < PAGE_SIZE ||
                        offset + response.data.size >= (response.meta?.total ?: Int.MAX_VALUE)
                    ) {
                        break
                    }
                    offset += response.data.size
                }
                ConflictIndex.Ready(entries.associateBy { it.id })
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                Timber.w(error, "Could not fetch conflict comparison data")
                val rateLimit = (error as? HttpException)?.takeIf { it.code() == HTTP_TOO_MANY_REQUESTS }
                ConflictIndex.Failed(rateLimited = rateLimit != null, retryAfterSeconds = rateLimit?.retryAfterSeconds())
            }
        }
    }

    private suspend fun memberIdFor(organizationId: String, ops: List<OutboxEntity>): String {
        val payloadMember = ops.firstNotNullOfOrNull { op ->
            when (op.opType) {
                OutboxOpType.START -> runCatching {
                    json.decodeFromString<StartPayload>(op.payloadJson).memberId
                }.getOrNull()
                OutboxOpType.CREATE -> runCatching {
                    json.decodeFromString<CreatePayload>(op.payloadJson).memberId
                }.getOrNull()
                else -> null
            }
        }
        if (!payloadMember.isNullOrBlank()) return payloadMember
        return remote.getMyMemberships().getOrThrow().firstOrNull { it.organizationId == organizationId }?.id
            ?: throw IOException("No membership available for queued sync")
    }

    private suspend fun conflictWindow(ops: List<OutboxEntity>): Pair<String?, String?> {
        val instants = buildList {
            ops.forEach { op ->
                val base = runCatching { json.decodeFromString<ConflictSnapshot>(op.baseSnapshotJson!!) }.getOrNull()
                base?.startMs?.let(::add)
                timeEntryDao.getById(op.timeEntryId)?.start?.let { raw ->
                    runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()?.let(::add)
                }
            }
        }
        if (instants.isEmpty()) return null to null
        val padding = Duration.ofDays(1).toMillis()

        // Solidtime's time-entry filters require `Y-m-dTH:i:sZ` exactly. Instant.toString()
        // includes a fractional component whenever the device clock has non-zero milliseconds,
        // causing the conflict preflight GET to fail validation before STOP/UPDATE/DELETE can run.
        fun wholeSecondUtc(epochMs: Long) = Instant.ofEpochMilli(epochMs)
            .truncatedTo(ChronoUnit.SECONDS)
            .toString()
        return wholeSecondUtc(instants.min() - padding) to
            wholeSecondUtc(maxOf(instants.max() + padding, clock.nowMs() + padding))
    }

    /** Return every server entry that could be this CREATE, scanning the bounded timestamp window. */
    private suspend fun matchingCreatedEntries(orgId: String, p: CreatePayload): List<TimeEntry> {
        val matches = mutableListOf<TimeEntry>()
        val payloadStart = parseTimeEntryInstant(p.start)
        val payloadEnd = parseTimeEntryInstant(p.end)
        var offset = 0
        while (offset < MAX_PAGE_SCAN) {
            val response = remote.getTimeEntries(
                TimeEntriesQuery(
                    organizationId = orgId,
                    memberId = p.memberId,
                    limit = PAGE_SIZE,
                    offset = offset,
                    onlyFullDates = false,
                    start = SolidtimeTimestamps.utc(p.start),
                    end = SolidtimeTimestamps.utc(p.end),
                ),
            ).getOrThrow()
            matches += response.data.filter { entry ->
                parseTimeEntryInstant(entry.start) == payloadStart &&
                    entry.end?.let(::parseTimeEntryInstant) == payloadEnd &&
                    entry.projectId == p.projectId &&
                    entry.taskId == p.taskId &&
                    (entry.description ?: "") == p.description
            }
            if (response.data.isEmpty() ||
                response.data.size < PAGE_SIZE ||
                offset + response.data.size >= (response.meta?.total ?: Int.MAX_VALUE)
            ) {
                break
            }
            offset += response.data.size
        }
        return matches
    }

    private suspend fun reconcile(op: OutboxEntity, server: TimeEntry, fallbackTagIds: List<String>? = null): Outcome.Success {
        val localId = op.timeEntryId
        var rekeyedTo: String? = null
        database.withTransaction {
            // An edit can be queued after this drain took its snapshot. Acknowledging START
            // as the latest state would erase that edit and mark it superseded on the next run.
            // Capture it before rekey, which can merge with a row already fetched by a pull.
            val pending = if (outboxDao.countNewerPending(localId, op.id) > 0) timeEntryDao.getById(localId) else null
            val pendingTags = pending?.let { timeEntryDao.tagIdsFor(localId) }
            if (localId != server.id) {
                // The authoritative row may already have arrived through a pull while this local
                // START/CREATE was waiting. TimeEntryDao.rekey merges that collision safely; then
                // every dependent outbox operation moves to the authoritative id atomically.
                timeEntryDao.rekey(localId, server.id)
                outboxDao.rekeyReferences(localId, server.id)
                if (op.opType == OutboxOpType.START) database.lastStartRekey = localId to server.id
                rekeyedTo = server.id
            }
            if (pending != null) {
                timeEntryDao.upsert(pending.copy(id = server.id))
                timeEntryDao.replaceTagRefs(server.id, pendingTags.orEmpty())
                return@withTransaction
            }
            // The user may have soft-deleted this entry while its START/CREATE was in flight; the
            // queued DELETE follows once this reply lands, so the row must stay hidden until then.
            val pendingDelete = timeEntryDao.getById(server.id)?.pendingDelete ?: false
            timeEntryDao.upsert(
                server.toEntity(updatedAt = clock.nowMs(), syncState = SyncState.SYNCED, pendingDelete = pendingDelete),
            )
            // Preserve the server's authoritative tag set; only fall back to the queued tags when
            // the server returned none (avoids clobbering a server-side tag merge).
            val tagIds = server.tags.map { it.id }.ifEmpty { fallbackTagIds.orEmpty() }
            timeEntryDao.replaceTagRefs(server.id, tagIds)
        }
        return Outcome.Success(rekeyedTo)
    }

    private suspend fun persistSynced(server: TimeEntry, fallbackTagIds: List<String>? = null) {
        timeEntryDao.upsert(server.toEntity(updatedAt = clock.nowMs(), syncState = SyncState.SYNCED))
        val tagIds = server.tags.map { it.id }.ifEmpty { fallbackTagIds.orEmpty() }
        timeEntryDao.replaceTagRefs(server.id, tagIds)
    }

    private fun classify(e: Exception): Outcome = when {
        e is IOException -> Outcome.Retry
        e is HttpException && e.code() == HTTP_REQUEST_TIMEOUT -> Outcome.Retry
        e is HttpException && e.code() == HTTP_TOO_MANY_REQUESTS -> Outcome.RateLimited(e.retryAfterSeconds())
        e is HttpException && e.code() >= HTTP_SERVER_ERROR_START -> Outcome.Retry
        else -> Outcome.Fail
    }

    /** Numeric Retry-After only; an HTTP-date form is treated as unknown. */
    private fun HttpException.retryAfterSeconds(): Long? = response()?.headers()?.get("Retry-After")?.trim()?.toLongOrNull()

    companion object {
        private const val PAGE_SIZE = 250
        private const val MAX_PAGE_SCAN = 15_000
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_REQUEST_TIMEOUT = 408
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVER_ERROR_START = 500

        // STOP is intentionally excluded: its wire request only sets `end`, so it cannot overwrite
        // server-side metadata and must remain available even when the history endpoint used for
        // content conflict checks is temporarily unavailable. UPDATE/DELETE still require the
        // preflight comparison.
        private val CONFLICT_CHECK_OPS = setOf(OutboxOpType.UPDATE, OutboxOpType.DELETE)

        /** Cap on transient retries before an op is moved to the dead-letter state. */
        const val MAX_ATTEMPTS = 5

        /** WorkManager normally serializes this unique work, but a restart/cancellation race can
         * still construct two workers in one process. Never POST the same outbox snapshot twice. */
        private val drainMutex = Mutex()
    }
}

private sealed class ConflictIndex {
    data class Ready(val entries: Map<String, TimeEntry>) : ConflictIndex()
    data class Failed(val rateLimited: Boolean, val retryAfterSeconds: Long? = null) : ConflictIndex()
}

private fun TimeEntry.toConflictSnapshot(): ConflictSnapshot = ConflictSnapshot.of(
    start = start,
    end = end,
    description = description,
    projectId = projectId,
    taskId = taskId,
    billable = billable,
    tagIds = tags.map { it.id },
    type = type,
)
