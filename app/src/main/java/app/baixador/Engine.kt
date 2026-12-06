package app.baixador

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

object Engine {

    private const val MAX_PARALLEL = 2
    private const val MAX_ITEMS = 100

    class CancelledException : Exception()

    class Item(val id: String, val url: String, val fmt: String, val quality: String) {
        @Volatile var status = "waiting"
        @Volatile var cancelled = false
        @Volatile var batch = 0
        @Volatile var title: String? = null
        @Volatile var thumbnail = ""
        @Volatile var progress = -1f
        @Volatile var phase = ""
        @Volatile var error: String? = null
        @Volatile var uri = ""
        @Volatile var mime = ""
        @Volatile var filename = ""
        @Volatile var size = 0L
        val host: String = Uri.parse(url).host?.removePrefix("www.") ?: ""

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
    }

    class Summary(val active: Int, val total: Int, val finished: Int, val title: String, val pct: Int)

    private lateinit var app: Context
    private val ready = CountDownLatch(1)

    @Volatile
    private var initError: String? = null
    private var started = false
    private var batchId = 0
    private val items = Collections.synchronizedList(ArrayList<Item>())
    private val pool = Executors.newFixedThreadPool(MAX_PARALLEL)

    @Volatile
    var onChange: (() -> Unit)? = null

    private fun changed() {
        onChange?.invoke()
    }

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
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

    fun enqueue(urls: List<String>, fmt: String, quality: String): JSONArray {
        val ids = JSONArray()
        synchronized(items) {
            if (activeCount() == 0) batchId += 1
            Unit
        }
        for (raw in urls) {
            val url = raw.trim()
            if (!(url.startsWith("http://") || url.startsWith("https://"))) continue
            val item = Item(UUID.randomUUID().toString().replace("-", ""), url, fmt, quality)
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
        for (it in list) out.put(it.toJson())
        return out
    }

    fun summary(): Summary {
        val list = synchronized(items) { items.toList() }
        val batch = list.filter { it.batch == batchId && it.status != "cancelled" }
        val active = batch.count { it.status == "waiting" || it.status == "downloading" }
        val finished = batch.count { it.status == "done" || it.status == "error" }
        val current = batch.firstOrNull { it.status == "downloading" }
        val pct = current?.progress?.toInt()?.coerceIn(0, 100) ?: -1
        return Summary(active, batch.size, finished, current?.title ?: "", pct)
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
                YoutubeDL.getInstance().destroyProcessById(item.id)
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
        return enqueue(listOf(old.url), old.fmt, old.quality)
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

    private fun videoSelector(quality: String): String {
        val h = quality.toIntOrNull() ?: return "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b"
        return "bv*[height<=$h][ext=mp4]+ba[ext=m4a]/b[height<=$h][ext=mp4]/" +
            "bv*[height<=$h]+ba/b[height<=$h]/b"
    }

    private fun saveToDownloads(file: File, name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = app.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Não foi possível criar o arquivo na pasta Downloads.")
        val out = resolver.openOutputStream(uri)
            ?: throw IOException("Não foi possível gravar na pasta Downloads.")
        out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    private fun run(item: Item) {
        if (item.cancelled) return
        val work = File(app.cacheDir, "dl_${item.id}").apply { mkdirs() }
        try {
            item.status = "downloading"
            changed()
            ready.await()
            initError?.let { throw IllegalStateException(it) }
            if (item.cancelled) throw CancelledException()

            val infoReq = YoutubeDLRequest(item.url)
            infoReq.addOption("--no-playlist")
            infoReq.addOption("--playlist-items", "1")
            val info = YoutubeDL.getInstance().getInfo(infoReq)
            val title = info.title ?: item.id
            item.title = title
            item.thumbnail = info.thumbnail ?: ""
            item.phase = "download"
            changed()
            if (item.cancelled) throw CancelledException()

            val req = YoutubeDLRequest(item.url)
            req.addOption("--no-playlist")
            req.addOption("--playlist-items", "1")
            req.addOption("--restrict-filenames")
            req.addOption("--no-mtime")
            req.addOption("-o", File(work, "%(id)s.%(ext)s").absolutePath)
            if (item.fmt == "mp3") {
                val abr = if (item.quality in setOf("128", "192", "320")) item.quality else "192"
                req.addOption("-f", "bestaudio/best")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", "${abr}K")
            } else {
                req.addOption("-f", videoSelector(item.quality))
                req.addOption("--merge-output-format", "mp4")
            }

            var lastPct = -1
            YoutubeDL.getInstance().execute(req, item.id) { progress, _, _ ->
                val pct = progress.toInt()
                if (progress >= 0f && pct != lastPct) {
                    lastPct = pct
                    item.progress = progress
                    changed()
                }
            }
            item.phase = "saving"
            changed()

            val output = work.listFiles()
                ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("O arquivo não foi gerado.")

            val safe = title.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().take(100).ifBlank { item.id }
            val filename = "$safe.${item.fmt}"
            val mime = if (item.fmt == "mp3") "audio/mpeg" else "video/mp4"
            val size = output.length()
            val uri = saveToDownloads(output, filename, mime)

            FileHistory.add(
                app,
                JSONObject()
                    .put("id", item.id)
                    .put("title", title)
                    .put("filename", filename)
                    .put("format", item.fmt)
                    .put("quality", item.quality)
                    .put("size", size)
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
            Stats.send(app, "download", item.fmt, item.quality, item.host)
            Notifier.done(app, item)
        } catch (e: Throwable) {
            if (item.cancelled) {
                item.status = "cancelled"
            } else {
                item.status = "error"
                item.error = friendly(e)
                Stats.send(app, "error", item.fmt, item.quality, item.host)
                Notifier.failed(app, item)
            }
            LinkLog.update(app, item)
        } finally {
            work.deleteRecursively()
            changed()
        }
    }
}
