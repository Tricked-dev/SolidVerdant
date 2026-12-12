/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.ui.calendar

import androidx.compose.ui.unit.dp
import dev.tricked.solidverdant.data.calendar.DeviceCalendarEvent
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.domain.time.inZone
import dev.tricked.solidverdant.domain.time.resolveTimeEntryInterval
import dev.tricked.solidverdant.domain.time.startOfDayIn
import dev.tricked.solidverdant.ui.theme.Dimens
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

private const val HOURS_PER_DAY = 24
private const val DAYS_PER_WEEK = 7
private const val MILLIS_PER_SECOND = 1000L

/** Minimum visible height for a timed block so a very short event stays perceivable. */
const val MIN_BLOCK_HEIGHT_FRACTION: Float = 0.012f

/** Minimum visible fraction for a tracked entry so a very short entry stays legible/tappable. */
const val MIN_ENTRY_HEIGHT_FRACTION: Float = 0.02f

// --- Shared time-grid metrics ------------------------------------------------------------------
// ONE grid geometry for both the week grid and the month/day timeline so entries and hour lines
// align identically across views. Pick these over per-view magic numbers.

/** Height of a single hour row in the timed grid. */
val CalendarHourHeight = Dimens.CalendarHourComfortable

/** Width of the leading gutter holding the hour labels (also the left inset for entry blocks). */
val CalendarGutterWidth = 48.dp

/** Full height of a 24h day column. */
val CalendarTotalHeight = CalendarHourHeight * HOURS_PER_DAY

fun calendarHourHeight(settings: CalendarGridSettings): androidx.compose.ui.unit.Dp = when (settings.density) {
    CalendarGridDensity.COMPACT -> Dimens.CalendarHourCompact
    CalendarGridDensity.COMFORTABLE -> Dimens.CalendarHourComfortable
    CalendarGridDensity.SPACIOUS -> Dimens.CalendarHourSpacious
}

fun calendarTotalHeight(settings: CalendarGridSettings): androidx.compose.ui.unit.Dp =
    calendarHourHeight(settings) * (settings.endHour - settings.startHour)

data class CalendarGridBounds(val start: Instant, val end: Instant) {
    val seconds: Long get() = end.epochSecond - start.epochSecond
}

fun calendarGridBounds(day: LocalDate, zone: ZoneId, settings: CalendarGridSettings = CalendarGridSettings()): CalendarGridBounds {
    val normalized = settings.normalized()
    val start = day.atTime(normalized.startHour, 0).inZone(zone).toInstant()
    val end = if (normalized.endHour == HOURS_PER_DAY) {
        day.plusDays(1).startOfDayIn(zone).toInstant()
    } else {
        day.atTime(normalized.endHour, 0).inZone(zone).toInstant()
    }
    return CalendarGridBounds(start, end)
}

fun clampToGridSeconds(
    startMs: Long,
    endMs: Long,
    day: LocalDate,
    zone: ZoneId,
    settings: CalendarGridSettings = CalendarGridSettings(),
): Pair<Long, Long>? {
    val bounds = calendarGridBounds(day, zone, settings)
    val gridStartMs = bounds.start.toEpochMilli()
    val gridEndMs = bounds.end.toEpochMilli()
    val clippedStart = maxOf(startMs, gridStartMs)
    val clippedEnd = minOf(endMs, gridEndMs)
    if (clippedEnd <= clippedStart) return null
    return ((clippedStart - gridStartMs) / MILLIS_PER_SECOND) to
        ((clippedEnd - gridStartMs) / MILLIS_PER_SECOND)
}

/**
 * Vertical placement of a tracked [entry] within [day], as `topFraction to heightFraction` of a
 * 24h column. Unparseable starts fall back to the day start; a running entry (no end) extends to
 * [now]. The height is floored at [MIN_ENTRY_HEIGHT_FRACTION] so very short entries stay visible.
 */
fun timelineOffsets(
    entry: TimeEntry,
    day: LocalDate,
    now: Instant,
    zone: ZoneId,
    settings: CalendarGridSettings = CalendarGridSettings(),
): Pair<Float, Float> {
    val dayStart = day.startOfDayIn(zone).toInstant()
    val grid = calendarGridBounds(day, zone, settings)
    val secondsInGrid = grid.seconds.toFloat()
    val (start, end) = resolveTimeEntryInterval(entry, now) ?: (dayStart to now)
    val topSec = (start.epochSecond - grid.start.epochSecond).coerceIn(0, grid.seconds)
    val endSec = (end.epochSecond - grid.start.epochSecond).coerceIn(0, grid.seconds)
    val top = topSec / secondsInGrid
    val height = ((endSec - topSec) / secondsInGrid).coerceAtLeast(MIN_ENTRY_HEIGHT_FRACTION)
    return top to height
}

/**
 * A device-calendar event positioned within a single day column.
 *
 * A midnight-spanning event yields one block per day it covers, each clipped to that day and
 * flagged with [continuesBefore]/[continuesAfter] so the UI can show it as a continuation.
 * [column]/[columnCount] pack mutually-overlapping events side by side within the column.
 */
data class EventBlock(
    val event: DeviceCalendarEvent,
    val startFraction: Float,
    val heightFraction: Float,
    val column: Int,
    val columnCount: Int,
    val continuesBefore: Boolean,
    val continuesAfter: Boolean,
)

/** A tracked entry positioned and overlap-packed within a single day column. */
data class TrackedEntryBlock(
    val entry: TimeEntry,
    val startFraction: Float,
    val heightFraction: Float,
    val column: Int,
    val columnCount: Int,
)

/**
 * The first day of the week containing [reference] for the given [weekStart].
 * Mirrors the lead-day math used by the month grid so both views agree on week boundaries.
 */
fun weekStartDate(reference: LocalDate, weekStart: DayOfWeek): LocalDate {
    val diff = ((reference.dayOfWeek.value - weekStart.value) + DAYS_PER_WEEK) % DAYS_PER_WEEK
    return reference.minusDays(diff.toLong())
}

/**
 * The consecutive dates shown for a week/multi-day page.
 *
 * A 7-day page is aligned to [weekStart] so the columns are stable regardless of which day inside
 * the week is selected. Narrower pages (e.g. the 3-day phone layout) anchor directly on [anchor]
 * and page by their own width, which keeps swiping predictable without week alignment.
 */
fun visibleCalendarDays(anchor: LocalDate, weekStart: DayOfWeek, dayCount: Int): List<LocalDate> {
    val safeCount = dayCount.coerceAtLeast(1)
    val start = if (safeCount >= DAYS_PER_WEEK) weekStartDate(anchor, weekStart) else anchor
    return (0 until safeCount).map { start.plusDays(it.toLong()) }
}

/**
 * Advances [anchor] by one page in [direction] (+1 next, -1 previous). 7-day pages step a full
 * aligned week; shorter pages step by their width. Returns an anchor that
 * [visibleCalendarDays] will normalise back onto the correct page.
 */
fun pageAnchor(anchor: LocalDate, weekStart: DayOfWeek, dayCount: Int, direction: Int): LocalDate {
    val safeCount = dayCount.coerceAtLeast(1)
    val step = if (safeCount >= DAYS_PER_WEEK) DAYS_PER_WEEK else safeCount
    val base = if (safeCount >= DAYS_PER_WEEK) weekStartDate(anchor, weekStart) else anchor
    return base.plusDays((step.toLong() * direction))
}

/**
 * Clips an instant range to [day] in [zone], returning the covered second-offsets within the day
 * as elapsed second offsets within the timezone-aware local day, or null when the range does not
 * intersect the day. A DST transition day can contain 23 or 25 elapsed hours.
 */
fun clampToDaySeconds(startMs: Long, endMs: Long, day: LocalDate, zone: ZoneId): Pair<Long, Long>? {
    val dayStartMs = day.startOfDayIn(zone).toInstant().toEpochMilli()
    val dayEndMs = day.plusDays(1).startOfDayIn(zone).toInstant().toEpochMilli()
    val s = maxOf(startMs, dayStartMs)
    val e = minOf(endMs, dayEndMs)
    if (e <= s) return null
    val secondsInDay = (dayEndMs - dayStartMs) / MILLIS_PER_SECOND
    val startSec = ((s - dayStartMs) / MILLIS_PER_SECOND).coerceIn(0L, secondsInDay)
    val endSec = ((e - dayStartMs) / MILLIS_PER_SECOND).coerceIn(0L, secondsInDay)
    if (endSec <= startSec) return null
    return startSec to endSec
}

/**
 * Assigns overlap columns to [intervals] (each `startSec to endSec`, in input order).
 *
 * Returns, per input interval, `column to columnCount`: its 0-based column and the number of
 * columns used by the maximal cluster of transitively-overlapping intervals it belongs to. This is
 * the standard day-view packing so concurrent events render side by side and non-overlapping
 * events each take the full width.
 */
fun packOverlaps(intervals: List<Pair<Long, Long>>): List<Pair<Int, Int>> {
    if (intervals.isEmpty()) return emptyList()
    val order = intervals.indices.sortedWith(
        compareBy({ intervals[it].first }, { intervals[it].second }),
    )
    val column = IntArray(intervals.size)
    val columnCount = IntArray(intervals.size)

    var clusterMembers = mutableListOf<Int>()
    var clusterEnd = Long.MIN_VALUE
    // Per-column running end time within the active cluster.
    var columnEnds = mutableListOf<Long>()

    fun closeCluster() {
        val count = columnEnds.size.coerceAtLeast(1)
        clusterMembers.forEach { columnCount[it] = count }
        clusterMembers = mutableListOf()
        columnEnds = mutableListOf()
        clusterEnd = Long.MIN_VALUE
    }

    for (idx in order) {
        val (start, end) = intervals[idx]
        if (clusterMembers.isNotEmpty() && start >= clusterEnd) {
            // No overlap with the running cluster -> finalise it and begin a new one.
            closeCluster()
        }
        // Reuse the first column whose last event has ended by this start.
        var assigned = -1
        for (c in columnEnds.indices) {
            if (columnEnds[c] <= start) {
                assigned = c
                columnEnds[c] = end
                break
            }
        }
        if (assigned == -1) {
            assigned = columnEnds.size
            columnEnds.add(end)
        }
        column[idx] = assigned
        clusterMembers.add(idx)
        clusterEnd = maxOf(clusterEnd, end)
    }
    if (clusterMembers.isNotEmpty()) closeCluster()

    return intervals.indices.map { column[it] to columnCount[it] }
}

/**
 * Lays out the timed (non all-day) [events] that intersect [day] into [EventBlock]s, packing
 * overlaps and flagging midnight continuations. Events are clipped to the day; all-day events are
 * excluded here and surfaced by [allDayEventsForDay].
 */
fun layoutTimedEvents(
    events: List<DeviceCalendarEvent>,
    day: LocalDate,
    zone: ZoneId,
    settings: CalendarGridSettings = CalendarGridSettings(),
): List<EventBlock> {
    data class Clipped(val event: DeviceCalendarEvent, val startSec: Long, val endSec: Long)

    val clipped = events
        .asSequence()
        .filter { !it.allDay }
        .mapNotNull { event ->
            clampToGridSeconds(event.startUtcMs, event.endUtcMs, day, zone, settings)
                ?.let { (s, e) -> Clipped(event, s, e) }
        }
        // Stable order: earliest start first, then longest, then event id for determinism.
        .sortedWith(compareBy({ it.startSec }, { -it.endSec }, { it.event.instanceId }))
        .toList()

    if (clipped.isEmpty()) return emptyList()

    val packing = packOverlaps(clipped.map { it.startSec to it.endSec })
    val grid = calendarGridBounds(day, zone, settings)
    val gridStartMs = grid.start.toEpochMilli()
    val gridEndMs = grid.end.toEpochMilli()
    val secondsInGrid = grid.seconds.toFloat()

    return clipped.mapIndexed { i, c ->
        val startFraction = c.startSec.toFloat() / secondsInGrid
        val rawHeight = (c.endSec - c.startSec).toFloat() / secondsInGrid
        val (col, colCount) = packing[i]
        EventBlock(
            event = c.event,
            startFraction = startFraction.coerceIn(0f, 1f),
            heightFraction = rawHeight.coerceIn(MIN_BLOCK_HEIGHT_FRACTION, 1f),
            column = col,
            columnCount = colCount,
            continuesBefore = c.event.startUtcMs < gridStartMs,
            continuesAfter = c.event.endUtcMs > gridEndMs,
        )
    }
}

/**
 * Lays out tracked entries for [day], clipping entries at day boundaries and placing concurrent
 * entries in adjacent columns. Ordering is stable so the same input always produces the same
 * lanes, including after process recreation or an offline refresh.
 */
fun layoutTrackedEntries(
    entries: List<TimeEntry>,
    day: LocalDate,
    now: Instant,
    zone: ZoneId,
    settings: CalendarGridSettings = CalendarGridSettings(),
): List<TrackedEntryBlock> {
    data class Clipped(val entry: TimeEntry, val startSec: Long, val endSec: Long)

    val clipped = entries.mapNotNull { entry ->
        val (start, end) = resolveTimeEntryInterval(entry, now) ?: return@mapNotNull null
        clampToGridSeconds(start.toEpochMilli(), end.toEpochMilli(), day, zone, settings)
            ?.let { (startSec, endSec) -> Clipped(entry, startSec, endSec) }
    }.sortedWith(compareBy({ it.startSec }, { -it.endSec }, { it.entry.id }))

    val secondsInGrid = calendarGridBounds(day, zone, settings).seconds.toFloat()
    val minimumVisibleFraction =
        (Dimens.EntryMinHeight.value / calendarTotalHeight(settings).value)
            .coerceAtLeast(MIN_ENTRY_HEIGHT_FRACTION)
    val minimumVisibleSeconds = (secondsInGrid * minimumVisibleFraction).toLong().coerceAtLeast(1L)
    // Pack using the visible interval, not only the factual interval. A short entry is deliberately
    // drawn tall enough to read and tap; adjacent short entries therefore need separate lanes when
    // those minimum-height blocks would otherwise paint over each other.
    val packing = packOverlaps(
        clipped.map { item -> item.startSec to maxOf(item.endSec, item.startSec + minimumVisibleSeconds) },
    )
    return clipped.mapIndexed { index, item ->
        val (column, columnCount) = packing[index]
        TrackedEntryBlock(
            entry = item.entry,
            startFraction = item.startSec.toFloat() / secondsInGrid,
            heightFraction = ((item.endSec - item.startSec).toFloat() / secondsInGrid)
                .coerceAtLeast(minimumVisibleFraction),
            column = column,
            columnCount = columnCount,
        )
    }
}

internal fun secondsInLocalDay(day: LocalDate, zone: ZoneId): Long =
    day.plusDays(1).startOfDayIn(zone).toEpochSecond() - day.startOfDayIn(zone).toEpochSecond()

/**
 * All-day events covering [day]. The provider expresses all-day boundaries as UTC midnight, so
 * coverage is computed in UTC: an event covers [day] when its UTC start date is on/before [day]
 * and its UTC end date (exclusive) is after [day].
 */
fun allDayEventsForDay(events: List<DeviceCalendarEvent>, day: LocalDate): List<DeviceCalendarEvent> = events.filter { event ->
    if (!event.allDay) return@filter false
    val startDate = Instant.ofEpochMilli(event.startUtcMs).atZone(ZoneOffset.UTC).toLocalDate()
    // END is exclusive midnight; guard equal begin/end (single-day) by treating <= start as +1 day.
    val endInstant = Instant.ofEpochMilli(event.endUtcMs).atZone(ZoneOffset.UTC).toLocalDate()
    val endDateExclusive = if (!endInstant.isAfter(startDate)) startDate.plusDays(1) else endInstant
    !day.isBefore(startDate) && day.isBefore(endDateExclusive)
}
