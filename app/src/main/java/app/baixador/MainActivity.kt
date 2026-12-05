package app.baixador

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private val ready = CountDownLatch(1)

    @Volatile
    private var initError: String? = null
    private val jobs = ConcurrentHashMap<String, JSONObject>()
    private val pool = Executors.newFixedThreadPool(2)
    private val historyLock = Any()
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B0D12"))
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/index.html")
        Thread { initEngine() }.start()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::web.isInitialized) {
            val text = clipText()
            web.post {
                web.evaluateJavascript(
                    "window.onClipboard&&window.onClipboard(${JSONObject.quote(text)})",
                    null
                )
            }
        }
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
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Não foi possível criar o arquivo na pasta Downloads.")
        val out = contentResolver.openOutputStream(uri)
            ?: throw IOException("Não foi possível gravar na pasta Downloads.")
        out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
        return uri
    }

    private fun run(id: String, url: String, fmt: String, quality: String) {
        val work = File(cacheDir, "dl_$id").apply { mkdirs() }
        try {
            ready.await()
            initError?.let { throw IllegalStateException(it) }

            val infoReq = YoutubeDLRequest(url)
            infoReq.addOption("--no-playlist")
            infoReq.addOption("--playlist-items", "1")
            val info = YoutubeDL.getInstance().getInfo(infoReq)
            val title = info.title ?: id
            val thumbnail = info.thumbnail ?: ""
            setJob(id) {
                put("title", title)
                put("thumbnail", thumbnail)
                put("phase", "download")
            }

            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("--playlist-items", "1")
            req.addOption("--restrict-filenames")
            req.addOption("--no-mtime")
            req.addOption("-o", File(work, "%(id)s.%(ext)s").absolutePath)
            if (fmt == "mp3") {
                val abr = if (quality in setOf("128", "192", "320")) quality else "192"
                req.addOption("-f", "bestaudio/best")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", "${abr}K")
            } else {
                req.addOption("-f", videoSelector(quality))
                req.addOption("--merge-output-format", "mp4")
            }

            var lastPct = -1
            YoutubeDL.getInstance().execute(req, id) { progress, _, _ ->
                val pct = progress.toInt()
                if (progress >= 0f && pct != lastPct) {
                    lastPct = pct
                    setJob(id) { put("progress", progress.toDouble()) }
                }
            }
            setJob(id) { put("phase", "saving") }

            val output = work.listFiles()
                ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("O arquivo não foi gerado.")

            val safe = title.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().take(100).ifBlank { id }
            val filename = "$safe.$fmt"
            val mime = if (fmt == "mp3") "audio/mpeg" else "video/mp4"
            val size = output.length()
            val uri = saveToDownloads(output, filename, mime)

            addHistory(
                JSONObject()
                    .put("id", id)
                    .put("title", title)
                    .put("filename", filename)
                    .put("format", fmt)
                    .put("quality", quality)
                    .put("size", size)
                    .put("date", System.currentTimeMillis())
                    .put("uri", uri.toString())
                    .put("mime", mime)
                    .put("thumbnail", thumbnail)
                    .put("source", url)
            )
            setJob(id) {
                put("status", "done")
                put("filename", filename)
                put("size", size)
                put("uri", uri.toString())
                put("mime", mime)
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

    private fun historyFile() = File(filesDir, "history.json")

    private fun readHistory(): JSONArray = synchronized(historyLock) {
        try {
            JSONArray(historyFile().readText())
        } catch (e: Throwable) {
            JSONArray()
        }
    }

    private fun writeHistory(arr: JSONArray) {
        synchronized(historyLock) { historyFile().writeText(arr.toString()) }
    }

    private fun addHistory(entry: JSONObject) {
        synchronized(historyLock) {
            val old = readHistory()
            val out = JSONArray()
            out.put(entry)
            for (i in 0 until minOf(old.length(), 199)) out.put(old.get(i))
            writeHistory(out)
        }
    }

    private fun uriExists(uriStr: String): Boolean {
        if (uriStr.isEmpty()) return false
        return try {
            contentResolver.query(
                Uri.parse(uriStr),
                arrayOf(MediaStore.MediaColumns._ID),
                null,
                null,
                null
            )?.use { it.moveToFirst() } ?: false
        } catch (e: Throwable) {
            false
        }
    }

    private fun clipText(): String {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip == null || clip.itemCount == 0) ""
            else clip.getItemAt(0).coerceToText(this).toString().trim()
        } catch (e: Throwable) {
            ""
        }
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    inner class Bridge {
        @JavascriptInterface
        fun start(url: String, format: String, quality: String): String {
            val u = url.trim()
            if (!(u.startsWith("http://") || u.startsWith("https://"))) return ""
            val id = UUID.randomUUID().toString().replace("-", "")
            jobs[id] = JSONObject().put("status", "working")
            val fmt = if (format == "mp3") "mp3" else "mp4"
            pool.execute { run(id, u, fmt, quality) }
            return id
        }

        @JavascriptInterface
        fun status(id: String): String {
            val job = jobs[id]
                ?: return JSONObject().put("status", "error").put("error", "Download não encontrado.").toString()
            return job.toString()
        }

        @JavascriptInterface
        fun paste(): String {
            var result = ""
            val latch = CountDownLatch(1)
            runOnUiThread {
                result = clipText()
                latch.countDown()
            }
            latch.await(1, TimeUnit.SECONDS)
            return result
        }

        @JavascriptInterface
        fun history(): String {
            val arr = readHistory()
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                o.put("exists", uriExists(o.optString("uri")))
                out.put(o)
            }
            return out.toString()
        }

        @JavascriptInterface
        fun open(uri: String, mime: String) {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_VIEW)
                        .setDataAndType(Uri.parse(uri), mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(i)
                } catch (e: Throwable) {
                    Toast.makeText(this@MainActivity, "Nenhum app encontrado para abrir este arquivo.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun share(uri: String, mime: String) {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_SEND)
                    i.type = mime
                    i.putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(i, "Compartilhar"))
                } catch (e: Throwable) {
                    Toast.makeText(this@MainActivity, "Não foi possível compartilhar o arquivo.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun remove(id: String, deleteFile: Boolean): String {
            var result = "ok"
            synchronized(historyLock) {
                val arr = readHistory()
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.optString("id") == id) {
                        if (deleteFile) {
                            val u = o.optString("uri")
                            try {
                                contentResolver.delete(Uri.parse(u), null, null)
                                if (uriExists(u)) result = "file_kept"
                            } catch (e: Throwable) {
                                result = "file_kept"
                            }
                        }
                    } else {
                        out.put(o)
                    }
                }
                writeHistory(out)
            }
            return result
        }
    }
}
