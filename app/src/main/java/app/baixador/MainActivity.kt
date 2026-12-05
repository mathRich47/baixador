package app.baixador

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val ready = CountDownLatch(1)

    @Volatile
    private var initError: String? = null
    private val jobs = ConcurrentHashMap<String, JSONObject>()
    private val pool = Executors.newFixedThreadPool(2)
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/index.html")
        Thread { initEngine() }.start()
    }

    private fun initEngine() {
        try {
            YoutubeDL.getInstance().init(applicationContext)
            FFmpeg.getInstance().init(applicationContext)
        } catch (e: Throwable) {
            initError = "Falha ao iniciar o motor de download: ${e.message ?: e.javaClass.simpleName}"
            ready.countDown()
            return
        }
        updateEngine()
        ready.countDown()
    }

    private fun updateEngine() {
        val prefs = getSharedPreferences("engine", MODE_PRIVATE)
        val last = prefs.getLong("last_update", 0L)
        if (System.currentTimeMillis() - last < 12L * 3600 * 1000) return
        try {
            YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
            prefs.edit().putLong("last_update", System.currentTimeMillis()).apply()
        } catch (e: Throwable) {
            // segue com a versão embutida
        }
    }

    private fun setJob(id: String, block: JSONObject.() -> Unit) {
        val next = JSONObject((jobs[id] ?: JSONObject()).toString())
        next.block()
        jobs[id] = next
    }

    private fun friendly(t: Throwable): String {
        val raw = (t.message ?: t.javaClass.simpleName)
            .replace(Regex("\u001B\\[[0-9;]*m"), "")
            .replace(Regex("^ERROR:\\s*"), "")
            .trim()
        val low = raw.lowercase()
        return when {
            "not a bot" in low || "sign in" in low ->
                "O YouTube pediu login (bloqueio anti-robô). Tente outro link ou mais tarde."
            "unsupported url" in low -> "Site ou link não suportado."
            "requested format is not available" in low -> "Formato não disponível para este vídeo."
            else -> raw.take(300).ifBlank { "Falha no download." }
        }
    }

    private fun saveToDownloads(file: File, name: String, mime: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Não foi possível criar o arquivo na pasta Downloads.")
        val out = contentResolver.openOutputStream(uri)
            ?: throw IOException("Não foi possível gravar na pasta Downloads.")
        out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
    }

    private fun run(id: String, url: String, fmt: String) {
        val work = File(cacheDir, "dl_$id").apply { mkdirs() }
        try {
            ready.await()
            initError?.let { throw IllegalStateException(it) }

            val infoReq = YoutubeDLRequest(url)
            infoReq.addOption("--no-playlist")
            infoReq.addOption("--playlist-items", "1")
            val info = YoutubeDL.getInstance().getInfo(infoReq)
            val title = info.title ?: id
            setJob(id) {
                put("title", title)
                put("thumbnail", info.thumbnail ?: "")
            }

            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("--playlist-items", "1")
            req.addOption("--restrict-filenames")
            req.addOption("--no-mtime")
            req.addOption("-o", File(work, "%(id)s.%(ext)s").absolutePath)
            if (fmt == "mp3") {
                req.addOption("-f", "bestaudio/best")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", "192K")
            } else {
                req.addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b")
                req.addOption("--merge-output-format", "mp4")
            }
            YoutubeDL.getInstance().execute(req)

            val output = work.listFiles()
                ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("O arquivo não foi gerado.")

            val safe = title.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().take(100).ifBlank { id }
            val filename = "$safe.$fmt"
            saveToDownloads(output, filename, if (fmt == "mp3") "audio/mpeg" else "video/mp4")
            setJob(id) {
                put("status", "done")
                put("filename", filename)
            }
        } catch (e: Throwable) {
            setJob(id) {
                put("status", "error")
                put("error", friendly(e))
            }
        } finally {
            work.deleteRecursively()
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun start(url: String, format: String): String {
            val u = url.trim()
            if (!(u.startsWith("http://") || u.startsWith("https://"))) return ""
            val id = UUID.randomUUID().toString().replace("-", "")
            jobs[id] = JSONObject().put("status", "working")
            val fmt = if (format == "mp3") "mp3" else "mp4"
            pool.execute { run(id, u, fmt) }
            return id
        }

        @JavascriptInterface
        fun status(id: String): String {
            val job = jobs[id]
                ?: return JSONObject().put("status", "error").put("error", "Download não encontrado.").toString()
            return job.toString()
        }
    }
}
