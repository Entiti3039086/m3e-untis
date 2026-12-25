package com.untis.m3e

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import javax.net.ssl.HttpsURLConnection

/** Error kinds the UI maps to messages; EXPIRED means "sign in again". */
class UntisException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { AUTH, EXPIRED, RPC, OFFLINE, TIMEOUT, TOO_MANY }
}

private fun httpCall(
    url: String,
    method: String,
    body: String?,
    headers: Map<String, String>,
): Pair<Int, String> {
    if (!url.startsWith("https://")) {
        throw UntisException(UntisException.Kind.OFFLINE, "Only HTTPS school servers are supported.")
    }
    val conn = try {
        URL(url).openConnection() as HttpsURLConnection
    } catch (e: Exception) {
        throw UntisException(UntisException.Kind.OFFLINE, "Invalid school server address.")
    }
    return try {
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", CLIENT_NAME)
        conn.setRequestProperty("Accept", "application/json, text/plain")
        conn.setRequestProperty("Accept-Encoding", "identity")
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        code to (stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "")
    } catch (e: SocketTimeoutException) {
        throw UntisException(UntisException.Kind.TIMEOUT, "The school server took too long to answer.")
    } catch (e: Exception) {
        throw UntisException(UntisException.Kind.OFFLINE, "No connection to the school server.")
    } finally {
        conn.disconnect()
    }
}

/** §2 School directory. Params are an array here and nowhere else. */
object SchoolSearch {
    suspend fun search(query: String): List<School> = withContext(Dispatchers.IO) {
        if (query.trim().length < 2) return@withContext emptyList()
        val body = JSONObject()
            .put("id", "1").put("jsonrpc", "2.0").put("method", "searchSchool")
            .put("params", JSONArray().put(JSONObject().put("search", query.trim())))
        val (code, text) = httpCall(
            "https://mobile.webuntis.com/ms/schoolquery2", "POST", body.toString(), emptyMap(),
        )
        if (code !in 200..299) {
            throw UntisException(UntisException.Kind.RPC, "School search answered with HTTP $code.")
        }
        JSONObject(text).optJSONObject("error")?.let { err ->
            val msg = err.optString("message")
            if (msg.contains("too many", ignoreCase = true)) {
                throw UntisException(UntisException.Kind.TOO_MANY, "Too many matches – keep typing.")
            }
            throw UntisException(UntisException.Kind.RPC, "School search failed: $msg")
        }
        parseSchools(text)
    }
}

/**
 * Mirrors docs/untis-server-communication.md; section numbers below point into that file.
 *
 * shortcut: read-only and JSON-RPC authenticate only — schools that force SAML/OIDC SSO cannot
 * sign in (§14); add a WebView login flow if that is ever needed.
 */
class UntisClient(val session: Session) {
    private var sessionId = ""
    private var token: String? = null
    private var rpcId = 0L
    var personId = session.personId
        private set
    var personType = session.personType
        private set
    private val requestLock = Mutex()
    private val tokenLock = Mutex()
    private var masterCache: MasterData? = null
    private var substitutionsAvailable = true
    private val cache = HashMap<String, Pair<Long, Any>>()

    private fun url(path: String) =
        "https://${session.server}/WebUntis/$path?school=${URLEncoder.encode(session.loginName, "UTF-8")}"

    private fun api(path: String) = "https://${session.server}/WebUntis/$path"

    suspend fun connect() = withContext(Dispatchers.IO) { tokenLock.withLock { authenticate() } }

    suspend fun logout() = withContext(Dispatchers.IO) {
        runCatching { requestLock.withLock { rpcOnce("logout", JSONObject()) } }
        sessionId = ""
        token = null
        cache.clear()
        masterCache = null
    }

    suspend fun clearCache() {
        cache.clear()
        masterCache = null
    }

    suspend fun classes(): List<Entity> = entitiesOf(arrayCall("getKlassen"))

    /** §5. Every sub-call is best effort; failing one yields an empty list, never an error. */
    suspend fun master(): MasterData {
        masterCache?.let { return it }
        val md = MasterData(
            teachers = entityCall("getTeachers"),
            subjects = entityCall("getSubjects"),
            rooms = entityCall("getRooms"),
            holidays = runCatching {
                parseHolidays(rpc("getHolidays", JSONObject()) as? JSONArray ?: JSONArray())
            }.getOrDefault(emptyList()),
        )
        masterCache = md
        return md
    }

    /** §7 Mon–Fri week for the class element. */
    suspend fun week(classId: Int, monday: LocalDate): List<Lesson> {
        val start = dateToInt(monday)
        val end = dateToInt(monday.plusDays(4))
        return cached("tt:$classId:$start") { fetchTimetable(classId, start, end) }
    }

    /** §8 Optional on many servers; always returns an empty list rather than throwing. */
    suspend fun substitutions(classId: Int, monday: LocalDate): List<Lesson> {
        if (!substitutionsAvailable) return emptyList()
        val start = dateToInt(monday)
        val end = dateToInt(monday.plusDays(4))
        return cached("subst:$classId:$start") {
            try {
                val result = rpc("getSubstitutions", substitutionsBody(classId, start, end))
                val arr = when (result) {
                    is JSONArray -> result
                    is JSONObject -> result.optJSONArray("substitutions") ?: JSONArray()
                    else -> JSONArray()
                }
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map(::substitutionOf)
            } catch (e: UntisException) {
                if (e.kind == UntisException.Kind.RPC &&
                    e.message.orEmpty().contains("method not found", ignoreCase = true)
                ) {
                    substitutionsAvailable = false // remembered for this session only (§12.6)
                }
                emptyList()
            }
        }
    }

    /** §9 News widget, falling back to the messages REST endpoint. */
    suspend fun news(date: Int = dateToInt(LocalDate.now())): List<NewsItem> =
        withContext(Dispatchers.IO) { cached("news:$date", 60_000) { fetchNews(date) } }

    // ---- session ----

    private fun authenticate() {
        val body = JSONObject()
            .put("id", "1").put("jsonrpc", "2.0").put("method", "authenticate")
            .put(
                "params",
                JSONObject()
                    .put("user", session.username)
                    .put("password", session.password)
                    .put("client", CLIENT_NAME),
            )
        token = null
        val (code, text) = httpCall(url("jsonrpc.do"), "POST", body.toString(), emptyMap())
        val json = runCatching { JSONObject(text) }.getOrElse {
            val msg = if (code == 200) "Unexpected answer from the school server."
            else "The school server answered with HTTP $code."
            throw UntisException(UntisException.Kind.AUTH, msg)
        }
        json.optJSONObject("error")?.let { err ->
            throw UntisException(
                UntisException.Kind.AUTH,
                friendlyAuthError(err.optString("message")),
            )
        }
        val result = json.optJSONObject("result")
            ?: throw UntisException(UntisException.Kind.AUTH, "Unexpected answer from the school server.")
        val sid = result.optString("sessionId")
        if (sid.isBlank()) {
            throw UntisException(UntisException.Kind.AUTH, "The school server did not return a session.")
        }
        sessionId = sid
        result.optInt("personId").takeIf { it != 0 }?.let { personId = it }
        result.optInt("personType").takeIf { it != 0 }?.let { personType = it }
        fetchTokenBestEffort()
    }

    private fun fetchTokenBestEffort() {
        val (code, text) = runCatching {
            httpCall(
                api("api/token/new"), "GET", null,
                mapOf("Cookie" to "JSESSIONID=$sessionId", "Accept" to "text/plain, application/json"),
            )
        }.getOrDefault(0 to "")
        if (code !in 200..299) return
        val trimmed = text.trim().trim('"')
        token = when {
            trimmed.startsWith("{") ->
                runCatching {
                    JSONObject(trimmed).let { it.optString("token").ifBlank { it.optString("access_token") } }
                }.getOrNull()?.takeIf { it.isNotBlank() }
            trimmed.isNotBlank() -> trimmed
            else -> null
        }
    }

    // ---- JSON-RPC ----

    private suspend fun rpc(method: String, params: JSONObject): Any = withContext(Dispatchers.IO) {
        val stale = sessionId
        try {
            requestLock.withLock { rpcOnce(method, params) }
        } catch (e: UntisException) {
            if (e.kind != UntisException.Kind.EXPIRED) throw e
            tokenLock.withLock { if (sessionId == stale || sessionId.isEmpty()) authenticate() }
            try {
                requestLock.withLock { rpcOnce(method, params) }
            } catch (e2: UntisException) {
                if (e2.kind == UntisException.Kind.EXPIRED) {
                    throw UntisException(
                        UntisException.Kind.EXPIRED,
                        "Your WebUntis session expired. Please sign in again.",
                    )
                }
                throw e2
            }
        }
    }

    private fun rpcOnce(method: String, params: JSONObject): Any {
        val body = JSONObject()
            .put("id", (++rpcId).toString()).put("jsonrpc", "2.0")
            .put("method", method).put("params", params)
        val (code, text) = httpCall(
            url("jsonrpc.do"), "POST", body.toString(),
            mapOf("Cookie" to "JSESSIONID=$sessionId"),
        )
        if (code == 401 || code == 403) throw UntisException(UntisException.Kind.EXPIRED, "Session expired.")
        if (text.startsWith("<")) throw UntisException(UntisException.Kind.EXPIRED, "Session expired.")
        val json = runCatching { JSONObject(text) }.getOrElse {
            throw UntisException(UntisException.Kind.RPC, "$method: unexpected answer (HTTP $code).")
        }
        json.optJSONObject("error")?.let { err ->
            val msg = err.optString("message")
            val lower = msg.lowercase()
            if (err.optInt("code") == -8520 || "not authenticated" in lower ||
                "session" in lower || "authenticate" in lower
            ) {
                throw UntisException(UntisException.Kind.EXPIRED, "Session expired.")
            }
            throw UntisException(UntisException.Kind.RPC, "$method: $msg")
        }
        return json.opt("result") ?: JSONObject.NULL
    }

    private suspend fun arrayCall(method: String, params: JSONObject = JSONObject()): JSONArray =
        rpc(method, params) as? JSONArray ?: JSONArray()

    private suspend fun entityCall(method: String): List<Entity> =
        runCatching { entitiesOf(arrayCall(method)) }.getOrDefault(emptyList())

    // ---- timetable ladder (§7.1) ----

    private suspend fun fetchTimetable(classId: Int, start: Int, end: Int): List<Lesson> {
        val failures = ArrayList<String>()
        for (shape in 0..2) {
            try {
                val result = rpc(
                    "getTimetable",
                    timetableBody(shape, classId, 1, start, end, System.currentTimeMillis()),
                )
                return (result as? JSONArray)?.let { parseLessons(it, start) } ?: emptyList()
            } catch (e: UntisException) {
                if (e.kind != UntisException.Kind.RPC) throw e
                failures += e.message.orEmpty()
            }
        }
        // §7.3 last resort: our own element, for schools that forbid class-wide reads.
        if (personId != 0) {
            try {
                val result = rpc(
                    "getTimetable",
                    timetableBody(0, personId, personType, start, end, System.currentTimeMillis()),
                )
                return (result as? JSONArray)?.let { parseLessons(it, start) } ?: emptyList()
            } catch (e: UntisException) {
                if (e.kind != UntisException.Kind.RPC) throw e
                failures += e.message.orEmpty()
            }
        }
        throw UntisException(UntisException.Kind.RPC, failures.joinToString(" · "))
    }

    // ---- REST (§6, §9) ----

    private suspend fun fetchNews(date: Int): List<NewsItem> {
        var widgetError: UntisException? = null
        val widget = try {
            parseNews(restGet("api/public/news/newsWidgetData?date=$date"))
        } catch (e: UntisException) {
            widgetError = e
            emptyList()
        }
        if (widget.isNotEmpty()) return widget
        val fallback = try {
            parseNews(restGet("api/rest/view/v1/messages?date=$date"))
        } catch (e: UntisException) {
            emptyList()
        }
        if (fallback.isNotEmpty()) return fallback
        widgetError?.let { throw it }
        return emptyList()
    }

    private suspend fun restGet(path: String): String {
        try {
            return fetchRest(path)
        } catch (e: UntisException) {
            if (e.kind != UntisException.Kind.EXPIRED) throw e
            tokenLock.withLock { authenticate() }
            return fetchRest(path)
        }
    }

    private fun fetchRest(path: String): String {
        val headers = mutableMapOf("Cookie" to "JSESSIONID=$sessionId")
        token?.let { headers["Authorization"] = "Bearer $it" }
        val (code, text) = httpCall(api(path), "GET", null, headers)
        if (code == 401 || code == 403) throw UntisException(UntisException.Kind.EXPIRED, "Session expired.")
        if (code !in 200..299) {
            throw UntisException(UntisException.Kind.RPC, "$path answered with HTTP $code.")
        }
        return text
    }

    // ---- cache ----

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any> cached(key: String, ttlMs: Long = 120_000, fetch: suspend () -> T): T {
        val now = System.currentTimeMillis()
        cache[key]?.let { (expiry, value) -> if (expiry > now) return value as T }
        val value = fetch()
        if (cache.size > 64) cache.entries.removeAll { it.value.first <= now }
        cache[key] = now + ttlMs to value
        return value
    }
}

// ---- request bodies (pure, so they can be unit tested offline) ----

internal fun authenticateBody(user: String, password: String): JSONObject = JSONObject()
    .put("id", "1").put("jsonrpc", "2.0").put("method", "authenticate")
    .put("params", JSONObject().put("user", user).put("password", password).put("client", CLIENT_NAME))

private fun timetableHints(): JSONObject = JSONObject()
    .put("showLsText", true).put("showStudentgroup", true).put("showLsNumber", true)
    .put("showSubstText", true).put("showInfo", true).put("showBooking", true)
    // §7.2 field names are case-sensitive: "longname", never "longName".
    .put("klasseFields", JSONArray(listOf("id", "name", "longname", "externalkey")))
    .put("roomFields", JSONArray(listOf("id", "name", "longname", "externalkey")))
    .put("subjectFields", JSONArray(listOf("id", "name", "longname", "externalkey")))
    .put("teacherFields", JSONArray(listOf("id", "name", "longname", "externalkey")))

internal fun timetableBody(
    shape: Int,
    elementId: Int,
    elementType: Int,
    start: Int,
    end: Int,
    cacheBuster: Long = 0L,
): JSONObject {
    val element = JSONObject().put("id", elementId).put("type", elementType)
    return when (shape) {
        0 -> JSONObject().put(
            "options",
            timetableHints()
                .put("id", cacheBuster)
                .put("element", element)
                .put("startDate", start)
                .put("endDate", end),
        )
        1 -> JSONObject()
            .put("id", elementId).put("type", elementType)
            .put("startDate", start).put("endDate", end)
            .put("options", timetableHints())
        else -> JSONObject()
            .put("id", elementId).put("type", elementType)
            .put("startDate", start).put("endDate", end)
    }
}

internal fun substitutionsBody(classId: Int, start: Int, end: Int): JSONObject = JSONObject()
    .put("id", classId).put("type", 1)
    .put("startDate", start).put("endDate", end)
    .put("departmentId", 0).put("filter", true)

private fun friendlyAuthError(message: String): String {
    val lower = message.lowercase()
    return when {
        lower.contains("school") -> "The school rejected the login: $message"
        "bad credentials" in lower || "invalid password" in lower ||
            "wrong password" in lower || "invalid user" in lower -> "Wrong username or password."
        lower.contains("password") -> "Wrong username or password."
        else -> "Login failed: $message"
    }
}

/**
 * getSubstitutions rows use YYYYMMDDHHMM stamps on some servers and the usual
 * date/startTime/endTime ints on others; both are accepted.
 */
internal fun substitutionOf(o: JSONObject): Lesson {
    val startStamp = o.optInt("startDateTime")
    val endStamp = o.optInt("endDateTime")
    val date = o.optInt("date").takeIf { it != 0 } ?: (startStamp / 10000)
    val start = o.optInt("startTime").takeIf { it != 0 } ?: (startStamp % 10000)
    val end = o.optInt("endTime").takeIf { it != 0 } ?: (endStamp % 10000)
    return Lesson(
        date = date,
        start = start,
        end = end,
        code = when {
            o.optBoolean("cancelled") -> "cancelled"
            else -> o.optString("code").ifBlank { o.optString("type") }
        },
        text = o.optString("lessonText").ifBlank { o.optString("lstext") },
        substText = o.optString("substitutionText").ifBlank { o.optString("substText") },
        info = o.optString("info"),
        teachers = entitiesOf(o.optJSONArray("te")),
        subjects = entitiesOf(o.optJSONArray("su")).ifEmpty {
            entitiesOf(o.optJSONArray("originalSubjects"))
        },
        rooms = entitiesOf(o.optJSONArray("ro")).ifEmpty {
            entitiesOf(o.optJSONArray("originalRooms"))
        },
    )
}
