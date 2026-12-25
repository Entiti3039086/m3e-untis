package com.untis.m3e

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class UntisLogicTest {

    @Test
    fun dateAndTimeEncodingsRoundTrip() {
        val date = LocalDate.of(2024, 1, 8)
        assertEquals(20240108, dateToInt(date))
        assertEquals(date, intToDate(20240108))
        assertEquals(LocalDate.of(2024, 1, 8), mondayOf(LocalDate.of(2024, 1, 14)))
        assertEquals("08:00", formatTime(800))
        assertEquals("13:45", formatTime(1345))
        assertEquals(2, weekNumber(LocalDate.of(2024, 1, 8)))
    }

    @Test
    fun authenticateBodyIsFlat() {
        val body = authenticateBody("max", "secret")
        val params = body.getJSONObject("params")
        // §3.1: an "auth" object breaks login with -8998 on real deployments.
        assertFalse(params.has("auth"))
        assertEquals("max", params.getString("user"))
        assertEquals("secret", params.getString("password"))
        assertEquals(CLIENT_NAME, params.getString("client"))
        assertEquals("1", body.getString("id"))
    }

    @Test
    fun timetableUsesOptionsElementShape() {
        val modern = timetableBody(0, 42, 1, 20240108, 20240112, 111L)
        val options = modern.getJSONObject("options")
        assertEquals(42, options.getJSONObject("element").getInt("id"))
        assertEquals(1, options.getJSONObject("element").getInt("type"))
        assertEquals(20240108, options.getInt("startDate"))
        assertEquals(111L, options.getLong("id"))
        assertFalse(modern.has("startDate"))
        // §7.2: field names are case-sensitive, "longName" makes the server throw.
        val fields = options.getJSONArray("klasseFields").toString()
        assertTrue(fields.contains("longname"))
        assertFalse(fields.contains("longName"))

        val legacy = timetableBody(1, 42, 1, 20240108, 20240112)
        assertEquals(42, legacy.getInt("id"))
        assertEquals(1, legacy.getInt("type"))
        assertEquals(20240108, legacy.getInt("startDate"))
        assertFalse(legacy.getJSONObject("options").has("element"))

        val minimal = timetableBody(2, 42, 1, 20240108, 20240112)
        assertFalse(minimal.has("options"))
        assertEquals(20240112, minimal.getInt("endDate"))
    }

    @Test
    fun schoolParsingDropsIncompleteEntries() {
        val body = """
            {"result":{"schools":[
              {"id":123,"loginName":"a-gym","server":"a.webuntis.com","displayName":"A Gym","address":"1, A"},
              {"schoolId":"456","loginName":"b-gym","server":"b.webuntis.com"},
              {"loginName":"no-server"}
            ]}}
        """.trimIndent()
        val schools = parseSchools(body)
        assertEquals(2, schools.size)
        assertEquals("123", schools[0].id)
        assertEquals("456", schools[1].id)
        assertEquals("b-gym", schools[1].displayName)
    }

    @Test
    fun lessonParsingToleratesNullAndMissingFields() {
        val json = """
            [
              {"id":1,"date":20240108,"startTime":800,"endTime":845,"code":"cancelled",
               "lstext":"moved","substText":"room swap","info":"info",
               "kl":[{"id":42,"name":"10a","longName":"Class 10a"}],
               "te":[{"id":7,"name":"MUE"}],
               "su":[{"id":3,"name":"Ma","longName":"Maths"}],
               "ro":[{"id":9,"name":"203","orgid":4,"orgname":"101"}]},
              {"id":2,"date":20240108,"startTime":850,"endTime":935,
               "kl":null,"te":[],"ro":null,"su":null}
            ]
        """.trimIndent()
        val lessons = parseLessons(JSONArray(json), 20240108)
        assertEquals(2, lessons.size)
        assertTrue(lessons[0].cancelled)
        assertEquals("Maths", lessons[0].subjectLabel)
        assertEquals("101 → 203", lessons[0].roomLabel)
        assertEquals("room swap", lessons[0].note)

        assertEquals(850, lessons[1].start)
        assertTrue(lessons[1].teachers.isEmpty())
        assertFalse(lessons[1].cancelled)
    }

    @Test
    fun newsParsingStripsHtmlPinsAndDedupes() {
        val body = """
            {"data":{
              "messagesOfDay":[{"title":"Pinned <b>one</b>","text":"A &amp; B"}],
              "news":[
                {"title":"Older","text":"x","date":20240102,"author":"Office"},
                {"title":"Newer","text":"y","date":"2024-01-09T08:00:00"},
                {"title":"Older","text":"x","date":20240102}
              ]}}
        """.trimIndent()
        val news = parseNews(body)
        assertEquals(3, news.size)
        assertTrue(news[0].pinned)
        assertEquals("Pinned one", news[0].title)
        assertEquals("A & B", news[0].body)
        assertEquals("2024-01-09", news[1].date)
        assertEquals("Office", news[2].author)
    }

    @Test
    fun newsParsingAcceptsBareArrayAndDropsEmptyEntries() {
        val body = """[{"title":"Hello","content":"<p>World</p>"},{"author":"nobody"}]"""
        val news = parseNews(body)
        assertEquals(1, news.size)
        assertEquals("Hello", news[0].title)
        assertEquals("World", news[0].body)
    }

    @Test
    fun daysMergeSubstitutionsAndMarkHolidays() {
        val lesson = Lesson(date = 20240108, start = 800, end = 845, subjects = listOf(Entity(1, "Ma", "Maths")))
        val duplicate = Lesson(date = 20240108, start = 800, end = 845, code = "irregular")
        val extra = Lesson(date = 20240108, start = 900, end = 945, code = "irregular")
        val plan = WeekPlan(
            lessons = listOf(lesson),
            substitutions = listOf(duplicate, extra),
            master = MasterData(holidays = listOf(Holiday("Autumn", 20240109, 20240110))),
        )
        val days = buildDays(plan, LocalDate.of(2024, 1, 8))
        assertEquals(5, days.size)
        assertEquals(2, days[0].lessons.size) // duplicate suppressed, extra kept
        assertEquals("Autumn", days[1].holiday)
    }

    @Test
    fun concurrentLessonsCollapseIntoOneGroup() {
        val a = Lesson(date = 20240108, start = 800, end = 845)
        val b = Lesson(date = 20240108, start = 800, end = 845)
        val overlapping = Lesson(date = 20240108, start = 830, end = 900)
        val later = Lesson(date = 20240108, start = 950, end = 1035)
        val adjacent = Lesson(date = 20240108, start = 1035, end = 1120)

        val groups = groupLessons(listOf(later, a, adjacent, overlapping, b))

        assertEquals(3, groups.size)
        assertEquals(3, groups[0].lessons.size)
        assertEquals(800, groups[0].start)
        assertEquals(900, groups[0].end)
        assertEquals(950, groups[1].start)
        assertEquals(1, groups[2].lessons.size) // back-to-back, not concurrent
    }

    @Test
    fun weekTableKeepsTheSameTimesAlignedAcrossDays() {
        val monday = listOf(
            Lesson(date = 20240108, start = 1400, end = 1445),
            Lesson(date = 20240108, start = 1445, end = 1530),
        )
        val tuesday = listOf(Lesson(date = 20240109, start = 1600, end = 1645))
        val bands = weekBands(monday + tuesday)

        // Times are never merged, so each slot gets its own row in every day column.
        assertEquals(
            listOf(TimeBand(1400, 1445), TimeBand(1445, 1530), TimeBand(1600, 1645)),
            bands,
        )
        assertEquals(1, lessonsIn(monday, bands[0]).size)
        assertEquals(1, lessonsIn(monday, bands[1]).size)
        assertTrue(lessonsIn(tuesday, bands[0]).isEmpty()) // Tuesday: free at 14:00
        assertTrue(lessonsIn(tuesday, bands[1]).isEmpty()) // and at 14:45
        assertEquals(1, lessonsIn(tuesday, bands[2]).size)

        // Equal times on different days share one row.
        val parallel = monday + tuesday + Lesson(date = 20240110, start = 1400, end = 1445)
        assertEquals(3, weekBands(parallel).size)
        assertEquals(2, lessonsIn(parallel, TimeBand(1400, 1445)).size)
        assertTrue(weekBands(emptyList()).isEmpty())
    }

    @Test
    fun weekPlanSurvivesCacheRoundTrip() {
        val plan = WeekPlan(
            lessons = listOf(Lesson(date = 20240108, start = 800, end = 845, code = "cancelled",
                teachers = listOf(Entity(7, "MUE", "Müller")),
                subjects = listOf(Entity(3, "Ma", "Maths")),
                rooms = listOf(Entity(9, "203", "101")))),
            substitutions = emptyList(),
            master = MasterData(
                subjects = listOf(Entity(3, "Ma", "Maths")),
                holidays = listOf(Holiday("Autumn", 20240109, 20240110)),
            ),
            savedAt = 123L,
        )
        val restored = weekPlanFrom(plan.toJson())
        assertEquals(1, restored.lessons.size)
        assertEquals("Müller", restored.lessons[0].teachers[0].label)
        assertEquals(123L, restored.savedAt)
        assertEquals("Autumn", restored.master.holidayOn(20240110))
        assertTrue(JSONObject(plan.toJson().toString()).has("master"))
    }
}
