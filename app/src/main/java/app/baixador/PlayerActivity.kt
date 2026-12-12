package app.baixador

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.util.Locale

class PlayerActivity : Activity() {

    companion object {
        private val BG = Color.parseColor("#0B0D12")
        private val SURFACE = Color.parseColor("#141821")
        private val SURFACE2 = Color.parseColor("#1B2030")
        private val ACCENT = Color.parseColor("#7C5CFF")
        private val TEXT = Color.parseColor("#F3F5FA")
        private val MUTED = Color.parseColor("#8F98AD")
    }

    private var player: ExoPlayer? = null
    private lateinit var scroll: ScrollView
    private lateinit var titleView: TextView
    private lateinit var playerView: PlayerView
    private lateinit var panel: LinearLayout
    private lateinit var startEdit: EditText
    private lateinit var endEdit: EditText
    private lateinit var preciseBox: CheckBox
    private lateinit var muteBtn: Button
    private lateinit var volume: SeekBar
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var resultRow: LinearLayout

    private val ui = Handler(Looper.getMainLooper())
    private var currentUri = ""
    private var currentMime = ""
    private var currentTitle = ""
    private var isVideo = true
    private var fullscreen = false
    private var muted = false
    private var playerHeightPx = 0
    private var lastOutUri = ""
    private var isPrivate = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        val uri = intent.getStringExtra("uri")
        if (uri == null) {
            finish()
            return
        }
        currentUri = uri
        isPrivate = uri.startsWith("file:")
        AudioPlayer.pauseForVideo()
        currentTitle = intent.getStringExtra("title")?.takeIf { it.isNotBlank() }
            ?: (Storage.displayName(this, Uri.parse(uri)) ?: "Arquivo")
        var mime = intent.getStringExtra("mime") ?: ""
        if (mime.isEmpty()) mime = contentResolver.getType(Uri.parse(uri)) ?: ""
        currentMime = mime
        isVideo = !mime.startsWith("audio")
        buildUi()
        initPlayer(uri)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

    private fun button(label: String, accent: Boolean, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 14f
            minHeight = 0
            minimumHeight = 0
            background = rounded(if (accent) ACCENT else SURFACE2)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setOnClickListener { onClick() }
        }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(MUTED)
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun weighted(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(4), 0, dp(4), 0)
        }

    private fun edit(hint: String): EditText = EditText(this).apply {
        this.hint = hint
        setHintTextColor(Color.parseColor("#5E667B"))
        setTextColor(TEXT)
        textSize = 15f
        setSingleLine(true)
        background = rounded(SURFACE, 10)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun buildUi() {
        scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        titleView = TextView(this).apply {
            text = currentTitle
            setTextColor(TEXT)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        content.addView(titleView)

        playerHeightPx = if (isVideo) resources.displayMetrics.widthPixels * 9 / 16 else dp(190)
        playerView = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            if (isVideo) {
                controllerShowTimeoutMs = 3500
            } else {
                controllerShowTimeoutMs = 0
                controllerHideOnTouch = false
            }
        }
        content.addView(
            playerView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, playerHeightPx)
        )

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }

        panel.addView(label("VOLUME"))
        val volRow = row()
        volume = SeekBar(this).apply {
            max = 100
            progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (fromUser) {
                        muted = value == 0
                        player?.volume = value / 100f
                        refreshMute()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        volRow.addView(volume, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        muteBtn = button("Mudo", false) { toggleMute() }
        volRow.addView(muteBtn)
        panel.addView(volRow)

        val trimParent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (isPrivate) visibility = View.GONE
        }
        trimParent.addView(label("CORTAR TRECHO"))
        val marks = row()
        marks.addView(button("Marcar início", false) { startEdit.setText(fmtMs(player?.currentPosition ?: 0L)) }, weighted())
        marks.addView(button("Marcar fim", false) { endEdit.setText(fmtMs(player?.currentPosition ?: 0L)) }, weighted())
        trimParent.addView(marks)

        val times = row()
        startEdit = edit("Início (MM:SS)")
        endEdit = edit("Fim (MM:SS)")
        times.addView(startEdit, weighted())
        times.addView(endEdit, weighted())
        val timesLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        timesLp.topMargin = dp(8)
        trimParent.addView(times, timesLp)

        preciseBox = CheckBox(this).apply {
            text = "Corte preciso (recodifica, mais lento)"
            setTextColor(MUTED)
            textSize = 13f
        }
        trimParent.addView(preciseBox)

        val actions = row()
        actions.addView(button("Cortar e salvar", true) { doCut() }, weighted())
        if (isVideo) actions.addView(button("Status do WhatsApp", false) { sendToWhatsapp() }, weighted())
        trimParent.addView(actions)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        val pbLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
        pbLp.topMargin = dp(14)
        trimParent.addView(progressBar, pbLp)

        statusText = TextView(this).apply {
            setTextColor(MUTED)
            textSize = 13f
            setPadding(0, dp(8), 0, 0)
        }
        trimParent.addView(statusText)

        resultRow = row().apply { visibility = View.GONE }
        resultRow.addView(button("Reproduzir corte", true) { playOutput() }, weighted())
        resultRow.addView(button("Compartilhar", false) { shareOutput() }, weighted())
        trimParent.addView(resultRow)
        panel.addView(trimParent)

        content.addView(panel)
        scroll.addView(content)
        setContentView(scroll)
    }

    private fun initPlayer(uri: String) {
        val p = ExoPlayer.Builder(this).build()
        player = p
        playerView.player = p
        if (isVideo) playerView.setFullscreenButtonClickListener { fs -> setFullscreen(fs) }
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                say("Não foi possível reproduzir este arquivo.")
            }
        })
        p.setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
        p.prepare()
        p.playWhenReady = true
    }

    private fun say(msg: String) {
        statusText.text = msg
    }

    private fun fmtMs(ms: Long): String {
        val h = ms / 3600000
        val m = (ms / 60000) % 60
        val s = (ms / 1000) % 60
        val milli = ms % 1000
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d.%03d", h, m, s, milli)
        else String.format(Locale.US, "%02d:%02d.%03d", m, s, milli)
    }

    private fun toggleMute() {
        muted = !muted
        player?.volume = if (muted) 0f else (volume.progress.coerceAtLeast(1) / 100f)
        refreshMute()
    }

    private fun refreshMute() {
        muteBtn.text = if (muted) "Ativar som" else "Mudo"
    }

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        titleView.visibility = if (on) View.GONE else View.VISIBLE
        panel.visibility = if (on) View.GONE else View.VISIBLE
        val lp = playerView.layoutParams
        lp.height = if (on) ViewGroup.LayoutParams.MATCH_PARENT else playerHeightPx
        playerView.layoutParams = lp
        scroll.isFillViewport = on
        scroll.scrollTo(0, 0)
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        hideSystemBars(on)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars(hide: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            if (hide) {
                c.hide(WindowInsets.Type.systemBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                c.show(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = if (hide) {
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            } else {
                0
            }
        }
    }

    private fun doCut() {
        val sRaw = startEdit.text.toString()
        val eRaw = endEdit.text.toString()
        val s = Tasks.parseTime(sRaw)
        val e = Tasks.parseTime(eRaw)
        if ((sRaw.isNotBlank() && s == null) || (eRaw.isNotBlank() && e == null)) {
            say("Tempo inválido. Use MM:SS ou HH:MM:SS.")
            return
        }
        if (s == null && e == null) {
            say("Defina o início e/ou o fim do corte (use Marcar início e Marcar fim).")
            return
        }
        val start = s ?: 0.0
        if (e != null && e <= start) {
            say("O fim precisa ser maior que o início.")
            return
        }
        player?.pause()
        resultRow.visibility = View.GONE
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
        say("Cortando…")
        val id = Tasks.trim(this, currentUri, currentTitle, start, e ?: -1.0, preciseBox.isChecked)
        pollTask(id)
    }

    private fun pollTask(id: String) {
        val j = try {
            JSONObject(Tasks.status(id))
        } catch (e: Throwable) {
            say("Não foi possível ler o status do corte.")
            progressBar.visibility = View.GONE
            return
        }
        progressBar.progress = j.optInt("progress", 0)
        when (j.optString("status")) {
            "done" -> {
                progressBar.visibility = View.GONE
                val outs = j.optJSONArray("outputs")
                if (outs != null && outs.length() > 0) {
                    lastOutUri = outs.getJSONObject(0).optString("uri")
                    say("Corte salvo. " + outs.getJSONObject(0).optString("name"))
                    resultRow.visibility = View.VISIBLE
                } else {
                    say("Corte concluído.")
                }
            }
            "error" -> {
                progressBar.visibility = View.GONE
                say(j.optString("error").ifBlank { "Falha ao cortar." })
            }
            else -> {
                say(j.optString("note"))
                ui.postDelayed({ pollTask(id) }, 500)
            }
        }
    }

    private fun playOutput() {
        if (lastOutUri.isEmpty()) return
        currentUri = lastOutUri
        val p = player ?: return
        p.setMediaItem(MediaItem.fromUri(Uri.parse(lastOutUri)))
        p.prepare()
        p.playWhenReady = true
        startEdit.setText("")
        endEdit.setText("")
        titleView.text = "$currentTitle (corte)"
        resultRow.visibility = View.GONE
        say("")
    }

    private fun shareOutput() {
        if (lastOutUri.isEmpty()) return
        try {
            val i = Intent(Intent.ACTION_SEND)
            i.type = if (isVideo) "video/*" else "audio/*"
            i.putExtra(Intent.EXTRA_STREAM, Uri.parse(lastOutUri))
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, "Compartilhar"))
        } catch (e: Throwable) {
            say("Não foi possível compartilhar.")
        }
    }

    private fun sendToWhatsapp() {
        setResult(RESULT_OK, Intent().putExtra("whatsapp_uri", currentUri).putExtra("title", currentTitle))
        finish()
    }

    override fun onPause() {
        player?.pause()
        super.onPause()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (fullscreen) setFullscreen(false) else super.onBackPressed()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        AudioPlayer.resumeAfterVideo()
        super.onDestroy()
    }
}
