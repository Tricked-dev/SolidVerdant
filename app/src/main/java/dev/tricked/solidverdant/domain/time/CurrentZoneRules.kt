/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.domain.time

import android.icu.util.TimeZone
import org.threeten.bp.zone.ZoneRulesProvider
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.threeten.bp.Instant as TzInstant
import org.threeten.bp.LocalDate as TzDate
import org.threeten.bp.LocalDateTime as TzLocalDateTime
import org.threeten.bp.ZoneId as TzZone
import org.threeten.bp.ZoneOffset as TzOffset
import org.threeten.bp.ZonedDateTime as TzDateTime

// Android updates its time-zone database separately from the app. Prefer the platform on
// equal or newer releases. ThreeTen's version can include a build suffix (e.g. "gtz").
internal fun preferBundledRules(device: String?, bundled: String): Boolean =
    device.isNullOrEmpty() || bundled.substringBefore("gtz") > device

private val bundledZones by lazy {
    val device = runCatching { TimeZone.getTZDataVersion() }.getOrNull()
    val ids = ZoneRulesProvider.getAvailableZoneIds()
    val version = ZoneRulesProvider.getVersions(ids.first()).lastKey()
    if (preferBundledRules(device, version)) ids else emptySet()
}

private fun ZoneId.bundledZone(): TzZone? = if (this !is ZoneOffset && id in bundledZones) TzZone.of(id) else null

// java.time cannot attach replacement rules to an Android ZoneId. Keep the region on
// the account and resolve every new instant or wall time in it, including picker edits.
// Use an offset for the result only when Android cannot represent that instant correctly.
private fun Instant.atResolvedOffset(zone: ZoneId, seconds: Int): ZonedDateTime =
    atZone(if (zone.rules.getOffset(this).totalSeconds == seconds) zone else ZoneOffset.ofTotalSeconds(seconds))

internal fun Instant.inZone(zone: ZoneId): ZonedDateTime {
    val bundled = zone.bundledZone() ?: return atZone(zone)
    return atResolvedOffset(zone, bundled.rules.getOffset(TzInstant.ofEpochSecond(epochSecond)).totalSeconds)
}

internal fun ZonedDateTime.inZone(zone: ZoneId): ZonedDateTime = toInstant().inZone(zone)

private fun TzDateTime.toJava(zone: ZoneId): ZonedDateTime =
    Instant.ofEpochSecond(toEpochSecond(), nano.toLong()).atResolvedOffset(zone, offset.totalSeconds)

internal fun LocalDateTime.inZone(zone: ZoneId, preferred: ZoneOffset? = null): ZonedDateTime {
    val bundled = zone.bundledZone() ?: return ZonedDateTime.ofLocal(this, zone, preferred)
    val local = TzLocalDateTime.of(year, monthValue, dayOfMonth, hour, minute, second, nano)
    return TzDateTime.ofLocal(local, bundled, preferred?.let { TzOffset.ofTotalSeconds(it.totalSeconds) }).toJava(zone)
}

internal fun LocalDate.startOfDayIn(zone: ZoneId): ZonedDateTime {
    val bundled = zone.bundledZone() ?: return atStartOfDay(zone)
    return TzDate.ofEpochDay(toEpochDay()).atStartOfDay(bundled).toJava(zone)
}

internal fun ZonedDateTime.withDateIn(date: LocalDate, zone: ZoneId): ZonedDateTime = date.atTime(toLocalTime()).inZone(zone, offset)

internal fun ZonedDateTime.withTimeIn(hour: Int, minute: Int, zone: ZoneId): ZonedDateTime =
    toLocalDate().atTime(hour, minute).inZone(zone, offset)

internal fun todayIn(zone: ZoneId): LocalDate = Instant.now().inZone(zone).toLocalDate()
