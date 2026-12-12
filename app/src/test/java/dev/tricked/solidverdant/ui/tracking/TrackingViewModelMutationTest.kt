/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.ui.tracking

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.tricked.solidverdant.data.local.SettingsDataStore
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.repository.AuthRepository
import dev.tricked.solidverdant.data.repository.TimeEntryRepository
import dev.tricked.solidverdant.domain.time.TemporalPolicyProvider
import dev.tricked.solidverdant.sync.SyncTrigger
import dev.tricked.solidverdant.util.Clock
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TrackingViewModelMutationTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var dispatcher: TestDispatcher
    private lateinit var settings: SettingsDataStore
    private val viewModels = mutableListOf<TrackingViewModel>()
    private val clock = object : Clock {
        override fun nowMs() = 1_000L
    }

    @Before
    fun setUp() {
        dispatcher = UnconfinedTestDispatcher(TestCoroutineScheduler())
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        settings = SettingsDataStore(context)
    }

    @After
    fun tearDown() {
        val jobs = viewModels.mapNotNull { it.cancelScopeForTest() }
        viewModels.clear()
        dispatcher.scheduler.advanceUntilIdle()
        kotlinx.coroutines.runBlocking { jobs.forEach { it.join() } }
        shadowOf(Looper.getMainLooper()).idle()
        kotlinx.coroutines.Dispatchers.resetMain()
    }

    @Test
    fun intermittent_start_failure_clears_mutation_loading_state() = runTest(dispatcher.scheduler) {
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery {
            repository.startEntry(any(), any(), any(), any(), any(), any(), any())
        } throws IOException("network disappeared")
        val viewModel = viewModel(repository)

        viewModel.startTimeEntry("org", "member", "user")
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.isLoading)
        assertEquals("network disappeared", viewModel.uiState.value.error)
        dispose(viewModel)
    }

    @Test
    fun intermittent_stop_failure_clears_mutation_loading_state() = runTest(dispatcher.scheduler) {
        val active = TimeEntry(
            id = "active",
            userId = "user",
            organizationId = "org",
            start = "2026-08-10T08:00:00Z",
            description = "work",
        )
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.stopEntryWithEdits(any(), any(), any(), any()) } throws IOException("network disappeared")
        settings.cacheTrackingState(
            SettingsDataStore.CachedTrackingState(
                organizationId = "org",
                timeEntries = listOf(active),
                projects = emptyList(),
                clients = emptyList(),
                tasks = emptyList(),
                tags = emptyList(),
                activeEntry = active,
            ),
        )
        val viewModel = viewModel(repository)

        viewModel.stopTimeEntry()
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.isLoading)
        assertEquals("network disappeared", viewModel.uiState.value.error)
        dispose(viewModel)
    }

    @Test
    fun stop_keeps_description_project_and_task_when_auto_clear_is_disabled() = runTest(dispatcher.scheduler) {
        val active = activeEntry()
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.stopEntryWithEdits(any(), any(), any(), any()) } just Runs
        cacheActiveEntry(active)
        val viewModel = viewModel(repository, retentionSettings(autoClear = false, clearDescription = false))

        viewModel.stopTimeEntry()
        dispatcher.scheduler.runCurrent()

        assertEquals("Precision setup", viewModel.uiState.value.editingDescription)
        assertEquals("project-1", viewModel.uiState.value.editingProjectId)
        assertEquals("task-1", viewModel.uiState.value.editingTaskId)
        assertFalse(viewModel.uiState.value.editingBillable)
        coVerify(exactly = 1) { repository.stopEntryWithEdits(active, "user", any(), any()) }
        dispose(viewModel)
    }

    @Test
    fun stop_clears_only_description_when_description_clear_is_enabled() = runTest(dispatcher.scheduler) {
        val active = activeEntry()
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.stopEntryWithEdits(any(), any(), any(), any()) } just Runs
        cacheActiveEntry(active)
        val viewModel = viewModel(repository, retentionSettings(autoClear = false, clearDescription = true))

        viewModel.stopTimeEntry()
        dispatcher.scheduler.runCurrent()

        assertEquals("", viewModel.uiState.value.editingDescription)
        assertEquals("project-1", viewModel.uiState.value.editingProjectId)
        assertEquals("task-1", viewModel.uiState.value.editingTaskId)
        coVerify(exactly = 1) { repository.stopEntryWithEdits(active, "user", any(), any()) }
        dispose(viewModel)
    }

    @Test
    fun stop_clears_entry_fields_when_auto_clear_is_enabled() = runTest(dispatcher.scheduler) {
        val active = activeEntry()
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.stopEntryWithEdits(any(), any(), any(), any()) } just Runs
        cacheActiveEntry(active)
        val viewModel = viewModel(repository, retentionSettings(autoClear = true, clearDescription = false))

        viewModel.stopTimeEntry()
        dispatcher.scheduler.runCurrent()

        assertEquals("", viewModel.uiState.value.editingDescription)
        assertEquals(null, viewModel.uiState.value.editingProjectId)
        assertEquals(null, viewModel.uiState.value.editingTaskId)
        dispose(viewModel)
    }

    @Test
    fun reset_clears_only_reusable_entry_fields() = runTest(dispatcher.scheduler) {
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.stopEntryWithEdits(any(), any(), any(), any()) } just Runs
        cacheActiveEntry(activeEntry())
        val viewModel = viewModel(repository, retentionSettings(autoClear = false, clearDescription = false))
        viewModel.stopTimeEntry()
        dispatcher.scheduler.runCurrent()
        viewModel.updateTags(listOf("tag-1"))
        viewModel.updateBillable(true)

        viewModel.resetEntryFields()

        assertEquals("", viewModel.uiState.value.editingDescription)
        assertEquals(null, viewModel.uiState.value.editingProjectId)
        assertEquals(null, viewModel.uiState.value.editingTaskId)
        assertEquals(listOf("tag-1"), viewModel.uiState.value.editingTags)
        assertTrue(viewModel.uiState.value.editingBillable)
        dispose(viewModel)
    }

    @Test
    fun repeated_start_is_ignored_while_the_first_mutation_is_in_flight() = runTest(dispatcher.scheduler) {
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val entry = TimeEntry(
            id = "local-start",
            userId = "user",
            organizationId = "org",
            start = "2026-08-10T08:00:00Z",
        )
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.startEntry(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            started.complete(Unit)
            release.await()
            entry
        }
        val viewModel = viewModel(repository)

        viewModel.startTimeEntry("org", "member", "user")
        assertTrue(started.isCompleted)
        viewModel.startTimeEntry("org", "member", "user")

        coVerify(exactly = 1) { repository.startEntry(any(), any(), any(), any(), any(), any(), any()) }
        release.complete(Unit)
        dispatcher.scheduler.runCurrent()
        dispose(viewModel)
    }

    @Test
    fun successful_start_projects_committed_entry_before_room_collectors_emit() = runTest(dispatcher.scheduler) {
        val entry = TimeEntry(
            id = "local-start",
            userId = "user",
            organizationId = "org",
            start = "2026-08-10T08:00:00Z",
        )
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.startEntry(any(), any(), any(), any(), any(), any(), any()) } returns entry
        val viewModel = viewModel(repository)

        viewModel.startTimeEntry("org", "member", "user")
        dispatcher.scheduler.runCurrent()

        assertEquals(entry, viewModel.uiState.value.currentTimeEntry)
        assertTrue(viewModel.uiState.value.isTracking)
        dispose(viewModel)
    }

    @Test
    fun successful_start_can_be_stopped_before_room_collectors_emit() = runTest(dispatcher.scheduler) {
        val entry = TimeEntry(
            id = "local-start",
            userId = "user",
            organizationId = "org",
            start = "2026-08-10T08:00:00Z",
        )
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.startEntry(any(), any(), any(), any(), any(), any(), any()) } returns entry
        coEvery { repository.stopEntryWithEdits(any(), any(), any(), any()) } just Runs
        val immediateSettings = spyk(settings)
        coEvery { immediateSettings.setWidgetTrackingState(any(), any(), any(), any(), any()) } just Runs
        val viewModel = viewModel(repository, immediateSettings)

        viewModel.startTimeEntry("org", "member", "user")
        dispatcher.scheduler.runCurrent()
        assertEquals(entry, viewModel.uiState.value.currentTimeEntry)

        viewModel.stopTimeEntry()
        dispatcher.scheduler.runCurrent()

        coVerify(exactly = 1) {
            repository.stopEntryWithEdits(entry, "user", match { it.id == entry.id }, emptyList())
        }
        assertFalse(viewModel.uiState.value.isTracking)
        assertNull(viewModel.uiState.value.currentTimeEntry)
        dispose(viewModel)
    }

    @Test
    fun repeated_stop_is_ignored_while_the_first_mutation_is_in_flight() = runTest(dispatcher.scheduler) {
        val release = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val active = TimeEntry(
            id = "active",
            userId = "user",
            organizationId = "org",
            start = "2026-08-10T08:00:00Z",
            description = "work",
        )
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        coEvery { repository.stopEntryWithEdits(any(), any(), any(), any()) } coAnswers {
            stopped.complete(Unit)
            release.await()
        }
        settings.cacheTrackingState(
            SettingsDataStore.CachedTrackingState(
                organizationId = "org",
                timeEntries = listOf(active),
                projects = emptyList(),
                clients = emptyList(),
                tasks = emptyList(),
                tags = emptyList(),
                activeEntry = active,
            ),
        )
        val viewModel = viewModel(repository)

        viewModel.stopTimeEntry()
        assertTrue(stopped.isCompleted)
        viewModel.stopTimeEntry()

        coVerify(exactly = 1) { repository.stopEntryWithEdits(any(), any(), any(), any()) }
        release.complete(Unit)
        dispatcher.scheduler.runCurrent()
        dispose(viewModel)
    }

    @Test
    fun editing_a_running_entry_changes_its_start_without_stopping_it() = runTest(dispatcher.scheduler) {
        val active = TimeEntry(
            id = "active",
            userId = "user",
            organizationId = "org",
            start = "2026-08-10T08:00:00Z",
            description = "work",
        )
        val repository = mockk<TimeEntryRepository>(relaxed = true)
        val local = active.copy(id = "local-original")
        coEvery { repository.updateEntry(any(), any()) } answers { firstArg<TimeEntry>().copy(id = active.id) }
        every { repository.observeTimeEntries("org") } returns flowOf(listOf(active.copy(id = "other", end = "2026-08-10T09:00:00Z")))
        settings.cacheTrackingState(
            SettingsDataStore.CachedTrackingState(
                organizationId = "org",
                timeEntries = listOf(active),
                projects = emptyList(),
                clients = emptyList(),
                tasks = emptyList(),
                tags = emptyList(),
                activeEntry = active,
            ),
        )
        val viewModel = viewModel(repository)
        val newStart = "2026-08-10T07:30:00Z"

        viewModel.updatePastTimeEntry(
            timeEntry = local,
            description = active.description,
            projectId = active.projectId,
            taskId = active.taskId,
            tags = emptyList(),
            billable = active.billable,
            start = newStart,
            end = null,
        )
        dispatcher.scheduler.runCurrent()

        coVerify(exactly = 1) {
            repository.updateEntry(match { it.id == local.id && it.start == newStart && it.end == null }, emptyList())
        }
        assertFalse(viewModel.uiState.value.isLoading)
        dispose(viewModel)
    }

    private fun viewModel(repository: TimeEntryRepository, settingsDataStore: SettingsDataStore = settings): TrackingViewModel =
        TrackingViewModel(
            authRepository = mockk<AuthRepository>(relaxed = true),
            settingsDataStore = settingsDataStore,
            timeEntryRepository = repository,
            syncTrigger = SyncTrigger {},
            temporalPolicyProvider = TemporalPolicyProvider(settingsDataStore),
            context = context,
            clock = clock,
        ).also { viewModels += it }

    private suspend fun dispose(viewModel: TrackingViewModel) {
        val scopeJob = viewModel.cancelScopeForTest()
        dispatcher.scheduler.advanceUntilIdle()
        scopeJob?.join()
        viewModels.remove(viewModel)
    }

    private fun retentionSettings(autoClear: Boolean, clearDescription: Boolean): SettingsDataStore = spyk(settings) {
        every { getCachedAutoClearEntryFieldsAfterStop() } returns autoClear
        every { getCachedClearDescriptionAfterStop() } returns clearDescription
        every { autoClearEntryFieldsAfterStop } returns flowOf(autoClear)
        every { clearDescriptionAfterStop } returns flowOf(clearDescription)
    }

    private fun activeEntry() = TimeEntry(
        id = "active",
        userId = "user",
        organizationId = "org",
        start = "2026-08-10T08:00:00Z",
        description = "Precision setup",
        projectId = "project-1",
        taskId = "task-1",
        billable = true,
    )

    private fun cacheActiveEntry(active: TimeEntry) {
        settings.cacheTrackingState(
            SettingsDataStore.CachedTrackingState(
                organizationId = "org",
                timeEntries = listOf(active),
                projects = emptyList(),
                clients = emptyList(),
                tasks = emptyList(),
                tags = emptyList(),
                activeEntry = active,
            ),
        )
    }
}
