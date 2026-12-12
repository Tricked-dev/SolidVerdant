/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.tricked.solidverdant.data.local.db.AppDatabase
import dev.tricked.solidverdant.data.local.db.OutboxEntity
import dev.tricked.solidverdant.data.local.db.OutboxOpType
import dev.tricked.solidverdant.data.local.db.RateLimitMarker
import dev.tricked.solidverdant.data.local.db.SyncState
import dev.tricked.solidverdant.data.local.db.toEntity
import dev.tricked.solidverdant.data.model.Tag
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.model.TimeEntryType
import dev.tricked.solidverdant.data.remote.FakeRemoteDataSource
import dev.tricked.solidverdant.sync.ConflictSnapshot
import dev.tricked.solidverdant.sync.CreatePayload
import dev.tricked.solidverdant.sync.StopPayload
import dev.tricked.solidverdant.sync.UpdatePayload
import dev.tricked.solidverdant.util.Clock
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Suppress("LargeClass")
class TimeEntryRepositoryWriteTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: TimeEntryRepository
    private val clock = object : Clock {
        override fun nowMs() = 1234L
    }
    private val testJson = Json { encodeDefaults = true }

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        repo = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            FakeRemoteDataSource(),
            clock,
            Json { encodeDefaults = true },
            db,
        )
    }

    @After fun teardown() = db.close()

    @Test fun refreshAll_does_not_clobber_pending_local_edit() = runTest {
        val serverVersion = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "server text",
        )
        val fake = FakeRemoteDataSource(entries = listOf(serverVersion))
        val repo2 = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            fake,
            clock,
            Json { encodeDefaults = true },
            db,
        )
        // Local PENDING edit (an unsynced correction) for the same id.
        val localEdit = serverVersion.copy(description = "my local edit")
        db.timeEntryDao().upsert(localEdit.toEntity(updatedAt = 1L, syncState = SyncState.PENDING))

        repo2.refreshAll("org1", "member")

        val stored = db.timeEntryDao().getById("server-1")
        assertEquals(SyncState.PENDING, stored?.syncState)
        assertEquals("my local edit", stored?.description)
    }

    @Test fun refreshAll_does_not_resurrect_pending_delete() = runTest {
        val serverVersion = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "server text",
        )
        val fake = FakeRemoteDataSource(entries = listOf(serverVersion))
        val repo2 = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            fake,
            clock,
            Json { encodeDefaults = true },
            db,
        )
        // Soft-deleted row awaiting server delete must not be resurrected by a pull.
        db.timeEntryDao().upsert(
            serverVersion.toEntity(updatedAt = 1L, syncState = SyncState.PENDING, pendingDelete = true),
        )

        repo2.refreshAll("org1", "member")

        assertEquals(true, db.timeEntryDao().getById("server-1")?.pendingDelete)
    }

    @Test fun start_writes_optimistic_local_entry_and_enqueues_outbox() = runTest {
        val entry = repo.startEntry("org1", "member1", "u1", projectId = "p1", taskId = null, description = "work", tagIds = emptyList())
        assertTrue(entry.id.startsWith("local-"))
        assertEquals(entry.id, repo.observeActiveEntry("org1").first()?.id)
        val ops = db.outboxDao().peekAll()
        assertEquals(listOf(OutboxOpType.START), ops.map { it.opType })
        assertEquals(entry.id, ops.first().timeEntryId)
    }

    @Test fun repeated_start_reuses_the_existing_local_active_entry() = runTest {
        val first = repo.startEntry("org1", "member1", "u1", null, null, "work", emptyList())
        val second = repo.startEntry("org1", "member1", "u1", null, null, "work again", emptyList())

        assertEquals(first.id, second.id)
        assertEquals(first.id, repo.observeActiveEntry("org1").first()?.id)
        assertEquals(listOf(OutboxOpType.START), db.outboxDao().peekAll().map { it.opType })
    }

    @Test fun switch_stops_the_running_entry_with_its_edits_then_starts_the_next() = runTest {
        val running = repo.startEntry("org1", "member1", "u1", projectId = "p1", taskId = null, description = "setup", tagIds = emptyList())

        val next = repo.switchEntry(
            running = running,
            editedRunning = running.copy(description = "setup, checked"),
            runningTagIds = emptyList(),
            organizationId = "org1",
            memberId = "member1",
            userId = "u1",
            projectId = "p2",
            taskId = null,
            description = "welding",
            tagIds = emptyList(),
            billable = true,
        )

        assertTrue(next.id != running.id)
        assertEquals(next.id, repo.observeActiveEntry("org1").first()?.id)
        assertEquals("welding", next.description)
        assertTrue(next.billable)
        val stopped = db.timeEntryDao().getById(running.id)
        assertNotNull(stopped?.end)
        assertEquals("setup, checked", stopped?.description)
        val ops = db.outboxDao().peekAll()
        assertEquals(
            listOf(
                OutboxOpType.START to running.id,
                OutboxOpType.UPDATE to running.id,
                OutboxOpType.STOP to running.id,
                OutboxOpType.START to next.id,
            ),
            ops.map { it.opType to it.timeEntryId },
        )
    }

    @Test fun delete_of_never_synced_entry_cancels_create_and_enqueues_no_delete() = runTest {
        // SV-008: deleting an entry that never reached the server (local- id) must cancel its queued
        // START/CREATE and enqueue NO server DELETE - otherwise the START uploads first on the next
        // drain and resurrects the "deleted" entry on the server.
        val e = repo.startEntry("org1", "m", "u", null, null, "x", emptyList())
        repo.deleteEntry(e)
        assertEquals(null, repo.observeActiveEntry("org1").first())
        val ops = db.outboxDao().peekAll()
        assertTrue(ops.none { it.opType == OutboxOpType.DELETE })
        assertTrue(ops.none { it.opType == OutboxOpType.START })
    }

    @Test fun delete_of_synced_entry_enqueues_server_delete() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "x",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))
        repo.deleteEntry(entry)
        assertTrue(db.outboxDao().peekAll().any { it.opType == OutboxOpType.DELETE })
    }

    @Test fun undo_within_window_restores_entry_and_never_enqueues_delete() = runTest {
        // SV-019: within the undo window a delete is only a local soft-delete (no outbox op), so undo
        // is a pure local restore and no DELETE can race the SyncWorker to the server.
        val entry = repo.startEntry("org1", "m", "u", null, null, "x", emptyList())
        repo.softDeleteLocal(entry)

        assertTrue(repo.undoDelete(entry, "m"))
        assertEquals(entry.id, repo.observeActiveEntry("org1").first()?.id)
        assertTrue(db.outboxDao().peekAll().none { it.opType == OutboxOpType.DELETE })
    }

    @Test fun undo_after_server_delete_enqueues_offline_recreation() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "work",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))
        repo.deleteEntry(entry)
        db.outboxDao().peekAll().forEach { db.outboxDao().delete(it) }
        db.timeEntryDao().deleteById(entry.id)

        assertTrue(repo.undoDelete(entry, "member"))
        val recreated = repo.observeTimeEntries("org1").first().single()
        assertTrue(recreated.id.startsWith("local-restore-"))
        assertEquals(OutboxOpType.CREATE, db.outboxDao().peekAll().single().opType)
    }

    @Test fun refreshAll_tombstones_server_deleted_entry_within_range() = runTest {
        // SV-020: a SYNCED row with no pending outbox op, whose server counterpart is gone from the
        // fetched page, must be deleted locally once its start falls inside the observed min/max range.
        val serverOne = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "will be deleted on server",
        )
        db.timeEntryDao().upsert(serverOne.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))

        // The fetched page brackets server-1's start with an earlier and a later entry, so the
        // min/max range computed from `entries` covers server-1's start even though it's absent
        // from the page itself.
        val earlier = TimeEntry(
            id = "server-earlier",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-01T00:00:00Z",
            end = "2026-07-01T01:00:00Z",
            description = "earlier",
        )
        val later = TimeEntry(
            id = "server-later",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-14T00:00:00Z",
            end = "2026-07-14T01:00:00Z",
            description = "later",
        )
        val fake = FakeRemoteDataSource(entries = listOf(earlier, later))
        val repo2 = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            fake,
            clock,
            Json { encodeDefaults = true },
            db,
        )

        repo2.refreshAll("org1", "member")

        assertEquals(null, db.timeEntryDao().getById("server-1"))
    }

    @Test fun refreshAll_does_not_tombstone_pending_local_row_within_range() = runTest {
        // SV-020: a PENDING (unsynced) row must survive tombstoning even though it's missing from
        // the server page and its start falls within the observed range.
        val localPending = TimeEntry(
            id = "local-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "unsynced local entry",
        )
        db.timeEntryDao().upsert(localPending.toEntity(updatedAt = 1L, syncState = SyncState.PENDING))

        val earlier = TimeEntry(
            id = "server-earlier",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-01T00:00:00Z",
            end = "2026-07-01T01:00:00Z",
            description = "earlier",
        )
        val later = TimeEntry(
            id = "server-later",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-14T00:00:00Z",
            end = "2026-07-14T01:00:00Z",
            description = "later",
        )
        val fake = FakeRemoteDataSource(entries = listOf(earlier, later))
        val repo2 = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            fake,
            clock,
            Json { encodeDefaults = true },
            db,
        )

        repo2.refreshAll("org1", "member")

        assertEquals("local-1", db.timeEntryDao().getById("local-1")?.id)
        assertEquals(SyncState.PENDING, db.timeEntryDao().getById("local-1")?.syncState)
    }

    @Test fun refreshAll_does_not_tombstone_synced_row_outside_range() = runTest {
        // SV-020: a SYNCED row whose start falls outside the fetched page's observed [min,max]
        // range must not be touched by tombstoning, even though it's absent from the page.
        val outOfRange = TimeEntry(
            id = "server-out-of-range",
            userId = "u",
            organizationId = "org1",
            start = "2026-08-20T00:00:00Z",
            end = "2026-08-20T01:00:00Z",
            description = "far in the future, outside fetched range",
        )
        db.timeEntryDao().upsert(outOfRange.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))

        val earlier = TimeEntry(
            id = "server-earlier",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-01T00:00:00Z",
            end = "2026-07-01T01:00:00Z",
            description = "earlier",
        )
        val later = TimeEntry(
            id = "server-later",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-14T00:00:00Z",
            end = "2026-07-14T01:00:00Z",
            description = "later",
        )
        val fake = FakeRemoteDataSource(entries = listOf(earlier, later))
        val repo2 = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            fake,
            clock,
            Json { encodeDefaults = true },
            db,
        )

        repo2.refreshAll("org1", "member")

        assertEquals("server-out-of-range", db.timeEntryDao().getById("server-out-of-range")?.id)
    }

    @Test fun undoDelete_of_synced_entry_restores_to_synced() = runTest {
        // SV-024: undoing a delete of a server-known (synced) entry within the soft-delete window
        // must restore it to SyncState.SYNCED, not PENDING, since no local edit occurred.
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "x",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.deleteEntry(entry)
        assertTrue(repo.undoDelete(entry, "m"))

        val restored = db.timeEntryDao().getById("server-1")
        assertEquals(SyncState.SYNCED, restored?.syncState)
        assertEquals(false, restored?.pendingDelete)
        assertTrue(db.outboxDao().peekAll().none { it.opType == OutboxOpType.DELETE })
    }

    @Test fun discardFailedSync_removes_dead_lettered_ops_for_entry() = runTest {
        // SV-029: discardFailedSync should delete only the dead-lettered outbox op(s) for the given
        // entry, and report success via its Boolean return value.
        val entryId = "server-1"
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = entryId,
                payloadJson = "{}",
                createdAtMs = 1L,
                attemptCount = 5,
                lastError = "boom",
                deadLettered = true,
            ),
        )

        assertTrue(repo.discardFailedSync(entryId))
        assertTrue(db.outboxDao().peekAll().none { it.timeEntryId == entryId })
    }

    @Test fun undo_keeps_the_row_pending_while_an_earlier_edit_is_still_queued() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "before",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))
        repo.updateEntry(entry.copy(description = "edited"), emptyList())

        // Window still open ...
        repo.softDeleteLocal(entry.copy(description = "edited"))
        assertTrue(repo.undoDelete(entry, "m"))
        assertEquals(SyncState.PENDING, db.timeEntryDao().getById(entry.id)?.syncState)

        // ... and after the DELETE was committed.
        repo.deleteEntry(entry.copy(description = "edited"))
        assertTrue(repo.undoDelete(entry, "m"))

        val restored = requireNotNull(db.timeEntryDao().getById(entry.id))
        assertEquals("A queued UPDATE must keep pulls from overwriting the edit", SyncState.PENDING, restored.syncState)
        assertEquals("edited", restored.description)
        assertEquals(listOf(OutboxOpType.UPDATE), db.outboxDao().peekAll().map { it.opType })
    }

    private fun repoAt(clockMs: () -> Long, remote: FakeRemoteDataSource = FakeRemoteDataSource()) = TimeEntryRepository(
        db.timeEntryDao(),
        db.catalogDao(),
        db.outboxDao(),
        db.syncMetaDao(),
        remote,
        object : Clock {
            override fun nowMs() = clockMs()
        },
        testJson,
        db,
    )

    @Test fun observed_entries_emit_once_per_change_and_skip_unrelated_writes() = runTest {
        db.catalogDao().upsertTags(listOf(dev.tricked.solidverdant.data.local.db.TagEntity("t1", "tag one", "org1")))
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))
        db.timeEntryDao().replaceTagRefs(entry.id, listOf("t1"))

        val emissions = java.util.concurrent.CopyOnWriteArrayList<List<TimeEntry>>()
        val collector = launch(kotlinx.coroutines.Dispatchers.Default) {
            repo.observeTimeEntries("org1").collect { emissions += it }
        }
        awaitUntil { emissions.size == 1 }
        assertEquals(listOf(Tag("t1", "tag one")), emissions.single().single().tags)

        // A write to another organization's entry invalidates the table but changes nothing here.
        db.timeEntryDao().upsert(entry.copy(id = "other-org", organizationId = "org2").toEntity(1L, SyncState.SYNCED))
        // A real change is delivered.
        db.timeEntryDao().upsert(entry.copy(description = "edited").toEntity(2L, SyncState.SYNCED))
        awaitUntil { emissions.size >= 2 }
        kotlinx.coroutines.delay(200)
        collector.cancelAndJoin()

        assertEquals(2, emissions.size)
        assertEquals("edited", emissions.last().single().description)
    }

    private suspend fun awaitUntil(condition: () -> Boolean) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        kotlinx.coroutines.withTimeout(5_000) {
            while (!condition()) kotlinx.coroutines.delay(10)
        }
    }

    @Test fun prune_keeps_months_loaded_in_this_process() = runTest {
        var now = java.time.Instant.parse("2026-09-01T00:00:00Z").toEpochMilli()
        val repository = repoAt({ now })
        val veryOld = TimeEntry(
            id = "very-old",
            userId = "u",
            organizationId = "org1",
            start = "2024-03-10T08:00:00Z",
            end = "2024-03-10T09:00:00Z",
        )
        val loadedOld = veryOld.copy(id = "loaded-old", start = "2024-06-10T08:00:00Z", end = "2024-06-10T09:00:00Z")
        db.timeEntryDao().upsert(veryOld.toEntity(1L, SyncState.SYNCED))
        db.timeEntryDao().upsert(loadedOld.toEntity(1L, SyncState.SYNCED))
        // The calendar shows June 2024 (its rows are unchanged, so nothing rewrote them).
        repository.loadMonth("org1", "m", java.time.YearMonth.of(2024, 6), java.time.ZoneOffset.UTC)

        assertEquals(1, repository.pruneOldCache())

        assertNull(db.timeEntryDao().getById(veryOld.id))
        assertNotNull(db.timeEntryDao().getById(loadedOld.id))
    }

    @Test fun soft_delete_whose_undo_window_was_lost_is_committed_by_the_sweep() = runTest {
        var now = 1_000L
        val repository = repoAt({ now })
        val synced = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
        )
        db.timeEntryDao().upsert(synced.toEntity(1L, SyncState.SYNCED))
        val neverSynced = repository.createCompletedEntry(
            "org1", "m", "u", "local", null, null, emptyList(), false, synced.start, synced.end!!,
        )
        repository.softDeleteLocal(synced)
        repository.softDeleteLocal(neverSynced)

        // Inside the undo window nothing is committed.
        now += 5_000L
        assertEquals(0, repository.commitOrphanedSoftDeletes())
        assertEquals(listOf(OutboxOpType.CREATE), db.outboxDao().peekAll().map { it.opType })

        // The ViewModel job died with the process; the sweep commits both deletes.
        now += SoftDeleteCommitter.ORPHANED_SOFT_DELETE_AGE_MS
        assertEquals(2, repository.commitOrphanedSoftDeletes())

        val op = db.outboxDao().peekAll().single()
        assertEquals(OutboxOpType.DELETE, op.opType)
        assertEquals(synced.id, op.timeEntryId)
        assertNull("A never-synced entry is dropped with its CREATE", db.timeEntryDao().getById(neverSynced.id))
        assertEquals(0, repository.commitOrphanedSoftDeletes())
    }

    @Test fun refresh_commits_orphaned_soft_deletes_before_pulling() = runTest {
        var now = 1_000L
        val server = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
        )
        val repository = repoAt({ now }, FakeRemoteDataSource(entries = listOf(server)))
        db.timeEntryDao().upsert(server.toEntity(1L, SyncState.SYNCED))
        repository.softDeleteLocal(server)
        now += SoftDeleteCommitter.ORPHANED_SOFT_DELETE_AGE_MS + 1

        assertTrue(repository.refreshAll("org1", "m").isSuccess)

        assertEquals(listOf(OutboxOpType.DELETE), db.outboxDao().peekAll().map { it.opType })
        assertEquals(true, db.timeEntryDao().getById(server.id)?.pendingDelete)
    }

    @Test fun discarding_a_rejected_edit_hands_the_row_back_to_pulls() = runTest {
        val server = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "server",
        )
        var now = 1_000L
        val fake = FakeRemoteDataSource(entries = listOf(server))
        val repository = repoAt({ now }, fake)
        db.timeEntryDao().upsert(server.toEntity(1L, SyncState.SYNCED))
        repository.updateEntry(server.copy(description = "rejected"), emptyList())
        db.outboxDao().peekAll().forEach { db.outboxDao().update(it.copy(deadLettered = true)) }

        assertTrue(repository.discardFailedSync(server.id))
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById(server.id)?.syncState)

        now += 10
        assertTrue(repository.refreshAll("org1", "m").isSuccess)
        assertEquals("server", db.timeEntryDao().getById(server.id)?.description)
    }

    @Test fun discarding_a_rejected_create_removes_the_local_only_entry() = runTest {
        val created = repo.createCompletedEntry(
            "org1", "m", "u", "rejected", null, null, emptyList(), false,
            "2026-07-07T08:00:00Z", "2026-07-07T09:00:00Z",
        )
        db.outboxDao().peekAll().forEach { db.outboxDao().update(it.copy(deadLettered = true)) }

        assertTrue(repo.discardFailedSync(created.id))

        assertNull(db.timeEntryDao().getById(created.id))
    }

    @Test fun writes_store_canonical_utc_timestamps_and_identity_lookups_accept_offsets() = runTest {
        val created = repo.createCompletedEntry(
            "org1", "m", "u", "offset", null, null, emptyList(), false,
            "2026-07-07T10:00:00+02:00", "2026-07-07T11:30:00+02:00",
        )
        assertEquals("2026-07-07T08:00:00Z", db.timeEntryDao().getById(created.id)?.start)
        assertEquals("2026-07-07T09:30:00Z", db.timeEntryDao().getById(created.id)?.end)

        // The worker rekeys the row to its server id while a surface still holds the local copy
        // with the offset form of the same instant.
        db.timeEntryDao().rekey(created.id, "server-1")
        db.outboxDao().peekAll().forEach { db.outboxDao().delete(it) }
        repo.updateEntry(
            created.copy(start = "2026-07-07T10:00:00+02:00", end = "2026-07-07T12:00:00+02:00", description = "moved"),
            emptyList(),
        )

        val stored = requireNotNull(db.timeEntryDao().getById("server-1"))
        assertEquals("moved", stored.description)
        assertEquals("2026-07-07T10:00:00Z", stored.end)
        assertNull(db.timeEntryDao().getById(created.id))
    }

    @Test fun update_on_synced_entry_captures_pre_mutation_base() = runTest {
        // SV-027 rule 3: no queued op yet, no queued START/CREATE -> base = pre-mutation content.
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "old text",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.updateEntry(entry.copy(description = "new text"), tagIds = emptyList())

        val op = db.outboxDao().peekAll().single { it.opType == OutboxOpType.UPDATE }
        val base = Json.decodeFromString<ConflictSnapshot>(op.baseSnapshotJson!!)
        assertEquals("old text", base.description)
    }

    @Test fun update_recomputes_stale_duration_from_multi_day_endpoints() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-06T23:00:00Z",
            end = "2026-07-08T01:00:00Z",
            duration = 3_600,
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.updateEntry(entry, tagIds = emptyList())

        assertEquals(26 * 3_600, db.timeEntryDao().getById(entry.id)?.duration)
    }

    @Test fun updating_running_entry_keeps_it_open_and_queues_the_new_start() = runTest {
        val entry = TimeEntry(
            id = "server-running",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            duration = null,
        )
        val newStart = "2026-07-07T07:30:00Z"
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.updateEntry(entry.copy(start = newStart), tagIds = emptyList())

        val stored = db.timeEntryDao().getById(entry.id)
        assertEquals(newStart, stored?.start)
        assertNull(stored?.end)
        assertNull(stored?.duration)
        val payload = Json.decodeFromString<UpdatePayload>(db.outboxDao().peekAll().single().payloadJson)
        assertEquals(newStart, payload.start)
        assertNull(payload.end)
    }

    @Test fun create_completed_entry_is_immediately_visible_with_derived_multi_day_duration() = runTest {
        val created = repo.createCompletedEntry(
            organizationId = "org1",
            memberId = "member",
            userId = "u",
            description = "multi-day",
            projectId = null,
            taskId = null,
            tagIds = emptyList(),
            billable = false,
            start = "2026-07-06T23:00:00Z",
            end = "2026-07-08T01:00:00Z",
        )

        assertEquals(26 * 3_600, created.duration)
        assertEquals(26 * 3_600, db.timeEntryDao().getById(created.id)?.duration)
    }

    @Test fun create_break_entry_persists_type_and_sends_break_payload() = runTest {
        val created = repo.createCompletedEntry(
            organizationId = "org1",
            memberId = "member",
            userId = "u",
            description = "Lunch",
            projectId = null,
            taskId = null,
            tagIds = emptyList(),
            billable = false,
            start = "2026-07-06T12:00:00Z",
            end = "2026-07-06T12:30:00Z",
            type = TimeEntryType.BREAK,
        )

        assertEquals(TimeEntryType.BREAK, created.type)
        assertEquals(TimeEntryType.BREAK, db.timeEntryDao().getById(created.id)?.type)
        val payload = Json.decodeFromString<CreatePayload>(db.outboxDao().peekAll().single().payloadJson)
        assertEquals(TimeEntryType.BREAK, payload.type)
        assertNull(payload.projectId)
        assertNull(payload.taskId)
        assertTrue(payload.tagIds.isEmpty())
        assertEquals(false, payload.billable)
    }

    @Test fun stop_captures_pre_stop_base() = runTest {
        // SV-027 rule 3: base for a STOP op must reflect the entry before `end` was written.
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "running",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.stopEntry(entry, "u")

        val op = db.outboxDao().peekAll().single { it.opType == OutboxOpType.STOP }
        val base = Json.decodeFromString<ConflictSnapshot>(op.baseSnapshotJson!!)
        assertNull(base.endMs)
    }

    @Test fun stop_resolves_a_stale_local_id_after_start_reconciliation() = runTest {
        val staleUiEntry = TimeEntry(
            id = "local-retired",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "running",
        )
        val reconciled = staleUiEntry.copy(id = "server-1")
        db.timeEntryDao().upsert(reconciled.toEntity(1L, SyncState.SYNCED))

        repo.stopEntry(staleUiEntry, "u")

        assertNull(db.timeEntryDao().getById(staleUiEntry.id))
        assertTrue(db.timeEntryDao().getById(reconciled.id)?.end != null)
        val stop = db.outboxDao().peekAll().single()
        assertEquals(OutboxOpType.STOP, stop.opType)
        assertEquals(reconciled.id, stop.timeEntryId)
    }

    @Test fun stop_with_unsaved_fields_persists_metadata_and_orders_update_before_stop() = runTest {
        val running = repo.startEntry("org1", "member", "u", null, null, "", emptyList())
        val edited = running.copy(
            description = "prep",
            projectId = "project-1",
            taskId = "task-1",
            billable = true,
            tags = listOf(Tag("tag-1")),
        )

        repo.stopEntryWithEdits(running, "u", edited, listOf("tag-1"))

        val stored = db.timeEntryDao().getById(running.id)
        assertEquals("prep", stored?.description)
        assertEquals("project-1", stored?.projectId)
        assertEquals("task-1", stored?.taskId)
        assertEquals(true, stored?.billable)
        assertTrue(stored?.end != null)
        assertEquals(listOf("tag-1"), db.timeEntryDao().tagIdsFor(running.id))

        val operations = db.outboxDao().peekAll()
        assertEquals(
            listOf(OutboxOpType.START, OutboxOpType.UPDATE, OutboxOpType.STOP),
            operations.map { it.opType },
        )
        val update = testJson.decodeFromString<UpdatePayload>(operations[1].payloadJson)
        assertEquals("prep", update.description)
        assertEquals("project-1", update.projectId)
        assertEquals("task-1", update.taskId)
        val stop = testJson.decodeFromString<StopPayload>(operations[2].payloadJson)
        assertEquals(running.start, stop.start)
        assertTrue(stop.end.isNotBlank())
    }

    @Test fun repeated_stop_is_idempotent_and_preserves_the_first_end_time() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "running",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.stopEntry(entry, "u")
        val firstEnd = db.timeEntryDao().getById(entry.id)?.end
        repo.stopEntry(entry, "u")

        assertEquals(firstEnd, db.timeEntryDao().getById(entry.id)?.end)
        assertEquals(1, db.outboxDao().peekAll().count { it.opType == OutboxOpType.STOP })
    }

    @Test fun delete_captures_base_despite_pending_flag() = runTest {
        // SV-027 rule 3: softDeleteLocal flips syncState to PENDING before commitDelete enqueues the
        // DELETE op, but the base must still be the untouched (pre-delete) server-acked content.
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "untouched content",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.softDeleteLocal(entry)
        repo.commitDelete(entry)

        val op = db.outboxDao().peekAll().single { it.opType == OutboxOpType.DELETE }
        val base = Json.decodeFromString<ConflictSnapshot>(op.baseSnapshotJson!!)
        assertEquals("untouched content", base.description)
    }

    @Test fun chained_ops_reuse_oldest_base() = runTest {
        // SV-027 rule 1: an offline STOP -> UPDATE chain must share the pre-stop base, not
        // re-snapshot the just-written (post-stop) content.
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "pre-stop text",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        repo.stopEntry(entry, "u")
        val stopped = entry.copy(end = "2026-07-07T09:00:00Z")
        repo.updateEntry(stopped.copy(description = "edited offline"), tagIds = emptyList())

        val ops = db.outboxDao().peekAll()
        val stopBase = Json.decodeFromString<ConflictSnapshot>(
            ops.single { it.opType == OutboxOpType.STOP }.baseSnapshotJson!!,
        )
        val updateBase = Json.decodeFromString<ConflictSnapshot>(
            ops.single { it.opType == OutboxOpType.UPDATE }.baseSnapshotJson!!,
        )
        assertEquals(stopBase, updateBase)
        assertEquals("pre-stop text", updateBase.description)
        assertNull(updateBase.endMs)
    }

    @Test fun ops_on_locally_created_entry_have_null_base() = runTest {
        // SV-027 rule 2: a queued START/CREATE for the entry means it was born locally - nothing on
        // the server to diverge from, so subsequent ops get a null base.
        val entry = repo.startEntry("org1", "m", "u", null, null, "x", emptyList())

        repo.updateEntry(entry.copy(description = "edited"), tagIds = emptyList())

        val updateOp = db.outboxDao().peekAll().single { it.opType == OutboxOpType.UPDATE }
        assertNull(updateOp.baseSnapshotJson)
    }

    @Test fun refresh_marks_diverged_pending_edit_as_conflict_and_drops_outbox() = runTest {
        val base = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "before",
        )
        val server = base.copy(description = "changed on web")
        val fake = FakeRemoteDataSource(entries = listOf(server))
        val repo2 =
            TimeEntryRepository(
                db.timeEntryDao(),
                db.catalogDao(),
                db.outboxDao(),
                db.syncMetaDao(),
                fake,
                clock,
                Json {
                    encodeDefaults =
                        true
                },
                db,
            )
        db.timeEntryDao().upsert(base.copy(description = "mine").toEntity(2L, SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = base.id,
                createdAtMs = 2L,
                payloadJson = "{}",
                baseSnapshotJson = testJson.encodeToString(
                    ConflictSnapshot.of(
                        base.start,
                        base.end,
                        base.description,
                        base.projectId,
                        base.taskId,
                        base.billable,
                        emptyList(),
                    ),
                ),
            ),
        )

        repo2.refreshAll("org1", "member")

        val stored = db.timeEntryDao().getById(base.id)
        assertEquals(SyncState.CONFLICT, stored?.syncState)
        assertEquals("mine", stored?.description)
        assertTrue(db.outboxDao().peekAll().isEmpty())
        assertTrue(stored?.conflictServerJson?.contains("changed on web") == true)
    }

    @Test fun refresh_conflict_keeps_a_queued_stop_and_keep_theirs_still_stops_the_timer() = runTest {
        val running = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "before",
        )
        val fake = FakeRemoteDataSource(entries = listOf(running.copy(description = "changed on web")))
        val repo2 = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            fake,
            clock,
            testJson,
            db,
        )
        db.timeEntryDao().upsert(running.toEntity(1L, SyncState.SYNCED))
        repo2.stopEntryWithEdits(running, "u", running.copy(description = "mine"), emptyList())

        repo2.refreshAll("org1", "member")

        val conflicted = requireNotNull(db.timeEntryDao().getById(running.id))
        assertEquals(SyncState.CONFLICT, conflicted.syncState)
        assertEquals("Only the metadata write is dropped", listOf(OutboxOpType.STOP), db.outboxDao().peekAll().map { it.opType })

        assertTrue(repo2.resolveKeepTheirs(running.id))

        val resolved = requireNotNull(db.timeEntryDao().getById(running.id))
        assertEquals("changed on web", resolved.description)
        assertEquals("The user's stop survives choosing the server's metadata", conflicted.end, resolved.end)
        assertEquals(SyncState.PENDING, resolved.syncState)
        assertEquals(listOf(OutboxOpType.STOP), db.outboxDao().peekAll().map { it.opType })
    }

    @Test fun refresh_keeps_pending_edit_when_server_still_matches_base() = runTest {
        val server = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "before",
        )
        val fake = FakeRemoteDataSource(entries = listOf(server))
        val repo2 =
            TimeEntryRepository(
                db.timeEntryDao(),
                db.catalogDao(),
                db.outboxDao(),
                db.syncMetaDao(),
                fake,
                clock,
                Json {
                    encodeDefaults =
                        true
                },
                db,
            )
        db.timeEntryDao().upsert(server.copy(description = "mine").toEntity(2L, SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = server.id,
                createdAtMs = 2L,
                payloadJson = "{}",
                baseSnapshotJson = testJson.encodeToString(
                    ConflictSnapshot.of(
                        server.start,
                        server.end,
                        server.description,
                        server.projectId,
                        server.taskId,
                        server.billable,
                        emptyList(),
                    ),
                ),
            ),
        )

        repo2.refreshAll("org1", "member")

        assertEquals(SyncState.PENDING, db.timeEntryDao().getById(server.id)?.syncState)
        assertEquals("mine", db.timeEntryDao().getById(server.id)?.description)
        assertEquals(1, db.outboxDao().peekAll().size)
    }

    @Test fun keep_mine_requeues_update_against_conflicting_server_copy() = runTest {
        val server = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "server",
        )
        val local = server.copy(description = "mine", tags = listOf(Tag("tag-1")))
        val json = Json { encodeDefaults = true }
        db.timeEntryDao().upsert(
            local.toEntity(2L, SyncState.CONFLICT).copy(conflictServerJson = json.encodeToString(server)),
        )
        db.timeEntryDao().replaceTagRefs(local.id, listOf("tag-1"))

        assertTrue(repo.resolveKeepMine(local.id, "member"))

        val stored = db.timeEntryDao().getById(local.id)
        val op = db.outboxDao().peekAll().single()
        assertEquals(SyncState.PENDING, stored?.syncState)
        assertNull(stored?.conflictServerJson)
        assertEquals(OutboxOpType.UPDATE, op.opType)
        assertEquals("server", Json.decodeFromString<ConflictSnapshot>(op.baseSnapshotJson!!).description)
    }

    @Test fun sync_operations_distinguish_delete_conflicts_from_edit_conflicts() = runTest {
        val server = TimeEntry(
            id = "delete-conflict",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "server",
        )
        val editConflict = server.copy(id = "edit-conflict", description = "mine")
        db.timeEntryDao().upsert(
            server.toEntity(2L, SyncState.CONFLICT, pendingDelete = true).copy(
                conflictServerJson = testJson.encodeToString(server.copy(description = "changed elsewhere")),
            ),
        )
        db.timeEntryDao().upsert(
            editConflict.toEntity(2L, SyncState.CONFLICT).copy(
                conflictServerJson = testJson.encodeToString(editConflict.copy(description = "changed elsewhere")),
            ),
        )

        val operations = repo.observeSyncOperations("org1").first().associateBy { it.entryId }

        assertEquals(OutboxOpType.DELETE, operations.getValue("delete-conflict").type)
        assertEquals(OutboxOpType.UPDATE, operations.getValue("edit-conflict").type)
        assertTrue(operations.values.all { it.status == TimeEntryRepository.EntrySyncStatus.CONFLICT })
    }

    @Test fun confirming_a_local_delete_conflict_requeues_the_delete() = runTest {
        val server = TimeEntry(
            id = "delete-conflict",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "changed elsewhere",
        )
        val local = server.copy(description = "local baseline")
        db.timeEntryDao().upsert(
            local.toEntity(2L, SyncState.CONFLICT, pendingDelete = true).copy(
                conflictServerJson = testJson.encodeToString(server),
            ),
        )

        assertTrue(repo.resolveKeepMine(local.id, "member"))

        val stored = db.timeEntryDao().getById(local.id)
        val operation = db.outboxDao().peekAll().single()
        assertEquals(SyncState.PENDING, stored?.syncState)
        assertEquals(true, stored?.pendingDelete)
        assertNull(stored?.conflictServerJson)
        assertEquals(OutboxOpType.DELETE, operation.opType)
    }

    @Test fun keep_theirs_restores_server_copy_and_clears_conflict() = runTest {
        val local = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "mine",
        )
        val server = local.copy(description = "server")
        val json = Json { encodeDefaults = true }
        db.timeEntryDao().upsert(
            local.toEntity(2L, SyncState.CONFLICT).copy(conflictServerJson = json.encodeToString(server)),
        )

        assertTrue(repo.resolveKeepTheirs(local.id))

        val stored = db.timeEntryDao().getById(local.id)
        assertEquals(SyncState.SYNCED, stored?.syncState)
        assertEquals("server", stored?.description)
        assertNull(stored?.conflictServerJson)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun conflicted_entry_can_stop_but_other_mutations_are_locked() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "mine",
        )
        db.timeEntryDao().upsert(
            entry.toEntity(2L, SyncState.CONFLICT).copy(conflictServerJson = ConflictSnapshot.DELETED_MARKER),
        )

        repo.stopEntry(entry, "u")

        assertEquals(SyncState.CONFLICT, db.timeEntryDao().getById(entry.id)?.syncState)
        assertTrue(db.timeEntryDao().getById(entry.id)?.end != null)
        val stop = db.outboxDao().peekAll().single()
        assertEquals(OutboxOpType.STOP, stop.opType)
        assertNull(stop.baseSnapshotJson)
        runCatching { repo.updateEntry(entry.copy(description = "blocked"), emptyList()) }
            .onSuccess { error("Expected conflicted edit to be rejected") }
            .onFailure { assertTrue(it is IllegalStateException) }
    }

    @Test fun duplicate_creates_completed_copy_with_same_metadata_and_enqueues_create() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "meeting",
            projectId = "p1",
            taskId = "t1",
            billable = true,
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))
        db.timeEntryDao().replaceTagRefs(entry.id, listOf("tag-1", "tag-2"))

        assertTrue(repo.duplicateEntry(entry.id, "member1").isSuccess)

        val copies = repo.observeTimeEntries("org1").first().filter { it.id != entry.id }
        assertEquals(1, copies.size)
        val copy = copies.single()
        assertTrue(copy.id.startsWith("local-create-"))
        assertEquals(entry.start, copy.start)
        assertEquals(entry.end, copy.end)
        assertEquals("meeting", copy.description)
        assertEquals("p1", copy.projectId)
        assertEquals("t1", copy.taskId)
        assertEquals(true, copy.billable)
        assertEquals(setOf("tag-1", "tag-2"), db.timeEntryDao().tagIdsFor(copy.id).toSet())

        val createOps = db.outboxDao().peekAll().filter { it.opType == OutboxOpType.CREATE }
        assertEquals(1, createOps.size)
        assertEquals(copy.id, createOps.single().timeEntryId)
    }

    @Test fun duplicate_refuses_running_entry() = runTest {
        val running = repo.startEntry("org1", "m", "u", null, null, "x", emptyList())
        db.outboxDao().peekAll().forEach { db.outboxDao().delete(it) }

        assertTrue(repo.duplicateEntry(running.id, "member1").isFailure)
        assertTrue(db.outboxDao().peekAll().none { it.opType == OutboxOpType.CREATE })
    }

    @Test fun duplicate_accepts_duration_only_multi_day_server_response() = runTest {
        val entry = TimeEntry(
            id = "duration-only",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T23:00:00+02:00",
            end = null,
            duration = 26 * 3600,
            description = "multi-day",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        val copy = repo.duplicateEntry(entry.id, "member1").getOrThrow()

        // Local writes store Solidtime's canonical UTC form.
        assertEquals("2026-07-07T21:00:00Z", copy.start)
        assertEquals("2026-07-08T23:00:00Z", copy.end)
        assertEquals(26 * 3600, copy.duration)
    }

    @Test fun duplicate_refuses_conflicted_entry() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "x",
        )
        db.timeEntryDao().upsert(entry.toEntity(2L, SyncState.CONFLICT))

        assertTrue(repo.duplicateEntry(entry.id, "member1").isFailure)
        assertTrue(db.outboxDao().peekAll().none { it.opType == OutboxOpType.CREATE })
    }

    @Test fun split_shortens_original_and_creates_second_half_with_metadata() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T10:00:00Z",
            description = "long task",
            projectId = "p1",
            taskId = "t1",
            billable = true,
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))
        db.timeEntryDao().replaceTagRefs(entry.id, listOf("tag-1"))

        val at = "2026-07-07T09:00:00Z"
        val newId = repo.splitEntry(entry.id, at, "member1").getOrNull()

        val original = db.timeEntryDao().getById("server-1")
        assertEquals(at, original?.end)

        assertTrue(newId != null && newId.startsWith("local-create-"))
        val second = db.timeEntryDao().getById(newId!!)
        assertEquals(at, second?.start)
        assertEquals("2026-07-07T10:00:00Z", second?.end)
        assertEquals("long task", second?.description)
        assertEquals("p1", second?.projectId)
        assertEquals("t1", second?.taskId)
        assertEquals(true, second?.billable)
        assertEquals(setOf("tag-1"), db.timeEntryDao().tagIdsFor(newId).toSet())

        val ops = db.outboxDao().peekAll()
        assertTrue(ops.any { it.opType == OutboxOpType.UPDATE && it.timeEntryId == "server-1" })
        assertTrue(ops.any { it.opType == OutboxOpType.CREATE && it.timeEntryId == newId })
    }

    @Test fun split_rejects_boundary_and_out_of_range_instants() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T10:00:00Z",
            description = "x",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        // at == start, at == end, before start, after end are all invalid (half-open interval).
        assertTrue(repo.splitEntry(entry.id, "2026-07-07T08:00:00Z", "member1").isFailure)
        assertTrue(repo.splitEntry(entry.id, "2026-07-07T10:00:00Z", "member1").isFailure)
        assertTrue(repo.splitEntry(entry.id, "2026-07-07T07:00:00Z", "member1").isFailure)
        assertTrue(repo.splitEntry(entry.id, "2026-07-07T11:00:00Z", "member1").isFailure)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun split_rejects_malformed_instant_without_mutating_the_original() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T10:00:00Z",
            description = "x",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        assertTrue(repo.splitEntry(entry.id, "not-an-instant", "member1").isFailure)

        assertEquals(entry.end, db.timeEntryDao().getById(entry.id)?.end)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun split_accepts_duration_only_multi_day_server_response() = runTest {
        val entry = TimeEntry(
            id = "duration-only",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T23:00:00+02:00",
            end = null,
            duration = 26 * 3600,
            description = "multi-day",
        )
        db.timeEntryDao().upsert(entry.toEntity(1L, SyncState.SYNCED))

        val secondId = repo.splitEntry(entry.id, "2026-07-08T10:00:00+02:00", "member1").getOrThrow()

        assertEquals("2026-07-08T08:00:00Z", db.timeEntryDao().getById(entry.id)?.end)
        assertEquals("2026-07-08T23:00:00Z", db.timeEntryDao().getById(secondId)?.end)
    }

    @Test fun split_refuses_running_and_conflicted_entries() = runTest {
        val running = repo.startEntry("org1", "m", "u", null, null, "x", emptyList())
        db.outboxDao().peekAll().forEach { db.outboxDao().delete(it) }
        assertTrue(repo.splitEntry(running.id, "2026-07-07T09:00:00Z", "member1").isFailure)

        val conflicted = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T10:00:00Z",
            description = "x",
        )
        db.timeEntryDao().upsert(conflicted.toEntity(2L, SyncState.CONFLICT))
        assertTrue(repo.splitEntry(conflicted.id, "2026-07-07T09:00:00Z", "member1").isFailure)

        assertTrue(db.outboxDao().peekAll().none { it.opType == OutboxOpType.CREATE })
    }

    @Test fun keep_mine_recreates_an_entry_deleted_on_server() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "mine",
        )
        db.timeEntryDao().upsert(
            entry.toEntity(2L, SyncState.CONFLICT).copy(conflictServerJson = ConflictSnapshot.DELETED_MARKER),
        )

        assertTrue(repo.resolveKeepMine(entry.id, "member"))

        val stored = db.timeEntryDao().getById(entry.id)
        val op = db.outboxDao().peekAll().single()
        assertEquals(SyncState.PENDING, stored?.syncState)
        assertEquals(OutboxOpType.CREATE, op.opType)
        assertEquals(entry.id, op.timeEntryId)
        assertNull(op.baseSnapshotJson)
    }

    /** What SyncWorker.reconcile does to a START/CREATE row once the server assigns its id. */
    private suspend fun simulateRekey(local: TimeEntry, serverId: String, pendingDelete: Boolean = false) {
        db.timeEntryDao().rekey(local.id, serverId)
        db.outboxDao().rekeyReferences(local.id, serverId)
        db.lastStartRekey = local.id to serverId
        db.outboxDao().peekAll().forEach { db.outboxDao().delete(it) }
        db.timeEntryDao().upsert(
            local.copy(id = serverId).toEntity(updatedAt = 2L, syncState = SyncState.SYNCED, pendingDelete = pendingDelete),
        )
    }

    @Test fun updateEntry_with_a_retired_local_id_edits_the_rekeyed_row() = runTest {
        val local = repo.startEntry("org1", "m", "u", null, null, "draft", emptyList())
        simulateRekey(local, "server-1")

        val adjusted = "2026-12-11T19:14:00Z"
        repo.updateEntry(local.copy(description = "edited", start = adjusted), tagIds = listOf("t1"))
        assertEquals(adjusted, db.timeEntryDao().getById("server-1")?.start)

        assertNull("no ghost row under the retired id", db.timeEntryDao().getById(local.id))
        assertEquals("edited", db.timeEntryDao().getById("server-1")?.description)
        assertEquals(listOf("t1"), db.timeEntryDao().tagIdsFor("server-1"))
        val op = db.outboxDao().peekAll().single()
        assertEquals(OutboxOpType.UPDATE, op.opType)
        assertEquals("server-1", op.timeEntryId)
        assertEquals(adjusted, testJson.decodeFromString<UpdatePayload>(op.payloadJson).start)
    }

    @Test fun editing_a_rekeyed_timer_after_stop_preserves_the_end_and_rejects_a_later_start() = runTest {
        val local = repo.startEntry("org1", "m", "u", null, null, "draft", emptyList())
        val end = "2026-08-10T09:15:00Z"
        simulateRekey(local.copy(start = "2026-08-10T08:00:00Z", end = end), "server-1")

        val invalid = runCatching { repo.updateEntry(local.copy(start = end), emptyList()) }
        assertTrue(invalid.exceptionOrNull() is TimeEntryRepository.TimerStartAfterEndException)
        assertTrue(db.outboxDao().peekAll().isEmpty())

        val saved = repo.updateEntry(local.copy(start = "2026-08-10T08:15:00Z", description = "edited"), emptyList())
        assertEquals("server-1", saved.id)
        assertEquals(end, saved.end)
        assertEquals(3600, saved.duration)
        assertEquals("edited", db.timeEntryDao().getById(saved.id)?.description)
        assertEquals(end, testJson.decodeFromString<UpdatePayload>(db.outboxDao().peekAll().single().payloadJson).end)
    }

    @Test fun updateEntry_with_an_unresolvable_local_id_throws_and_writes_nothing() = runTest {
        val orphan = TimeEntry(
            id = "local-gone",
            userId = "u",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
        )

        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { repo.updateEntry(orphan, emptyList()) }
        }

        assertNull(db.timeEntryDao().getById("local-gone"))
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun commitDelete_after_a_rekey_enqueues_a_server_delete_for_the_new_id() = runTest {
        val local = repo.startEntry("org1", "m", "u", null, null, "x", emptyList())
        repo.softDeleteLocal(local)
        simulateRekey(local, "server-1", pendingDelete = true)

        repo.commitDelete(local)

        val op = db.outboxDao().peekAll().single()
        assertEquals(OutboxOpType.DELETE, op.opType)
        assertEquals("server-1", op.timeEntryId)
        assertEquals(true, db.timeEntryDao().getById("server-1")?.pendingDelete)
        assertNull(db.timeEntryDao().getById(local.id))
    }

    @Test fun softDelete_and_undo_with_a_retired_local_id_act_on_the_rekeyed_row() = runTest {
        val local = repo.startEntry("org1", "m", "u", null, null, "x", emptyList())
        simulateRekey(local, "server-1")

        repo.softDeleteLocal(local)
        assertEquals(true, db.timeEntryDao().getById("server-1")?.pendingDelete)
        assertNull(db.timeEntryDao().getById(local.id))

        assertTrue(repo.undoDelete(local, "m"))
        val restored = db.timeEntryDao().getById("server-1")
        assertFalse(restored!!.pendingDelete)
        assertEquals(SyncState.SYNCED, restored.syncState)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun rate_limited_operation_reads_as_retrying_without_an_attempt() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = "server-1",
                payloadJson = "{}",
                createdAtMs = 1L,
                lastError = RateLimitMarker.encode(45),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = "server-2",
                payloadJson = "{}",
                createdAtMs = 2L,
            ),
        )

        val operations = repo.observeSyncOperations("org1").first().associateBy { it.entryId }

        assertEquals(TimeEntryRepository.EntrySyncStatus.RETRYING, operations.getValue("server-1").status)
        assertEquals(0, operations.getValue("server-1").attemptCount)
        assertEquals("rate_limited:45", operations.getValue("server-1").error)
        assertEquals(TimeEntryRepository.EntrySyncStatus.PENDING, operations.getValue("server-2").status)
    }

    @Test fun failed_count_outside_organization_ignores_current_org_and_pending_rows() = runTest {
        suspend fun insert(org: String, entryId: String, deadLettered: Boolean) = db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = org,
                timeEntryId = entryId,
                payloadJson = "{}",
                createdAtMs = 1L,
                deadLettered = deadLettered,
            ),
        )
        insert("org1", "current-failed", deadLettered = true)
        insert("org2", "other-failed", deadLettered = true)
        insert("org3", "other-failed-2", deadLettered = true)
        insert("org2", "other-pending", deadLettered = false)

        assertEquals(2, repo.observeFailedOperationCountOutsideOrganization("org1").first())
        assertEquals(2, repo.observeFailedOperationCountOutsideOrganization("org2").first())
        assertEquals(3, repo.observeFailedOperationCountOutsideOrganization("org-none").first())
    }
}
