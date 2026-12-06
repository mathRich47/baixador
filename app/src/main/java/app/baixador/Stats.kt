package app.baixador

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object Stats {

    private fun installId(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("stats", Context.MODE_PRIVATE)
        val saved = prefs.getString("install_id", null)
        if (saved != null) return saved
        val fresh = UUID.randomUUID().toString()
        prefs.edit().putString("install_id", fresh).apply()
        return fresh
    }

    fun send(ctx: Context, event: String, format: String = "", quality: String = "", host: String = "") {
        val endpoint = Config.STATS_URL
        if (!endpoint.startsWith("https://")) return
        val id = installId(ctx)
        Thread {
            try {
                val body = JSONObject()
                    .put("t", Config.STATS_TOKEN)
                    .put("id", id)
                    .put("event", event)
                    .put("format", format)
                    .put("quality", quality)
                    .put("host", host)
                    .put("v", "5.0")
                    .toString()
                val conn = URL(endpoint).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                conn.doOutput = true
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray()) }
                conn.responseCode
                conn.disconnect()
            } catch (e: Throwable) {
                // estatística nunca deve atrapalhar o app
            }
        }.start()
    }
}
