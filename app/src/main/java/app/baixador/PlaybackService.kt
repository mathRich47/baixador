package app.baixador

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.Looper

class PlaybackService : Service() {

    companion object {
        const val CHANNEL = "playback"
        const val NOTIF_ID = 2001
        const val A_TOGGLE = "app.baixador.action.TOGGLE"
        const val A_NEXT = "app.baixador.action.NEXT"
        const val A_PREV = "app.baixador.action.PREV"
        const val A_STOP = "app.baixador.action.STOP"

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, PlaybackService::class.java))
            } catch (e: Throwable) {
                // sem permissão para iniciar agora: o player segue sem notificação
            }
        }
    }

    private var session: MediaSession? = null
    private val main = Handler(Looper.getMainLooper())
    private var cover: Bitmap? = null
    private var coverId = ""
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL, "Reprodução de música", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)

        val s = MediaSession(this, "BaixadorMusic")
        s.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                AudioPlayer.resume()
            }

            override fun onPause() {
                AudioPlayer.pause()
            }

            override fun onSkipToNext() {
                AudioPlayer.next()
            }

            override fun onSkipToPrevious() {
                AudioPlayer.prev()
            }

            override fun onSeekTo(pos: Long) {
                AudioPlayer.seek(pos.toInt())
            }

            override fun onStop() {
                AudioPlayer.stop()
            }
        })
        s.setSessionActivity(openApp())
        s.isActive = true
        session = s
        AudioPlayer.listener = { main.post { refresh() } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_TOGGLE -> AudioPlayer.toggle()
            A_NEXT -> AudioPlayer.next()
            A_PREV -> AudioPlayer.prev()
            A_STOP -> AudioPlayer.stop()
        }
        session?.isActive = true
        startForeground(
            NOTIF_ID,
            build(AudioPlayer.info()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
        foreground = true
        refresh()
        return START_NOT_STICKY
    }

    private fun openApp(): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun action(icon: Int, title: String, act: String, code: Int): Notification.Action {
        val pi = PendingIntent.getService(
            this,
            code,
            Intent(this, PlaybackService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), title, pi).build()
    }

    private fun build(info: AudioPlayer.Info): Notification {
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (info.title.isEmpty()) "Baixador" else info.title)
            .setContentText("Baixador")
            .setContentIntent(openApp())
            .setOnlyAlertOnce(true)
            .setOngoing(info.playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        cover?.let { builder.setLargeIcon(it) }
        builder.addAction(action(R.drawable.ic_prev, "Anterior", A_PREV, 1))
        builder.addAction(
            if (info.playing) action(R.drawable.ic_pause, "Pausar", A_TOGGLE, 2)
            else action(R.drawable.ic_play, "Tocar", A_TOGGLE, 2)
        )
        builder.addAction(action(R.drawable.ic_next, "Próxima", A_NEXT, 3))
        builder.addAction(action(R.drawable.ic_close, "Fechar", A_STOP, 4))
        val st = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        session?.let { st.setMediaSession(it.sessionToken) }
        builder.setStyle(st)
        return builder.build()
    }

    private fun refresh() {
        val info = AudioPlayer.info()
        if (!info.active) {
            session?.isActive = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
            return
        }
        if (info.id != coverId) {
            coverId = info.id
            cover = Covers.bitmap(this, info.id, 320)
            if (cover == null) {
                Covers.fetchAsync(this, info.id) {
                    main.post {
                        coverId = ""
                        refresh()
                    }
                }
            }
        }
        val meta = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, info.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Baixador")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, info.dur)
        cover?.let { meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        session?.setMetadata(meta.build())

        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    if (info.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    info.pos,
                    if (info.playing) 1f else 0f
                )
                .build()
        )

        val n = build(info)
        if (!foreground) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            foreground = true
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!AudioPlayer.playingNow) AudioPlayer.stop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        AudioPlayer.listener = null
        session?.release()
        session = null
        super.onDestroy()
    }
}
