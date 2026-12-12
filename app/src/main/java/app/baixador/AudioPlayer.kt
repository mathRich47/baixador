package app.baixador

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.json.JSONArray
import org.json.JSONObject

object AudioPlayer {

    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var titles: List<String> = emptyList()
    private var ids: List<String> = emptyList()

    @Volatile
    private var snapshot: String = "{\"active\":false}"

    private val ticker = object : Runnable {
        override fun run() {
            publish()
            if (player?.isPlaying == true) main.postDelayed(this, 400)
        }
    }

    private fun ensure(ctx: Context): ExoPlayer {
        player?.let { return it }
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val p = ExoPlayer.Builder(ctx.applicationContext)
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                publish()
                if (player.isPlaying) {
                    main.removeCallbacks(ticker)
                    main.post(ticker)
                }
            }
        })
        this.player = p
        return p
    }

    private fun publish() {
        val p = player
        if (p == null || p.mediaItemCount == 0) {
            snapshot = "{\"active\":false}"
            return
        }
        val idx = p.currentMediaItemIndex
        val dur = p.duration
        snapshot = JSONObject()
            .put("active", true)
            .put("index", idx)
            .put("id", ids.getOrElse(idx) { "" })
            .put("title", titles.getOrElse(idx) { "" })
            .put("playing", p.isPlaying)
            .put("pos", p.currentPosition)
            .put("dur", if (dur > 0) dur else 0L)
            .put("shuffle", p.shuffleModeEnabled)
            .put("repeat", p.repeatMode == Player.REPEAT_MODE_ALL)
            .put("count", p.mediaItemCount)
            .toString()
    }

    fun state(): String = snapshot

    fun play(ctx: Context, listJson: String, start: Int) {
        val arr = try {
            JSONArray(listJson)
        } catch (e: Throwable) {
            return
        }
        if (arr.length() == 0) return
        val uris = ArrayList<String>()
        val t = ArrayList<String>()
        val i = ArrayList<String>()
        for (n in 0 until arr.length()) {
            val o = arr.getJSONObject(n)
            uris.add(o.optString("uri"))
            t.add(o.optString("title"))
            i.add(o.optString("id"))
        }
        main.post {
            val p = ensure(ctx)
            titles = t
            ids = i
            p.setMediaItems(uris.map { MediaItem.fromUri(Uri.parse(it)) }, start.coerceIn(0, uris.size - 1), 0L)
            p.prepare()
            p.playWhenReady = true
            publish()
        }
    }

    fun toggle() {
        main.post {
            val p = player ?: return@post
            if (p.playbackState == Player.STATE_ENDED) {
                p.seekTo(0, 0L)
                p.play()
            } else if (p.isPlaying) {
                p.pause()
            } else {
                p.play()
            }
            publish()
        }
    }

    fun pause() {
        main.post {
            player?.pause()
            publish()
        }
    }

    fun next() {
        main.post {
            player?.seekToNext()
            publish()
        }
    }

    fun prev() {
        main.post {
            player?.seekToPrevious()
            publish()
        }
    }

    fun seek(ms: Int) {
        main.post {
            player?.seekTo(ms.toLong())
            publish()
        }
    }

    fun shuffle(on: Boolean) {
        main.post {
            player?.shuffleModeEnabled = on
            publish()
        }
    }

    fun repeat(on: Boolean) {
        main.post {
            player?.repeatMode = if (on) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
            publish()
        }
    }

    fun stop() {
        main.post {
            player?.stop()
            player?.clearMediaItems()
            publish()
        }
    }

    fun release() {
        main.post {
            main.removeCallbacks(ticker)
            player?.release()
            player = null
            publish()
        }
    }
}
