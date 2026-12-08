/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class ShopCalendarClientTest {
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: MockWebServer
    private lateinit var client: ShopCalendarClient
    private lateinit var baseUrl: String

    private val projectId = "6f1c2a7e-1b2c-4d5e-8f90-123456789abc"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString()
        client = ShopCalendarClient(json, OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `finds the part a project is linked to, as the calendar stores it`() = runTest {
        server.enqueue(MockResponse().setBody("""{"matches":[{"projectId":"$projectId","eventId":485}]}"""))
        server.enqueue(
            MockResponse().setBody(
                """
                {"event":{"id":485,"customer_name":"Acme Oilfield","po_number":"4410"},
                 "items":[
                   {"id":9000,"solidtime_project_id":"other","part_number":"X1"},
                   {"id":9001,"solidtime_project_id":"${projectId.uppercase()}","part_number":"M5753",
                    "qt_hours":"5.50","qm_hours":"0.80","qp_hours":null,"is_multi_stage":0,"is_shipping":0,
                    "labels":[{"id":3,"code":"RUSH","display_name":"Rush"}],
                    "stages":[],"stage_completed":[],
                    "external_route":[{"processName":"Black oxide","isCompleted":true},{"processName":"Phosphate","isCompleted":false}]}
                 ],
                 "network_attachments":[]}
                """.trimIndent(),
            ),
        )

        val part = client.findPart(baseUrl, projectId)!!

        assertEquals("/api/integrations/solidtime-projects?ids=$projectId", server.takeRequest().path)
        assertEquals("/api/calendar/485", server.takeRequest().path)
        assertEquals(485L, part.eventId)
        assertEquals(9001L, part.itemId)
        assertEquals("M5753", part.partNumber)
        assertEquals("Acme Oilfield", part.customer)
        assertEquals("4410", part.purchaseOrder)
        assertEquals(setOf("RUSH"), part.labels)
        assertEquals(5.5, part.turningHours, 0.0)
        assertEquals(0.8, part.millingHours, 0.0)
        assertEquals("Phosphate", part.nextOutsideProcess)
        assertTrue(part.stages.isEmpty())
    }

    @Test
    fun `reads a staged part's route and completion`() = runTest {
        server.enqueue(MockResponse().setBody("""{"matches":[{"eventId":"12"}]}"""))
        server.enqueue(
            MockResponse().setBody(
                """
                {"event":{},"items":[{"id":"77","solidtime_project_id":"$projectId","part_number":"P2",
                  "is_multi_stage":true,
                  "stages":[{"id":"a","type":"Turning","hours":3},{"type":"external","name":"Anodize"}],
                  "stage_completed":[true,null]}]}
                """.trimIndent(),
            ),
        )

        val part = client.findPart(baseUrl, projectId)!!

        assertEquals(listOf(PartStage("a", "turning", null), PartStage(null, "external", "Anodize")), part.stages)
        assertEquals(listOf(true, false), part.stageCompleted)
        assertNull(part.customer)
    }

    @Test
    fun `a project on no calendar part finds nothing`() = runTest {
        server.enqueue(MockResponse().setBody("""{"matches":[]}"""))

        assertNull(client.findPart(baseUrl, projectId))
        assertEquals(1, server.requestCount)
    }

    @Test(expected = IOException::class)
    fun `an unreachable calendar is reported, not mistaken for an unlinked project`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))

        client.findPart(baseUrl, projectId)
    }

    @Test(expected = IOException::class)
    fun `a login page answered with 200 is unreachable, not a crash`() = runTest {
        server.enqueue(MockResponse().setBody("<!doctype html><title>Sign in</title>"))

        client.findPart(baseUrl, projectId)
    }

    @Test
    fun `a label change is the narrow status write, with the calendar's origin and one key`() = runTest {
        server.enqueue(MockResponse().setBody("""{"labels":[],"changed":true}"""))

        val result = client.apply(baseUrl, 485, 9001, NextStepChange.SetLabel(LABEL_MILLING), "solidverdant:key-0001")

        val request = server.takeRequest()
        assertEquals(ShopCalendarClient.ApplyResult.Done, result)
        assertEquals("PUT", request.method)
        assertEquals("/api/calendar/485/items/9001/status", request.path)
        assertEquals("http://${server.hostName}:${server.port}", request.getHeader("Origin"))
        assertEquals("solidverdant:key-0001", request.getHeader("Idempotency-Key"))
        assertNull(request.getHeader("Authorization"))
        val labels = json.parseToJsonElement(request.body.readUtf8()).jsonObject["labels"] as JsonObject
        assertEquals(mapOf("MILLING" to true), labels.mapValues { it.value.jsonPrimitive.boolean })
    }

    @Test
    fun `a stage change completes the current stage by index and identity`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true}"""))

        client.apply(baseUrl, 12, 77, NextStepChange.CompleteStage(1, "s2", "milling"), "solidverdant:key-0002")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/calendar/12/items/77/stages", request.path)
        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(1, body["stageIndex"]!!.jsonPrimitive.int)
        assertEquals("s2", body["stageId"]!!.jsonPrimitive.content)
        assertEquals("milling", body["stageType"]!!.jsonPrimitive.content)
        assertEquals(true, body["completed"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `server errors and an operation still being applied are retried but a refusal is final`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"still going","code":"OPERATION_PENDING"}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"This stage is already complete."}"""))
        val change = NextStepChange.SetLabel(LABEL_COMPLETED)

        assertEquals(ShopCalendarClient.ApplyResult.Retry, client.apply(baseUrl, 1, 2, change, "solidverdant:key-0003"))
        assertEquals(ShopCalendarClient.ApplyResult.Retry, client.apply(baseUrl, 1, 2, change, "solidverdant:key-0003"))
        assertEquals(
            ShopCalendarClient.ApplyResult.Refused("This stage is already complete."),
            client.apply(baseUrl, 1, 2, change, "solidverdant:key-0003"),
        )
    }

    @Test
    fun `no connection is retried`() = runTest {
        server.shutdown()

        val result = client.apply(baseUrl, 1, 2, NextStepChange.SetLabel(LABEL_OFC_SC), "solidverdant:key-0004")

        assertEquals(ShopCalendarClient.ApplyResult.Retry, result)
    }

    @Test
    fun `only http and https addresses are calendars`() {
        assertEquals("https://erp.example.test/", ShopCalendarClient.parseBaseUrl(" https://erp.example.test/ ").toString())
        assertNull(ShopCalendarClient.parseBaseUrl("erp.example.test"))
        assertNull(ShopCalendarClient.parseBaseUrl("ftp://erp.example.test"))
        assertNull(ShopCalendarClient.parseBaseUrl(""))
    }
}
