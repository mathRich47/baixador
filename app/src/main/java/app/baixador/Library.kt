package app.baixador

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.json.JSONArray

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
