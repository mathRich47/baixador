package app.baixador

import android.content.Context
import org.json.JSONObject
import java.io.File

object Prefs {
    private val lock = Any()

    private fun file(ctx: Context) = File(ctx.filesDir, "config.json")

    private fun defaults(): JSONObject = JSONObject()
        .put("theme", "dark")
        .put("folderUri", "")
        .put("folderName", "")
        .put("defaultFormat", "mp4")
        .put("defaultQuality", "best")
        .put("openFolder", false)
        .put("waSplit", "30")
        .put("waRatio", "keep")
        .put("statusUri", "")
        .put("embedCover", false)
        .put("wifiOnly", false)
        .put("subs", false)

    fun read(ctx: Context): JSONObject = synchronized(lock) {
        val out = defaults()
        try {
            val saved = JSONObject(file(ctx).readText())
            val keys = saved.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (out.has(k)) out.put(k, saved.get(k))
            }
        } catch (e: Throwable) {
            // usa os padrões
        }
        out
    }

    fun update(ctx: Context, patch: JSONObject) {
        synchronized(lock) {
            val cur = read(ctx)
            val keys = patch.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (cur.has(k)) cur.put(k, patch.get(k))
            }
            val theme = cur.optString("theme")
            if (theme != "light" && theme != "dark") cur.put("theme", "dark")
            file(ctx).writeText(cur.toString())
        }
    }

    fun str(ctx: Context, key: String): String = read(ctx).optString(key)

    fun bool(ctx: Context, key: String): Boolean = read(ctx).optBoolean(key)
}
