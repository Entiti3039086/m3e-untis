@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.untis.m3e

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun UntisApp(vm: AppViewModel) {
    val state by vm.state.collectAsState()
    UntisTheme(state.theme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            AnimatedContent(targetState = ScreenKey.of(state), label = "screen") { key ->
                when (key) {
                    ScreenKey.BOOT -> BootScreen()
                    ScreenKey.LOGIN -> LoginScreen(state, vm)
                    ScreenKey.CLASSES -> ClassPickerScreen(state, vm)
                    ScreenKey.MAIN -> MainScaffold(state, vm)
                }
            }
        }
    }
}

enum class ScreenKey {
    BOOT, LOGIN, CLASSES, MAIN;

    companion object {
        fun of(s: UiState) = when {
            s.booting -> BOOT
            s.session == null -> LOGIN
            s.session.classId == 0 || s.choosingClass -> CLASSES
            else -> MAIN
        }
    }
}

@Composable
private fun BootScreen() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
            LoadingIndicator(Modifier.size(64.dp))
            Text("Connecting to WebUntis…", style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun MainScaffold(state: UiState, vm: AppViewModel) {
    val session = state.session ?: return
    val title = when (state.tab) {
        Tab.WEEK -> session.className.ifBlank { "Timetable" }
        Tab.NEWS -> "News"
        Tab.SETTINGS -> "Settings"
    }
    val showTemporary = state.tab == Tab.WEEK && state.temporaryClass != null
    BackHandler(enabled = showTemporary, onBack = vm::exitTemporaryClass)
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    if (showTemporary) {
                        IconButton(onClick = vm::exitTemporaryClass) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to ${session.className}",
                            )
                        }
                    }
                },
                title = {
                    if (state.tab == Tab.WEEK) {
                        WeekTitle(state, vm)
                    } else {
                        Text(title, fontWeight = FontWeight.SemiBold)
                    }
                },
                actions = {
                    if (state.tab == Tab.WEEK) {
                        IconButton(onClick = vm::thisWeek) {
                            Icon(Icons.Filled.DateRange, contentDescription = "Current week")
                        }
                    }
                    if (state.tab != Tab.SETTINGS) {
                        IconButton(onClick = vm::refresh) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                        }
                    }
                },
            )
        },
        bottomBar = {
            ShortNavigationBar {
                ShortNavigationBarItem(
                    selected = state.tab == Tab.WEEK,
                    onClick = { vm.selectTab(Tab.WEEK) },
                    icon = { Icon(Icons.Filled.DateRange, contentDescription = null) },
                    label = { Text("Week") },
                )
                ShortNavigationBarItem(
                    selected = state.tab == Tab.NEWS,
                    onClick = { vm.selectTab(Tab.NEWS) },
                    icon = { Icon(Icons.Filled.Email, contentDescription = null) },
                    label = { Text("News") },
                )
                ShortNavigationBarItem(
                    selected = state.tab == Tab.SETTINGS,
                    onClick = { vm.selectTab(Tab.SETTINGS) },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    label = { Text("Settings") },
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (state.tab) {
                Tab.WEEK -> WeekScreen(state, vm)
                Tab.NEWS -> NewsScreen(state, vm)
                Tab.SETTINGS -> SettingsScreen(state, vm)
            }
        }
    }
}

/** Timetable title: tap the class name to peek at another class without changing the default. */
@Composable
private fun WeekTitle(state: UiState, vm: AppViewModel) {
    val session = state.session ?: return
    var menu by remember { mutableStateOf(false) }
    val peeking = state.temporaryClass != null
    Box {
        Row(
            Modifier.clip(CircleShape)
                .clickable(enabled = state.classes.isNotEmpty()) { menu = true }
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    state.temporaryClass?.label ?: session.className.ifBlank { "Timetable" },
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (peeking) {
                    Text(
                        "Temporary · default ${session.className}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (state.classes.isNotEmpty()) {
                Icon(
                    Icons.Filled.KeyboardArrowDown,
                    contentDescription = "Choose class",
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            for (entity in state.classes) {
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(entity.label)
                            if (entity.id == session.classId) {
                                Text(
                                    "  default",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    onClick = {
                        menu = false
                        vm.viewClass(entity)
                    },
                )
            }
        }
    }
}

@Composable
internal fun LoadingBlock(text: String = "Loading…") {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularWavyProgressIndicator(Modifier.size(48.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 16.dp))
    }
}

@Composable
internal fun ErrorCard(message: String, onRetry: (() -> Unit)? = null) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.padding(16.dp),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Something went wrong", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(message, style = MaterialTheme.typography.bodyMedium)
            onRetry?.let {
                androidx.compose.material3.TextButton(onClick = it) { Text("Try again") }
            }
        }
    }
}

@Composable
internal fun NoticeCard(message: String) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
internal fun EmptyBlock(title: String, subtitle: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
