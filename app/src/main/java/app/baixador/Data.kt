package app.baixador

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class JsonStore(private val fileName: String, private val max: Int) {
    private val lock = Any()

    private fun file(ctx: Context) = File(ctx.filesDir, fileName)

    fun read(ctx: Context): JSONArray = synchronized(lock) {
        try {
            JSONArray(file(ctx).readText())
        } catch (e: Throwable) {
            JSONArray()
        }
    }

    fun write(ctx: Context, arr: JSONArray) {
        synchronized(lock) { file(ctx).writeText(arr.toString()) }
    }

    fun addFirst(ctx: Context, entry: JSONObject) {
        synchronized(lock) {
            val old = read(ctx)
            val out = JSONArray()
            out.put(entry)
            for (i in 0 until minOf(old.length(), max - 1)) out.put(old.get(i))
            write(ctx, out)
        }
    }

    fun update(ctx: Context, id: String, block: JSONObject.() -> Unit) {
        synchronized(lock) {
            val arr = read(ctx)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("id") == id) {
                    o.block()
                    write(ctx, arr)
                    return
                }
            }
        }
    }

    fun remove(ctx: Context, id: String) {
        synchronized(lock) {
            val arr = read(ctx)
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("id") != id) out.put(o)
            }
            write(ctx, out)
        }
    }

    fun clear(ctx: Context) {
        synchronized(lock) { write(ctx, JSONArray()) }
    }
}

object FileHistory {
    val store = JsonStore("history.json", 200)

    fun add(ctx: Context, entry: JSONObject) = store.addFirst(ctx, entry)

    fun uriExists(ctx: Context, uriStr: String): Boolean {
        if (uriStr.isEmpty()) return false
        return try {
            ctx.contentResolver.query(
                Uri.parse(uriStr),
                arrayOf(MediaStore.MediaColumns._ID),
                null,
                null,
                null
            )?.use { it.moveToFirst() } ?: false
        } catch (e: Throwable) {
            false
        }
    }

    fun list(ctx: Context): JSONArray {
        val arr = store.read(ctx)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            o.put("exists", uriExists(ctx, o.optString("uri")))
            out.put(o)
        }
        return out
    }

    fun remove(ctx: Context, id: String, deleteFile: Boolean): String {
        var result = "ok"
        if (deleteFile) {
            val arr = store.read(ctx)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("id") == id) {
                    val u = o.optString("uri")
                    try {
                        ctx.contentResolver.delete(Uri.parse(u), null, null)
                        if (uriExists(ctx, u)) result = "file_kept"
                    } catch (e: Throwable) {
                        result = "file_kept"
                    }
                }
            }
        }
        store.remove(ctx, id)
        return result
    }
}

object LinkLog {
    val store = JsonStore("links.json", 300)

    fun record(ctx: Context, item: Engine.Item) {
        store.addFirst(
            ctx,
            JSONObject()
                .put("id", item.id)
                .put("url", item.url)
                .put("host", item.host)
                .put("title", "")
                .put("format", item.fmt)
                .put("quality", item.quality)
                .put("status", item.status)
                .put("date", System.currentTimeMillis())
        )
    }

    fun update(ctx: Context, item: Engine.Item) {
        store.update(ctx, item.id) {
            put("status", item.status)
            put("title", item.title ?: "")
        }
    }
}
