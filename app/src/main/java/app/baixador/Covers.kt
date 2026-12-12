package app.baixador

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

object Covers {

    private val inflight = Collections.synchronizedSet(HashSet<String>())
    private val lastTry = ConcurrentHashMap<String, Long>()

    private fun dir(ctx: Context): File = File(ctx.filesDir, "covers").apply { mkdirs() }

    fun file(ctx: Context, id: String): File = File(dir(ctx), "$id.jpg")

    fun save(ctx: Context, id: String, url: String): Boolean {
        if (id.isEmpty() || !url.startsWith("http")) return false
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            val src = conn.inputStream.use { BitmapFactory.decodeStream(it) } ?: return false
            val side = minOf(src.width, src.height)
            val square = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
            val out = Bitmap.createScaledBitmap(square, 512, 512, true)
            file(ctx, id).outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            true
        } catch (e: Throwable) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    fun bitmap(ctx: Context, id: String, px: Int): Bitmap? {
        val f = file(ctx, id)
        if (!f.exists()) return null
        val src = BitmapFactory.decodeFile(f.absolutePath) ?: return null
        return if (src.width == px) src else Bitmap.createScaledBitmap(src, px, px, true)
    }

    private fun urlFor(ctx: Context, id: String): String {
        val arr = FileHistory.store.read(ctx)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("id") == id) return o.optString("thumbnail")
        }
        return ""
    }

    fun fetchAsync(ctx: Context, id: String, done: (() -> Unit)? = null) {
        if (id.isEmpty() || file(ctx, id).exists()) return
        val now = System.currentTimeMillis()
        if (now - (lastTry[id] ?: 0L) < 60000L) return
        if (!inflight.add(id)) return
        lastTry[id] = now
        val app = ctx.applicationContext
        Thread {
            try {
                val url = urlFor(app, id)
                if (url.isNotEmpty() && save(app, id, url)) done?.invoke()
            } finally {
                inflight.remove(id)
            }
        }.start()
    }

    fun dataUrl(ctx: Context, id: String, px: Int): String {
        if (!file(ctx, id).exists()) {
            fetchAsync(ctx, id)
            return ""
        }
        val bmp = bitmap(ctx, id, px.coerceIn(48, 512)) ?: return ""
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos)
        return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
