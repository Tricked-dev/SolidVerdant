/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import dev.tricked.solidverdant.BuildConfig
import dev.tricked.solidverdant.di.createLoggingInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val TIMEOUT_SECONDS = 15L
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Reads parts from, and moves them along, the shop calendar in the NovaPro ERP.
 *
 * Only the calendar's visitor routes are used: the job read, the Solidtime project lookup, and the
 * two narrow writes anyone on the calendar may make (a part's status labels and its current
 * stage). None of them takes a session, so this client carries no credential, and it is built
 * apart from the Solidtime client so the Solidtime token can never reach the ERP.
 *
 * The calendar refuses a write whose Origin is not its own host, which stops another website from
 * making these changes in a visitor's browser. An app is not a browser page, so it names the
 * calendar's own origin, as the calendar's pages do.
 */
@Singleton
class ShopCalendarClient internal constructor(private val json: Json, private val http: OkHttpClient) {
    @Inject
    constructor(json: Json) : this(
        json,
        OkHttpClient.Builder()
            .addInterceptor(createLoggingInterceptor(BuildConfig.DEBUG))
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build(),
    )

    sealed interface ApplyResult {
        data object Done : ApplyResult

        /** Worth sending again later: no network, a server error, or the calendar still busy. */
        data object Retry : ApplyResult

        /** The calendar refused it for good, for example because the part has moved on. */
        data class Refused(val message: String?) : ApplyResult
    }

    /**
     * The calendar part linked to a Solidtime project, or null when the project is on no part.
     * Throws [IOException] when the calendar cannot be reached or answers with an error.
     */
    suspend fun findPart(baseUrl: String, projectId: String): CalendarPart? = withContext(Dispatchers.IO) {
        val base = parseBaseUrl(baseUrl) ?: throw IOException("Invalid shop calendar address")
        val lookup = base.newBuilder()
            .addPathSegments("api/integrations/solidtime-projects")
            .addQueryParameter("ids", projectId)
            .build()
        val match = getJson(lookup)["matches"]?.asArray()?.firstOrNull()?.asObject() ?: return@withContext null
        val eventId = match["eventId"]?.asLong() ?: return@withContext null

        val job = getJson(base.newBuilder().addPathSegments("api/calendar/$eventId").build())
        val event = job["event"]?.asObject()
        val item = job["items"]?.asArray()
            ?.mapNotNull { it.asObject() }
            ?.firstOrNull { it["solidtime_project_id"]?.asText().equals(projectId, ignoreCase = true) }
            ?: return@withContext null
        parsePart(eventId, event, item)
    }

    suspend fun apply(baseUrl: String, eventId: Long, itemId: Long, change: NextStepChange, idempotencyKey: String): ApplyResult =
        withContext(Dispatchers.IO) {
            val base = parseBaseUrl(baseUrl) ?: return@withContext ApplyResult.Refused(null)
            val itemPath = "api/calendar/$eventId/items/$itemId"
            val (url, method, body) = when (change) {
                is NextStepChange.SetLabel -> Triple(
                    base.newBuilder().addPathSegments("$itemPath/status").build(),
                    "PUT",
                    buildJsonObject { putJsonObject("labels") { put(change.code, true) } },
                )
                is NextStepChange.CompleteStage -> Triple(
                    base.newBuilder().addPathSegments("$itemPath/stages").build(),
                    "POST",
                    buildJsonObject {
                        put("stageIndex", change.index)
                        change.stageId?.let { put("stageId", it) }
                        put("stageType", change.stageType)
                        put("completed", true)
                    },
                )
            }
            val request = Request.Builder()
                .url(url)
                .method(method, body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Origin", originOf(base))
                .header("Idempotency-Key", idempotencyKey)
                .header("User-Agent", USER_AGENT)
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    val text = response.body.string()
                    when {
                        response.isSuccessful -> ApplyResult.Done
                        response.code >= 500 || response.code == 408 || response.code == 429 -> ApplyResult.Retry
                        // A retry that meets its own first attempt still being applied.
                        errorCode(text) == "OPERATION_PENDING" -> ApplyResult.Retry
                        else -> ApplyResult.Refused(errorMessage(text))
                    }
                }
            } catch (_: IOException) {
                ApplyResult.Retry
            }
        }

    private fun getJson(url: HttpUrl): JsonObject {
        val request = Request.Builder().url(url).get().header("User-Agent", USER_AGENT).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Shop calendar answered ${response.code}")
            // A login page or a proxy's error page arrives as 200 HTML: treat it as unreachable.
            val parsed = try {
                json.parseToJsonElement(response.body.string())
            } catch (e: SerializationException) {
                throw IOException("Shop calendar answered with something other than JSON", e)
            }
            return parsed.asObject() ?: throw IOException("Shop calendar answered with something other than an object")
        }
    }

    private fun parsePart(eventId: Long, event: JsonObject?, item: JsonObject): CalendarPart? {
        val itemId = item["id"]?.asLong() ?: return null
        val multiStage = item["is_multi_stage"]?.asFlag() == true
        val stages = if (multiStage) {
            item["stages"]?.asArray().orEmpty().mapNotNull { element ->
                val stage = element.asObject() ?: return@mapNotNull null
                PartStage(
                    id = stage["id"]?.asText(),
                    type = stage["type"]?.asText()?.lowercase() ?: return@mapNotNull null,
                    name = stage["name"]?.asText()?.takeIf { it.isNotBlank() },
                )
            }
        } else {
            emptyList()
        }
        val nextOutside = item["external_route"]?.asArray().orEmpty()
            .mapNotNull { it.asObject() }
            .firstOrNull { it["isCompleted"]?.asFlag() != true }
            ?.get("processName")?.asText()?.takeIf { it.isNotBlank() }
        return CalendarPart(
            eventId = eventId,
            itemId = itemId,
            partNumber = item["part_number"]?.asText().orEmpty(),
            customer = event?.get("customer_name")?.asText()?.takeIf { it.isNotBlank() },
            purchaseOrder = event?.get("po_number")?.asText()?.takeIf { it.isNotBlank() },
            labels = item["labels"]?.asArray().orEmpty()
                .mapNotNull { it.asObject()?.get("code")?.asText() }
                .toSet(),
            isShipping = item["is_shipping"]?.asFlag() == true,
            stages = stages,
            stageCompleted = item["stage_completed"]?.asArray().orEmpty().map { it.asFlag() == true },
            turningHours = item["qt_hours"]?.asNumber() ?: 0.0,
            millingHours = (item["qm_hours"]?.asNumber() ?: 0.0) + (item["qp_hours"]?.asNumber() ?: 0.0),
            nextOutsideProcess = nextOutside,
        )
    }

    private fun errorCode(text: String): String? = runCatching {
        json.parseToJsonElement(text).asObject()?.get("code")?.asText()
    }.getOrNull()

    private fun errorMessage(text: String): String? = runCatching {
        json.parseToJsonElement(text).asObject()?.get("error")?.asText()
    }.getOrNull()

    companion object {
        private const val USER_AGENT = "SolidVerdant/1.0 (Android)"

        /** The calendar's base address, or null unless it is an http(s) URL. */
        fun parseBaseUrl(value: String): HttpUrl? {
            val url = value.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
            return url.newBuilder().query(null).fragment(null).build()
        }

        private fun originOf(url: HttpUrl): String {
            val defaultPort = HttpUrl.defaultPort(url.scheme)
            return if (url.port == defaultPort) "${url.scheme}://${url.host}" else "${url.scheme}://${url.host}:${url.port}"
        }
    }
}

private fun JsonElement.asObject(): JsonObject? = this as? JsonObject
private fun JsonElement.asArray(): JsonArray? = this as? JsonArray
private fun JsonElement.asText(): String? = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
private fun JsonElement.asLong(): Long? = (this as? JsonPrimitive)?.let { it.longOrNull ?: it.content.toLongOrNull() }
private fun JsonElement.asNumber(): Double? = (this as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }

/** MariaDB flags arrive as 1/0, "1"/"0", or true/false. */
private fun JsonElement.asFlag(): Boolean? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.booleanOrNull ?: primitive.longOrNull?.let { it != 0L } ?: primitive.content.toLongOrNull()?.let { it != 0L }
}
