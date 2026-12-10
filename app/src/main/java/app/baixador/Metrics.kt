package app.baixador

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

object Metrics {
    val store = JsonStore("events.json", 1000)

    fun network(host: String): String {
        val h = host.lowercase()
        return when {
            h.isEmpty() -> "Outros"
            h.endsWith("youtube.com") || h == "youtu.be" || h.endsWith("youtube-nocookie.com") -> "YouTube"
            h.endsWith("tiktok.com") -> "TikTok"
            h.endsWith("instagram.com") -> "Instagram"
            h.endsWith("facebook.com") || h == "fb.watch" || h.endsWith("fb.com") -> "Facebook"
            h == "x.com" || h.endsWith(".x.com") || h.endsWith("twitter.com") -> "X (Twitter)"
            h.endsWith("vimeo.com") -> "Vimeo"
            h.endsWith("reddit.com") || h == "redd.it" -> "Reddit"
            h.endsWith("twitch.tv") -> "Twitch"
            h.endsWith("kwai.com") -> "Kwai"
            h.endsWith("pinterest.com") || h == "pin.it" -> "Pinterest"
            else -> h
        }
    }

    fun record(ctx: Context, type: String, fmt: String, quality: String, host: String, size: Long = 0L, msg: String = "") {
        try {
            store.addFirst(
                ctx,
                JSONObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("t", System.currentTimeMillis())
                    .put("type", type)
                    .put("fmt", fmt)
                    .put("q", quality)
                    .put("host", host)
                    .put("size", size)
                    .put("msg", msg.take(160))
            )
        } catch (e: Throwable) {
            // métrica local nunca pode atrapalhar o app
        }
        Stats.send(ctx, type, fmt, quality, host)
    }

    private fun startOfDay(ms: Long): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = ms
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    fun summary(ctx: Context): JSONObject {
        val dayMs = 86400000L
        val now = System.currentTimeMillis()
        val startToday = startOfDay(now)
        val events = store.read(ctx)

        var total = 0
        var today = 0
        var week = 0
        var errors = 0
        var trims = 0
        var whats = 0
        var mp4 = 0
        var mp3 = 0
        val perDay = IntArray(7)
        val byNet = LinkedHashMap<String, Int>()
        val recentErrors = JSONArray()

        for (i in 0 until events.length()) {
            val o = events.getJSONObject(i)
            val t = o.optLong("t")
            when (o.optString("type")) {
                "download" -> {
                    total += 1
                    if (t >= startToday) today += 1
                    if (now - t < 7 * dayMs) week += 1
                    if (o.optString("fmt") == "mp3") mp3 += 1 else mp4 += 1
                    val name = network(o.optString("host"))
                    byNet[name] = (byNet[name] ?: 0) + 1
                    val daysAgo = ((startToday + dayMs - 1 - t) / dayMs).toInt()
                    if (daysAgo in 0..6) perDay[daysAgo] += 1
                }
                "error" -> {
                    errors += 1
                    if (recentErrors.length() < 15) {
                        recentErrors.put(
                            JSONObject()
                                .put("t", t)
                                .put("host", network(o.optString("host")))
                                .put("msg", o.optString("msg"))
                        )
                    }
                }
                "trim" -> trims += 1
                "whatsapp" -> whats += 1
            }
        }

        val fmtDay = SimpleDateFormat("dd/MM", Locale("pt", "BR"))
        val days = JSONArray()
        for (i in 6 downTo 0) {
            days.put(JSONObject().put("d", fmtDay.format(Date(startToday - i * dayMs))).put("n", perDay[i]))
        }
        val nets = JSONArray()
        byNet.entries.sortedByDescending { it.value }.take(10).forEach {
            nets.put(JSONObject().put("name", it.key).put("n", it.value))
        }

        var files = 0
        var bytes = 0L
        val hist = FileHistory.store.read(ctx)
        for (i in 0 until hist.length()) {
            val h = hist.getJSONObject(i)
            if (Storage.exists(ctx, h.optString("uri"))) {
                files += 1
                bytes += h.optLong("size")
            }
        }
        val cache = ctx.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

        var free = 0L
        var totalSpace = 0L
        try {
            val st = StatFs(Environment.getDataDirectory().path)
            free = st.availableBytes
            totalSpace = st.totalBytes
        } catch (e: Throwable) {
            // sem dados de armazenamento
        }

        var version = "?"
        var code = 0L
        try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            version = pi.versionName ?: "?"
            code = pi.longVersionCode
        } catch (e: Throwable) {
            // sem versão
        }

        return JSONObject()
            .put("total", total)
            .put("today", today)
            .put("week", week)
            .put("errors", errors)
            .put("trims", trims)
            .put("whatsapp", whats)
            .put("mp4", mp4)
            .put("mp3", mp3)
            .put("days", days)
            .put("networks", nets)
            .put("recentErrors", recentErrors)
            .put("files", files)
            .put("filesBytes", bytes)
            .put("cacheBytes", cache)
            .put("freeBytes", free)
            .put("totalBytes", totalSpace)
            .put("version", version)
            .put("versionCode", code)
            .put("android", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "")
            .put("remote", Config.STATS_URL.startsWith("https://"))
    }
}
