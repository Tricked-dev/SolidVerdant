/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.e2e.flows

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.components.SingletonComponent
import dev.tricked.solidverdant.data.local.SettingsDataStore
import dev.tricked.solidverdant.e2e.E2eFixture
import dev.tricked.solidverdant.e2e.E2eRule
import dev.tricked.solidverdant.e2e.robots.TrackRobot
import dev.tricked.solidverdant.nextstep.NextStepApplyWorker
import dev.tricked.solidverdant.service.TimeTrackingNotificationService
import dev.tricked.solidverdant.ui.nextstep.NextStepTestTags
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/**
 * Stopping a timer on a shop calendar part asks what happens to the part next, and the answer is
 * written to the calendar. The ERP is a local mock that answers the calendar's visitor routes the
 * way the NovaPro ERP does, so the test proves the requests the app really sends.
 */
@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class NextStepPromptE2eTest {

    @get:Rule
    val e2e = E2eRule(this)

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface SettingsEntryPoint {
        fun settingsDataStore(): SettingsDataStore
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val settings: SettingsDataStore
        get() = EntryPointAccessors.fromApplication(context, SettingsEntryPoint::class.java).settingsDataStore()

    private val erp = MockWebServer()
    private val erpWrites: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
    private var linkedProjectId = ""

    @Before
    fun startErp() {
        erp.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    request.method == "GET" && path.startsWith("/api/integrations/solidtime-projects") ->
                        json("""{"matches":[{"projectId":"$linkedProjectId","eventId":485}]}""")
                    request.method == "GET" && path == "/api/calendar/485" -> json(jobJson())
                    request.method == "PUT" && path == "/api/calendar/485/items/9001/status" -> {
                        erpWrites += request
                        json("""{"labels":[],"changed":true,"edit_version":2}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        erp.start()
    }

    @After
    fun stopErp() {
        runBlocking {
            settings.setNextStepEnabled(false)
            settings.setShopCalendarUrl("")
        }
        context.stopService(Intent(context, TimeTrackingNotificationService::class.java))
        context.getSystemService(NotificationManager::class.java).cancelAll()
        erp.shutdown()
    }

    @Test
    fun stopping_a_calendar_part_asks_whats_next_and_sends_the_answer_to_the_calendar() {
        startTimerOnCalendarPart()

        TrackRobot(e2e.composeRule).tapStop()
        e2e.composeRule.waitUntilAtLeastOneExists(hasTestTag(NextStepTestTags.choice(1)), WAIT_MS)
        e2e.composeRule.onNodeWithTag(NextStepTestTags.choice(1), useUnmergedTree = true).performClick()
        e2e.composeRule.onNodeWithTag(NextStepTestTags.SEND, useUnmergedTree = true).performClick()

        releaseApplyWork()
        val write = awaitWrite()
        assertEquals("http://${erp.hostName}:${erp.port}", write.getHeader("Origin"))
        assertTrue(write.getHeader("Idempotency-Key").orEmpty().startsWith("solidverdant:"))
        val labels = JSONObject(write.body.readUtf8()).getJSONObject("labels")
        assertEquals(true, labels.getBoolean("OFC_SC"))
        assertEquals(1, labels.length())
    }

    @Test
    fun not_yet_leaves_the_part_as_it_was() {
        startTimerOnCalendarPart()

        TrackRobot(e2e.composeRule).tapStop()
        e2e.composeRule.waitUntilAtLeastOneExists(hasTestTag(NextStepTestTags.NOT_YET), WAIT_MS)
        e2e.composeRule.onNodeWithTag(NextStepTestTags.NOT_YET, useUnmergedTree = true).performClick()
        e2e.composeRule.waitUntil(WAIT_MS) {
            e2e.composeRule.onAllNodes(hasTestTag(NextStepTestTags.SHEET)).fetchSemanticsNodes().isEmpty()
        }

        releaseApplyWork()
        assertTrue("Dismissing must not write to the calendar", erpWrites.isEmpty())
    }

    private fun startTimerOnCalendarPart() {
        val catalog = e2e.catalogFixture()
        linkedProjectId = catalog.project.id
        runBlocking {
            settings.setShopCalendarUrl(erp.url("/").toString())
            settings.setNextStepEnabled(true)
        }
        val running = e2e.completedFixtureEntry(logicalId = "calendar-part-timer", description = "Turning M5753")
            .copy(end = null, duration = null, projectId = catalog.project.id, taskId = catalog.task.id)
        e2e.prepare(E2eFixture.Active(running))
        e2e.launchApp()
    }

    /** The apply work waits for a network; the test WorkManager needs to be told it has one. */
    private fun releaseApplyWork() {
        val infos = WorkManager.getInstance(context).getWorkInfosByTag(NextStepApplyWorker.TAG).get()
        infos.filter { it.state == WorkInfo.State.ENQUEUED }.forEach { e2e.testDriver?.setAllConstraintsMet(it.id) }
    }

    private fun awaitWrite(): RecordedRequest {
        e2e.composeRule.waitUntil(WAIT_MS) {
            releaseApplyWork()
            erpWrites.isNotEmpty()
        }
        return erpWrites.single()
    }

    private fun jobJson(): String = """
        {"event":{"id":485,"customer_name":"Acme Oilfield","po_number":"4410"},
         "items":[{"id":9001,"solidtime_project_id":"$linkedProjectId","part_number":"M5753",
           "qt_hours":"2.00","qm_hours":"1.50","qp_hours":"0","is_multi_stage":0,"is_shipping":0,
           "labels":[],"stages":[],"stage_completed":[],
           "external_route":[{"processName":"Phosphate","isCompleted":false}]}],
         "network_attachments":[]}
    """.trimIndent()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
