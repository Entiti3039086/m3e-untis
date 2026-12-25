package com.untis.m3e

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val CLIENT_NAME = "untis-native/0.1"

data class School(
    val id: String,
    val loginName: String,
    val server: String,
    val displayName: String,
    val address: String,
)

data class Entity(
    val id: Int = 0,
    val name: String = "",
    val longName: String = "",
    /** orgid/orgname on a timetable entry mean "this replaced X" (§7.3). */
    val orgName: String = "",
) {
    val label: String get() = longName.ifBlank { name }
    val changeLabel: String get() = if (orgName.isNotBlank()) "$orgName → $name" else label
}

data class Holiday(val name: String, val start: Int, val end: Int)

data class MasterData(
    val teachers: List<Entity> = emptyList(),
    val subjects: List<Entity> = emptyList(),
    val rooms: List<Entity> = emptyList(),
    val holidays: List<Holiday> = emptyList(),
) {
    fun holidayOn(date: Int): String? =
        holidays.firstOrNull { date in it.start..it.end }?.name
}

data class Lesson(
    val date: Int = 0,
    val start: Int = 0,
    val end: Int = 0,
    val code: String = "",
    val lsNumber: Int = 0,
    val text: String = "",
    val substText: String = "",
    val info: String = "",
    val classes: List<Entity> = emptyList(),
    val teachers: List<Entity> = emptyList(),
    val subjects: List<Entity> = emptyList(),
    val rooms: List<Entity> = emptyList(),
) {
    val cancelled: Boolean get() = code.equals("cancelled", ignoreCase = true)
    val irregular: Boolean get() = code.equals("irregular", ignoreCase = true)
    val replacedRoom: Boolean get() = rooms.any { it.orgName.isNotBlank() }

    val subjectLabel: String get() = subjects.firstOrNull()?.label.orEmpty()
    val teacherLabel: String get() = teachers.firstOrNull()?.changeLabel.orEmpty()
    val roomLabel: String get() = rooms.firstOrNull()?.changeLabel.orEmpty()
    val note: String get() = listOf(substText, info, text).firstOrNull { it.isNotBlank() }.orEmpty()
}

/** One distinct lesson time; a row of the week table. */
data class TimeBand(val start: Int, val end: Int)

/**
 * Table rows across the whole week: every distinct lesson time, never merged. Times stay
 * comparable across days, so a free period shows as an empty cell at the very same row.
 */
internal fun weekBands(lessons: List<Lesson>): List<TimeBand> =
    lessons.filter { it.start < it.end }
        .map { TimeBand(it.start, it.end) }
        .distinct()
        .sortedWith(compareBy({ it.start }, { it.end }))

/** Lessons of one day that occupy exactly this time. */
internal fun lessonsIn(lessons: List<Lesson>, band: TimeBand): List<Lesson> =
    lessons.filter { it.start == band.start && it.end == band.end }

/** Lessons that run at overlapping times, collapsed to one row until the user expands it. */
data class LessonGroup(val start: Int, val end: Int, val lessons: List<Lesson>)

internal fun groupLessons(lessons: List<Lesson>): List<LessonGroup> {
    val groups = ArrayList<LessonGroup>()
    for (lesson in lessons.sortedWith(compareBy({ it.start }, { it.end }))) {
        val last = groups.lastOrNull()
        if (last != null && lesson.start < last.end) {
            groups[groups.size - 1] =
                LessonGroup(last.start, maxOf(last.end, lesson.end), last.lessons + lesson)
        } else {
            groups += LessonGroup(lesson.start, lesson.end, listOf(lesson))
        }
    }
    return groups
}

data class NewsItem(
    val title: String = "",
    val body: String = "",
    val author: String = "",
    val date: String = "",
    val pinned: Boolean = false,
)

data class Session(
    val server: String = "",
    val loginName: String = "",
    val schoolName: String = "",
    val username: String = "",
    val password: String = "",
    val classId: Int = 0,
    val className: String = "",
    val personId: Int = 0,
    val personType: Int = 0,
)

data class WeekPlan(
    val lessons: List<Lesson> = emptyList(),
    val substitutions: List<Lesson> = emptyList(),
    val master: MasterData = MasterData(),
    val savedAt: Long = 0L,
)

// ---- date / time helpers (Untis encodings: date YYYYMMDD int, time HHMM int, weekday 1=Mon) ----

fun dateToInt(d: LocalDate): Int = d.year * 10000 + d.monthValue * 100 + d.dayOfMonth

fun intToDate(i: Int): LocalDate =
    runCatching { LocalDate.of(i / 10000, (i / 100) % 100, i % 100) }.getOrElse { LocalDate.now() }

fun mondayOf(d: LocalDate): LocalDate = d.minusDays((d.dayOfWeek.value - 1).toLong())

fun formatTime(v: Int): String = "%02d:%02d".format(v / 100, v % 100)

fun weekdayLabel(d: LocalDate): String =
    d.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.getDefault())

fun dayLabel(d: LocalDate): String = "${weekdayLabel(d)} ${d.dayOfMonth}."

fun weekRangeLabel(monday: LocalDate): String {
    val friday = monday.plusDays(4)
    val fmt = DateTimeFormatter.ofPattern("d. MMM", Locale.getDefault())
    return "${monday.format(fmt)} – ${friday.format(fmt)}"
}

fun weekNumber(monday: LocalDate): Int =
    monday.get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear())

// ---- JSON parsing (tolerant: servers omit fields and send null instead of []) ----

private fun JSONObject.str(key: String): String {
    if (!has(key) || isNull(key)) return ""
    return optString(key)
}

private fun JSONObject.arr(key: String): JSONArray =
    if (!has(key) || isNull(key)) JSONArray() else optJSONArray(key) ?: JSONArray()

internal fun entityOf(o: JSONObject): Entity = Entity(
    id = o.optInt("id"),
    name = o.str("name"),
    longName = o.str("longName").ifBlank { o.str("longname") }.ifBlank { o.str("long_name") },
    orgName = o.str("orgname"),
)

internal fun entitiesOf(a: JSONArray?): List<Entity> =
    (0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it) }.map(::entityOf)

internal fun parseSchools(body: String): List<School> {
    val schools = JSONObject(body).optJSONObject("result")?.optJSONArray("schools") ?: return emptyList()
    return (0 until schools.length()).mapNotNull { schools.optJSONObject(it) }.mapNotNull { o ->
        val login = o.str("loginName")
        val server = o.str("server")
        if (login.isBlank() || server.isBlank()) return@mapNotNull null
        School(
            id = o.str("schoolId").ifBlank { o.str("id") },
            loginName = login,
            server = server,
            displayName = o.str("displayName").ifBlank { login },
            address = o.str("address"),
        )
    }
}

internal fun parseLessons(a: JSONArray, date: Int): List<Lesson> =
    (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
        Lesson(
            date = o.optInt("date", date),
            start = o.optInt("startTime"),
            end = o.optInt("endTime"),
            code = o.str("code"),
            lsNumber = o.optInt("lsnumber"),
            text = o.str("lstext"),
            substText = o.str("substText"),
            info = o.str("info"),
            classes = entitiesOf(o.optJSONArray("kl")),
            teachers = entitiesOf(o.optJSONArray("te")),
            subjects = entitiesOf(o.optJSONArray("su")),
            rooms = entitiesOf(o.optJSONArray("ro")),
        )
    }

internal fun parseHolidays(a: JSONArray): List<Holiday> =
    (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
        Holiday(it.str("name"), it.optInt("startDate"), it.optInt("endDate"))
    }

internal fun parseNews(body: String): List<NewsItem> {
    val root = runCatching { JSONObject(body) }.getOrNull()
    val data = root?.optJSONObject("data") ?: root
    val arrays = ArrayList<Pair<JSONArray, Boolean>>()
    fun pick(o: JSONObject?, key: String, pinned: Boolean) {
        o?.optJSONArray(key)?.let { arrays += it to pinned }
    }
    pick(data, "messagesOfDay", true)
    for (key in listOf("newsWidgetData", "news", "announcements", "messages")) pick(data, key, false)
    if (arrays.isEmpty()) runCatching { arrays += JSONArray(body) to false }
    if (arrays.isEmpty() && root != null) arrays.add(JSONArray().put(root) to false)

    val seen = HashSet<String>()
    return arrays.flatMap { (arr, pinned) ->
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { o ->
            val title = listOf("title", "subject", "headline").firstNonBlank(o)
            val text = listOf("text", "content", "message", "body", "description").firstNonBlank(o)
            if (title.isBlank() && text.isBlank()) return@mapNotNull null
            if (!seen.add("$title|$text")) return@mapNotNull null
            NewsItem(
                title = cleanText(title),
                body = cleanText(text),
                author = cleanText(listOf("author", "createdBy", "creator", "sender").firstNonBlank(o)),
                date = dateText(o.opt("date") ?: o.opt("startDate") ?: o.opt("createdTime")
                    ?: o.opt("publishDate") ?: o.opt("lastModified")),
                pinned = pinned,
            )
        }
    }.sortedWith(compareByDescending<NewsItem> { it.pinned }.thenByDescending { it.date })
}

private fun List<String>.firstNonBlank(o: JSONObject): String =
    firstNotNullOfOrNull { k -> o.str(k).takeIf { it.isNotBlank() } }.orEmpty()

private fun dateText(v: Any?): String = when (v) {
    null, JSONObject.NULL -> ""
    is Int -> intToDate(v).toString()
    is Long -> intToDate(v.toInt()).toString()
    is Number -> if (v.toDouble() > 100_000_000_000L) {
        java.time.Instant.ofEpochMilli(v.toLong()).atZone(java.time.ZoneId.systemDefault())
            .toLocalDate().toString()
    } else intToDate(v.toInt()).toString()
    else -> v.toString().take(10)
}

/** Strips HTML the news endpoints embed; the UI renders plain text only. */
internal fun cleanText(s: String): String = s
    .replace(Regex("<[^>]*>"), " ")
    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
    .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
    .replace(Regex("\\s+"), " ")
    .trim()

// ---- cache serialisation ----

private fun Entity.toJson() = JSONObject().put("id", id).put("name", name)
    .put("longName", longName).put("orgname", orgName)

private fun List<Entity>.toJson() = JSONArray().also { a -> forEach { a.put(it.toJson()) } }

private fun Lesson.toJson() = JSONObject()
    .put("date", date).put("start", start).put("end", end).put("code", code)
    .put("lsnumber", lsNumber).put("text", text).put("substText", substText).put("info", info)
    .put("kl", classes.toJson()).put("te", teachers.toJson())
    .put("su", subjects.toJson()).put("ro", rooms.toJson())

private fun lessonOf(o: JSONObject) = Lesson(
    date = o.optInt("date"), start = o.optInt("start"), end = o.optInt("end"),
    code = o.str("code"), lsNumber = o.optInt("lsnumber"), text = o.str("text"),
    substText = o.str("substText"), info = o.str("info"),
    classes = entitiesOf(o.optJSONArray("kl")), teachers = entitiesOf(o.optJSONArray("te")),
    subjects = entitiesOf(o.optJSONArray("su")), rooms = entitiesOf(o.optJSONArray("ro")),
)

fun WeekPlan.toJson(): JSONObject {
    val lessonsOut = JSONArray().also { a -> lessons.forEach { a.put(it.toJson()) } }
    val substOut = JSONArray().also { a -> substitutions.forEach { a.put(it.toJson()) } }
    val masterOut = JSONObject()
        .put("teachers", master.teachers.toJson()).put("subjects", master.subjects.toJson())
        .put("rooms", master.rooms.toJson())
        .put("holidays", JSONArray().also { a ->
            master.holidays.forEach { a.put(JSONObject().put("name", it.name).put("start", it.start).put("end", it.end)) }
        })
    return JSONObject().put("savedAt", savedAt)
        .put("lessons", lessonsOut).put("substitutions", substOut).put("master", masterOut)
}

fun weekPlanFrom(o: JSONObject): WeekPlan {
    fun list(key: String) = o.optJSONArray(key)?.let { a ->
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map(::lessonOf)
    } ?: emptyList()
    val m = o.optJSONObject("master")
    val holidays = m?.optJSONArray("holidays")?.let { a ->
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            Holiday(it.str("name"), it.optInt("start"), it.optInt("end"))
        }
    } ?: emptyList()
    return WeekPlan(
        lessons = list("lessons"),
        substitutions = list("substitutions"),
        master = MasterData(
            teachers = entitiesOf(m?.optJSONArray("teachers")),
            subjects = entitiesOf(m?.optJSONArray("subjects")),
            rooms = entitiesOf(m?.optJSONArray("rooms")),
            holidays = holidays,
        ),
        savedAt = o.optLong("savedAt"),
    )
}
