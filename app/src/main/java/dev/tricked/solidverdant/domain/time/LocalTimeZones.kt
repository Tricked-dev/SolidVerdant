/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.domain.time

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

// tzdb before 2026c still rolls Edmonton back at 08:00Z on November 1. Use the
// whole local day so an editor opened at 01:30 can move past 02:00 without a fold.
// Keep the account's region ID for exports, earlier dates and updated devices.
private val albertaTime = ZoneOffset.ofHours(-6)
private val albertaDate = LocalDate.of(2026, 11, 1)
private val albertaMidnight = albertaDate.atStartOfDay(albertaTime).toInstant()
private val cancelledRollback = albertaMidnight.plusSeconds(2 * 3600L)

private fun ZoneId.needsAlbertaTime(): Boolean =
    (id == "America/Edmonton" || id == "Canada/Mountain") && rules.getOffset(cancelledRollback) != albertaTime

private fun ZoneId.onDate(date: LocalDate): ZoneId = if (date >= albertaDate && needsAlbertaTime()) albertaTime else this

internal fun Instant.inZone(zone: ZoneId): ZonedDateTime =
    atZone(if (this >= albertaMidnight && zone.needsAlbertaTime()) albertaTime else zone)

internal fun ZonedDateTime.inZone(zone: ZoneId): ZonedDateTime = toInstant().inZone(zone)

internal fun LocalDateTime.inZone(zone: ZoneId): ZonedDateTime = atZone(zone.onDate(toLocalDate()))

internal fun LocalDate.startOfDayIn(zone: ZoneId): ZonedDateTime = atStartOfDay(zone.onDate(this))

internal fun ZonedDateTime.withDateIn(date: LocalDate, zone: ZoneId): ZonedDateTime =
    ZonedDateTime.ofLocal(date.atTime(toLocalTime()), zone.onDate(date), offset)

internal fun todayIn(zone: ZoneId): LocalDate = Instant.now().inZone(zone).toLocalDate()
