/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.domain.inbox.rekeyInboxIssueKey
import dev.tricked.solidverdant.sync.ConflictSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

private val conflictJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

// A pull may cache the server copy while START is still assigning its id. An earlier
// start chosen locally must win until the queued write succeeds or becomes terminal.
private const val ACTIVE = "organizationId = :orgId AND type = 'work' AND end IS NULL " +
    "AND (duration IS NULL OR duration <= 0) AND pendingDelete = 0"
private const val PENDING_WRITE = "EXISTS (SELECT 1 FROM outbox WHERE timeEntryId = time_entries.id AND deadLettered = 0)"
private const val ACTIVE_ENTRY = "SELECT * FROM time_entries WHERE $ACTIVE ORDER BY $PENDING_WRITE DESC, start DESC LIMIT 1"

@Dao
interface TimeEntryDao {
    @Query("SELECT * FROM time_entries WHERE organizationId = :orgId ORDER BY start DESC")
    fun observeEntries(orgId: String): Flow<List<TimeEntryEntity>>

    @Query("SELECT * FROM time_entries WHERE organizationId = :orgId AND pendingDelete = 0 ORDER BY start DESC")
    fun observeVisibleEntries(orgId: String): Flow<List<TimeEntryEntity>>

    /**
     * Visible entries joined with their catalogue tags in one query, so one Room write produces
     * one emission (three separately observed flows produced two or three). Tags missing from the
     * organization's catalogue are left out, as before; `r.rowid` keeps each entry's tag order.
     */
    @Query(
        "SELECT e.*, t.id AS tagId, t.name AS tagName FROM time_entries e " +
            "LEFT JOIN time_entry_tag_cross_ref r ON r.timeEntryId = e.id " +
            "LEFT JOIN tags t ON t.id = r.tagId AND t.organizationId = e.organizationId " +
            "WHERE e.organizationId = :orgId AND e.pendingDelete = 0 ORDER BY e.start DESC, r.rowid",
    )
    fun observeVisibleEntriesWithTags(orgId: String): Flow<List<TimeEntryWithTagRow>>

    /**
     * The running work timer, by the domain rule ([dev.tricked.solidverdant.domain.time.isRunningTimeEntry]):
     * no end and no positive duration. A cached completed entry can come back with `end = null`
     * and a positive duration; that one is finished, not running.
     */
    @Query(ACTIVE_ENTRY)
    fun observeActive(orgId: String): Flow<TimeEntryEntity?>

    @Query("SELECT * FROM time_entries WHERE id = :id")
    suspend fun getById(id: String): TimeEntryEntity?

    /**
     * The row a START/CREATE reply preserves when it rekeys a `local-` id: same organization,
     * user and start. A visible row wins over one awaiting its server DELETE.
     */
    @Query(
        "SELECT * FROM time_entries WHERE organizationId = :orgId AND userId = :userId AND start = :start " +
            "ORDER BY pendingDelete ASC, updatedAt DESC LIMIT 1",
    )
    suspend fun findByIdentity(orgId: String, userId: String, start: String): TimeEntryEntity?

    @Query(ACTIVE_ENTRY)
    suspend fun getActive(orgId: String): TimeEntryEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM time_entries WHERE $ACTIVE AND $PENDING_WRITE)")
    suspend fun hasPendingActiveWrite(orgId: String): Boolean

    /**
     * Rows hidden by a soft delete whose commit never happened: the undo window's job lives in a
     * ViewModel and dies with the process or the screen. No DELETE was queued, and pulls skip
     * pending deletes, so without a sweep the entry stays hidden locally and alive on the server.
     */
    @Query(
        "SELECT * FROM time_entries WHERE pendingDelete = 1 AND syncState != 'CONFLICT' AND updatedAt < :cutoffMs " +
            "AND id NOT IN (SELECT timeEntryId FROM outbox WHERE opType = 'DELETE')",
    )
    suspend fun findUncommittedSoftDeletes(cutoffMs: Long): List<TimeEntryEntity>

    @Query("SELECT * FROM time_entries WHERE organizationId = :orgId AND syncState = 'CONFLICT' ORDER BY start DESC")
    fun observeConflicts(orgId: String): Flow<List<TimeEntryEntity>>

    @Upsert
    suspend fun upsert(entry: TimeEntryEntity)

    @Upsert
    suspend fun upsertAll(entries: List<TimeEntryEntity>)

    @Query("DELETE FROM time_entries WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE time_entries SET pendingDelete = 0, syncState = :syncState WHERE id = :id")
    suspend fun restoreDeleted(id: String, syncState: SyncState)

    @Query("UPDATE time_entries SET id = :newId WHERE id = :oldId")
    suspend fun updateId(oldId: String, newId: String)

    /**
     * Move an entry and everything keyed by its id (tag refs, Time Inbox dismissals) from the
     * optimistic `local-` id to the id the server assigned. Outbox references move separately in
     * [OutboxDao.rekeyReferences] inside the same reconcile transaction.
     */
    @Transaction
    suspend fun rekey(oldId: String, newId: String) {
        if (oldId == newId) return
        if (getById(newId) == null) {
            updateId(oldId, newId)
            updateTagRefEntryId(oldId, newId)
        } else {
            // A pull can insert the authoritative server row before a queued START/CREATE adopts
            // that same id. Merge by dropping the obsolete optimistic row; reconcile immediately
            // overwrites the target row and its tag set with the authoritative response.
            clearTagRefs(oldId)
            deleteById(oldId)
        }
        // Issue keys embed entry ids, so a dismissal recorded against the local id would stop
        // matching the same issue after sync and the dismissed item would resurface.
        findDismissalsReferencing(oldId).forEach { dismissal ->
            val rekeyed = rekeyInboxIssueKey(dismissal.issueKey, oldId, newId)
            if (rekeyed == dismissal.issueKey) return@forEach
            deleteDismissal(dismissal.issueKey)
            insertDismissal(dismissal.copy(issueKey = rekeyed))
        }
    }

    @Query("SELECT * FROM inbox_dismissals WHERE issueKey LIKE '%' || :entryId || '%'")
    suspend fun findDismissalsReferencing(entryId: String): List<InboxDismissalEntity>

    @Query("DELETE FROM inbox_dismissals WHERE issueKey = :issueKey")
    suspend fun deleteDismissal(issueKey: String)

    @Upsert
    suspend fun insertDismissal(dismissal: InboxDismissalEntity)

    @Query("SELECT tagId FROM time_entry_tag_cross_ref WHERE timeEntryId = :entryId")
    suspend fun tagIdsFor(entryId: String): List<String>

    /**
     * All tag refs for an organization's entries in one reactive query. The per-entry
     * [tagIdsFor] inside observeTimeEntries was an N+1: with 250 cached entries every Room
     * invalidation re-ran 250 point queries (simpleperf showed tagIdsFor alone at ~9% of total
     * CPU during history scrolling).
     */
    @Query(
        "SELECT r.timeEntryId AS timeEntryId, r.tagId AS tagId FROM time_entry_tag_cross_ref r " +
            "INNER JOIN time_entries e ON e.id = r.timeEntryId WHERE e.organizationId = :orgId",
    )
    fun observeTagRefs(orgId: String): Flow<List<TimeEntryTagRef>>

    @Query("DELETE FROM time_entry_tag_cross_ref WHERE timeEntryId = :entryId")
    suspend fun clearTagRefs(entryId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTagRefs(refs: List<TimeEntryTagCrossRef>)

    @Query("UPDATE time_entry_tag_cross_ref SET timeEntryId = :newId WHERE timeEntryId = :oldId")
    suspend fun updateTagRefEntryId(oldId: String, newId: String)

    @Transaction
    suspend fun replaceTagRefs(entryId: String, tagIds: List<String>) {
        clearTagRefs(entryId)
        insertTagRefs(tagIds.map { TimeEntryTagCrossRef(entryId, it) })
    }

    /**
     * Apply a page of server entries in ONE transaction. Per-entry upsert+replaceTagRefs used to
     * produce 2-3 transactions per entry (500+ for a 250-entry refresh), and every transaction
     * fires Room's invalidation tracker — re-running every observer (full entry list, tag refs,
     * catalog) and the whole downstream UI pipeline per write. One transaction = one invalidation.
     *
     * Never lets a server pull clobber an unsynced local edit or a pending soft-delete.
     */
    @Transaction
    suspend fun applyServerEntries(
        entries: List<TimeEntryEntity>,
        tagIdsByEntry: Map<String, List<String>>,
        baseSnapshotsByEntry: Map<String, String> = emptyMap(),
        serverJsonByEntry: Map<String, String> = emptyMap(),
        pullStartedAtMs: Long? = null,
    ) {
        entries.forEach { entity ->
            val local = getById(entity.id)
            val tagIds = tagIdsByEntry[entity.id].orEmpty()
            val serverJson = serverJsonByEntry[entity.id] ?: serverJson(entity, tagIds)
            if (local?.syncState == SyncState.CONFLICT) {
                // An unresolved conflict owns the local row. Pulls may refresh only "theirs";
                // replacing the row here would destroy the recovery copy shown in Review.
                if (!sameServerSnapshot(local.conflictServerJson, entity, tagIds)) {
                    upsert(local.copy(conflictServerJson = serverJson))
                }
                return@forEach
            }
            if (
                local != null &&
                local.syncState == SyncState.SYNCED &&
                !local.pendingDelete &&
                pullStartedAtMs != null &&
                local.updatedAt > pullStartedAtMs
            ) {
                // This response was already in flight when the local row was last written.
                // Keep the newer Room value; a later pull will observe the server copy. Equality
                // belongs to the previous pull's completion, which may share a millisecond with
                // this pull's start on fast or deterministic clocks.
                return@forEach
            }
            if (local != null && (local.syncState == SyncState.PENDING || local.pendingDelete)) {
                val base = baseSnapshotsByEntry[entity.id]
                if (base == null) return@forEach
                val baseSnapshot = runCatching { conflictJson.decodeFromString<ConflictSnapshot>(base) }.getOrNull()
                val serverSnapshot = ConflictSnapshot.of(
                    start = entity.start,
                    end = entity.end,
                    description = entity.description,
                    projectId = entity.projectId,
                    taskId = entity.taskId,
                    billable = entity.billable,
                    tagIds = tagIds,
                    type = entity.type,
                )
                if (baseSnapshot?.matches(serverSnapshot) == true) return@forEach
                upsert(local.copy(syncState = SyncState.CONFLICT, conflictServerJson = serverJson))
                return@forEach
            }
            if (local != null && local.copy(updatedAt = entity.updatedAt) == entity && tagIdsFor(entity.id).toSet() == tagIds.toSet()) {
                // Unchanged: rewriting it would wake every observer of the table for nothing.
                return@forEach
            }
            upsert(entity)
            replaceTagRefs(entity.id, tagIds)
        }
    }

    private fun serverJson(entity: TimeEntryEntity, tagIds: List<String>): String = conflictJson.encodeToString(
        TimeEntry(
            id = entity.id,
            description = entity.description,
            userId = entity.userId,
            start = entity.start,
            end = entity.end,
            duration = entity.duration,
            taskId = entity.taskId,
            projectId = entity.projectId,
            tags = tagIds.map { dev.tricked.solidverdant.data.model.Tag(it) },
            billable = entity.billable,
            organizationId = entity.organizationId,
            type = entity.type,
        ),
    )

    private fun sameServerSnapshot(existingJson: String?, entity: TimeEntryEntity, tagIds: List<String>): Boolean {
        val previous = existingJson
            ?.let { runCatching { conflictJson.decodeFromString<TimeEntry>(it) }.getOrNull() }
        return previous?.let {
            ConflictSnapshot.of(
                it.start,
                it.end,
                it.description,
                it.projectId,
                it.taskId,
                it.billable,
                it.tags.map { tag -> tag.id },
                it.type,
            ).matches(
                ConflictSnapshot.of(
                    entity.start,
                    entity.end,
                    entity.description,
                    entity.projectId,
                    entity.taskId,
                    entity.billable,
                    tagIds,
                    entity.type,
                ),
            )
        } ?: false
    }

    /**
     * IDs of local rows that must be tombstoned after fetching a bounded server page (SV-020):
     * rows that are `SYNCED` (never a locally-unsynced edit), have no `pendingDelete` flag, have no
     * outbox operation still queued against them (never clobber an unsynced local mutation), fall
     * within the fetched `[rangeStart, rangeEnd]` window (by `start`, inclusive). Callers must derive
     * [rangeStart]/[rangeEnd] from the actual bounds of the page(s) fetched — never a wider window
     * than what was actually pulled, or an entry outside the fetch would be wrongly deleted.
     */
    @Query(
        "SELECT id FROM time_entries WHERE organizationId = :orgId AND syncState = 'SYNCED' " +
            "AND pendingDelete = 0 AND start >= :rangeStart AND start <= :rangeEnd " +
            "AND (:pullStartedAtMs IS NULL OR updatedAt < :pullStartedAtMs) " +
            "AND id NOT IN (SELECT timeEntryId FROM outbox)",
    )
    suspend fun findTombstoneCandidates(orgId: String, rangeStart: String, rangeEnd: String, pullStartedAtMs: Long? = null): List<String>

    @Query("DELETE FROM time_entries WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    /**
     * Remove local rows that the server no longer has, scoped to a known fetched window
     * (SV-020: server-side deletions never propagated locally before this). See
     * [findTombstoneCandidates] for exactly which rows are eligible; entries outside
     * [rangeStart, rangeEnd], still pending, or mid-flight in the outbox are never touched.
     */
    @Transaction
    suspend fun tombstoneMissing(
        orgId: String,
        rangeStart: String,
        rangeEnd: String,
        serverIds: List<String>,
        pullStartedAtMs: Long? = null,
    ) {
        // Keep the potentially multi-page server id set out of SQL: Android SQLite has a bounded
        // variable count, so one NOT IN list fails for large histories. Candidate rows are already
        // tightly scoped by organization, fetched start range, sync state and outbox ownership.
        val serverIdSet = serverIds.toHashSet()
        findTombstoneCandidates(orgId, rangeStart, rangeEnd, pullStartedAtMs)
            .asSequence()
            .filterNot(serverIdSet::contains)
            .chunked(SQLITE_SAFE_ID_CHUNK)
            .forEach { deleteByIds(it) }
    }

    /**
     * Cached server copies that are safe to drop: SYNCED, not hidden by a pending delete, nothing
     * queued or parked for them, completed, started before [startBefore] and not written since
     * [untouchedSinceMs]. Pending edits, conflicts and anything the outbox references are never
     * candidates; a later pull or month load re-downloads a pruned entry.
     */
    @Query(
        "SELECT id FROM time_entries WHERE syncState = 'SYNCED' AND pendingDelete = 0 " +
            "AND start < :startBefore AND updatedAt < :untouchedSinceMs " +
            "AND (end IS NOT NULL OR duration > 0) " +
            "AND id NOT IN (SELECT timeEntryId FROM outbox)",
    )
    suspend fun findPrunableSyncedEntries(startBefore: String, untouchedSinceMs: Long): List<String>

    @Query("DELETE FROM time_entry_tag_cross_ref WHERE timeEntryId IN (:ids)")
    suspend fun clearTagRefsFor(ids: List<String>)

    /** Drop old cached server copies (see [findPrunableSyncedEntries]). Returns how many. */
    @Transaction
    suspend fun pruneSyncedEntries(startBefore: String, untouchedSinceMs: Long): Int {
        val ids = findPrunableSyncedEntries(startBefore, untouchedSinceMs)
        ids.chunked(SQLITE_SAFE_ID_CHUNK).forEach { chunk ->
            clearTagRefsFor(chunk)
            deleteByIds(chunk)
        }
        return ids.size
    }

    private companion object {
        const val SQLITE_SAFE_ID_CHUNK = 900
    }
}
