package app.baixador

import android.app.Activity
import android.app.AlertDialog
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
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

class ReelsActivity : Activity() {

    private class Reel(val id: String, val uri: String, val title: String, val mime: String)

    private val items = ArrayList<Reel>()
    private var index = 0
    private var priv = false
    private var player: ExoPlayer? = null
    private val ui = Handler(Looper.getMainLooper())
    private var animating = false
    private var seeking = false
    private var wasPlaying = false
    private var muted = false
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L

    private lateinit var host: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var titleView: TextView
    private lateinit var counter: TextView
    private lateinit var seek: SeekBar
    private lateinit var timeView: TextView
    private lateinit var playBtn: TextView
    private lateinit var muteBtn: TextView
    private lateinit var privBtn: TextView
    private lateinit var shareBtn: TextView
    private lateinit var waBtn: TextView
    private lateinit var pausedHint: TextView

    private val ticker = object : Runnable {
        override fun run() {
            refreshProgress()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AudioPlayer.pauseForVideo()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        priv = intent.getBooleanExtra("private", false)
        try {
            val arr = JSONArray(intent.getStringExtra("items") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(Reel(o.optString("id"), o.optString("uri"), o.optString("title"), o.optString("mime")))
            }
        } catch (e: Throwable) {
            // lista vazia
        }
        if (items.isEmpty()) {
            finish()
            return
        }
        index = intent.getIntExtra("start", 0).coerceIn(0, items.size - 1)
        buildUi()
        initPlayer()
        loadCurrent()
        hideBars()
        ui.post(ticker)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun circle(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 10f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#66000000"))
            setStroke(dp(1), Color.parseColor("#55FFFFFF"))
        }
        setOnClickListener { onClick() }
    }

    private fun pill(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.parseColor("#66000000"))
            setStroke(dp(1), Color.parseColor("#55FFFFFF"))
        }
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        host = FrameLayout(this)
        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
        }
        host.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val shade = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#CC000000"))
            )
        }
        host.addView(shade, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260), Gravity.BOTTOM))

        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        val titleLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        titleLp.setMargins(dp(16), 0, dp(84), dp(128))
        host.addView(titleView, titleLp)
        root.addView(host, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val touch = View(this)
        touch.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downT = ev.eventTime
                }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dy) > dp(70) && abs(dy) > abs(dx)) {
                        go(if (dy < 0) 1 else -1)
                    } else if (abs(dx) < dp(14) && abs(dy) < dp(14) && ev.eventTime - downT < 400) {
                        togglePlay()
                    }
                }
            }
            true
        }
        root.addView(touch, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        pausedHint = TextView(this).apply {
            text = "Pausado"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#99000000"))
            }
            visibility = View.GONE
        }
        root.addView(pausedHint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(36), dp(16), 0)
        }
        top.addView(pill("Voltar") { finish() })
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        counter = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        }
        top.addView(counter)
        root.addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun add(b: TextView) {
            side.addView(b, LinearLayout.LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(12) })
        }
        muteBtn = circle("Som") { toggleMute() }
        shareBtn = circle("Enviar") { shareCurrent() }
        waBtn = circle("Status") { sendToWhatsapp() }
        privBtn = circle(if (priv) "Tirar" else "Privada") { if (priv) restoreCurrent() else moveToVault() }
        val delBtn = circle("Excluir") { confirmDelete() }
        add(muteBtn)
        if (!priv) {
            add(shareBtn)
            add(waBtn)
        }
        add(privBtn)
        add(delBtn)
        val sideLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
        sideLp.setMargins(0, 0, dp(14), dp(96))
        root.addView(side, sideLp)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(18))
        }
        val ctl = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        playBtn = pill("Pausar") { togglePlay() }
        ctl.addView(playBtn)
        ctl.addView(pill("Reiniciar") { player?.seekTo(0); player?.play() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        ctl.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        timeView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        ctl.addView(timeView)
        bottom.addView(ctl)
        seek = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    seeking = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val p = player
                    val dur = p?.duration ?: 0L
                    if (p != null && dur > 0) p.seekTo(dur * (seekBar?.progress ?: 0) / 1000)
                    seeking = false
                }
            })
        }
        bottom.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)
    }

    private fun initPlayer() {
        val p = ExoPlayer.Builder(this).build()
        p.repeatMode = Player.REPEAT_MODE_ONE
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playBtn.text = if (isPlaying) "Pausar" else "Reproduzir"
                pausedHint.visibility = if (isPlaying) View.GONE else View.VISIBLE
            }

            override fun onPlayerError(error: PlaybackException) {
                toast("Não foi possível reproduzir este vídeo.")
            }
        })
        player = p
        playerView.player = p
    }

    private fun loadCurrent() {
        val r = items[index]
        titleView.text = r.title
        counter.text = "${index + 1} / ${items.size}"
        val p = player ?: return
        p.setMediaItem(MediaItem.fromUri(Uri.parse(r.uri)))
        p.prepare()
        p.playWhenReady = true
        p.volume = if (muted) 0f else 1f
        seek.progress = 0
    }

    private fun go(delta: Int) {
        val target = index + delta
        if (animating) return
        if (target < 0 || target >= items.size) {
            toast(if (delta > 0) "Último vídeo" else "Primeiro vídeo")
            return
        }
        animating = true
        val h = host.height.toFloat()
        val out = -delta * h
        host.animate().translationY(out).alpha(0f).setDuration(150).withEndAction {
            index = target
            loadCurrent()
            host.translationY = -out
            host.animate().translationY(0f).alpha(1f).setDuration(170).withEndAction { animating = false }.start()
        }.start()
    }

    private fun togglePlay() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    private fun toggleMute() {
        muted = !muted
        player?.volume = if (muted) 0f else 1f
        muteBtn.text = if (muted) "Mudo" else "Som"
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    private fun refreshProgress() {
        val p = player ?: return
        val dur = p.duration
        val pos = p.currentPosition
        if (!seeking && dur > 0) seek.progress = (pos * 1000 / dur).toInt()
        timeView.text = fmt(pos) + " / " + (if (dur > 0) fmt(dur) else "--:--")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun shareCurrent() {
        val r = items[index]
        try {
            val i = Intent(Intent.ACTION_SEND)
            i.type = if (r.mime.isNotEmpty()) r.mime else "video/*"
            i.putExtra(Intent.EXTRA_STREAM, Uri.parse(r.uri))
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, "Compartilhar"))
        } catch (e: Throwable) {
            toast("Não foi possível compartilhar.")
        }
    }

    private fun sendToWhatsapp() {
        val r = items[index]
        setResult(RESULT_OK, Intent().putExtra("whatsapp_uri", r.uri).putExtra("title", r.title))
        finish()
    }

    private fun input(hint: String): EditText = EditText(this).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine(true)
    }

    private fun askNewPin(onOk: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val a = input("Nova senha (mínimo 4 caracteres)")
        val b = input("Repita a senha")
        box.addView(a)
        box.addView(b)
        AlertDialog.Builder(this)
            .setTitle("Criar senha da pasta privada")
            .setView(box)
            .setPositiveButton("Criar") { _, _ ->
                val x = a.text.toString()
                if (x.length < 4) {
                    toast("A senha precisa ter pelo menos 4 caracteres.")
                } else if (x != b.text.toString()) {
                    toast("As senhas não são iguais.")
                } else if (Vault.setPin(applicationContext, x)) {
                    onOk()
                } else {
                    toast("Não foi possível criar a senha.")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun askPin(onOk: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val a = input("Senha da pasta privada")
        box.addView(a)
        AlertDialog.Builder(this)
            .setTitle("Pasta privada")
            .setView(box)
            .setPositiveButton("Entrar") { _, _ ->
                val res = Vault.login(applicationContext, a.text.toString())
                when {
                    res == "ok" -> onOk()
                    res.startsWith("locked:") -> toast("Muitas tentativas. Aguarde ${res.substringAfter(':')} s.")
                    else -> toast("Senha incorreta.")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun needVault(then: () -> Unit) {
        val ctx = applicationContext
        when {
            !Vault.hasPin(ctx) -> askNewPin(then)
            !Vault.unlocked -> askPin(then)
            else -> then()
        }
    }

    private fun moveToVault() {
        needVault {
            val r = items[index]
            toast("Movendo para a pasta privada…")
            Thread {
                val res = Vault.move(applicationContext, r.id)
                runOnUiThread {
                    when (res) {
                        "ok" -> {
                            toast("Movido para a pasta privada")
                            removeCurrent()
                        }
                        "orig_kept" -> toast("Não foi possível remover o original. Nada foi movido.")
                        else -> toast("Não foi possível mover o vídeo.")
                    }
                }
            }.start()
        }
    }

    private fun restoreCurrent() {
        val r = items[index]
        Thread {
            val res = Vault.restore(applicationContext, r.id)
            runOnUiThread {
                if (res == "ok") {
                    toast("Voltou para os downloads")
                    removeCurrent()
                } else {
                    toast("Não foi possível restaurar o vídeo.")
                }
            }
        }.start()
    }

    private fun confirmDelete() {
        val r = items[index]
        AlertDialog.Builder(this)
            .setTitle("Excluir vídeo?")
            .setMessage(r.title)
            .setPositiveButton("Excluir") { _, _ ->
                Thread {
                    var res = "ok"
                    if (priv) Vault.delete(applicationContext, r.id)
                    else res = FileHistory.remove(applicationContext, r.id, true)
                    runOnUiThread {
                        toast(if (res == "file_kept") "Removido do histórico, mas o arquivo não pôde ser apagado." else "Vídeo excluído")
                        removeCurrent()
                    }
                }.start()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun removeCurrent() {
        items.removeAt(index)
        if (items.isEmpty()) {
            finish()
            return
        }
        if (index >= items.size) index = items.size - 1
        loadCurrent()
    }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            c.hide(WindowInsets.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    override fun onPause() {
        wasPlaying = player?.isPlaying == true
        player?.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (wasPlaying) player?.play()
    }

    override fun onStop() {
        if (priv) Vault.lock()
        super.onStop()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        AudioPlayer.resumeAfterVideo()
        super.onDestroy()
    }
}
