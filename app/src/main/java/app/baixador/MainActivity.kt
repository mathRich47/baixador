package app.baixador

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.start(applicationContext)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B0D12"))
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/index.html")
        Stats.send(applicationContext, "open")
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

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("engine", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notif", false)) return
        prefs.edit().putBoolean("asked_notif", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
    }

    private fun startDownloadService() {
        try {
            startForegroundService(Intent(this, DownloadService::class.java))
        } catch (e: Throwable) {
            Toast.makeText(this, "Não foi possível iniciar o serviço em segundo plano.", Toast.LENGTH_SHORT).show()
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun enqueue(urlsJson: String, format: String, quality: String): String {
            val urls = ArrayList<String>()
            try {
                val arr = JSONArray(urlsJson)
                for (i in 0 until arr.length()) urls.add(arr.getString(i))
            } catch (e: Throwable) {
                return "[]"
            }
            val fmt = if (format == "mp3") "mp3" else "mp4"
            val ids = Engine.enqueue(urls, fmt, quality)
            if (ids.length() > 0) {
                runOnUiThread {
                    askNotificationPermission()
                    startDownloadService()
                }
            }
            return ids.toString()
        }

        @JavascriptInterface
        fun queue(): String = Engine.snapshot().toString()

        @JavascriptInterface
        fun cancel(id: String) {
            Engine.cancel(id)
        }

        @JavascriptInterface
        fun retry(id: String): String {
            val ids = Engine.retry(id)
            if (ids.length() > 0) runOnUiThread { startDownloadService() }
            return ids.toString()
        }

        @JavascriptInterface
        fun clearFinished() {
            Engine.clearFinished()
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
        fun copy(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("link", text))
                Toast.makeText(this@MainActivity, "Link copiado", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun history(): String = FileHistory.list(applicationContext).toString()

        @JavascriptInterface
        fun remove(id: String, deleteFile: Boolean): String =
            FileHistory.remove(applicationContext, id, deleteFile)

        @JavascriptInterface
        fun links(): String = LinkLog.store.read(applicationContext).toString()

        @JavascriptInterface
        fun deleteLink(id: String) {
            LinkLog.store.remove(applicationContext, id)
        }

        @JavascriptInterface
        fun clearLinks() {
            LinkLog.store.clear(applicationContext)
        }

        @JavascriptInterface
        fun mail(address: String) {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$address"))
                        .putExtra(Intent.EXTRA_SUBJECT, "Baixador")
                    startActivity(i)
                } catch (e: Throwable) {
                    Toast.makeText(this@MainActivity, "Nenhum app de e-mail encontrado.", Toast.LENGTH_SHORT).show()
                }
            }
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
    }
}
