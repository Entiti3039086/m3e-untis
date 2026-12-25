package com.untis.m3e

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.time.LocalDate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Session (including the password re-auth needs) is AES/GCM encrypted with a non-exportable
 * Android Keystore key before it lands in SharedPreferences.
 */
object SessionStore {
    private const val PREFS = "untis"
    private const val KEY = "session"
    private const val ALIAS = "untis-session-key"

    fun load(ctx: Context): Session? = runCatching {
        val stored = prefs(ctx).getString(KEY, null) ?: return@runCatching null
        val o = JSONObject(decrypt(stored))
        Session(
            server = o.optString("server"),
            loginName = o.optString("loginName"),
            schoolName = o.optString("schoolName"),
            username = o.optString("username"),
            password = o.optString("password"),
            classId = o.optInt("classId"),
            className = o.optString("className"),
            personId = o.optInt("personId"),
            personType = o.optInt("personType"),
        ).takeIf { it.server.isNotBlank() && it.username.isNotBlank() }
    }.getOrNull()

    fun save(ctx: Context, s: Session) {
        val o = JSONObject()
            .put("server", s.server).put("loginName", s.loginName)
            .put("schoolName", s.schoolName).put("username", s.username)
            .put("password", s.password).put("classId", s.classId)
            .put("className", s.className).put("personId", s.personId)
            .put("personType", s.personType)
        runCatching {
            prefs(ctx).edit().putString(KEY, encrypt(o.toString())).apply()
        }
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY).apply()
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val (iv, ct) = stored.split(":", limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, key(),
            javax.crypto.spec.GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
        )
        return String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
    }
}

/** Theme preferences; nothing secret, so plain SharedPreferences. */
object SettingsStore {
    private const val PREFS = "untis-settings"

    fun load(ctx: Context): ThemePrefs {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ThemePrefs(
            mode = ThemeMode.entries.firstOrNull { it.name == prefs.getString("mode", null) } ?: ThemeMode.SYSTEM,
            palette = PalettePreset.entries.firstOrNull { it.name == prefs.getString("palette", null) }
                ?: PalettePreset.SYSTEM,
            oledBlack = prefs.getBoolean("oled", false),
        )
    }

    fun save(ctx: Context, theme: ThemePrefs) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("mode", theme.mode.name)
            .putString("palette", theme.palette.name)
            .putBoolean("oled", theme.oledBlack)
            .apply()
    }
}

/** §11.3 disk cache; one plain-JSON file per school/class/week, like untis-native. */
object WeekCache {
    fun load(ctx: Context, session: Session, classId: Int, monday: LocalDate): WeekPlan? =
        runCatching { weekPlanFrom(JSONObject(file(ctx, session, classId, monday).readText())) }.getOrNull()

    fun save(ctx: Context, session: Session, classId: Int, monday: LocalDate, plan: WeekPlan) {
        runCatching {
            val f = file(ctx, session, classId, monday)
            f.parentFile?.mkdirs()
            f.writeText(plan.toJson().toString())
        }
    }

    private fun file(ctx: Context, session: Session, classId: Int, monday: LocalDate): File {
        fun san(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val name = "${san(session.server)}-${san(session.loginName)}-$classId-$monday.json"
        return File(File(ctx.filesDir, "weeks"), name)
    }
}

/** How far back the history log should reach. */
enum class LogRetention(val label: String, val days: Int) {
    DAYS_7("7 days", 7),
    DAYS_30("30 days", 30),
    DAYS_90("3 months", 90),
    DAYS_180("6 months", 180),
    DAYS_365("1 year", 365),
    FOREVER("Forever", Int.MAX_VALUE),
}

enum class LogScope(val label: String) {
    DEFAULT_CLASS("Default class only"),
    ALL_CLASSES("All classes"),
}

data class LogSettings(
    val enabled: Boolean = false,
    val retention: LogRetention = LogRetention.DAYS_30,
    val scope: LogScope = LogScope.DEFAULT_CLASS,
)

/** Persisted log settings. */
object LogSettingsStore {
    private const val PREFS = "untis-settings"
    private const val KEY_ENABLED = "log_enabled"
    private const val KEY_RETENTION = "log_retention"
    private const val KEY_SCOPE = "log_scope"

    fun load(ctx: Context): LogSettings {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return LogSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            retention = LogRetention.entries.firstOrNull { it.name == prefs.getString(KEY_RETENTION, null) }
                ?: LogRetention.DAYS_30,
            scope = LogScope.entries.firstOrNull { it.name == prefs.getString(KEY_SCOPE, null) }
                ?: LogScope.DEFAULT_CLASS,
        )
    }

    fun save(ctx: Context, settings: LogSettings) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putString(KEY_RETENTION, settings.retention.name)
            .putString(KEY_SCOPE, settings.scope.name)
            .apply()
    }
}

/** Disk log for historical weeks; one plain-JSON file per school/class/week. */
object HistoryLog {
    fun load(ctx: Context, session: Session, classId: Int, monday: LocalDate): WeekPlan? =
        runCatching { weekPlanFrom(JSONObject(file(ctx, session, classId, monday).readText())) }.getOrNull()

    fun save(ctx: Context, session: Session, classId: Int, monday: LocalDate, plan: WeekPlan) {
        runCatching {
            val f = file(ctx, session, classId, monday)
            f.parentFile?.mkdirs()
            f.writeText(plan.toJson().toString())
        }
    }

    /** Returns all logged Mondays for this class, newest first. */
    fun listLoggedMondays(ctx: Context, session: Session, classId: Int): List<LocalDate> {
        val dir = File(ctx.filesDir, "history")
        if (!dir.exists()) return emptyList()
        fun san(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val prefix = "${san(session.server)}-${san(session.loginName)}-$classId-"
        return dir.listFiles()?.mapNotNull { f ->
            f.name.removePrefix(prefix).removeSuffix(".json")
                .let { runCatching { LocalDate.parse(it) }.getOrNull() }
        }?.sortedDescending() ?: emptyList()
    }

    /** Deletes logs older than the retention period. */
    fun pruneOld(ctx: Context, session: Session, classId: Int, retentionDays: Int) {
        val cutoff = LocalDate.now().minusDays(retentionDays.toLong())
        val dir = File(ctx.filesDir, "history")
        if (!dir.exists()) return
        fun san(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val prefix = "${san(session.server)}-${san(session.loginName)}-$classId-"
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix)) {
                val dateStr = f.name.removePrefix(prefix).removeSuffix(".json")
                runCatching { LocalDate.parse(dateStr) }?.getOrNull()?.let { date ->
                    if (date < cutoff) f.delete()
                }
            }
        }
    }

    private fun file(ctx: Context, session: Session, classId: Int, monday: LocalDate): File {
        fun san(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val name = "${san(session.server)}-${san(session.loginName)}-$classId-$monday.json"
        return File(File(ctx.filesDir, "history"), name)
    }
}

/** Background task that backfills history from today backwards. */
object HistoryLogger {
    private const val MAX_EMPTY_WEEKS = 3 // stop after N consecutive empty/error weeks

    /**
     * Fetches weeks from [fromMonday] backwards until [retentionDays] ago or empty/error.
     * Returns the number of weeks successfully saved.
     */
    suspend fun backfill(
        ctx: Context,
        client: UntisClient,
        session: Session,
        classIds: List<Int>,
        fromMonday: LocalDate = mondayOf(LocalDate.now()),
        retentionDays: Int,
    ): Int {
        var saved = 0
        for (classId in classIds) {
            saved += backfillClass(ctx, client, session, classId, fromMonday, retentionDays)
        }
        return saved
    }

    private suspend fun backfillClass(
        ctx: Context,
        client: UntisClient,
        session: Session,
        classId: Int,
        fromMonday: LocalDate,
        retentionDays: Int,
    ): Int {
        if (classId == 0) return 0
        var saved = 0
        var consecutiveEmpty = 0
        var current = fromMonday
        val cutoff = LocalDate.now().minusDays(retentionDays.toLong())

        while (current >= cutoff && consecutiveEmpty < MAX_EMPTY_WEEKS) {
            val weekPlan = try {
                val master = client.master()
                val lessons = client.week(classId, current)
                val substitutions = client.substitutions(classId, current)
                WeekPlan(lessons, substitutions, master, System.currentTimeMillis())
            } catch (e: Exception) {
                consecutiveEmpty++
                current = current.minusWeeks(1)
                continue
            }

            val hasData = weekPlan.lessons.isNotEmpty() || weekPlan.substitutions.isNotEmpty()
            if (hasData) {
                withContext(Dispatchers.IO) { HistoryLog.save(ctx, session, classId, current, weekPlan) }
                saved++
                consecutiveEmpty = 0
            } else {
                consecutiveEmpty++
            }
            current = current.minusWeeks(1)
        }

        // Prune old entries after backfill
        withContext(Dispatchers.IO) { HistoryLog.pruneOld(ctx, session, classId, retentionDays) }
        return saved
    }
}

