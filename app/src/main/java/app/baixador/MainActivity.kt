package app.baixador

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    companion object {
        const val REQ_FOLDER = 11
        const val REQ_STATUS = 12
        const val REQ_PICK = 13
        const val REQ_PLAYER = 14
    }

    private lateinit var web: WebView
    private var pickPurpose = "play"
    private var pendingShared: String? = null
    private var pageReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.start(applicationContext)
        web = WebView(this)
        setContentView(web)
        applyTheme(Prefs.str(applicationContext, "theme"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                deliverShared()
            }
        }
        captureShared(intent)
        web.loadUrl("file:///android_asset/index.html")
        Stats.send(applicationContext, "open")
    }

    override fun onResume() {
        super.onResume()
        Engine.appVisible = true
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            captureShared(intent)
            deliverShared()
        }
    }

    private fun captureShared(i: Intent?) {
        if (i == null || i.action != Intent.ACTION_SEND) return
        if (i.type?.startsWith("text/") != true) return
        pendingShared = i.getStringExtra(Intent.EXTRA_TEXT)
    }

    private fun deliverShared() {
        val text = pendingShared ?: return
        if (!pageReady) return
        pendingShared = null
        js("window.onShared&&window.onShared(${JSONObject.quote(text)})")
    }

    override fun onPause() {
        Engine.appVisible = false
        super.onPause()
    }

    override fun onStop() {
        Admin.lock()
        Vault.lock()
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing && !AudioPlayer.playingNow) AudioPlayer.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::web.isInitialized) {
            val text = clipText()
            js("window.onClipboard&&window.onClipboard(${JSONObject.quote(text)})")
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (!::web.isInitialized) {
            super.onBackPressed()
            return
        }
        web.evaluateJavascript("(window.onBack?window.onBack():false)") { r ->
            if (r != "true") super@MainActivity.onBackPressed()
        }
    }

    private fun bioAvailable(): Boolean {
        return try {
            val bm = getSystemService(BiometricManager::class.java)
            bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS
        } catch (e: Throwable) {
            false
        }
    }

    private fun js(code: String) {
        if (::web.isInitialized) web.post { web.evaluateJavascript(code, null) }
    }

    @Suppress("DEPRECATION")
    private fun applyTheme(theme: String) {
        val light = theme == "light"
        val bg = Color.parseColor(if (light) "#F4F6FB" else "#0B0D12")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.setBackgroundDrawable(ColorDrawable(bg))
        if (::web.isInitialized) web.setBackgroundColor(bg)
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController
            if (c != null) {
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                c.setSystemBarsAppearance(if (light) mask else 0, mask)
            }
        } else {
            var flags = window.decorView.systemUiVisibility
            val lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            flags = if (light) flags or lightFlags else flags and lightFlags.inv()
            window.decorView.systemUiVisibility = flags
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

    private fun startPlayer(uri: String, mime: String, title: String) {
        val i = Intent(this, PlayerActivity::class.java)
            .setData(Uri.parse(uri))
            .putExtra("uri", uri)
            .putExtra("mime", mime)
            .putExtra("title", title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivityForResult(i, REQ_PLAYER)
    }

    private fun treeIntent(write: Boolean, initial: Uri?): Intent {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        if (write) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        i.addFlags(flags)
        if (initial != null && Build.VERSION.SDK_INT >= 26) i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
        return i
    }

    private fun persist(uri: Uri, write: Boolean) {
        try {
            var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (write) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: Throwable) {
            // permissão temporária basta para este uso
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_FOLDER -> {
                val uri = data.data ?: return
                persist(uri, true)
                Prefs.update(
                    applicationContext,
                    JSONObject().put("folderUri", uri.toString()).put("folderName", Storage.treeName(this, uri))
                )
                js("window.onSettings&&window.onSettings()")
            }
            REQ_STATUS -> {
                val uri = data.data ?: return
                persist(uri, false)
                Prefs.update(applicationContext, JSONObject().put("statusUri", uri.toString()))
                js("window.onStatusFolder&&window.onStatusFolder()")
            }
            REQ_PICK -> {
                val uri = data.data ?: return
                persist(uri, false)
                val title = Storage.displayName(this, uri) ?: "Arquivo"
                val mime = contentResolver.getType(uri) ?: ""
                if (pickPurpose == "wa") {
                    js("window.onPrepare&&window.onPrepare(${JSONObject.quote(uri.toString())},${JSONObject.quote(title)})")
                } else {
                    startPlayer(uri.toString(), mime, title)
                }
            }
            REQ_PLAYER -> {
                val u = data.getStringExtra("whatsapp_uri") ?: return
                val t = data.getStringExtra("title") ?: "Vídeo"
                js("window.onPrepare&&window.onPrepare(${JSONObject.quote(u)},${JSONObject.quote(t)})")
            }
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun enqueue(urlsJson: String, format: String, quality: String, start: String, end: String): String {
            val urls = ArrayList<String>()
            try {
                val arr = JSONArray(urlsJson)
                for (i in 0 until arr.length()) urls.add(arr.getString(i))
            } catch (e: Throwable) {
                return "[]"
            }
            val fmt = if (format == "mp3") "mp3" else "mp4"
            val s = Tasks.parseTime(start) ?: -1.0
            val e = Tasks.parseTime(end) ?: -1.0
            val ids = Engine.enqueue(urls, fmt, quality, s, e)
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
        fun play(uri: String, mime: String, title: String) {
            runOnUiThread { startPlayer(uri, mime, title) }
        }

        @JavascriptInterface
        fun pickFile(purpose: String) {
            runOnUiThread {
                pickPurpose = purpose
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "audio/*"))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                startActivityForResult(i, REQ_PICK)
            }
        }

        @JavascriptInterface
        fun getSettings(): String = Prefs.read(applicationContext).toString()

        @JavascriptInterface
        fun saveSettings(json: String) {
            try {
                Prefs.update(applicationContext, JSONObject(json))
            } catch (e: Throwable) {
                // ignora JSON inválido
            }
            runOnUiThread { applyTheme(Prefs.str(applicationContext, "theme")) }
        }

        @JavascriptInterface
        fun pickFolder() {
            runOnUiThread { startActivityForResult(treeIntent(true, null), REQ_FOLDER) }
        }

        @JavascriptInterface
        fun clearFolder() {
            Prefs.update(applicationContext, JSONObject().put("folderUri", "").put("folderName", ""))
        }

        @JavascriptInterface
        fun openFolder() {
            runOnUiThread { Storage.openFolder(this@MainActivity) }
        }

        @JavascriptInterface
        fun prepareWhatsApp(uri: String, title: String, split: Int, ratio: String): String =
            Tasks.whatsapp(this@MainActivity, uri, title, split, ratio)

        @JavascriptInterface
        fun taskStatus(id: String): String = Tasks.status(id)

        @JavascriptInterface
        fun cancelTask(id: String) {
            Tasks.cancel(id)
        }

        @JavascriptInterface
        fun shareMany(urisJson: String, mime: String, pkg: String) {
            runOnUiThread {
                val list = ArrayList<Uri>()
                try {
                    val arr = JSONArray(urisJson)
                    for (i in 0 until arr.length()) list.add(Uri.parse(arr.getString(i)))
                } catch (e: Throwable) {
                    return@runOnUiThread
                }
                val i = Intent(Intent.ACTION_SEND_MULTIPLE)
                i.type = mime
                i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, list)
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    if (pkg.isNotEmpty()) {
                        i.setPackage(pkg)
                        startActivity(i)
                    } else {
                        startActivity(Intent.createChooser(i, "Compartilhar"))
                    }
                } catch (e: ActivityNotFoundException) {
                    i.setPackage(null)
                    try {
                        startActivity(Intent.createChooser(i, "Compartilhar"))
                    } catch (x: Throwable) {
                        Toast.makeText(this@MainActivity, "Não foi possível compartilhar.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun openWhatsApp() {
            runOnUiThread {
                val intent = packageManager.getLaunchIntentForPackage("com.whatsapp")
                    ?: packageManager.getLaunchIntentForPackage("com.whatsapp.w4b")
                if (intent != null) startActivity(intent)
                else Toast.makeText(this@MainActivity, "WhatsApp não encontrado.", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun statusInfo(): String {
            val uri = Prefs.str(applicationContext, "statusUri")
            return JSONObject().put("granted", uri.isNotEmpty()).toString()
        }

        @JavascriptInterface
        fun pickStatusFolder() {
            runOnUiThread { startActivityForResult(treeIntent(false, Statuses.initialUri()), REQ_STATUS) }
        }

        @JavascriptInterface
        fun clearStatusFolder() {
            Prefs.update(applicationContext, JSONObject().put("statusUri", ""))
        }

        @JavascriptInterface
        fun statuses(): String = Statuses.list(applicationContext).toString()

        @JavascriptInterface
        fun statusThumb(uri: String, mime: String): String = Statuses.thumb(applicationContext, uri, mime)

        @JavascriptInterface
        fun saveStatus(uri: String, name: String, mime: String): Boolean =
            Statuses.save(applicationContext, uri, name, mime)

        @JavascriptInterface
        fun appInfo(): String {
            return try {
                val pi = packageManager.getPackageInfo(packageName, 0)
                JSONObject().put("versionName", pi.versionName ?: "").put("versionCode", pi.longVersionCode).toString()
            } catch (e: Throwable) {
                "{}"
            }
        }

        @JavascriptInterface
        fun openLink(url: String) {
            if (!url.startsWith("https://github.com/")) return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: Throwable) {
                    Toast.makeText(this@MainActivity, "Nenhum navegador encontrado.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun storageInfo(): String = Library.storage(applicationContext).toString()

        @JavascriptInterface
        fun clearCache(): String = Library.clearCache(applicationContext)

        @JavascriptInterface
        fun netState(): String {
            NetState.refreshNow(applicationContext)
            return JSONObject()
                .put("online", NetState.online)
                .put("vpn", NetState.vpn)
                .put("wifi", NetState.wifi)
                .toString()
        }

        @JavascriptInterface
        fun musicList(): String = Library.media(applicationContext, true).toString()

        @JavascriptInterface
        fun videoList(): String = Library.media(applicationContext, false).toString()

        @JavascriptInterface
        fun probeDuration(id: String, uri: String): Int = Library.probeDuration(applicationContext, id, uri)

        @JavascriptInterface
        fun thumb(uri: String, mime: String): String = Statuses.thumb(applicationContext, uri, mime)

        @JavascriptInterface
        fun musicPlay(listJson: String, start: Int) {
            runOnUiThread { askNotificationPermission() }
            AudioPlayer.play(applicationContext, listJson, start)
        }

        @JavascriptInterface
        fun cover(id: String, px: Int): String = Covers.dataUrl(applicationContext, id, px)

        @JavascriptInterface
        fun musicToggle() {
            AudioPlayer.toggle()
        }

        @JavascriptInterface
        fun musicNext() {
            AudioPlayer.next()
        }

        @JavascriptInterface
        fun musicPrev() {
            AudioPlayer.prev()
        }

        @JavascriptInterface
        fun musicSeek(ms: Int) {
            AudioPlayer.seek(ms)
        }

        @JavascriptInterface
        fun musicShuffle(on: Boolean) {
            AudioPlayer.shuffle(on)
        }

        @JavascriptInterface
        fun musicRepeat(on: Boolean) {
            AudioPlayer.repeat(on)
        }

        @JavascriptInterface
        fun musicStop() {
            AudioPlayer.stop()
        }

        @JavascriptInterface
        fun musicState(): String = AudioPlayer.state()

        @JavascriptInterface
        fun openReels(listJson: String, start: Int, priv: Boolean) {
            runOnUiThread {
                val i = Intent(this@MainActivity, ReelsActivity::class.java)
                    .putExtra("items", listJson)
                    .putExtra("start", start)
                    .putExtra("private", priv)
                startActivityForResult(i, REQ_PLAYER)
            }
        }

        @JavascriptInterface
        fun vaultState(): String =
            JSONObject()
                .put("hasPin", Vault.hasPin(applicationContext))
                .put("unlocked", Vault.unlocked)
                .put("bio", Vault.bioEnabled(applicationContext))
                .put("bioAvail", bioAvailable())
                .toString()

        @JavascriptInterface
        fun vaultSetBio(on: Boolean): Boolean = Vault.setBio(applicationContext, on)

        @JavascriptInterface
        fun vaultBio() {
            if (!Vault.hasPin(applicationContext) || !Vault.bioEnabled(applicationContext)) return
            runOnUiThread {
                try {
                    val prompt = BiometricPrompt.Builder(this@MainActivity)
                        .setTitle("Pasta privada")
                        .setSubtitle("Confirme sua identidade")
                        .setNegativeButton("Cancelar", mainExecutor) { _, _ ->
                            js("window.onVaultBio&&window.onVaultBio(false)")
                        }
                        .build()
                    prompt.authenticate(
                        CancellationSignal(),
                        mainExecutor,
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                                Vault.unlocked = true
                                js("window.onVaultBio&&window.onVaultBio(true)")
                            }

                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                                js("window.onVaultBio&&window.onVaultBio(false)")
                            }
                        }
                    )
                } catch (e: Throwable) {
                    js("window.onVaultBio&&window.onVaultBio(false)")
                }
            }
        }

        @JavascriptInterface
        fun vaultMoveAsync(id: String) {
            Thread {
                val res = Vault.move(applicationContext, id)
                js("window.onVaultMove&&window.onVaultMove(${JSONObject.quote(res)})")
            }.start()
        }

        @JavascriptInterface
        fun expandPlaylist(url: String) {
            Thread {
                val list = try {
                    Engine.expandPlaylist(url)
                } catch (e: Throwable) {
                    emptyList()
                }
                js("window.onPlaylist&&window.onPlaylist(${JSONObject.quote(url)},${JSONObject.quote(JSONArray(list).toString())})")
            }.start()
        }

        @JavascriptInterface
        fun musicSpeed(pct: Int) {
            AudioPlayer.speed(pct)
        }

        @JavascriptInterface
        fun musicSleep(minutes: Int) {
            AudioPlayer.sleep(minutes)
        }

        @JavascriptInterface
        fun musicEnqueue(id: String, uri: String, title: String, next: Boolean) {
            AudioPlayer.enqueue(applicationContext, id, uri, title, next)
        }

        @JavascriptInterface
        fun vaultSetPin(pin: String): Boolean = Vault.setPin(applicationContext, pin)

        @JavascriptInterface
        fun vaultLogin(pin: String): String = Vault.login(applicationContext, pin)

        @JavascriptInterface
        fun vaultLock() {
            Vault.lock()
        }

        @JavascriptInterface
        fun vaultList(): String = Vault.list(applicationContext).toString()

        @JavascriptInterface
        fun vaultRestore(id: String) {
            Thread {
                val res = Vault.restore(applicationContext, id)
                js("window.onVaultResult&&window.onVaultResult(${JSONObject.quote(res)})")
            }.start()
        }

        @JavascriptInterface
        fun vaultDelete(id: String) {
            if (Vault.unlocked) Vault.delete(applicationContext, id)
        }

        @JavascriptInterface
        fun adminState(): String =
            JSONObject().put("hasPin", Admin.hasPin(applicationContext)).put("unlocked", Admin.unlocked).toString()

        @JavascriptInterface
        fun adminSetPin(pin: String): Boolean {
            if (Admin.hasPin(applicationContext)) return false
            return Admin.setPin(applicationContext, pin)
        }

        @JavascriptInterface
        fun adminLogin(pin: String): String = Admin.login(applicationContext, pin)

        @JavascriptInterface
        fun adminChangePin(old: String, new: String): String = Admin.changePin(applicationContext, old, new)

        @JavascriptInterface
        fun adminLock() {
            Admin.lock()
        }

        @JavascriptInterface
        fun adminMetrics(): String =
            if (Admin.unlocked) Metrics.summary(applicationContext).toString() else ""

        @JavascriptInterface
        fun adminClearMetrics() {
            if (Admin.unlocked) Metrics.store.clear(applicationContext)
        }

        @JavascriptInterface
        fun adminGetUrl(): String = Admin.getUrl(applicationContext)

        @JavascriptInterface
        fun adminSetUrl(url: String): Boolean = Admin.setUrl(applicationContext, url)

        @JavascriptInterface
        fun adminOpenUrl() {
            val u = Admin.getUrl(applicationContext)
            if (u.startsWith("https://")) {
                runOnUiThread {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
                    } catch (e: Throwable) {
                        Toast.makeText(this@MainActivity, "Nenhum navegador encontrado.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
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
