package com.untis.m3e

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

enum class Tab { WEEK, NEWS, SETTINGS }

enum class ViewMode { DAY, WEEK, TABLE }

data class DayPlan(val date: LocalDate, val holiday: String?, val lessons: List<Lesson>)

data class UiState(
    val booting: Boolean = true,
    val tab: Tab = Tab.WEEK,
    val theme: ThemePrefs = ThemePrefs(),
    val session: Session? = null,
    val choosingClass: Boolean = false,
    // login
    val query: String = "",
    val schools: List<School> = emptyList(),
    val searching: Boolean = false,
    val searchError: String? = null,
    val school: School? = null,
    val username: String = "",
    val password: String = "",
    val signingIn: Boolean = false,
    val loginError: String? = null,
    val classes: List<Entity> = emptyList(),
    // week
    val monday: LocalDate = mondayOf(LocalDate.now()),
    /** Class peeked at temporarily; the stored session class stays untouched. */
    val temporaryClass: Entity? = null,
    val viewMode: ViewMode = ViewMode.WEEK,
    val selectedDay: Int = todayIndex(),
    val plan: WeekPlan? = null,
    val days: List<DayPlan> = emptyList(),
    val weekLoading: Boolean = false,
    val weekError: String? = null,
    val notice: String? = null,
    // news
    val news: List<NewsItem> = emptyList(),
    val newsLoading: Boolean = false,
    val newsError: String? = null,
)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UiState(theme = SettingsStore.load(app)))
    val state = _state.asStateFlow()

    private var client: UntisClient? = null
    private var searchJob: Job? = null
    private var weekJob: Job? = null
    private var historyJob: Job? = null

    init {
        boot()
    }

    // ---- boot / session ----

    private fun boot() {
        val saved = SessionStore.load(getApplication()) ?: run {
            _state.update { it.copy(booting = false) }
            return
        }
        viewModelScope.launch {
            val c = UntisClient(saved)
            try {
                c.connect()
                client = c
                val live = saved.copy(personId = c.personId, personType = c.personType)
                val classes = runCatching { c.classes() }.getOrDefault(emptyList())
                _state.update { it.copy(booting = false, session = live, classes = classes) }
                loadWeek()
                loadNews()
                maybeStartHistoryBackfill(live)
            } catch (e: Exception) {
                if (e is UntisException && e.kind == UntisException.Kind.AUTH) {
                    SessionStore.clear(getApplication())
                }
                _state.update {
                    it.copy(
                        booting = false,
                        school = School("", saved.loginName, saved.server, saved.schoolName, ""),
                        username = saved.username,
                        loginError = "Could not reconnect. Please sign in again.",
                    )
                }
            }
        }
    }

    private fun onExpired() {
        val s = _state.value.session
        SessionStore.clear(getApplication())
        client = null
        _state.update {
            UiState(
                booting = false,
                theme = it.theme,
                school = s?.let { School("", it.loginName, it.server, it.schoolName, "") },
                username = s?.username.orEmpty(),
                loginError = "Your WebUntis session expired. Please sign in again.",
            )
        }
    }

    // ---- login ----

    fun onQueryChange(q: String) {
        _state.update { it.copy(query = q, searchError = null) }
        searchJob?.cancel()
        if (q.trim().length < 2) {
            _state.update { it.copy(schools = emptyList(), searching = false) }
            return
        }
        searchJob = viewModelScope.launch {
            delay(450) // debounce, like the desktop client
            _state.update { it.copy(searching = true) }
            try {
                val found = SchoolSearch.search(q)
                _state.update { it.copy(searching = false, schools = found) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(searching = false, schools = emptyList(), searchError = message(e)) }
            }
        }
    }

    fun selectSchool(school: School) {
        searchJob?.cancel()
        _state.update { it.copy(school = school, schools = emptyList(), query = "", loginError = null) }
    }

    fun backToSearch() {
        _state.update { it.copy(school = null, loginError = null) }
    }

    fun onUsernameChange(v: String) = _state.update { it.copy(username = v, loginError = null) }

    fun onPasswordChange(v: String) = _state.update { it.copy(password = v, loginError = null) }

    fun signIn() {
        val s = _state.value
        val school = s.school ?: return
        if (s.signingIn) return
        if (s.username.isBlank() || s.password.isBlank()) {
            _state.update { it.copy(loginError = "Enter your username and password.") }
            return
        }
        _state.update { it.copy(signingIn = true, loginError = null) }
        viewModelScope.launch {
            val remembered = withContext(Dispatchers.IO) {
                SessionStore.load(getApplication())?.takeIf { it.loginName == school.loginName }
            }
            val session = Session(
                server = school.server,
                loginName = school.loginName,
                schoolName = school.displayName,
                username = s.username.trim(),
                password = s.password,
                classId = remembered?.classId ?: 0,
                className = remembered?.className.orEmpty(),
            )
            val c = UntisClient(session)
            try {
                c.connect()
                val classes = c.classes()
                if (classes.isEmpty()) {
                    throw UntisException(UntisException.Kind.AUTH, "This account has no classes.")
                }
                client = c
                val live = session.copy(personId = c.personId, personType = c.personType)
                val picked = classes.firstOrNull { it.id == live.classId }
                _state.update {
                    it.copy(
                        signingIn = false,
                        loginError = null,
                        session = live,
                        classes = classes,
                        tab = Tab.WEEK,
                        monday = mondayOf(LocalDate.now()),
                    )
                }
                if (picked != null) pickClass(picked) else _state.update { it.copy(choosingClass = true) }
            } catch (e: Exception) {
                client = null
                _state.update { it.copy(signingIn = false, loginError = message(e)) }
            }
        }
    }

    /** Shows [entity]'s timetable only; picking the default class clears the peek. */
    fun viewClass(entity: Entity) {
        val session = _state.value.session ?: return
        _state.update {
            it.copy(
                temporaryClass = entity.takeIf { c -> c.id != session.classId },
                days = emptyList(),
                plan = null,
                weekError = null,
            )
        }
        loadWeek()
    }

    fun exitTemporaryClass() {
        if (_state.value.temporaryClass == null) return
        _state.update { it.copy(temporaryClass = null, days = emptyList(), plan = null, weekError = null) }
        loadWeek()
    }

    private fun activeClassId(session: Session): Int =
        _state.value.temporaryClass?.id ?: session.classId

    fun openClassPicker() {
        _state.update { it.copy(choosingClass = true) }
    }

    fun cancelClassPicker() {
        _state.update { it.copy(choosingClass = false) }
    }

    fun pickClass(entity: Entity) {
        val s = _state.value.session ?: return
        val updated = s.copy(classId = entity.id, className = entity.label)
        // First pick after sign-in lands on the timetable; a later change keeps the current tab.
        val firstPick = s.classId == 0
        _state.update {
            it.copy(
                session = updated,
                temporaryClass = null,
                choosingClass = false,
                tab = if (firstPick) Tab.WEEK else it.tab,
            )
        }
        viewModelScope.launch(Dispatchers.IO) { SessionStore.save(getApplication(), updated) }
        loadWeek()
        loadNews()
    }

    // ---- timetable ----

    fun setThemeMode(mode: ThemeMode) = updateTheme { it.copy(mode = mode) }

    fun setPalette(palette: PalettePreset) = updateTheme { it.copy(palette = palette) }

    fun setOledBlack(on: Boolean) = updateTheme { it.copy(oledBlack = on) }

    private fun updateTheme(change: (ThemePrefs) -> ThemePrefs) {
        val theme = change(_state.value.theme)
        _state.update { it.copy(theme = theme) }
        viewModelScope.launch(Dispatchers.IO) { SettingsStore.save(getApplication(), theme) }
    }

    fun setViewMode(mode: ViewMode) = _state.update { it.copy(viewMode = mode) }

    fun selectDay(index: Int) = _state.update { it.copy(selectedDay = index.coerceIn(0, 4)) }

    fun shiftWeek(weeks: Long) {
        _state.update {
            it.copy(monday = it.monday.plusWeeks(weeks), days = emptyList(), weekError = null)
        }
        loadWeek()
    }

    fun thisWeek() {
        _state.update {
            it.copy(
                monday = mondayOf(LocalDate.now()),
                selectedDay = todayIndex(),
                days = emptyList(),
                weekError = null,
            )
        }
        loadWeek()
    }

    fun loadWeek() {
        val session = _state.value.session ?: return
        val classId = activeClassId(session)
        if (classId == 0) return
        val c = client ?: return
        val monday = _state.value.monday
        weekJob?.cancel()
        weekJob = viewModelScope.launch {
            _state.update { it.copy(weekLoading = true, weekError = null, notice = null) }
            try {
                val master = c.master()
                val lessons = c.week(classId, monday)
                val substitutions = c.substitutions(classId, monday)
                val plan = WeekPlan(lessons, substitutions, master, System.currentTimeMillis())
                withContext(Dispatchers.IO) {
                    WeekCache.save(getApplication(), session, classId, monday, plan)
                }
                if (_state.value.monday != monday || activeClassId(session) != classId) return@launch
                _state.update {
                    it.copy(
                        weekLoading = false,
                        plan = plan,
                        days = buildDays(plan, monday),
                        notice = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is UntisException && e.kind == UntisException.Kind.EXPIRED) {
                    onExpired()
                    return@launch
                }
                val cached = withContext(Dispatchers.IO) {
                    WeekCache.load(getApplication(), session, classId, monday)
                }
                if (_state.value.monday != monday || activeClassId(session) != classId) return@launch
                if (cached != null) {
                    _state.update {
                        it.copy(
                            weekLoading = false,
                            plan = cached,
                            days = buildDays(cached, monday),
                            notice = "Offline – showing the last saved timetable.",
                        )
                    }
                } else {
                    _state.update { it.copy(weekLoading = false, weekError = message(e)) }
                }
            }
        }
    }

    // ---- news ----

    fun loadNews(force: Boolean = false) {
        val c = client ?: return
        if (_state.value.newsLoading && !force) return
        viewModelScope.launch {
            _state.update { it.copy(newsLoading = true, newsError = null) }
            try {
                val items = c.news()
                _state.update { it.copy(newsLoading = false, news = items) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A news-only 401 must not sign the user out; the next timetable load decides.
                _state.update { it.copy(newsLoading = false, newsError = message(e)) }
            }
        }
    }

    // ---- history log ----

    private fun maybeStartHistoryBackfill(session: Session) {
        val settings = LogSettingsStore.load(getApplication())
        if (!settings.enabled) return
        val c = client ?: return
        val classIds = when (settings.scope) {
            LogScope.DEFAULT_CLASS -> listOf(session.classId)
            LogScope.ALL_CLASSES -> _state.value.classes.map { it.id }
        }
        if (classIds.isEmpty() || classIds.contains(0)) return
        historyJob?.cancel()
        historyJob = viewModelScope.launch(Dispatchers.IO) {
            HistoryLogger.backfill(
                getApplication(),
                c,
                session,
                classIds,
                retentionDays = settings.retention.days,
            )
        }
    }

    fun setLogEnabled(enabled: Boolean) {
        val current = LogSettingsStore.load(getApplication())
        val updated = current.copy(enabled = enabled)
        viewModelScope.launch(Dispatchers.IO) { LogSettingsStore.save(getApplication(), updated) }
        if (enabled) {
            val s = _state.value.session ?: return
            maybeStartHistoryBackfill(s)
        } else {
            historyJob?.cancel()
        }
    }

    fun setLogRetention(retention: LogRetention) {
        val current = LogSettingsStore.load(getApplication())
        val updated = current.copy(retention = retention)
        viewModelScope.launch(Dispatchers.IO) { LogSettingsStore.save(getApplication(), updated) }
        if (current.enabled) {
            val s = _state.value.session ?: return
            maybeStartHistoryBackfill(s)
        }
    }

    fun setLogScope(scope: LogScope) {
        val current = LogSettingsStore.load(getApplication())
        val updated = current.copy(scope = scope)
        viewModelScope.launch(Dispatchers.IO) { LogSettingsStore.save(getApplication(), updated) }
        if (current.enabled) {
            val s = _state.value.session ?: return
            maybeStartHistoryBackfill(s)
        }
    }

    // ---- misc ----

    fun selectTab(tab: Tab) {
        _state.update { it.copy(tab = tab) }
        if (tab == Tab.NEWS && _state.value.news.isEmpty()) loadNews()
    }

    fun refresh() {
        val c = client ?: return
        viewModelScope.launch {
            c.clearCache()
            loadWeek()
            loadNews(force = true)
        }
    }

    fun logout() {
        val c = client
        viewModelScope.launch {
            c?.logout()
            SessionStore.clear(getApplication())
            client = null
            _state.update { UiState(booting = false, theme = it.theme) }
        }
    }

    private fun message(e: Throwable): String =
        (e as? UntisException)?.message ?: e.message ?: "Unexpected error."
}

/** Index 0..4 of today within its week; weekends fall back to Friday. */
internal fun todayIndex(): Int = (LocalDate.now().dayOfWeek.value - 1).coerceIn(0, 4)

/** Lessons + substitution rows for Mon–Fri, with substitution duplicates suppressed (§8). */
internal fun buildDays(plan: WeekPlan, monday: LocalDate): List<DayPlan> {
    val lessonKeys = plan.lessons.map { Triple(it.date, it.start, it.end) }.toSet()
    val extra = plan.substitutions.filter { Triple(it.date, it.start, it.end) !in lessonKeys }
    return (0..4).map { offset ->
        val date = monday.plusDays(offset.toLong())
        val dayInt = dateToInt(date)
        DayPlan(
            date = date,
            holiday = plan.master.holidayOn(dayInt),
            lessons = (plan.lessons + extra)
                .filter { it.date == dayInt }
                .sortedWith(compareBy({ it.start }, { it.end })),
        )
    }
}