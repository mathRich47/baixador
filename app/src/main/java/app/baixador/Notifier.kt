package app.baixador

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notifier {
    const val CH_PROGRESS = "progress"
    const val CH_DONE = "done"
    const val PROGRESS_ID = 1001

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_PROGRESS, "Progresso dos downloads", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, "Downloads concluídos", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun openApp(ctx: Context): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun progress(ctx: Context, s: Engine.Summary): Notification {
        val title = when {
            s.processing -> "Processando vídeo…"
            s.total > 1 -> "Baixando ${minOf(s.finished + 1, s.total)} de ${s.total}"
            else -> "Baixando…"
        }
        val builder = Notification.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(if (s.title.isBlank()) "Preparando…" else s.title)
            .setContentIntent(openApp(ctx))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (s.pct >= 0) builder.setProgress(100, s.pct, false) else builder.setProgress(0, 0, true)
        return builder.build()
    }

    fun done(ctx: Context, item: Engine.Item) {
        val text = item.title ?: item.filename
        post(ctx, item.id.hashCode(), "Download concluído", text)
    }

    fun failed(ctx: Context, item: Engine.Item) {
        post(ctx, item.id.hashCode(), "Falha no download", item.error ?: item.url)
    }

    private fun post(ctx: Context, id: Int, title: String, text: String) {
        try {
            ensureChannels(ctx)
            val n = Notification.Builder(ctx, CH_DONE)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openApp(ctx))
                .setAutoCancel(true)
                .build()
            ctx.getSystemService(NotificationManager::class.java).notify(id, n)
        } catch (e: Throwable) {
            // sem permissão de notificação: segue sem avisar
        }
    }
}
