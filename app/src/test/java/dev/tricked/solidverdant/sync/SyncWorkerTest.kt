/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import dev.tricked.solidverdant.data.local.db.AppDatabase
import dev.tricked.solidverdant.data.local.db.InboxDismissalEntity
import dev.tricked.solidverdant.data.local.db.OutboxEntity
import dev.tricked.solidverdant.data.local.db.OutboxOpType
import dev.tricked.solidverdant.data.local.db.RateLimitMarker
import dev.tricked.solidverdant.data.local.db.SyncState
import dev.tricked.solidverdant.data.local.db.toEntity
import dev.tricked.solidverdant.data.local.db.toModel
import dev.tricked.solidverdant.data.model.Membership
import dev.tricked.solidverdant.data.model.Organization
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.remote.FakeRemoteDataSource
import dev.tricked.solidverdant.data.remote.RemoteDataSource
import dev.tricked.solidverdant.data.repository.TimeEntryRepository
import dev.tricked.solidverdant.util.Clock
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Suppress("LargeClass")
class SyncWorkerTest {
    private lateinit var db: AppDatabase
    private lateinit var remote: FakeRemoteDataSource
    private val json = Json { encodeDefaults = true }
    private var nowMs = 1L
    private val clock = object : Clock {
        override fun nowMs() = nowMs
    }

    @Before fun setup() {
        nowMs = 1L
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        remote = FakeRemoteDataSource()
    }

    @After fun teardown() = db.close()

    /** Follow-up runs the worker scheduled for itself (delay in ms), e.g. after a Retry-After. */
    private val followUps = mutableListOf<Long>()

    private fun buildWorker(status: SyncStatusReporter = SyncStatusReporter(), remoteDataSource: RemoteDataSource = remote) =
        TestListenableWorkerBuilder<SyncWorker>(ApplicationProvider.getApplicationContext())
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters,
                ) = SyncWorker(
                    appContext,
                    workerParameters,
                    db.outboxDao(),
                    db.timeEntryDao(),
                    db.syncMetaDao(),
                    db,
                    remoteDataSource,
                    json,
                    clock,
                    status,
                    { delayMs -> followUps += delayMs },
                )
            }).build()

    @Test fun start_op_reconciles_temp_id_to_server_id() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", "p1", null, "work", emptyList()),
                ),
            ),
        )
        remote.startResult = { it.copy(id = "server-1") }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(db.outboxDao().peekAll().isEmpty())
        // temp id row was rekeyed
        assertNull(db.timeEntryDao().getById("local-1"))
    }

    @Test fun intermittent_active_lookup_failure_retries_without_posting_a_duplicate_start() = runTest {
        val server = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = server.start),
                ),
            ),
        )
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } returnsMany listOf(
            Result.failure(IOException("network unavailable")),
            Result.success(null),
        )
        coEvery {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        } returns Result.success(server)

        assertEquals(ListenableWorker.Result.retry(), buildWorker(remoteDataSource = syncRemote).doWork())
        assertEquals(1, db.outboxDao().peekAll().single().attemptCount)
        coVerify(exactly = 0) {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        }

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())
        coVerify(exactly = 1) {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        }
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun cancellation_during_active_lookup_is_not_converted_to_a_retry_result() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList()),
                ),
            ),
        )
        val lookupGate = CompletableDeferred<Result<TimeEntry?>>()
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } coAnswers { lookupGate.await() }

        val failure = runCatching {
            withTimeout(100L) { buildWorker(remoteDataSource = syncRemote).doWork() }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException)
        assertEquals(0, db.outboxDao().peekAll().single().attemptCount)
    }

    @Test fun start_does_not_adopt_an_active_entry_from_another_organization() = runTest {
        val activeInOtherOrganization = TimeEntry(
            id = "server-other",
            userId = "u1",
            organizationId = "org2",
            start = "2026-07-07T08:00:00Z",
            end = null,
        )
        val startedInCurrentOrganization = activeInOtherOrganization.copy(
            id = "server-current",
            organizationId = "org1",
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = activeInOtherOrganization.start),
                ),
            ),
        )
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } returns Result.success(activeInOtherOrganization)
        coEvery {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        } returns Result.success(startedInCurrentOrganization)

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())
        coVerify(exactly = 1) {
            syncRemote.startTimeEntry("org1", "m1", "u1", null, null, "work", activeInOtherOrganization.start)
        }
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById(startedInCurrentOrganization.id)?.syncState)
        assertNull(db.timeEntryDao().getById(activeInOtherOrganization.id))
    }

    @Test fun concurrent_workers_post_one_outbox_start_only_once() = runTest {
        val enteredStart = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val startCalls = AtomicInteger(0)
        val server = TimeEntry(
            id = "server-concurrent",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = server.start),
                ),
            ),
        )
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } returns Result.success(null)
        coEvery {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            startCalls.incrementAndGet()
            enteredStart.countDown()
            check(releaseStart.await(2, TimeUnit.SECONDS))
            Result.success(server)
        }

        coroutineScope {
            val first = async(Dispatchers.Default) { buildWorker(remoteDataSource = syncRemote).doWork() }
            assertTrue(enteredStart.await(2, TimeUnit.SECONDS))
            val second = async(Dispatchers.Default) { buildWorker(remoteDataSource = syncRemote).doWork() }
            releaseStart.countDown()

            assertEquals(ListenableWorker.Result.success(), first.await())
            assertEquals(ListenableWorker.Result.success(), second.await())
        }

        assertEquals(1, startCalls.get())
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun fresh_duplicate_create_does_not_adopt_the_identical_source_entry() = runTest {
        val source = TimeEntry(
            id = "server-source",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "meeting",
        )
        val localCopy = source.copy(id = "local-copy")
        db.timeEntryDao().upsert(source.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))
        db.timeEntryDao().upsert(localCopy.toEntity(updatedAt = 2L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.CREATE,
                organizationId = "org1",
                timeEntryId = localCopy.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    CreatePayload(
                        memberId = "m1",
                        userId = source.userId,
                        start = source.start,
                        end = source.end!!,
                        description = source.description!!,
                        projectId = null,
                        taskId = null,
                        billable = false,
                        tagIds = emptyList(),
                    ),
                ),
            ),
        )
        remote.entries = listOf(source)
        remote.startResult = { it.copy(id = "server-copy") }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertEquals(1, remote.created.size)
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById(source.id)?.syncState)
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById("server-copy")?.syncState)
        assertNull(db.timeEntryDao().getById(localCopy.id))
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun retried_duplicate_adopts_only_a_matching_entry_created_after_its_baseline() = runTest {
        val source = TimeEntry(
            id = "server-source",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "meeting",
        )
        val createdWhileResponseWasLost = source.copy(id = "server-copy")
        val localCopy = source.copy(id = "local-copy")
        db.timeEntryDao().upsert(source.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))
        db.timeEntryDao().upsert(localCopy.toEntity(updatedAt = 2L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.CREATE,
                organizationId = "org1",
                timeEntryId = localCopy.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    CreatePayload(
                        memberId = "m1",
                        userId = source.userId,
                        start = source.start,
                        end = source.end!!,
                        description = source.description!!,
                        projectId = null,
                        taskId = null,
                        billable = false,
                        tagIds = emptyList(),
                        recoveryBaselineEntryIds = listOf(source.id),
                    ),
                ),
            ),
        )
        remote.entries = listOf(source, createdWhileResponseWasLost)

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertTrue("Retry should adopt the committed response instead of posting twice", remote.created.isEmpty())
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById(source.id)?.syncState)
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById(createdWhileResponseWasLost.id)?.syncState)
        assertNull(db.timeEntryDao().getById(localCopy.id))
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun successful_drain_stamps_push_timestamp() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", "p1", null, "work", emptyList()),
                ),
            ),
        )
        remote.startResult = { it.copy(id = "server-1") }

        buildWorker().doWork()

        val meta = db.syncMetaDao().get("org1")
        assertEquals(1L, meta?.lastPushAtMs)
        // Push stamping must not invent a pull moment: lastFullSyncAtMs stays at its seed default.
        assertEquals(0L, meta?.lastFullSyncAtMs)
    }

    @Test fun transient_failure_returns_retry_and_keeps_op() = runTest {
        remote.failNextWrite = true
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "server-1",
                createdAtMs = 1L,
                payloadJson = "{}",
            ),
        )
        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(1, db.outboxDao().peekAll().size)
        // No op reached the server, so no push timestamp is written.
        assertNull(db.syncMetaDao().get("org1"))
    }

    @Test fun rejected_op_is_dead_lettered_and_not_reattempted() = runTest {
        remote.writeError = IllegalStateException("rejected") // non-IOException -> FAIL
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "server-1",
                createdAtMs = 1L,
                payloadJson = "{}",
            ),
        )

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        // The op remains (visible for user retry) but is dead-lettered and no longer drained.
        val stored = db.outboxDao().peekAll().single()
        assertTrue(stored.deadLettered)
        assertTrue(db.outboxDao().peekPending().isEmpty())

        // A subsequent run must not touch the server again.
        remote.writeError = null
        buildWorker().doWork()
        assertTrue(remote.deleted.isEmpty())
    }

    @Test fun solidtime_validation_and_domain_errors_are_dead_lettered() = runTest {
        listOf(
            400 to """{"error":true,"key":"overlapping_time_entry","message":"The time entry overlaps."}""",
            422 to """{"message":"The given data was invalid.","errors":{"project_id":["Invalid project."]}}""",
        ).forEachIndexed { index, (code, body) ->
            remote.writeError = httpException(code, body)
            val entryId = "server-$index"
            db.outboxDao().insert(
                OutboxEntity(
                    opType = OutboxOpType.DELETE,
                    organizationId = "org1",
                    timeEntryId = entryId,
                    createdAtMs = index.toLong() + 1,
                    payloadJson = "{}",
                ),
            )

            assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
            assertTrue(db.outboxDao().peekAll().single { it.timeEntryId == entryId }.deadLettered)
        }
    }

    @Test fun timeout_rate_limit_and_server_errors_remain_retryable() = runTest {
        listOf(408 to 1, 429 to 0, 503 to 1).forEachIndexed { index, (code, expectedAttempts) ->
            remote.writeError = httpException(code, """{"message":"temporary"}""")
            val entryId = "server-$index"
            db.outboxDao().insert(
                OutboxEntity(
                    opType = OutboxOpType.DELETE,
                    organizationId = "org1",
                    timeEntryId = entryId,
                    createdAtMs = index.toLong() + 1,
                    payloadJson = "{}",
                ),
            )

            // A rate limit schedules its own follow-up from Retry-After instead of WorkManager's
            // exponential backoff; the other failures retry through WorkManager.
            val expected = if (code == 429) ListenableWorker.Result.success() else ListenableWorker.Result.retry()
            assertEquals(expected, buildWorker().doWork())
            val stored = db.outboxDao().peekAll().single { it.timeEntryId == entryId }
            assertEquals(expectedAttempts, stored.attemptCount)
            assertEquals(false, stored.deadLettered)
            db.outboxDao().delete(stored)
        }
        assertEquals(listOf(SyncWorker.DEFAULT_RATE_LIMIT_WAIT_SECONDS * 1_000L), followUps)
    }

    @Test fun rate_limit_halts_the_run_and_schedules_the_next_one_from_retry_after() = runTest {
        listOf("server-a", "server-b").forEachIndexed { index, id ->
            db.outboxDao().insert(
                OutboxEntity(
                    opType = OutboxOpType.DELETE,
                    organizationId = "org1",
                    timeEntryId = id,
                    createdAtMs = index + 1L,
                    payloadJson = "{}",
                ),
            )
        }
        var deleteAttempts = 0
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.deleteTimeEntry(any(), any()) } coAnswers {
            deleteAttempts += 1
            Result.failure(rateLimitedWithRetryAfter("30"))
        }

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())

        assertEquals("Every further request would be refused too", 1, deleteAttempts)
        assertEquals(listOf(30_000L), followUps)
        assertEquals(listOf(0, 0), db.outboxDao().peekAll().map { it.attemptCount })
    }

    @Test fun rate_limit_wait_is_clamped() = runTest {
        remote.writeError = rateLimitedWithRetryAfter("86400")
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "server-1",
                createdAtMs = 1L,
                payloadJson = "{}",
            ),
        )

        buildWorker().doWork()

        assertEquals(listOf(SyncWorker.MAX_RATE_LIMIT_WAIT_SECONDS * 1_000L), followUps)
    }

    @Test fun expired_session_waits_for_sign_in_without_spending_the_retry_budget() = runTest {
        remote.writeError = httpException(401, """{"message":"Unauthenticated."}""")
        listOf("server-a", "server-b").forEachIndexed { index, id ->
            db.outboxDao().insert(
                OutboxEntity(
                    opType = OutboxOpType.DELETE,
                    organizationId = "org1",
                    timeEntryId = id,
                    createdAtMs = index + 1L,
                    payloadJson = "{}",
                ),
            )
        }

        repeat(SyncWorker.MAX_ATTEMPTS + 1) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }

        val stored = db.outboxDao().peekAll()
        assertEquals(2, stored.size)
        assertTrue(stored.none { it.deadLettered })
        assertTrue(stored.all { it.attemptCount == 0 })
    }

    @Test fun transient_failures_keep_retrying_within_the_retry_window() = runTest {
        remote.failNextWrite = true
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "server-1",
                createdAtMs = 1L,
                attemptCount = SyncWorker.MAX_ATTEMPTS + 3,
                payloadJson = "{}",
            ),
        )
        nowMs = SyncWorker.RETRY_WINDOW_MS - 1

        assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())

        val stored = db.outboxDao().peekAll().single()
        assertFalse("An outage shorter than the retry window must not dead-letter work", stored.deadLettered)
        assertEquals(SyncWorker.MAX_ATTEMPTS + 4, stored.attemptCount)
    }

    private fun rateLimitedWithRetryAfter(seconds: String): HttpException {
        val raw = okhttp3.Response.Builder()
            .code(429)
            .message("Too Many Requests")
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .request(okhttp3.Request.Builder().url("http://localhost/").build())
            .header("Retry-After", seconds)
            .build()
        return HttpException(Response.error<Unit>("""{"message":"Too Many Attempts."}""".toResponseBody(), raw))
    }

    @Test fun repeated_rate_limits_never_dead_letter_the_change() = runTest {
        remote.writeError = httpException(429, """{"message":"Too Many Attempts."}""")
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "server-rate-limited",
                createdAtMs = 1L,
                payloadJson = "{}",
            ),
        )

        repeat(SyncWorker.MAX_ATTEMPTS + 1) {
            assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        }

        val stored = db.outboxDao().peekAll().single()
        assertFalse(stored.deadLettered)
        assertTrue(db.outboxDao().peekPending().contains(stored))
        assertEquals(SyncWorker.MAX_ATTEMPTS + 1, followUps.size)
    }

    @Test fun repeated_rate_limits_during_conflict_preflight_never_dead_letter_the_change() = runTest {
        val local = TimeEntry(
            id = "server-rate-limited-preflight",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "edited locally",
        )
        db.timeEntryDao().upsert(local.toEntity(updatedAt = 1L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = local.organizationId,
                timeEntryId = local.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        userId = local.userId,
                        start = local.start,
                        end = local.end,
                        description = local.description,
                        projectId = null,
                        taskId = null,
                        billable = false,
                        tagIds = emptyList(),
                    ),
                ),
                baseSnapshotJson = json.encodeToString(
                    ConflictSnapshot.of(
                        start = local.start,
                        end = local.end,
                        description = "before",
                        projectId = null,
                        taskId = null,
                        billable = false,
                        tagIds = emptyList(),
                    ),
                ),
            ),
        )
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        remote.timeEntriesQueryValidator = {
            httpException(429, """{"message":"Too Many Attempts."}""")
        }

        repeat(SyncWorker.MAX_ATTEMPTS + 1) {
            assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        }
        assertEquals(SyncWorker.MAX_ATTEMPTS + 1, followUps.size)

        val stored = db.outboxDao().peekAll().single()
        assertFalse(stored.deadLettered)
        assertTrue(db.outboxDao().peekPending().contains(stored))
    }

    private fun httpException(code: Int, body: String): HttpException = HttpException(
        Response.error<Unit>(code, body.toResponseBody()),
    )

    @Test fun transient_failures_are_dead_lettered_after_attempt_cap() = runTest {
        remote.failNextWrite = true // IOException -> RETRY
        remote.active = TimeEntry(id = "server-1", userId = "u1", organizationId = "org1", start = "2026-07-07T08:00:00Z")
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = "server-1",
                createdAtMs = 1L,
                attemptCount = SyncWorker.MAX_ATTEMPTS - 1,
                payloadJson = json.encodeToString(StopPayload("u1", "2026-07-07T08:00:00Z")),
            ),
        )
        // The attempt cap applies only once the change has been retrying for the whole window.
        nowMs = 1L + SyncWorker.RETRY_WINDOW_MS

        val result = buildWorker().doWork()
        // Cap reached: dead-lettered instead of endless retry, worker completes successfully.
        assertEquals(ListenableWorker.Result.success(), result)
        val stored = db.outboxDao().peekAll().single()
        assertTrue(stored.deadLettered)
        assertTrue(db.outboxDao().peekPending().isEmpty())
    }

    @Test fun failed_create_cascades_dead_letter_to_dependent_ops() = runTest {
        remote.writeError = IllegalStateException("rejected")
        // START creates the entry; STOP depends on the not-yet-rekeyed local id.
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList()),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 2L,
                payloadJson = json.encodeToString(StopPayload("u1", "s")),
            ),
        )

        buildWorker().doWork()
        // Both the failed create and its dependent are dead-lettered; none re-attempted.
        assertTrue(db.outboxDao().peekPending().isEmpty())
        assertTrue(db.outboxDao().peekAll().all { it.deadLettered })
        assertEquals(2, db.outboxDao().peekAll().size)
    }

    @Test fun start_retry_adopts_existing_active_entry_without_duplicate() = runTest {
        // A prior attempt already created the entry on the server (attemptCount > 0).
        remote.active = TimeEntry(
            id = "server-9",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                attemptCount = 1,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = "2026-07-07T08:00:00Z"),
                ),
            ),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        // No duplicate start POST; op cleared and reconciled to the server entry.
        assertTrue(remote.started.isEmpty())
        assertTrue(db.outboxDao().peekAll().isEmpty())
        assertNull(db.timeEntryDao().getById("local-1"))
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById("server-9")?.syncState)
    }

    @Test fun stop_success_persists_authoritative_server_entry_as_synced() = runTest {
        val local = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
        )
        db.timeEntryDao().upsert(local.toEntity(updatedAt = 1L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(StopPayload("u1", local.start)),
            ),
        )
        remote.active = local.copy(end = null)
        remote.stopResult = { local.copy(duration = 3600) }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        val stored = db.timeEntryDao().getById(local.id)
        assertEquals(SyncState.SYNCED, stored?.syncState)
        assertEquals(3600, stored?.duration)
    }

    @Test fun stop_is_not_blocked_by_history_conflict_preflight() = runTest {
        val serverBase = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-08-07T12:00:00Z",
            end = null,
        )
        val stopped = serverBase.copy(end = "2026-08-08T12:00:00Z")
        db.timeEntryDao().upsert(stopped.toEntity(updatedAt = 1L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = serverBase.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(StopPayload("u1", serverBase.start, stopped.end!!)),
                baseSnapshotJson = json.encodeToString(
                    ConflictSnapshot.of(
                        serverBase.start,
                        serverBase.end,
                        serverBase.description,
                        serverBase.projectId,
                        serverBase.taskId,
                        serverBase.billable,
                        emptyList(),
                    ),
                ),
            ),
        )
        remote.timeEntriesQueryValidator = { java.io.IOException("history endpoint unavailable") }
        remote.active = serverBase
        remote.stopResult = { stopped }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertTrue(db.outboxDao().peekAll().isEmpty())
        assertEquals(stopped.end, db.timeEntryDao().getById(serverBase.id)?.end)
        assertNull(remote.lastTimeEntriesQuery)
    }

    @Test fun stop_reaches_server_without_discarding_existing_metadata_conflict() = runTest {
        val localConflict = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-08-07T12:00:00Z",
            end = "2026-08-08T12:00:00Z",
            description = "mine",
        )
        db.timeEntryDao().upsert(
            localConflict.toEntity(updatedAt = 1L, syncState = SyncState.CONFLICT).copy(
                conflictServerJson = json.encodeToString(localConflict.copy(description = "theirs", end = null)),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = localConflict.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(StopPayload("u1", localConflict.start, localConflict.end!!)),
            ),
        )
        remote.active = localConflict.copy(description = "theirs", end = null)
        remote.stopResult = {
            localConflict.copy(description = "theirs", end = localConflict.end, duration = 86_400)
        }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        val stored = db.timeEntryDao().getById(localConflict.id)
        assertEquals(SyncState.CONFLICT, stored?.syncState)
        assertEquals("mine", stored?.description)
        val serverCopy = json.decodeFromString<TimeEntry>(stored!!.conflictServerJson!!)
        assertEquals("theirs", serverCopy.description)
        assertEquals(localConflict.end, serverCopy.end)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun rejected_update_then_successful_stop_preserves_metadata_through_refresh() = runTest {
        val serverActive = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-08-24T08:00:00Z",
            end = null,
            description = null,
        )
        val localStopped = serverActive.copy(
            end = "2026-08-24T09:00:00Z",
            duration = 3_600,
            description = "prep",
            projectId = "project-1",
            taskId = "task-1",
        )
        db.timeEntryDao().upsert(localStopped.toEntity(updatedAt = 2L, syncState = SyncState.PENDING))
        val activeBase = json.encodeToString(
            ConflictSnapshot.of(
                serverActive.start,
                serverActive.end,
                serverActive.description,
                serverActive.projectId,
                serverActive.taskId,
                serverActive.billable,
                emptyList(),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = serverActive.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        "u1",
                        serverActive.start,
                        null,
                        localStopped.description,
                        localStopped.projectId,
                        localStopped.taskId,
                        false,
                        emptyList(),
                    ),
                ),
                baseSnapshotJson = activeBase,
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = serverActive.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    StopPayload("u1", serverActive.start, localStopped.end!!),
                ),
                baseSnapshotJson = activeBase,
            ),
        )
        remote.entries = listOf(serverActive)
        remote.active = serverActive
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        remote.updateError = IllegalStateException("metadata rejected")
        remote.stopResult = { request -> serverActive.copy(end = request.end, duration = 3_600) }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        val failedUpdate = db.outboxDao().peekAll().single()
        assertEquals(OutboxOpType.UPDATE, failedUpdate.opType)
        assertTrue(failedUpdate.deadLettered)
        val retryPayload = json.decodeFromString<UpdatePayload>(failedUpdate.payloadJson)
        assertEquals(localStopped.end, retryPayload.end)
        val afterStop = db.timeEntryDao().getById(serverActive.id)
        assertEquals(SyncState.PENDING, afterStop?.syncState)
        assertEquals("prep", afterStop?.description)
        assertEquals("project-1", afterStop?.projectId)
        assertEquals("task-1", afterStop?.taskId)

        remote.entries = listOf(serverActive.copy(end = localStopped.end, duration = 3_600))
        val repository = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            remote,
            clock,
            json,
            db,
        )
        assertTrue(repository.refreshAll("org1", "m1").isSuccess)

        val refreshed = db.timeEntryDao().getById(serverActive.id)
        assertEquals(SyncState.PENDING, refreshed?.syncState)
        assertEquals("prep", refreshed?.description)
        assertEquals("project-1", refreshed?.projectId)
        assertEquals("task-1", refreshed?.taskId)
        assertEquals(localStopped.end, refreshed?.end)
        assertTrue(db.outboxDao().peekAll().single().deadLettered)
    }

    @Test fun update_conflict_preserves_mine_and_does_not_write_server() = runTest {
        val base = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "before",
        )
        val server = base.copy(description = "web edit")
        remote.entries = listOf(server)
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        val local = base.copy(description = "mine")
        db.timeEntryDao().upsert(local.toEntity(2L, SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        "u1",
                        local.start,
                        local.end,
                        local.description,
                        local.projectId,
                        local.taskId,
                        local.billable,
                        emptyList(),
                    ),
                ),
                baseSnapshotJson = json.encodeToString(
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

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(SyncState.CONFLICT, db.timeEntryDao().getById(local.id)?.syncState)
        assertEquals("mine", db.timeEntryDao().getById(local.id)?.description)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun update_pushes_when_server_still_matches_base() = runTest {
        val base = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "before",
        )
        remote.entries = listOf(base)
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        remote.updateResult = { it.copy(description = "server ack") }
        val local = base.copy(description = "mine")
        db.timeEntryDao().upsert(local.toEntity(2L, SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        "u1",
                        local.start,
                        local.end,
                        local.description,
                        local.projectId,
                        local.taskId,
                        local.billable,
                        emptyList(),
                    ),
                ),
                baseSnapshotJson = json.encodeToString(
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

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById(local.id)?.syncState)
        assertEquals("server ack", db.timeEntryDao().getById(local.id)?.description)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun conflict_preflight_uses_solidtime_compatible_whole_second_timestamps() = runTest {
        nowMs = java.time.Instant.parse("2026-08-08T10:00:00Z").toEpochMilli() + 123L
        val base = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-01T08:00:00Z",
            end = "2026-07-01T09:00:00Z",
            description = "before",
        )
        remote.entries = listOf(base)
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        remote.timeEntriesQueryValidator = { query ->
            val wholeSecondUtc = Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z")
            if (query.start?.matches(wholeSecondUtc) == true && query.end?.matches(wholeSecondUtc) == true) {
                null
            } else {
                IllegalArgumentException("Solidtime rejects fractional-second time-entry filters")
            }
        }
        val local = base.copy(description = "mine")
        db.timeEntryDao().upsert(local.toEntity(2L, SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        "u1",
                        local.start,
                        local.end,
                        local.description,
                        local.projectId,
                        local.taskId,
                        local.billable,
                        emptyList(),
                    ),
                ),
                baseSnapshotJson = json.encodeToString(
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

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertTrue(db.outboxDao().peekAll().isEmpty())
        assertEquals("mine", db.timeEntryDao().getById(local.id)?.description)
    }

    @Test fun absent_server_entry_becomes_deleted_conflict() = runTest {
        val local = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "mine",
        )
        remote.entries = emptyList()
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        db.timeEntryDao().upsert(local.toEntity(2L, SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 2L,
                payloadJson = "{}",
                baseSnapshotJson = json.encodeToString(
                    ConflictSnapshot.of(
                        local.start,
                        local.end,
                        local.description,
                        local.projectId,
                        local.taskId,
                        local.billable,
                        emptyList(),
                    ),
                ),
            ),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(SyncState.CONFLICT, db.timeEntryDao().getById(local.id)?.syncState)
        assertEquals(ConflictSnapshot.DELETED_MARKER, db.timeEntryDao().getById(local.id)?.conflictServerJson)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    // SV-017: an offline START must transmit the timestamp captured when the user actually
    // pressed start, not a value recomputed at sync time (which would be whenever connectivity
    // happened to return).
    @Test fun offline_start_sends_captured_start_time_not_sync_time() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = "2020-01-01T09:00:00Z"),
                ),
            ),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertEquals("2020-01-01T09:00:00Z", remote.lastStartTime)
    }

    // SV-017: an offline STOP must transmit the capture-time end timestamp, not a sync-time value.
    @Test fun offline_stop_sends_captured_end_time_not_sync_time() = runTest {
        val local = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2020-01-01T09:00:00Z",
            end = "2020-01-01T10:00:00Z",
        )
        db.timeEntryDao().upsert(local.toEntity(updatedAt = 1L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StopPayload("u1", local.start, end = "2020-01-01T10:00:00Z"),
                ),
            ),
        )
        remote.active = local.copy(end = null)

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertEquals("2020-01-01T10:00:00Z", remote.lastEndTime)
    }

    // SV-018: a START and its dependent STOP for the same local- id, drained in the same run, must
    // have the STOP rekeyed to the server id the START reconciled to - not 404 (or dead-letter) on
    // the retired local- id. Mirrors failed_create_cascades_dead_letter_to_dependent_ops but for the
    // success path: both ops must clear from the outbox and the STOP must actually reach the server.
    @Test fun start_then_stop_in_one_drain_rekeys_stop_to_server_id() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = "2020-01-01T09:00:00Z"),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    StopPayload("u1", "2020-01-01T09:00:00Z", end = "2020-01-01T10:00:00Z"),
                ),
            ),
        )
        remote.startResult = { it.copy(id = "server-42") }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        // Both ops drained cleanly - no dead-letter cascade like the failure-path test asserts.
        assertTrue(db.outboxDao().peekAll().isEmpty())
        // The STOP actually reached the server (for the rekeyed id), proving it did not 404 on the
        // retired local- id.
        assertEquals("2020-01-01T10:00:00Z", remote.lastEndTime)
        assertNull(db.timeEntryDao().getById("local-1"))
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById("server-42")?.syncState)
    }

    // A common offline multi-action experience can enqueue START -> STOP -> UPDATE before the
    // worker gets a network window. The final UPDATE must survive the intermediate synced writes
    // produced while START and STOP are reconciled in this same drain.
    @Test fun start_stop_update_in_one_drain_rekeys_every_op_and_keeps_the_latest_metadata() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "initial", emptyList(), start = "2020-01-01T09:00:00Z"),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    StopPayload("u1", "2020-01-01T09:00:00Z", end = "2020-01-01T10:00:00Z"),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 3L,
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        userId = "u1",
                        start = "2020-01-01T09:00:00Z",
                        end = "2020-01-01T10:00:00Z",
                        description = "latest metadata",
                        projectId = "project-2",
                        taskId = "task-2",
                        billable = true,
                        tagIds = listOf("tag-2"),
                    ),
                ),
            ),
        )
        remote.startResult = { it.copy(id = "server-42") }
        // Make reconciliation timestamps newer than every queued op. Same-drain writes are not
        // evidence that the later queued UPDATE was superseded.
        nowMs = 100L

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertTrue(db.outboxDao().peekAll().isEmpty())
        assertNull(db.timeEntryDao().getById("local-1"))
        val stored = requireNotNull(db.timeEntryDao().getById("server-42"))
        assertEquals("latest metadata", stored.description)
        assertEquals("project-2", stored.projectId)
        assertEquals("task-2", stored.taskId)
        assertTrue(stored.billable)
        assertEquals(listOf("tag-2"), db.timeEntryDao().tagIdsFor(stored.id))
        assertEquals(SyncState.SYNCED, stored.syncState)
    }

    // Editing a running timer and then stopping it is another common offline ordering. STOP only
    // narrows the end timestamp, so it must not make the earlier metadata UPDATE redundant.
    @Test fun start_update_stop_in_one_drain_applies_metadata_before_the_narrow_stop() = runTest {
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "initial", emptyList(), start = "2020-01-01T09:00:00Z"),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    UpdatePayload(
                        userId = "u1",
                        start = "2020-01-01T09:00:00Z",
                        end = null,
                        description = "edited while running",
                        projectId = "project-2",
                        taskId = "task-2",
                        billable = true,
                        tagIds = listOf("tag-2"),
                    ),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 3L,
                payloadJson = json.encodeToString(
                    StopPayload("u1", "2020-01-01T09:00:00Z", end = "2020-01-01T10:00:00Z"),
                ),
            ),
        )
        remote.startResult = { it.copy(id = "server-42") }
        var updateCalls = 0
        remote.updateResult = {
            updateCalls += 1
            it
        }
        remote.stopResult = {
            it.copy(
                description = "edited while running",
                projectId = "project-2",
                taskId = "task-2",
                billable = true,
            )
        }
        nowMs = 100L

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(1, updateCalls)
        assertTrue(db.outboxDao().peekAll().isEmpty())
        val stored = requireNotNull(db.timeEntryDao().getById("server-42"))
        assertEquals("edited while running", stored.description)
        assertEquals("2020-01-01T10:00:00Z", stored.end)
        assertEquals(SyncState.SYNCED, stored.syncState)
    }

    @Test fun transient_start_failure_defers_its_stop_and_update_but_not_independent_work() = runTest {
        val local = TimeEntry(
            id = "local-1",
            userId = "u1",
            organizationId = "org1",
            start = "2020-01-01T09:00:00Z",
            end = "2020-01-01T10:00:00Z",
            description = "edited offline",
        )
        db.timeEntryDao().upsert(local.toEntity(updatedAt = 4L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "initial", emptyList(), start = local.start),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(StopPayload("u1", local.start, end = checkNotNull(local.end))),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 3L,
                payloadJson = json.encodeToString(
                    UpdatePayload("u1", local.start, local.end, local.description.orEmpty(), null, null, true, emptyList()),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "independent-server-entry",
                createdAtMs = 4L,
                payloadJson = "{}",
            ),
        )
        val server = local.copy(id = "server-42", end = null, description = "initial")
        val syncRemote = mockk<RemoteDataSource>()
        // Idle for both START attempts; the second START's timer is running when STOP checks.
        coEvery { syncRemote.getActiveTimeEntry() } returnsMany listOf(
            Result.success(null),
            Result.success(null),
            Result.success(server),
        )
        coEvery {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        } returnsMany listOf(Result.failure(java.io.IOException("offline")), Result.success(server))
        coEvery { syncRemote.stopTimeEntry(any(), any(), any(), any(), any()) } returns Result.success(
            server.copy(end = local.end),
        )
        coEvery { syncRemote.updateTimeEntry(any(), any(), any()) } coAnswers {
            Result.success(secondArg())
        }
        coEvery { syncRemote.deleteTimeEntry(any(), any()) } returns Result.success(Unit)

        assertEquals(ListenableWorker.Result.retry(), buildWorker(remoteDataSource = syncRemote).doWork())

        val deferred = db.outboxDao().peekAll()
        assertEquals(listOf(OutboxOpType.START, OutboxOpType.STOP, OutboxOpType.UPDATE), deferred.map { it.opType })
        assertEquals(listOf(1, 0, 0), deferred.map { it.attemptCount })
        coVerify(exactly = 0) { syncRemote.stopTimeEntry(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { syncRemote.updateTimeEntry(any(), any(), any()) }
        coVerify(exactly = 1) { syncRemote.deleteTimeEntry("org1", "independent-server-entry") }

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())

        assertTrue(db.outboxDao().peekAll().isEmpty())
        coVerify(exactly = 2) { syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { syncRemote.stopTimeEntry(any(), "server-42", any(), any(), any()) }
        coVerify(exactly = 1) { syncRemote.updateTimeEntry("org1", match { it.id == "server-42" }, any()) }
        val stored = requireNotNull(db.timeEntryDao().getById("server-42"))
        assertEquals("edited offline", stored.description)
        assertTrue(stored.billable)
        assertEquals(SyncState.SYNCED, stored.syncState)
    }

    @Test fun rate_limited_start_preserves_its_retry_budget_and_defers_the_dependent_stop() = runTest {
        val start = "2020-01-01T09:00:00Z"
        val end = "2020-01-01T10:00:00Z"
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-rate-limited",
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = start),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = "local-rate-limited",
                createdAtMs = 2L,
                payloadJson = json.encodeToString(StopPayload("u1", start, end)),
            ),
        )
        val server = TimeEntry(
            id = "server-rate-limited",
            userId = "u1",
            organizationId = "org1",
            start = start,
            end = null,
        )
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } returnsMany listOf(
            Result.success(null),
            Result.success(null),
            Result.success(server),
        )
        coEvery {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        } returnsMany listOf(
            Result.failure(httpException(429, "rate limited")),
            Result.success(server),
        )
        coEvery { syncRemote.stopTimeEntry(any(), any(), any(), any(), any()) } returns Result.success(server.copy(end = end))

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())

        val deferred = db.outboxDao().peekAll()
        assertEquals(listOf(OutboxOpType.START, OutboxOpType.STOP), deferred.map { it.opType })
        assertEquals(listOf(0, 0), deferred.map { it.attemptCount })
        assertTrue(RateLimitMarker.matches(deferred.first().lastError))
        coVerify(exactly = 0) { syncRemote.stopTimeEntry(any(), any(), any(), any(), any()) }
        assertEquals(1, followUps.size)

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())

        assertTrue(db.outboxDao().peekAll().isEmpty())
        coVerify(exactly = 1) { syncRemote.stopTimeEntry(any(), "server-rate-limited", any(), any(), end) }
        assertEquals(end, db.timeEntryDao().getById(server.id)?.end)
    }

    @Test fun exhausted_start_retry_budget_dead_letters_its_chain_without_blocking_other_entries() = runTest {
        val start = "2020-01-01T09:00:00Z"
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-exhausted",
                createdAtMs = 1L,
                attemptCount = SyncWorker.MAX_ATTEMPTS - 1,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = start),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = "local-exhausted",
                createdAtMs = 2L,
                payloadJson = json.encodeToString(StopPayload("u1", start, "2020-01-01T10:00:00Z")),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = "local-exhausted",
                createdAtMs = 3L,
                payloadJson = json.encodeToString(
                    UpdatePayload("u1", start, null, "latest", null, null, false, emptyList()),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "independent-server-entry",
                createdAtMs = 4L,
                payloadJson = "{}",
            ),
        )
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } returns Result.success(null)
        coEvery {
            syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any())
        } returns Result.failure(java.io.IOException("still offline"))
        coEvery { syncRemote.deleteTimeEntry(any(), any()) } returns Result.success(Unit)
        nowMs = 1L + SyncWorker.RETRY_WINDOW_MS

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())

        val failedChain = db.outboxDao().peekAll()
        assertEquals(3, failedChain.size)
        assertTrue(failedChain.all { it.timeEntryId == "local-exhausted" && it.deadLettered })
        coVerify(exactly = 0) { syncRemote.stopTimeEntry(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { syncRemote.updateTimeEntry(any(), any(), any()) }
        coVerify(exactly = 1) { syncRemote.deleteTimeEntry("org1", "independent-server-entry") }
    }

    @Test fun adopted_start_merges_when_the_server_row_was_already_pulled_into_room() = runTest {
        val local = TimeEntry(
            id = "local-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "local optimistic timer",
        )
        val server = local.copy(id = "server-9", description = "server timer")
        db.timeEntryDao().upsert(local.toEntity(updatedAt = 2L, syncState = SyncState.PENDING))
        db.timeEntryDao().upsert(server.toEntity(updatedAt = 3L, syncState = SyncState.SYNCED))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = local.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, local.description.orEmpty(), emptyList(), start = local.start),
                ),
            ),
        )
        remote.active = server

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertTrue("The adopted operation must not be dead-lettered by a primary-key collision", db.outboxDao().peekAll().isEmpty())
        assertNull(db.timeEntryDao().getById(local.id))
        val stored = requireNotNull(db.timeEntryDao().getById(server.id))
        assertEquals(server.description, stored.description)
        assertEquals(SyncState.SYNCED, stored.syncState)
        assertTrue("Adopting an already-known active entry must not POST a duplicate", remote.started.isEmpty())
    }

    @Test fun server_pull_then_start_sync_rekeys_the_optimistic_room_row_without_a_duplicate() = runTest {
        val repository = TimeEntryRepository(
            db.timeEntryDao(),
            db.catalogDao(),
            db.outboxDao(),
            db.syncMetaDao(),
            remote,
            clock,
            json,
            db,
        )
        val local = repository.startEntry(
            organizationId = "org1",
            memberId = "m1",
            userId = "u1",
            projectId = null,
            taskId = null,
            description = "started in the app",
            tagIds = emptyList(),
        )
        val server = local.copy(id = "server-active", description = "started elsewhere", end = null)
        remote.entries = listOf(server)
        remote.active = server

        assertTrue(repository.refreshAll("org1", "m1").isSuccess)
        assertEquals(
            setOf(local.id, server.id),
            db.timeEntryDao().observeEntries("org1").first().map { it.id }.toSet(),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        val roomRows = db.timeEntryDao().observeEntries("org1").first()
        assertEquals(listOf(server.id), roomRows.map { it.id })
        assertEquals(SyncState.SYNCED, roomRows.single().syncState)
        assertTrue("The worker should adopt the pulled server timer", remote.started.isEmpty())
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    // SV-025: a parked (dead-lettered) UPDATE must never be replayed over a newer edit. The newer
    // full-content UPDATE retires it when it applies, so a later "Retry all" has nothing stale to
    // revive (this replaced the updatedAt heuristic that also dropped legitimate queued edits).
    @Test fun applied_update_retires_older_parked_writes_so_retry_cannot_revert_it() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T09:00:00Z",
            description = "newer",
        )
        db.timeEntryDao().upsert(entry.toEntity(updatedAt = 3L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = entry.id,
                createdAtMs = 1L,
                deadLettered = true,
                payloadJson = json.encodeToString(
                    UpdatePayload("u1", entry.start, entry.end, "stale", null, null, true, emptyList()),
                ),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = entry.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    UpdatePayload("u1", entry.start, entry.end, "newer", null, null, false, emptyList()),
                ),
            ),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertTrue("The parked stale UPDATE is obsolete once the newer one applied", db.outboxDao().peekAll().isEmpty())
        assertFalse(repository().prepareRetryAll("org1"))
        assertEquals(listOf("newer"), remote.updated.map { it.description })
        val stored = db.timeEntryDao().getById(entry.id)
        assertEquals("newer", stored?.description)
        assertEquals(SyncState.SYNCED, stored?.syncState)
    }

    @Test fun start_success_keeps_a_queued_edit_visible_and_a_later_retry_still_applies_it() = runTest {
        val repository = repository()
        val local = repository.startEntry("org1", "m1", "u1", null, null, "initial", emptyList())
        repository.updateEntry(local.copy(description = "edited offline"), emptyList())
        val syncRemote = mockk<RemoteDataSource>()
        val server = local.copy(id = "server-1", description = "initial")
        coEvery { syncRemote.getActiveTimeEntry() } returns Result.success(null)
        coEvery { syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(server)
        coEvery { syncRemote.updateTimeEntry(any(), any(), any()) } returnsMany listOf(
            Result.failure(IOException("dropped")),
            Result.success(server.copy(description = "edited offline")),
        )
        nowMs = 100L

        assertEquals(ListenableWorker.Result.retry(), buildWorker(remoteDataSource = syncRemote).doWork())

        val afterStart = requireNotNull(db.timeEntryDao().getById(server.id))
        assertEquals("The queued edit must stay visible while it waits", "edited offline", afterStart.description)
        assertEquals(SyncState.PENDING, afterStart.syncState)
        assertEquals(listOf(OutboxOpType.UPDATE), db.outboxDao().peekAll().map { it.opType })

        nowMs = 200L
        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())

        coVerify(exactly = 2) { syncRemote.updateTimeEntry("org1", match { it.description == "edited offline" }, any()) }
        val synced = requireNotNull(db.timeEntryDao().getById(server.id))
        assertEquals("edited offline", synced.description)
        assertEquals(SyncState.SYNCED, synced.syncState)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun worker_commits_and_sends_a_delete_whose_undo_window_was_lost() = runTest {
        val entry =
            TimeEntry(id = "server-1", userId = "u1", organizationId = "org1", start = "2026-07-07T08:00:00Z", end = "2026-07-07T09:00:00Z")
        db.timeEntryDao().upsert(entry.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))
        repository().softDeleteLocal(entry)
        remote.entries = listOf(entry)
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        nowMs = 1L + dev.tricked.solidverdant.data.repository.SoftDeleteCommitter.ORPHANED_SOFT_DELETE_AGE_MS + 1

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(listOf(entry.id), remote.deleted)
        assertNull(db.timeEntryDao().getById(entry.id))
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun start_sends_the_tags_and_billable_flag_chosen_on_start() = runTest {
        repository().startEntry("org1", "m1", "u1", null, null, "tagged", listOf("tag-1"), billable = true)

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(listOf("tag-1"), remote.lastStartTagIds)
        assertEquals(true, remote.lastStartBillable)
        assertEquals(listOf("tag-1"), db.timeEntryDao().tagIdsFor("server-1"))
    }

    @Test fun start_does_not_adopt_an_unrelated_running_timer() = runTest {
        val repository = repository()
        val local = repository.startEntry("org1", "m1", "u1", null, null, "offline timer", emptyList())
        remote.active = TimeEntry(
            id = "web-timer",
            userId = "u1",
            organizationId = "org1",
            start = "2020-01-01T09:30:00Z",
            description = "started on the web",
        )
        remote.startResult = { it.copy(id = "server-own") }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals("A queued START must POST instead of taking over another timer", 1, remote.started.size)
        assertEquals(local.start, remote.lastStartTime)
        assertNull(db.timeEntryDao().getById("web-timer"))
        assertEquals("offline timer", db.timeEntryDao().getById("server-own")?.description)
    }

    @Test fun stop_for_an_entry_already_stopped_elsewhere_keeps_the_server_end() = runTest {
        val staleRunning = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
        )
        db.timeEntryDao().upsert(staleRunning.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))
        repository().stopEntry(staleRunning, "u1")
        // The timer was stopped on the web long ago; the account has no running timer now.
        remote.active = null
        val webStopped = staleRunning.copy(end = "2026-07-07T08:30:00Z", duration = 1_800)
        remote.entries = listOf(webStopped)

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertTrue("The stale stop must not overwrite the real end", remote.stopped.isEmpty())
        assertTrue(db.outboxDao().peekAll().isEmpty())
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById(staleRunning.id)?.syncState)

        nowMs += 10
        assertTrue(repository().refreshAll("org1", "m1").isSuccess)
        assertEquals(webStopped.end, db.timeEntryDao().getById(staleRunning.id)?.end)
    }

    @Test fun conflict_capture_keeps_a_queued_stop_so_the_server_timer_still_ends() = runTest {
        val serverRunning = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "before",
        )
        val repository = repository()
        db.timeEntryDao().upsert(serverRunning.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))
        repository.stopEntryWithEdits(serverRunning, "u1", serverRunning.copy(description = "mine"), emptyList())
        remote.entries = listOf(serverRunning.copy(description = "web edit"))
        remote.active = serverRunning.copy(description = "web edit")
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(SyncState.CONFLICT, db.timeEntryDao().getById(serverRunning.id)?.syncState)
        assertEquals("The STOP must survive the metadata conflict", listOf(serverRunning.id), remote.stopped)
        assertTrue(remote.updated.isEmpty())
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    @Test fun transient_stop_failure_holds_back_the_later_edit_so_the_corrected_end_wins() = runTest {
        val entry = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = "2026-07-07T10:00:00Z",
        )
        db.timeEntryDao().upsert(entry.toEntity(updatedAt = 1L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.STOP,
                organizationId = "org1",
                timeEntryId = entry.id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(StopPayload("u1", entry.start, "2026-07-07T10:00:00Z")),
            ),
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = entry.id,
                createdAtMs = 2L,
                payloadJson = json.encodeToString(
                    UpdatePayload("u1", entry.start, "2026-07-07T09:15:00Z", "corrected", null, null, false, emptyList()),
                ),
            ),
        )
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } returns Result.success(entry.copy(end = null))
        coEvery { syncRemote.stopTimeEntry(any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(IOException("flaky")),
            Result.success(entry),
        )
        coEvery { syncRemote.updateTimeEntry(any(), any(), any()) } coAnswers { Result.success(secondArg()) }

        assertEquals(ListenableWorker.Result.retry(), buildWorker(remoteDataSource = syncRemote).doWork())
        coVerify(exactly = 0) { syncRemote.updateTimeEntry(any(), any(), any()) }

        assertEquals(ListenableWorker.Result.success(), buildWorker(remoteDataSource = syncRemote).doWork())

        io.mockk.coVerifyOrder {
            syncRemote.stopTimeEntry(any(), entry.id, any(), any(), any())
            syncRemote.updateTimeEntry(any(), match { it.end == "2026-07-07T09:15:00Z" }, any())
        }
        assertEquals("2026-07-07T09:15:00Z", db.timeEntryDao().getById(entry.id)?.end)
    }

    @Test fun deferred_stop_holds_back_a_later_start_of_another_entry() = runTest {
        val running = TimeEntry(id = "server-1", userId = "u1", organizationId = "org1", start = "2026-07-07T08:00:00Z")
        db.timeEntryDao().upsert(running.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))
        val repository = repository()
        repository.stopEntry(running, "u1")
        repository.startEntry("org1", "m1", "u1", null, null, "next", emptyList())
        val syncRemote = mockk<RemoteDataSource>()
        coEvery { syncRemote.getActiveTimeEntry() } returns Result.success(running)
        coEvery { syncRemote.stopTimeEntry(any(), any(), any(), any(), any()) } returns Result.failure(IOException("flaky"))

        assertEquals(ListenableWorker.Result.retry(), buildWorker(remoteDataSource = syncRemote).doWork())

        coVerify(exactly = 0) { syncRemote.startTimeEntry(any(), any(), any(), any(), any(), any(), any()) }
        assertEquals(listOf(OutboxOpType.STOP, OutboxOpType.START), db.outboxDao().peekAll().map { it.opType })
        assertEquals(listOf(1, 0), db.outboxDao().peekAll().map { it.attemptCount })
    }

    @Test fun own_stop_does_not_turn_a_retried_edit_into_a_false_conflict() = runTest {
        val serverRunning = TimeEntry(
            id = "server-1",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
            description = "before",
        )
        val repository = repository()
        db.timeEntryDao().upsert(serverRunning.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))
        repository.stopEntry(serverRunning, "u1")
        val stopped = requireNotNull(db.timeEntryDao().getById(serverRunning.id))
        repository.updateEntry(stopped.toModel(emptyList()).copy(description = "after stop"), emptyList())
        remote.entries = listOf(serverRunning)
        remote.active = serverRunning
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        remote.stopResult = { it.copy(description = "before") }
        remote.updateError = IOException("dropped")

        assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        assertEquals(listOf(serverRunning.id), remote.stopped)

        // The server now holds our own stop; the retried UPDATE must still apply.
        remote.entries = listOf(serverRunning.copy(end = stopped.end))
        remote.updateError = null
        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        val stored = requireNotNull(db.timeEntryDao().getById(serverRunning.id))
        assertEquals(SyncState.SYNCED, stored.syncState)
        assertEquals("after stop", stored.description)
        assertTrue(db.outboxDao().peekAll().isEmpty())
    }

    // SV-023: START duplicate-adoption runs unconditionally, not only when a prior attempt already
    // bumped attemptCount. A brand-new (attemptCount = 0) START op must still adopt a matching
    // already-active server entry instead of re-POSTing a duplicate start.
    @Test fun fresh_start_adopts_existing_active_entry_unconditionally() = runTest {
        remote.active = TimeEntry(
            id = "server-9",
            userId = "u1",
            organizationId = "org1",
            start = "2026-07-07T08:00:00Z",
            end = null,
        )
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.START,
                organizationId = "org1",
                timeEntryId = "local-1",
                createdAtMs = 1L,
                attemptCount = 0, // first attempt, not a retry - adoption must still run
                payloadJson = json.encodeToString(
                    StartPayload("m1", "u1", null, null, "work", emptyList(), start = "2026-07-07T08:00:00Z"),
                ),
            ),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        // No duplicate start POST; op cleared and reconciled to the already-active server entry.
        assertTrue(remote.started.isEmpty())
        assertTrue(db.outboxDao().peekAll().isEmpty())
        assertNull(db.timeEntryDao().getById("local-1"))
        assertEquals(SyncState.SYNCED, db.timeEntryDao().getById("server-9")?.syncState)
    }

    private fun repository() = TimeEntryRepository(
        db.timeEntryDao(),
        db.catalogDao(),
        db.outboxDao(),
        db.syncMetaDao(),
        remote,
        clock,
        json,
        db,
    )

    @Test fun open_editor_follows_adopted_timer_even_when_another_entry_matches_the_original_start() = runTest {
        val repository = repository()
        val local = repository.startEntry("org1", "m1", "u1", null, null, "work", emptyList())
        remote.active = local.copy(id = "adopted")
        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        val other = local.copy(id = "other", end = java.time.Instant.parse(local.start).plusSeconds(60).toString())
        db.timeEntryDao().upsert(other.toEntity(updatedAt = 1L, syncState = SyncState.SYNCED))

        val adjusted = "2026-12-11T19:14:00Z"
        assertEquals("adopted", repository.updateEntry(local.copy(start = adjusted), emptyList()).id)

        assertEquals("adopted", db.outboxDao().peekPending().single().timeEntryId)
        assertEquals(adjusted, db.timeEntryDao().getById("adopted")?.start)
        assertEquals(local.start, db.timeEntryDao().getById("other")?.start)
        assertTrue(repository.hasPendingActiveWrite("org1"))
        db.outboxDao().deadLetterByEntryId("adopted", "rejected")
        assertFalse(repository.hasPendingActiveWrite("org1"))
    }

    @Test fun start_reply_keeps_a_soft_delete_that_landed_while_the_start_was_in_flight() = runTest {
        val repository = repository()
        val local = repository.startEntry("org1", "m1", "u1", null, null, "work", emptyList())
        repository.softDeleteLocal(local)
        remote.startResult = { it.copy(id = "server-1") }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        val row = db.timeEntryDao().getById("server-1")
        assertNotNull(row)
        assertTrue("CREATE reply must not resurrect a delete in progress", row!!.pendingDelete)
        assertNull(db.timeEntryDao().getById(local.id))
    }

    @Test fun start_reply_rekeys_inbox_dismissals_recorded_against_the_local_id() = runTest {
        val local = repository().startEntry("org1", "m1", "u1", null, null, "", emptyList())
        db.inboxDismissalDao().upsert(InboxDismissalEntity("missing:v1:${local.id}:1000:DESCRIPTION", "org1", 1L))
        remote.startResult = { it.copy(id = "server-1") }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(
            listOf("missing:v1:server-1:1000:DESCRIPTION"),
            db.inboxDismissalDao().observeDismissedKeys("org1").first(),
        )
    }

    private suspend fun queueEditWithBase(id: String, start: String, end: String) {
        val entry = TimeEntry(id = id, userId = "u1", organizationId = "org1", start = start, end = end, description = "before")
        db.timeEntryDao().upsert(entry.copy(description = "mine").toEntity(updatedAt = 1L, syncState = SyncState.PENDING))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.UPDATE,
                organizationId = "org1",
                timeEntryId = id,
                createdAtMs = 1L,
                payloadJson = json.encodeToString(UpdatePayload("u1", start, end, "mine", null, null, false, emptyList())),
                baseSnapshotJson = json.encodeToString(ConflictSnapshot.of(start, end, "before", null, null, false, emptyList())),
            ),
        )
    }

    @Test fun conflict_check_fetches_narrow_windows_around_queued_entries_not_up_to_now() = runTest {
        nowMs = java.time.Instant.parse("2026-09-01T10:00:00Z").toEpochMilli()
        queueEditWithBase("server-a", "2026-07-01T08:00:00Z", "2026-07-01T09:00:00Z")
        queueEditWithBase("server-b", "2026-07-01T12:00:00Z", "2026-07-01T13:00:00Z")
        queueEditWithBase("server-c", "2026-07-20T08:00:00Z", "2026-07-20T09:00:00Z")
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        remote.entries = listOf(
            TimeEntry("server-a", "before", "u1", "2026-07-01T08:00:00Z", "2026-07-01T09:00:00Z", organizationId = "org1"),
            TimeEntry("server-b", "before", "u1", "2026-07-01T12:00:00Z", "2026-07-01T13:00:00Z", organizationId = "org1"),
            TimeEntry("server-c", "before", "u1", "2026-07-20T08:00:00Z", "2026-07-20T09:00:00Z", organizationId = "org1"),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        assertEquals(
            listOf(
                "2026-06-30T08:00:00Z" to "2026-07-02T12:00:00Z",
                "2026-07-19T08:00:00Z" to "2026-07-21T08:00:00Z",
            ),
            remote.timeEntriesQueries.map { it.start to it.end },
        )
        assertEquals(3, remote.updated.size)
    }

    @Test fun truncated_conflict_scan_retries_instead_of_calling_entries_deleted() = runTest {
        queueEditWithBase("server-old", "2026-07-01T08:00:00Z", "2026-07-01T09:00:00Z")
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        // A window that never ends (every page full, no total): the scan hits its safety cap.
        remote.entries = List(250) { index ->
            TimeEntry("other-$index", "x", "u1", "2026-07-01T08:00:00Z", "2026-07-01T09:00:00Z", organizationId = "org1")
        }

        assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())

        val row = db.timeEntryDao().getById("server-old")
        assertEquals("An incomplete scan is not evidence of a server deletion", SyncState.PENDING, row?.syncState)
        assertEquals(1, db.outboxDao().peekAll().single().attemptCount)
        assertTrue(remote.updated.isEmpty())
    }

    @Test fun member_id_is_resolved_once_and_cached_for_later_runs() = runTest {
        queueEditWithBase("server-a", "2026-07-01T08:00:00Z", "2026-07-01T09:00:00Z")
        remote.memberships = listOf(Membership("m1", "member", Organization("org1", "Org", "USD")))
        remote.failNextWrite = true

        buildWorker().doWork()
        buildWorker().doWork()

        assertEquals(1, remote.membershipRequests)
        assertTrue(remote.timeEntriesQueries.all { it.memberId == "m1" })
    }

    @Test fun rate_limit_records_marker_and_retry_after_without_spending_an_attempt() = runTest {
        val body = """{"message":"Too Many Attempts."}""".toResponseBody()
        val raw = okhttp3.Response.Builder()
            .code(429)
            .message("Too Many Requests")
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .request(okhttp3.Request.Builder().url("http://localhost/").build())
            .header("Retry-After", "30")
            .build()
        remote.writeError = HttpException(Response.error<Unit>(body, raw))
        db.outboxDao().insert(
            OutboxEntity(
                opType = OutboxOpType.DELETE,
                organizationId = "org1",
                timeEntryId = "server-rate-limited",
                createdAtMs = 1L,
                payloadJson = "{}",
            ),
        )

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())

        val stored = db.outboxDao().peekAll().single()
        assertEquals(0, stored.attemptCount)
        assertEquals("rate_limited:30", stored.lastError)
        assertTrue(RateLimitMarker.matches(stored.lastError))

        remote.writeError = httpException(429, """{"message":"Too Many Attempts."}""")
        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertEquals("rate_limited", db.outboxDao().peekAll().single().lastError)
        assertEquals(listOf(30_000L, SyncWorker.DEFAULT_RATE_LIMIT_WAIT_SECONDS * 1_000L), followUps)
    }
}
