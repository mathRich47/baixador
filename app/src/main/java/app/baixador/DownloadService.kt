package app.baixador

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock

class DownloadService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var last = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        Engine.onChange = { main.post { refresh(false) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            Notifier.PROGRESS_ID,
            Notifier.progress(this, Engine.summary()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        refresh(true)
        return START_NOT_STICKY
    }

    private fun refresh(force: Boolean) {
        val s = Engine.summary()
        if (s.active == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && now - last < 400) return
        last = now
        getSystemService(NotificationManager::class.java)
            .notify(Notifier.PROGRESS_ID, Notifier.progress(this, s))
    }

    override fun onDestroy() {
        Engine.onChange = null
        super.onDestroy()
    }
}
