/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.domain.time

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class TimeEntryTimestampTest {
    private val amsterdam = ZoneId.of("Europe/Amsterdam")

    @Test fun `local wall time is written as UTC seconds with a Z suffix`() {
        val local = ZonedDateTime.of(2026, 7, 6, 10, 30, 0, 0, amsterdam)
        assertEquals("2026-07-06T08:30:00Z", formatTimeEntryInstant(local))
    }

    @Test fun `prefer the latest available rule set including devices newer than this build`() {
        assertEquals(true, preferBundledRules("2025b", "2026egtz"))
        assertEquals(false, preferBundledRules("2026e", "2026egtz"))
        assertEquals(false, preferBundledRules("2026f", "2026egtz"))
        assertEquals(true, preferBundledRules(null, "2026egtz"))
    }

    @Test fun `picker respects gaps and the selected occurrence of a repeated hour`() {
        val spring = Instant.parse("2026-03-29T00:30:00Z").inZone(amsterdam)
        assertEquals("2026-03-29T01:30:00Z", formatTimeEntryInstant(spring.withTimeIn(2, 30, amsterdam)))
        val late = Instant.parse("2026-10-25T01:30:00Z").inZone(amsterdam)
        assertEquals("2026-10-25T01:15:00Z", formatTimeEntryInstant(late.withTimeIn(2, 15, amsterdam)))
        val fixed = ZoneOffset.ofHoursMinutes(5, 45)
        assertEquals(fixed, late.inZone(fixed).zone)
    }

    @Test fun `Alberta running start and elapsed agree with the December wall clock`() {
        val now = Instant.parse("2026-12-11T21:42:09Z")
        for (name in listOf("America/Edmonton", "Canada/Mountain")) {
            val zone = ZoneId.of(name)
            val start = now.inZone(zone).withTimeIn(13, 14, zone)
            assertEquals("2026-12-11T19:14:00Z", formatTimeEntryInstant(start))
            assertEquals(Duration.parse("PT2H28M9S"), Duration.between(start.toInstant(), now))
            assertEquals(LocalDateTime.parse("2026-12-11T15:42:09"), now.inZone(zone).toLocalDateTime())
        }
    }

    @Test fun `Alberta skips the 2026 rollback without changing past winters or Denver`() {
        val zone = ZoneId.of("America/Edmonton")
        val firstDay = LocalDate.of(2026, 11, 1)
        assertEquals(Duration.ofHours(24), Duration.between(firstDay.startOfDayIn(zone), firstDay.plusDays(1).startOfDayIn(zone)))
        assertEquals(2, Instant.parse("2026-11-01T08:00:00Z").inZone(zone).hour)
        val winter = LocalDateTime.parse("2025-12-11T13:14:00").inZone(zone)
        assertEquals("2025-12-11T20:14:00Z", formatTimeEntryInstant(winter))
        val moved = winter.withDateIn(LocalDate.of(2026, 12, 11), zone)
        assertEquals("2026-12-11T19:14:00Z", formatTimeEntryInstant(moved))
        assertEquals(winter, moved.withDateIn(winter.toLocalDate(), zone))
        val denver = moved.toLocalDateTime().inZone(ZoneId.of("America/Denver"))
        assertEquals("2026-12-11T20:14:00Z", formatTimeEntryInstant(denver))
    }

    @Test fun `sub-second precision is dropped so the string matches server echoes`() {
        val local = ZonedDateTime.of(2026, 7, 6, 10, 30, 15, 750_000_000, amsterdam)
        assertEquals("2026-07-06T08:30:15Z", formatTimeEntryInstant(local))
    }

    @Test fun `formatted value parses back to the same instant`() {
        val local = ZonedDateTime.of(2026, 3, 29, 2, 45, 0, 0, amsterdam)
        assertEquals(local.toInstant(), parseTimeEntryInstant(formatTimeEntryInstant(local)))
    }

    @Test fun `string order matches chronological order against server timestamps`() {
        val local = formatTimeEntryInstant(ZonedDateTime.of(2026, 7, 6, 10, 30, 0, 0, amsterdam))
        val sorted = listOf("2026-07-06T09:00:00Z", local, "2026-07-06T08:00:00Z").sortedDescending()
        assertEquals(listOf("2026-07-06T09:00:00Z", "2026-07-06T08:30:00Z", "2026-07-06T08:00:00Z"), sorted)
    }
}
