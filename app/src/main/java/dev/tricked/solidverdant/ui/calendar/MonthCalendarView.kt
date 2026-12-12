/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.ui.calendar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.tricked.solidverdant.R
import dev.tricked.solidverdant.data.model.Client
import dev.tricked.solidverdant.data.model.Project
import dev.tricked.solidverdant.data.model.Task
import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.repository.TimeEntryRepository.EntrySyncStatus
import dev.tricked.solidverdant.domain.time.inZone
import dev.tricked.solidverdant.domain.time.isRunningTimeEntry
import dev.tricked.solidverdant.ui.components.EntryBlock
import dev.tricked.solidverdant.ui.components.LoadingState
import dev.tricked.solidverdant.ui.localization.appLocale
import dev.tricked.solidverdant.ui.theme.Dimens
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle

@Composable
fun MonthCalendarView(
    state: CalendarUiState,
    onSelectDate: (LocalDate) -> Unit,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onEntryClick: (TimeEntry) -> Unit,
    onMoveEntry: (TimeEntry, String, String) -> Unit = { _, _, _ -> },
    onCreateRange: (CalendarTimeRange) -> Unit = {},
    modifier: Modifier = Modifier,
    projects: List<Project> = emptyList(),
    tasks: List<Task> = emptyList(),
    clients: List<Client> = emptyList(),
    syncStatusByEntryId: Map<String, EntrySyncStatus> = emptyMap(),
) {
    var monthExpanded by remember { mutableStateOf(true) }
    val locale = appLocale()
    val selectedEntries = state.bucketsByDate[state.selectedDate]?.entries.orEmpty()
    val hasRunningEntry = remember(selectedEntries) { selectedEntries.any(::isRunningTimeEntry) }
    // Only a running block and the now line read the per-second clock; the rest follows the minute.
    val clock = rememberCalendarClock(secondPrecision = hasRunningEntry)
    val minuteNow by rememberCalendarMinute(clock)
    val initialScrollHours = calendarInitialScrollHours(minuteNow, state.zone, state.calendarSettings).toFloat()
    val timelineInitialScroll = with(LocalDensity.current) {
        (calendarHourHeight(state.calendarSettings) * initialScrollHours).roundToPx()
    }
    val timelineScrollState = rememberScrollState(initial = timelineInitialScroll)
    val selectedDateTitle = remember(state.selectedDate, locale) {
        state.selectedDate.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale))
    }
    Column(modifier = modifier.fillMaxWidth().padding(Dimens.Space12)) {
        if (!monthExpanded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { monthExpanded = true }
                    .padding(horizontal = Dimens.Space4, vertical = Dimens.Space8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    selectedDateTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Icon(
                    Icons.Default.CalendarMonth,
                    contentDescription = stringResource(R.string.calendar_show_month),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }

        AnimatedVisibility(
            visible = monthExpanded,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            MonthCalendarGrid(
                state = state,
                locale = locale,
                onPreviousMonth = onPreviousMonth,
                onNextMonth = onNextMonth,
                onSelectDate = onSelectDate,
                onCollapse = { monthExpanded = false },
                today = minuteNow.inZone(state.zone).toLocalDate(),
            )
        }

        SelectedDayEntries(
            state = state,
            selectedDateTitle = selectedDateTitle,
            monthExpanded = monthExpanded,
            projects = projects,
            tasks = tasks,
            clients = clients,
            scrollState = timelineScrollState,
            onEntryClick = onEntryClick,
            syncStatusByEntryId = syncStatusByEntryId,
            onMoveEntry = onMoveEntry,
            onCreateRange = onCreateRange,
            now = minuteNow,
            clock = clock,
            settings = state.calendarSettings,
        )
    }
}

@Composable
private fun MonthCalendarGrid(
    state: CalendarUiState,
    locale: java.util.Locale,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectDate: (LocalDate) -> Unit,
    onCollapse: () -> Unit,
    today: LocalDate,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            IconButton(onClick = onPreviousMonth) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = stringResource(R.string.calendar_previous_month),
                )
            }
            Text(
                text = stringResource(
                    R.string.calendar_month_header,
                    state.visibleMonth.month.getDisplayName(TextStyle.FULL, locale),
                    state.visibleMonth.year,
                ),
                style = MaterialTheme.typography.titleMedium,
            )
            IconButton(onClick = onNextMonth) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = stringResource(R.string.calendar_next_month),
                )
            }
        }
        if (state.isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.Space4))
        }
        Column(Modifier.calendarSwipePaging(onPrevious = onPreviousMonth, onNext = onNextMonth)) {
            MonthCalendarGridWeeks(state, today, onSelectDate, onCollapse)
        }
    }
}

@Composable
private fun MonthCalendarGridWeeks(state: CalendarUiState, today: LocalDate, onSelectDate: (LocalDate) -> Unit, onCollapse: () -> Unit) {
    val weeks = remember(state.visibleMonth, state.weekStart) { monthGridWeeks(state.visibleMonth, state.weekStart) }
    val maxSeconds = remember(state.bucketsByDate) { state.bucketsByDate.values.maxOfOrNull { it.totalSeconds } ?: 0L }
    weeks.forEach { week ->
        Row(modifier = Modifier.fillMaxWidth()) {
            week.forEach { day ->
                MonthCalendarDay(
                    day = day,
                    state = state,
                    maxSeconds = maxSeconds,
                    today = today,
                    onSelectDate = onSelectDate,
                    onCollapse = onCollapse,
                )
            }
        }
    }
}

@Composable
private fun RowScope.MonthCalendarDay(
    day: LocalDate,
    state: CalendarUiState,
    maxSeconds: Long,
    today: LocalDate,
    onSelectDate: (LocalDate) -> Unit,
    onCollapse: () -> Unit,
) {
    val bucket = state.bucketsByDate[day]
    val inMonth = java.time.YearMonth.from(day) == state.visibleMonth
    val selected = day == state.selectedDate
    val isToday = day == today
    val intensity = monthHeatIntensity(bucket?.totalSeconds ?: 0L, maxSeconds)
    val colors = MaterialTheme.colorScheme
    // Grey cards like the entry cards; tracked days warm toward the accent by their share of the
    // busiest day, and the selected day takes the accent itself.
    val background = when {
        selected -> colors.primary
        else -> lerp(colors.surfaceContainerHighest, colors.primaryContainer, intensity * MONTH_HEAT_MAX)
    }
    val dateColor = when {
        selected -> colors.onPrimary
        isToday -> colors.primary
        inMonth -> colors.onSurface
        else -> colors.onSurfaceVariant
    }
    val totalColor = if (selected) colors.onPrimary else colors.onSurfaceVariant
    Column(
        modifier = Modifier
            .weight(1f)
            .aspectRatio(1f)
            .padding(Dimens.Space2)
            .clip(MaterialTheme.shapes.small)
            .background(background)
            .clickable {
                onSelectDate(day)
                onCollapse()
            }
            .testTag("day-cell-$day"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = day.dayOfMonth.toString(),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (selected || isToday) FontWeight.Bold else FontWeight.Normal,
            color = dateColor,
        )
        bucket?.let {
            Text(
                text = formatDuration(it.totalSeconds),
                style = MaterialTheme.typography.labelSmall,
                color = totalColor,
            )
        }
    }
}

@Composable
private fun ColumnScope.SelectedDayEntries(
    state: CalendarUiState,
    selectedDateTitle: String,
    monthExpanded: Boolean,
    projects: List<Project>,
    tasks: List<Task>,
    clients: List<Client>,
    scrollState: ScrollState,
    onEntryClick: (TimeEntry) -> Unit,
    syncStatusByEntryId: Map<String, EntrySyncStatus>,
    onMoveEntry: (TimeEntry, String, String) -> Unit,
    onCreateRange: (CalendarTimeRange) -> Unit,
    now: Instant,
    clock: State<Instant>,
    settings: CalendarGridSettings = CalendarGridSettings(),
) {
    val entries = state.bucketsByDate[state.selectedDate]?.entries.orEmpty()
    if (monthExpanded) {
        Text(
            text = selectedDateTitle,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = Dimens.Space16, bottom = Dimens.Space8),
        )
    }
    when {
        entries.isEmpty() && state.isLoading -> LoadingState(label = stringResource(R.string.calendar_loading_entries))
        entries.isEmpty() -> DayTimeline(
            day = state.selectedDate,
            entries = emptyList(),
            projects = projects,
            tasks = tasks,
            clients = clients,
            zone = state.zone,
            settings = settings,
            scrollState = scrollState,
            fillViewport = true,
            onEntryClick = onEntryClick,
            syncStatusByEntryId = syncStatusByEntryId,
            onMoveEntry = onMoveEntry,
            onCreateRange = onCreateRange,
            now = now,
            clock = clock,
            modifier = Modifier.weight(1f),
        )
        !monthExpanded -> DayTimeline(
            day = state.selectedDate,
            entries = entries,
            projects = projects,
            tasks = tasks,
            clients = clients,
            zone = state.zone,
            settings = settings,
            scrollState = scrollState,
            fillViewport = true,
            onEntryClick = onEntryClick,
            syncStatusByEntryId = syncStatusByEntryId,
            onMoveEntry = onMoveEntry,
            onCreateRange = onCreateRange,
            now = now,
            clock = clock,
            modifier = Modifier.weight(1f),
        )
        else -> LazyColumn(modifier = Modifier.fillMaxWidth()) {
            item(key = state.selectedDate) {
                DayTimeline(
                    day = state.selectedDate,
                    entries = entries,
                    projects = projects,
                    tasks = tasks,
                    clients = clients,
                    zone = state.zone,
                    settings = settings,
                    scrollState = scrollState,
                    onEntryClick = onEntryClick,
                    syncStatusByEntryId = syncStatusByEntryId,
                    onMoveEntry = onMoveEntry,
                    onCreateRange = onCreateRange,
                    now = now,
                    clock = clock,
                )
            }
        }
    }
}

/**
 * Single-day vertical timeline for the selected day. Shares the week grid's hour gutter/gridlines
 * ([HourGridlines]), entry treatment ([EntryBlock]) and current-time marker ([CurrentTimeMarker])
 * so a day rendered here is visually identical to the same day inside the week grid.
 */
@Composable
fun DayTimeline(
    day: LocalDate,
    entries: List<TimeEntry>,
    projects: List<Project>,
    tasks: List<Task>,
    clients: List<Client> = emptyList(),
    zone: ZoneId,
    now: Instant,
    settings: CalendarGridSettings = CalendarGridSettings(),
    onEntryClick: (TimeEntry) -> Unit,
    syncStatusByEntryId: Map<String, EntrySyncStatus> = emptyMap(),
    onMoveEntry: (TimeEntry, String, String) -> Unit = { _, _, _ -> },
    onCreateRange: (CalendarTimeRange) -> Unit = {},
    modifier: Modifier = Modifier,
    scrollState: ScrollState? = null,
    fillViewport: Boolean = false,
    /** A live clock for a running entry's height and the now line; [now] is used when absent. */
    clock: State<Instant>? = null,
) {
    val today = now.inZone(zone).toLocalDate()
    val fallbackClock = rememberUpdatedState(now)
    val liveClock = clock ?: fallbackClock
    // Laid out once per data change; with a running entry, once a minute.
    val layoutKey = calendarLayoutClockKey(entries, now)
    val blocks = remember(entries, day, zone, settings, layoutKey) { layoutTrackedEntries(entries, day, now, zone, settings) }
    val initialScrollHours = calendarInitialScrollHours(now, zone, settings).toFloat()
    val initialScroll = with(LocalDensity.current) {
        (calendarHourHeight(settings) * initialScrollHours).roundToPx()
    }
    val effectiveScrollState = scrollState ?: rememberScrollState(initial = initialScroll)
    val projectsById = remember(projects) { projects.associateBy { it.id } }
    val tasksById = remember(tasks) { tasks.associateBy { it.id } }
    val clientsById = remember(clients) { clients.associateBy { it.id } }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .then(if (fillViewport) Modifier.fillMaxHeight() else Modifier.height(520.dp))
            .verticalScroll(effectiveScrollState),
    ) {
        val totalHeight = calendarTotalHeight(settings)
        val entryAreaWidth = maxWidth - CalendarGutterWidth - Dimens.Space2
        Box(modifier = Modifier.fillMaxWidth().height(totalHeight)) {
            HourGridlines(settings = settings)
            CalendarTimeSelectionLayer(
                day = day,
                zone = zone,
                settings = settings,
                onSelectionComplete = onCreateRange,
                modifier = Modifier.padding(start = CalendarGutterWidth),
            )

            val density = LocalDensity.current
            val gridHeightPx = with(density) { totalHeight.toPx() }
            val entryAreaWidthPx = with(density) { entryAreaWidth.toPx() }
            blocks.forEach { block ->
                val entry = block.entry
                val project = projectsById[entry.projectId]
                val slotWidth = entryAreaWidth / block.columnCount.coerceAtLeast(1)
                key(entry.id) {
                    CalendarEntryBlockItem(
                        block = block,
                        day = day,
                        zone = zone,
                        settings = settings,
                        clock = liveClock,
                        totalHeight = totalHeight,
                        gridHeightPx = gridHeightPx,
                        columnWidthPx = entryAreaWidthPx,
                        dayIndex = 0,
                        dayCount = 1,
                        project = project,
                        task = tasksById[entry.taskId],
                        client = project?.clientId?.let(clientsById::get),
                        syncStatus = syncStatusByEntryId[entry.id],
                        testTag = "entry-row-${entry.id}",
                        showBreakSubtitle = false,
                        formatOpenDuration = ::formatDuration,
                        onEntryClick = onEntryClick,
                        onMoveEntry = onMoveEntry,
                        modifier = Modifier
                            .offset(x = CalendarGutterWidth + (slotWidth * block.column), y = totalHeight * block.startFraction)
                            .width(slotWidth)
                            .padding(end = Dimens.Space1),
                    )
                }
            }

            if (day == today) {
                CurrentTimeMarker(
                    clock = liveClock,
                    day = day,
                    zone = zone,
                    settings = settings,
                    modifier = Modifier.padding(start = CalendarGutterWidth),
                )
            }
        }
    }
}

/**
 * A day's share of the busiest loaded day, 0..1. When no loaded day has work time (only breaks or
 * empty days) every day is 0 rather than a NaN colour from dividing by zero.
 */
internal fun monthHeatIntensity(seconds: Long, maxSeconds: Long): Float =
    if (maxSeconds <= 0L) 0f else (seconds.toFloat() / maxSeconds).coerceIn(0f, 1f)

/** How far the busiest day blends from the grey card toward the accent container. */
private const val MONTH_HEAT_MAX = 0.7f
