package ir.night.guard

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/** Solar noon is available offline; remote API is accepted only if within a plausible range. */
object PrayerClock {
    val zone: ZoneId = ZoneId.of("Asia/Tehran")
    const val SOURCE_ONLINE = "yazd-aladhan-v1"
    const val SOURCE_OFFLINE = "yazd-offline-v1"

    private const val TAG = "PrayerClock"
    private val apiDate = DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.ROOT)
    private const val YAZD_LATITUDE = 31.90
    private const val YAZD_LONGITUDE = 54.37
    private const val MAX_API_DRIFT_SECONDS = 15L * 60L
    private const val RETRY_BACKOFF_MS = 30L * 60_000L
    private const val MAX_RESPONSE_CHARS = 65_536

    private val lastAttemptElapsedMs = AtomicLong(0L)

    fun nowInTehran(): ZonedDateTime = ZonedDateTime.now(zone)

    fun noonEpochSeconds(
        store: GuardStore,
        day: LocalDate = nowInTehran().toLocalDate(),
        persistEstimate: Boolean = true
    ): Long {
        val dayKey = day.toString()
        if (store.prayerDay == dayKey && store.prayerNoonSeconds > 0L &&
            store.prayerSource in setOf(SOURCE_ONLINE, SOURCE_OFFLINE)) {
            return store.prayerNoonSeconds
        }
        val approx = estimatedNoon(day)
        if (persistEstimate) {
            store.savePrayerTime(dayKey, approx, SOURCE_OFFLINE)
        }
        return approx
    }

    /** NOAA approximation of equation of time, no misleading hard-coded prayer time. */
    fun estimatedNoon(day: LocalDate): Long {
        val days = if (day.isLeapYear) 366.0 else 365.0
        val gamma = 2.0 * PI / days * (day.dayOfYear - 1)
        val eot = 229.18 * (
            0.000075 +
                0.001868 * cos(gamma) -
                0.032077 * sin(gamma) -
                0.014615 * cos(2 * gamma) -
                0.040849 * sin(2 * gamma)
            )
        val minutes = 720.0 - 4.0 * YAZD_LONGITUDE - eot + 3.5 * 60.0
        return day.atStartOfDay(zone).plusSeconds((minutes * 60.0).roundToLong()).toEpochSecond()
    }

    /**
     * Call from a background thread.
     * Skips network I/O when today's Yazd time is already cached or within retry backoff.
     * Returns true only when stored prayer noon actually changed.
     */
    fun refreshOnline(store: GuardStore): Boolean {
        val today = nowInTehran().toLocalDate()
        val todayKey = today.toString()
        if (store.prayerDay == todayKey && store.prayerSource == SOURCE_ONLINE && store.prayerNoonSeconds > 0L) {
            return false
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        val previousAttempt = lastAttemptElapsedMs.get()
        if (previousAttempt != 0L && nowElapsed - previousAttempt < RETRY_BACKOFF_MS) {
            return false
        }
        lastAttemptElapsedMs.set(nowElapsed)

        var conn: HttpURLConnection? = null
        try {
            val date = today.format(apiDate)
            val url = "https://api.aladhan.com/v1/timings/$date?latitude=$YAZD_LATITUDE" +
                "&longitude=$YAZD_LONGITUDE&method=7&timezonestring=Asia%2FTehran"
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return false
            val text = readBoundedText(conn)
            val root = JSONObject(text)
            val body = root.getJSONObject("data")
            if (body.getJSONObject("date").getJSONObject("gregorian").getString("date") != date) return false
            val time = LocalTime.parse(body.getJSONObject("timings").getString("Dhuhr"))
            val proposed = today.atTime(time).atZone(zone).toEpochSecond()
            val approx = estimatedNoon(today)
            if (abs(proposed - approx) > MAX_API_DRIFT_SECONDS) {
                Log.w(TAG, "Online noon differs from Yazd estimate; ignored")
                return false
            }
            // Do not allow a delayed network reply to overwrite another day's time.
            if (nowInTehran().toLocalDate() != today) return false
            val changed = store.prayerDay != todayKey ||
                store.prayerNoonSeconds != proposed ||
                store.prayerSource != SOURCE_ONLINE
            if (changed) {
                store.savePrayerTime(todayKey, proposed, SOURCE_ONLINE)
            }
            return changed
        } catch (e: Exception) {
            Log.w(TAG, "Prayer API unavailable; using offline estimate", e)
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBoundedText(conn: HttpURLConnection): String {
        val sb = StringBuilder()
        val buf = CharArray(2048)
        BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
            while (sb.length < MAX_RESPONSE_CHARS) {
                val read = reader.read(buf, 0, minOf(buf.size, MAX_RESPONSE_CHARS - sb.length))
                if (read < 0) break
                sb.append(buf, 0, read)
            }
        }
        return sb.toString()
    }
}
