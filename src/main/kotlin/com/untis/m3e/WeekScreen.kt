@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.untis.m3e

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.LocalDate

@Composable
fun WeekScreen(state: UiState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        WeekSwitcher(state, vm)
        ViewModeRow(state, vm)
        if (state.viewMode == ViewMode.DAY) DayPicker(state, vm)
        if (state.notice != null) NoticeCard(state.notice)
        if (state.weekLoading) {
            LinearWavyProgressIndicator(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        when {
            state.weekError != null && state.days.isEmpty() ->
                ErrorCard(state.weekError, onRetry = vm::loadWeek)
            state.weekLoading && state.days.isEmpty() -> LoadingBlock("Loading your week…")
            state.viewMode == ViewMode.TABLE -> WeekTable(state)
            else -> WeekList(state)
        }
    }
}

@Composable
private fun WeekSwitcher(state: UiState, vm: AppViewModel) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalIconButton(onClick = { vm.shiftWeek(-1) }) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous week")
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "KW ${weekNumber(state.monday)}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                weekRangeLabel(state.monday),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FilledTonalIconButton(onClick = { vm.shiftWeek(1) }) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next week")
        }
    }
}

/** Day | Week | Table toggle; every week range is Mon–Fri. */
@Composable
private fun ViewModeRow(state: UiState, vm: AppViewModel) {
    val modes = listOf(ViewMode.DAY to "Day", ViewMode.WEEK to "Week", ViewMode.TABLE to "Table")
    SingleChoiceSegmentedButtonRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    ) {
        modes.forEachIndexed { index, (mode, label) ->
            SegmentedButton(
                selected = state.viewMode == mode,
                onClick = { vm.setViewMode(mode) },
                shape = SegmentedButtonDefaults.itemShape(index, modes.size),
            ) {
                Text(label)
            }
        }
    }
}

@Composable
private fun DayPicker(state: UiState, vm: AppViewModel) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (index in 0..4) {
            val date = state.monday.plusDays(index.toLong())
            ToggleButton(
                checked = state.selectedDay == index,
                onCheckedChange = { vm.selectDay(index) },
                modifier = Modifier.weight(1f),
                buttonSize = ToggleButtonSize.Small,
                contentPadding = PaddingValues(horizontal = 2.dp),
            ) {
                Text(
                    weekdayLabel(date),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun WeekList(state: UiState) {
    val days = if (state.viewMode == ViewMode.DAY) {
        listOfNotNull(state.days.getOrNull(state.selectedDay))
    } else {
        state.days
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        items(days, key = { it.date.toString() }) { day -> DaySection(day) }
    }
}

/** The whole Mon–Fri week at once: time bands as rows, days as columns. */
@Composable
private fun WeekTable(state: UiState) {
    val bands = remember(state.days) { weekBands(state.days.flatMap { it.lessons }) }
    var dialog by remember { mutableStateOf<List<Lesson>>(emptyList()) }

    if (bands.isEmpty()) {
        EmptyBlock("No lessons", "Nothing is scheduled for this week.")
        return
    }
    Column(Modifier.fillMaxSize()) {
        TableHeader(state.days)
        LazyColumn(Modifier.fillMaxSize()) {
            itemsIndexed(bands) { index, band ->
                TableRow(
                    band = band,
                    days = state.days,
                    // Back-to-back periods touch: no gap, no rounded corners at the seam.
                    connectedAbove = index > 0 && bands[index - 1].end == band.start,
                    connectedBelow = index < bands.lastIndex && bands[index + 1].start == band.end,
                    onClick = { dialog = it },
                )
            }
        }
    }
    if (dialog.isNotEmpty()) {
        LessonDialog(dialog) { dialog = emptyList() }
    }
}

@Composable
private fun TableHeader(days: List<DayPlan>) {
    val today = LocalDate.now()
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Spacer(Modifier.width(44.dp))
        for (day in days) {
            val isToday = day.date == today
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    weekdayLabel(day.date),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isToday) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "${day.date.dayOfMonth}.",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isToday) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun TableRow(
    band: TimeBand,
    days: List<DayPlan>,
    connectedAbove: Boolean,
    connectedBelow: Boolean,
    onClick: (List<Lesson>) -> Unit,
) {
    val cellShape = connectedShape(connectedAbove, connectedBelow, 8.dp)
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 76.dp)
            .height(IntrinsicSize.Min)
            .padding(
                start = 8.dp,
                end = 8.dp,
                top = if (connectedAbove) 0.dp else 3.dp,
                bottom = if (connectedBelow) 0.dp else 3.dp,
            ),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.width(44.dp).padding(top = 6.dp)) {
            Text(
                formatTime(band.start),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                formatTime(band.end),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for (day in days) {
            val cell = lessonsIn(day.lessons, band)
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .padding(horizontal = 1.dp)
                    .clip(cellShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .clickable(enabled = cell.isNotEmpty()) { onClick(cell) }
                    .padding(
                        start = 3.dp,
                        end = 3.dp,
                        top = if (connectedAbove) 0.dp else 3.dp,
                        bottom = if (connectedBelow) 0.dp else 3.dp,
                    ),
            ) {
                val groups = groupLessons(cell)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    groups.forEachIndexed { index, group ->
                        TableChip(
                            group = group,
                            // Chips of back-to-back periods meet without a seam.
                            connectedAbove = connectedAbove && index == 0,
                            connectedBelow = connectedBelow && index == groups.lastIndex,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TableChip(group: LessonGroup, connectedAbove: Boolean, connectedBelow: Boolean) {
    val first = group.lessons.first()
    val base = first.subjects.firstOrNull()?.name?.takeIf { it.isNotBlank() }
        ?: first.subjectLabel.takeIf { it.isNotBlank() }
        ?: first.text.takeIf { it.isNotBlank() }
        ?: "Lesson"
    val container = when {
        first.cancelled -> MaterialTheme.colorScheme.errorContainer
        first.irregular -> MaterialTheme.colorScheme.tertiaryContainer
        else -> lessonAccent(first).copy(alpha = 0.20f)
    }
    Surface(
        shape = connectedShape(connectedAbove, connectedBelow, 4.dp),
        color = container,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 6.dp, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                if (group.lessons.size > 1) "$base +${group.lessons.size - 1}" else base,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (first.cancelled) TextDecoration.LineThrough else null,
            )
        }
    }
}

@Composable
private fun LessonDialog(lessons: List<Lesson>, onDismiss: () -> Unit) {
    val first = lessons.firstOrNull() ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        title = { Text("${formatTime(first.start)} – ${formatTime(first.end)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (lesson in lessons) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            lesson.subjectLabel.ifBlank { lesson.text.ifBlank { "Lesson" } },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            textDecoration = if (lesson.cancelled) TextDecoration.LineThrough else null,
                        )
                        val details = listOf(lesson.teacherLabel, lesson.roomLabel, lesson.classes.firstOrNull()?.label.orEmpty())
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                        if (details.isNotBlank()) {
                            Text(
                                details,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (lesson.note.isNotBlank()) {
                            Text(lesson.note, style = MaterialTheme.typography.bodySmall)
                        }
                        val flags = buildList {
                            if (lesson.cancelled) add("Cancelled")
                            if (lesson.irregular) add("Changed")
                        }.joinToString(" · ")
                        if (flags.isNotBlank()) {
                            Text(flags, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun DaySection(day: DayPlan) {
    val today = day.date == LocalDate.now()
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                dayLabel(day.date),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            if (today) {
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ) {
                    Text(
                        "Today",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (day.holiday != null) {
                Text(day.holiday, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary)
            }
        }
        if (day.lessons.isEmpty()) {
            Text(
                if (day.holiday != null) "No school today" else "No lessons",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        } else {
            val groups = groupLessons(day.lessons)
            Column {
                for (index in groups.indices) {
                    val group = groups[index]
                    val previous = groups.getOrNull(index - 1)
                    val connectedAbove = previous != null && previous.end == group.start
                    if (previous != null && !connectedAbove) {
                        FreeSlotRow(previous.end, group.start)
                    }
                    val shape = connectedShape(
                        topConnected = connectedAbove,
                        bottomConnected = groups.getOrNull(index + 1)?.start == group.end,
                        radius = 16.dp,
                    )
                    if (group.lessons.size == 1) {
                        LessonCard(group.lessons[0], shape)
                    } else {
                        ParallelLessonsCard(group, shape)
                    }
                }
            }
        }
    }
}

@Composable
private fun lessonContainer(lesson: Lesson): Color = when {
    lesson.cancelled -> MaterialTheme.colorScheme.errorContainer
    lesson.irregular -> MaterialTheme.colorScheme.tertiaryContainer
    else -> MaterialTheme.colorScheme.surfaceContainerHigh
}

@Composable
private fun lessonAccent(lesson: Lesson): Color {
    val scheme = MaterialTheme.colorScheme
    if (lesson.cancelled) return scheme.error
    if (lesson.irregular) return scheme.tertiary
    val palette = listOf(scheme.primary, scheme.tertiary, scheme.secondary)
    val key = lesson.subjects.firstOrNull()?.id?.takeIf { it != 0 } ?: lesson.lsNumber
    return palette[Math.floorMod(key, palette.size)]
}

@Composable
private fun LessonCard(lesson: Lesson, shape: Shape = MaterialTheme.shapes.large) {
    Card(
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = lessonContainer(lesson)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(6.dp).fillMaxHeight().background(lessonAccent(lesson)))
            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.width(52.dp)) {
                    Text(formatTime(lesson.start), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        formatTime(lesson.end),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        lesson.subjectLabel.ifBlank { lesson.text.ifBlank { "Lesson" } },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        textDecoration = if (lesson.cancelled) TextDecoration.LineThrough else null,
                    )
                    val details = listOf(lesson.teacherLabel, lesson.roomLabel, lesson.classes.firstOrNull()?.label.orEmpty())
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                    if (details.isNotBlank()) {
                        Text(
                            details,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (lesson.note.isNotBlank()) {
                        Text(lesson.note, style = MaterialTheme.typography.bodySmall)
                    }
                    val scheme = MaterialTheme.colorScheme
                    val badges = buildList {
                        if (lesson.cancelled) add("Cancelled" to scheme.error)
                        if (lesson.irregular) add("Changed" to scheme.tertiary)
                        if (!lesson.cancelled && lesson.replacedRoom) add("Room changed" to scheme.secondary)
                    }
                    if (badges.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                            for ((label, color) in badges) Pill(label, color)
                        }
                    }
                }
            }
        }
    }
}

/** Concurrent lessons stay collapsed into one row until tapped. */
@Composable
private fun ParallelLessonsCard(group: LessonGroup, shape: Shape = MaterialTheme.shapes.large) {
    var expanded by remember(group.lessons.firstOrNull()?.date, group.start) { mutableStateOf(false) }
    val subjects = group.lessons
        .map { it.subjectLabel.ifBlank { it.text } }
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" · ")
    Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(
            onClick = { expanded = !expanded },
            shape = shape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.width(52.dp)) {
                    Text(formatTime(group.start), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        formatTime(group.end),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${group.lessons.size} parallel lessons",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (subjects.isNotBlank()) {
                        Text(
                            subjects,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (expanded) "Tap to collapse" else "Tap to expand",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Icon(
                    Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    modifier = Modifier.rotate(if (expanded) 180f else 0f),
                )
            }
        }
        if (expanded) {
            for (lesson in group.lessons) LessonCard(lesson)
        }
    }
}

/** Rounds only the corners that are not joined to a directly connected period. */
private fun connectedShape(topConnected: Boolean, bottomConnected: Boolean, radius: Dp): Shape =
    RoundedCornerShape(
        topStart = if (topConnected) 0.dp else radius,
        topEnd = if (topConnected) 0.dp else radius,
        bottomStart = if (bottomConnected) 0.dp else radius,
        bottomEnd = if (bottomConnected) 0.dp else radius,
    )

/** Free gap between two lessons of the same day, so the day reads as a real timeline. */
@Composable
private fun FreeSlotRow(from: Int, to: Int) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            "Free ${formatTime(from)} – ${formatTime(to)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun Pill(label: String, color: Color) {
    Surface(shape = CircleShape, color = color.copy(alpha = 0.16f), contentColor = color) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
