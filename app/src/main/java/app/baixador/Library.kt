package app.baixador

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object Library {

    fun media(ctx: Context, audio: Boolean): JSONArray {
        val src = FileHistory.store.read(ctx)
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val o = src.getJSONObject(i)
            val mime = o.optString("mime")
            val isAudio = mime.startsWith("audio") || o.optString("format") == "mp3"
            if (isAudio != audio) continue
            if (!Storage.exists(ctx, o.optString("uri"))) continue
            out.put(o)
        }
        return out
    }

    private fun keep(f: File): Boolean = f.name.startsWith("WebView") || f.name.startsWith("org.chromium")

    fun cacheBytes(ctx: Context): Long =
        ctx.cacheDir.listFiles()?.filter { !keep(it) }
            ?.sumOf { dir -> dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } } ?: 0L

    fun clearCache(ctx: Context): String {
        if (Engine.busy()) return "busy"
        val freed = cacheBytes(ctx)
        ctx.cacheDir.listFiles()?.filter { !keep(it) }?.forEach { it.deleteRecursively() }
        return freed.toString()
    }

    fun storage(ctx: Context): JSONObject {
        var files = 0
        var bytes = 0L
        val hist = FileHistory.store.read(ctx)
        for (i in 0 until hist.length()) {
            val h = hist.getJSONObject(i)
            if (Storage.exists(ctx, h.optString("uri"))) {
                files += 1
                bytes += h.optLong("size")
            }
        }
        var free = 0L
        var total = 0L
        try {
            val st = StatFs(Environment.getDataDirectory().path)
            free = st.availableBytes
            total = st.totalBytes
        } catch (e: Throwable) {
            // sem dados de armazenamento
        }
        return JSONObject()
            .put("files", files)
            .put("filesBytes", bytes)
            .put("cacheBytes", cacheBytes(ctx))
            .put("freeBytes", free)
            .put("totalBytes", total)
    }

    fun probeDuration(ctx: Context, id: String, uriStr: String): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, Uri.parse(uriStr))
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val sec = (ms / 1000).toInt()
            if (sec > 0 && id.isNotEmpty()) FileHistory.store.update(ctx, id) { put("duration", sec) }
            sec
        } catch (e: Throwable) {
            0
        } finally {
            r.release()
        }
    }
}
