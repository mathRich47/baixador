package app.baixador

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.json.JSONArray
import org.json.JSONObject

object AudioPlayer {

    class Info(
        val active: Boolean,
        val id: String,
        val title: String,
        val playing: Boolean,
        val pos: Long,
        val dur: Long
    )

    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var titles: MutableList<String> = ArrayList()
    private var ids: MutableList<String> = ArrayList()
    private var resumeAfterVideo = false
    private var sleepAt = 0L

    @Volatile
    private var snapshot: String = "{\"active\":false}"

    @Volatile
    var playingNow = false

    @Volatile
    var listener: (() -> Unit)? = null

    private val ticker = object : Runnable {
        override fun run() {
            publish()
            if (player?.isPlaying == true) main.postDelayed(this, 400)
        }
    }

    private val sleepRunnable = Runnable {
        player?.pause()
        sleepAt = 0L
        publish()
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
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                publish()
                listener?.invoke()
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
            playingNow = false
            return
        }
        val idx = p.currentMediaItemIndex
        val dur = p.duration
        playingNow = p.isPlaying
        val sleepLeft = if (sleepAt > 0) maxOf(0L, sleepAt - SystemClock.elapsedRealtime()) else 0L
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
            .put("speed", Math.round(p.playbackParameters.speed * 100))
            .put("sleepLeft", sleepLeft)
            .toString()
    }

    fun state(): String = snapshot

    fun info(): Info {
        val p = player
        if (p == null || p.mediaItemCount == 0) return Info(false, "", "", false, 0L, 0L)
        val idx = p.currentMediaItemIndex
        val dur = p.duration
        return Info(
            true,
            ids.getOrElse(idx) { "" },
            titles.getOrElse(idx) { "" },
            p.isPlaying,
            p.currentPosition,
            if (dur > 0) dur else 0L
        )
    }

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
        val app = ctx.applicationContext
        main.post {
            val p = ensure(app)
            titles = t
            ids = i
            resumeAfterVideo = false
            p.setMediaItems(uris.map { MediaItem.fromUri(Uri.parse(it)) }, start.coerceIn(0, uris.size - 1), 0L)
            p.prepare()
            p.playWhenReady = true
            publish()
            PlaybackService.start(app)
        }
    }

    fun enqueue(ctx: Context, id: String, uri: String, title: String, next: Boolean) {
        val app = ctx.applicationContext
        main.post {
            val p = ensure(app)
            if (p.mediaItemCount == 0) {
                titles = arrayListOf(title)
                ids = arrayListOf(id)
                p.setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
                p.prepare()
                p.playWhenReady = true
                publish()
                PlaybackService.start(app)
            } else {
                val idx = if (next) p.currentMediaItemIndex + 1 else p.mediaItemCount
                p.addMediaItem(idx, MediaItem.fromUri(Uri.parse(uri)))
                titles.add(idx, title)
                ids.add(idx, id)
                publish()
            }
        }
    }

    fun speed(pct: Int) {
        main.post {
            player?.setPlaybackSpeed(pct.coerceIn(50, 200) / 100f)
            publish()
        }
    }

    fun sleep(minutes: Int) {
        main.post {
            main.removeCallbacks(sleepRunnable)
            if (minutes > 0) {
                sleepAt = SystemClock.elapsedRealtime() + minutes * 60_000L
                main.postDelayed(sleepRunnable, minutes * 60_000L)
            } else {
                sleepAt = 0L
            }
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

    fun resume() {
        main.post {
            val p = player ?: return@post
            if (p.playbackState == Player.STATE_ENDED) p.seekTo(0, 0L)
            p.play()
            publish()
        }
    }

    fun pause() {
        main.post {
            player?.pause()
            publish()
        }
    }

    fun pauseForVideo() {
        main.post {
            val p = player
            resumeAfterVideo = p?.isPlaying == true
            p?.pause()
            publish()
        }
    }

    fun resumeAfterVideo() {
        main.post {
            if (resumeAfterVideo) {
                resumeAfterVideo = false
                player?.play()
                publish()
            }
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
            main.removeCallbacks(sleepRunnable)
            sleepAt = 0L
            player?.stop()
            player?.clearMediaItems()
            publish()
            listener?.invoke()
        }
    }

    fun release() {
        main.post {
            main.removeCallbacks(ticker)
            main.removeCallbacks(sleepRunnable)
            player?.release()
            player = null
            publish()
            listener?.invoke()
        }
    }
}
