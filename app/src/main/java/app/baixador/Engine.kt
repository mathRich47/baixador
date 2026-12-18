package app.baixador

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object Engine {

    private const val MAX_PARALLEL = 2
    private const val MAX_ITEMS = 100

    private val PERMANENT = listOf(
        "private video", "is private", "unsupported url", "unavailable", "has been removed",
        "does not exist", "sign in", "log in", "login", "not a bot", "copyright", "members-only",
        "requested format is not available"
    )

    class CancelledException : Exception()

    class Item(
        val id: String,
        val url: String,
        val fmt: String,
        val quality: String,
        val startSec: Double,
        val endSec: Double
    ) {
        @Volatile var status = "waiting"
        @Volatile var cancelled = false
        @Volatile var batch = 0
        @Volatile var processId = ""
        @Volatile var title: String? = null
        @Volatile var thumbnail = ""
        @Volatile var progress = -1f
        @Volatile var phase = ""
        @Volatile var error: String? = null
        @Volatile var uri = ""
        @Volatile var mime = ""
        @Volatile var filename = ""
        @Volatile var size = 0L
        @Volatile var durationSec = 0
        val host: String = Uri.parse(url).host?.removePrefix("www.") ?: ""
        val hasSection: Boolean get() = startSec >= 0 || endSec > 0

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("url", url)
            .put("host", host)
            .put("format", fmt)
            .put("quality", quality)
            .put("status", status)
            .put("title", title ?: "")
            .put("thumbnail", thumbnail)
            .put("progress", progress.toDouble())
            .put("phase", phase)
            .put("error", error ?: "")
            .put("uri", uri)
            .put("mime", mime)
            .put("filename", filename)
            .put("size", size)
            .put("start", startSec)
            .put("end", endSec)
    }

    class Summary(
        val active: Int,
        val total: Int,
        val finished: Int,
        val title: String,
        val pct: Int,
        val processing: Boolean
    )

    private lateinit var app: Context
    private val ready = CountDownLatch(1)

    @Volatile
    private var initError: String? = null
    private var started = false
    private var batchId = 0
    private val items = Collections.synchronizedList(ArrayList<Item>())
    private val pool = Executors.newFixedThreadPool(MAX_PARALLEL)
    private val extra = AtomicInteger(0)

    @Volatile
    var extraTitle = ""

    @Volatile
    var extraPct = -1

    @Volatile
    var appVisible = false

    @Volatile
    var onChange: (() -> Unit)? = null

    private fun changed() {
        onChange?.invoke()
    }

    fun busy(): Boolean = activeCount() > 0 || extra.get() > 0

    fun beginExtra(title: String) {
        extraTitle = title
        extraPct = -1
        extra.incrementAndGet()
        changed()
    }

    fun endExtra() {
        extra.decrementAndGet()
        changed()
    }

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        NetState.start(app)
        Thread { initEngine() }.start()
    }

    private fun initEngine() {
        try {
            YoutubeDL.getInstance().init(app)
            FFmpeg.getInstance().init(app)
        } catch (e: Throwable) {
            initError = "Falha ao iniciar o motor de download: ${e.message ?: e.javaClass.simpleName}"
            ready.countDown()
            return
        }
        updateEngine()
        ready.countDown()
    }

    private fun updateEngine() {
        val prefs = app.getSharedPreferences("engine", Context.MODE_PRIVATE)
        val last = prefs.getLong("last_update", 0L)
        if (System.currentTimeMillis() - last < 12L * 3600 * 1000) return
        try {
            YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
            prefs.edit().putLong("last_update", System.currentTimeMillis()).apply()
        } catch (e: Throwable) {
            // segue com a versão embutida
        }
    }

    private fun activeCount(): Int = synchronized(items) {
        items.count { it.status == "waiting" || it.status == "downloading" }
    }

    fun enqueue(urls: List<String>, fmt: String, quality: String, startSec: Double, endSec: Double): JSONArray {
        val ids = JSONArray()
        synchronized(items) {
            if (activeCount() == 0) batchId += 1
            Unit
        }
        for (raw in urls) {
            val url = raw.trim()
            if (!(url.startsWith("http://") || url.startsWith("https://"))) continue
            val item = Item(UUID.randomUUID().toString().replace("-", ""), url, fmt, quality, startSec, endSec)
            item.batch = batchId
            synchronized(items) {
                items.add(item)
                while (items.size > MAX_ITEMS) {
                    val old = items.firstOrNull { it.status != "waiting" && it.status != "downloading" } ?: break
                    items.remove(old)
                }
            }
            LinkLog.record(app, item)
            ids.put(item.id)
            pool.execute { run(item) }
        }
        changed()
        return ids
    }

    fun snapshot(): JSONArray {
        val out = JSONArray()
        val list = synchronized(items) { items.toList() }
        for (entry in list) out.put(entry.toJson())
        return out
    }

    fun summary(): Summary {
        val list = synchronized(items) { items.toList() }
        val batch = list.filter { it.batch == batchId && it.status != "cancelled" }
        val dlActive = batch.count { it.status == "waiting" || it.status == "downloading" }
        val finished = batch.count { it.status == "done" || it.status == "error" }
        val current = batch.firstOrNull { it.status == "downloading" }
        val extras = extra.get()
        val processing = dlActive == 0 && extras > 0
        val title = if (processing) extraTitle else (current?.title ?: "")
        val pct = if (processing) extraPct else (current?.progress?.toInt()?.coerceIn(0, 100) ?: -1)
        return Summary(dlActive + extras, batch.size, finished, title, pct, processing)
    }

    fun cancel(id: String) {
        val item = synchronized(items) { items.firstOrNull { it.id == id } } ?: return
        if (item.status != "waiting" && item.status != "downloading") return
        item.cancelled = true
        if (item.status == "waiting") {
            item.status = "cancelled"
            LinkLog.update(app, item)
        } else {
            try {
                YoutubeDL.getInstance().destroyProcessById(item.processId)
            } catch (e: Throwable) {
                // o job termina sozinho e vira "cancelado"
            }
        }
        changed()
    }

    fun retry(id: String): JSONArray {
        val old = synchronized(items) { items.firstOrNull { it.id == id } } ?: return JSONArray()
        if (old.status != "error" && old.status != "cancelled") return JSONArray()
        synchronized(items) { items.remove(old) }
        return enqueue(listOf(old.url), old.fmt, old.quality, old.startSec, old.endSec)
    }

    fun clearFinished() {
        synchronized(items) {
            items.removeAll { it.status != "waiting" && it.status != "downloading" }
        }
        changed()
    }

    private fun friendly(t: Throwable): String {
        val raw = (t.message ?: t.javaClass.simpleName)
            .replace(Regex("\u001B\\[[0-9;]*m"), "")
            .replace(Regex("^ERROR:\\s*"), "")
            .trim()
        val low = raw.lowercase()
        return when {
            "unable to resolve host" in low || "network is unreachable" in low ||
                "timed out" in low || "unknownhost" in low || "failed to connect" in low ->
                "Sem conexão com a internet. Verifique sua rede e tente de novo."
            "not a bot" in low || "sign in" in low || "log in" in low || "login" in low ->
                "O site pediu login ou bloqueou o acesso automático. Tente outro link ou mais tarde."
            "private video" in low || "is private" in low -> "Este vídeo é privado."
            "unsupported url" in low -> "Link inválido ou site não suportado."
            "requested format is not available" in low -> "Qualidade não disponível para este vídeo. Tente outra."
            "unavailable" in low || "has been removed" in low || "does not exist" in low ->
                "Vídeo indisponível ou removido."
            else -> raw.take(300).ifBlank { "Falha no download." }
        }
    }

    private fun retryable(t: Throwable): Boolean {
        val low = (t.message ?: "").lowercase()
        return PERMANENT.none { it in low }
    }

    private fun videoSelector(quality: String): String {
        val h = quality.toIntOrNull() ?: return "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b"
        return "bv*[height<=$h][ext=mp4]+ba[ext=m4a]/b[height<=$h][ext=mp4]/" +
            "bv*[height<=$h]+ba/b[height<=$h]/b"
    }

    private fun sec(v: Double): String = String.format(Locale.US, "%.3f", v)

    private val NET_MARKERS = listOf(
        "unable to resolve host", "network is unreachable", "unknownhost", "connection reset",
        "connection refused", "connection aborted", "timed out", "temporary failure", "broken pipe",
        "no route to host", "failed to connect", "remote end closed", "incompleteread", "incomplete read",
        "eof occurred", "ssl handshake", "name resolution", "name or service not known",
        "nodename nor servname", "software caused connection abort", "http error 502", "http error 503",
        "http error 504", "transporterror", "urlopen error", "read timeout", "connection error"
    )

    private fun isNetworkError(t: Throwable): Boolean {
        val low = (t.message ?: "").lowercase()
        if ("certificate" in low) return false
        return NET_MARKERS.any { it in low }
    }

    private fun isForbidden(t: Throwable): Boolean {
        val low = (t.message ?: "").lowercase()
        return "403" in low || "forbidden" in low
    }

    private fun onWifi(): Boolean {
        NetState.refreshNow(app)
        return NetState.wifi
    }

    private fun <T> withNetRetry(item: Item, block: () -> T): T {
        var tries = 0
        val started = System.currentTimeMillis()
        while (true) {
            val gen = NetState.generation
            try {
                return block()
            } catch (e: Throwable) {
                if (item.cancelled) throw CancelledException()
                val netChanged = NetState.generation != gen
                val recoverable = isNetworkError(e) || (netChanged && isForbidden(e))
                if (!recoverable) throw e
                tries += 1
                if (tries > 40 || System.currentTimeMillis() - started > 20 * 60_000L) throw e
                val before = item.phase
                item.phase = "offline"
                changed()
                val backoff = minOf(2000L * tries, 15000L)
                var waited = 0L
                while (waited < backoff || (!NetState.online && waited < 10 * 60_000L)) {
                    if (item.cancelled) throw CancelledException()
                    Thread.sleep(500)
                    waited += 500
                }
                item.phase = if (before == "offline") "download" else before
                changed()
            }
        }
    }

    fun expandPlaylist(url: String): List<String> {
        ready.await()
        val req = YoutubeDLRequest(url)
        req.addOption("--flat-playlist")
        req.addOption("--yes-playlist")
        req.addOption("--playlist-end", "50")
        req.addOption("--no-warnings")
        req.addOption("--print", "%(webpage_url,url)s")
        val resp = YoutubeDL.getInstance().execute(req)
        return resp.out.lines().map { it.trim() }.filter { it.startsWith("http") }.distinct()
    }

    private fun buildRequest(item: Item, work: File, fast: Boolean, extras: Boolean): YoutubeDLRequest {
        val req = YoutubeDLRequest(item.url)
        req.addOption("--no-playlist")
        req.addOption("--playlist-items", "1")
        req.addOption("--restrict-filenames")
        req.addOption("--no-mtime")
        req.addOption("-o", File(work, "%(id)s.%(ext)s").absolutePath)
        if (fast) {
            req.addOption("-N", "8")
            req.addOption("--http-chunk-size", "10M")
            req.addOption("--buffer-size", "64K")
            req.addOption("--retries", "10")
            req.addOption("--fragment-retries", "10")
            req.addOption("--socket-timeout", "20")
        } else {
            req.addOption("--retries", "5")
            req.addOption("--socket-timeout", "20")
        }
        if (item.hasSection) {
            val from = if (item.startSec >= 0) item.startSec else 0.0
            val to = if (item.endSec > 0) sec(item.endSec) else "inf"
            req.addOption("--download-sections", "*${sec(from)}-$to")
        }
        if (item.fmt == "mp3") {
            val abr = if (item.quality in setOf("128", "192", "320")) item.quality else "192"
            req.addOption("-f", "bestaudio/best")
            req.addOption("-x")
            req.addOption("--audio-format", "mp3")
            req.addOption("--audio-quality", "${abr}K")
            if (extras && Prefs.bool(app, "embedCover")) {
                req.addOption("--embed-thumbnail")
                req.addOption("--convert-thumbnails", "jpg")
                req.addOption("--embed-metadata")
            }
        } else {
            req.addOption("-f", videoSelector(item.quality))
            req.addOption("--merge-output-format", "mp4")
            if (extras && Prefs.bool(app, "subs")) {
                req.addOption("--write-subs")
                req.addOption("--write-auto-subs")
                req.addOption("--sub-langs", "pt.*,en.*")
                req.addOption("--embed-subs")
            }
        }
        return req
    }

    private fun run(item: Item) {
        if (item.cancelled) return
        val work = File(app.cacheDir, "dl_${item.id}").apply { mkdirs() }
        try {
            item.status = "downloading"
            changed()
            while (Prefs.bool(app, "wifiOnly") && !onWifi()) {
                item.phase = "wifi"
                changed()
                if (item.cancelled) throw CancelledException()
                Thread.sleep(3000)
            }
            var waitedNet = 0L
            while (!NetState.online) {
                if (item.cancelled) throw CancelledException()
                if (waitedNet > 30 * 60_000L) throw IOException("Sem conexão por muito tempo.")
                item.phase = "offline"
                changed()
                Thread.sleep(1000)
                waitedNet += 1000
            }
            if (item.phase == "offline") {
                item.phase = ""
                changed()
            }
            ready.await()
            initError?.let { throw IllegalStateException(it) }
            if (item.cancelled) throw CancelledException()

            val infoReq = YoutubeDLRequest(item.url)
            infoReq.addOption("--no-playlist")
            infoReq.addOption("--playlist-items", "1")
            val info = withNetRetry(item) { YoutubeDL.getInstance().getInfo(infoReq) }
            val title = info.title ?: item.id
            item.title = title
            item.thumbnail = info.thumbnail ?: ""
            item.durationSec = info.duration
            item.phase = "download"
            changed()
            if (item.cancelled) throw CancelledException()

            var attempt = 0
            while (true) {
                attempt += 1
                val fast = attempt == 1
                try {
                    withNetRetry(item) {
                        item.processId = "${item.id}_${attempt}_${System.nanoTime()}"
                        val req = buildRequest(item, work, fast, attempt == 1)
                        var lastPct = -1
                        YoutubeDL.getInstance().execute(req, item.processId) { progress, _, _ ->
                            val pct = progress.toInt()
                            if (progress >= 0f && pct != lastPct) {
                                lastPct = pct
                                item.progress = progress
                                changed()
                            }
                        }
                    }
                    break
                } catch (e: Throwable) {
                    if (item.cancelled) throw CancelledException()
                    if (!fast || !retryable(e)) throw e
                    work.listFiles()?.forEach { it.delete() }
                    item.progress = -1f
                }
            }
            item.phase = "saving"
            changed()

            val output = work.listFiles()
                ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("O arquivo não foi gerado.")

            val safe = title.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().take(100).ifBlank { item.id }
            val suffix = if (item.hasSection) "_corte" else ""
            val filename = "$safe$suffix.${item.fmt}"
            val mime = if (item.fmt == "mp3") "audio/mpeg" else "video/mp4"
            val size = output.length()
            val uri = Storage.saveDownload(app, output, filename, mime)
            if (item.fmt == "mp3") Covers.save(app, item.id, item.thumbnail)

            FileHistory.add(
                app,
                JSONObject()
                    .put("id", item.id)
                    .put("title", title)
                    .put("filename", filename)
                    .put("format", item.fmt)
                    .put("quality", item.quality)
                    .put("size", size)
                    .put("duration", item.durationSec)
                    .put("date", System.currentTimeMillis())
                    .put("uri", uri.toString())
                    .put("mime", mime)
                    .put("thumbnail", item.thumbnail)
                    .put("source", item.url)
            )
            item.filename = filename
            item.size = size
            item.uri = uri.toString()
            item.mime = mime
            item.status = "done"
            LinkLog.update(app, item)
            Metrics.record(app, "download", item.fmt, item.quality, item.host, size)
            Notifier.done(app, item)
            if (appVisible && Prefs.bool(app, "openFolder")) Storage.openFolder(app)
        } catch (e: Throwable) {
            if (item.cancelled) {
                item.status = "cancelled"
            } else {
                item.error = friendly(e)
                item.status = "error"
                Metrics.record(app, "error", item.fmt, item.quality, item.host, 0L, item.error ?: "")
                Notifier.failed(app, item)
            }
            LinkLog.update(app, item)
        } finally {
            work.deleteRecursively()
            changed()
        }
    }
}
