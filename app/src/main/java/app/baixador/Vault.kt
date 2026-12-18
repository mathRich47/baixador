package app.baixador

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object Vault {
    @Volatile
    var unlocked = false

    private var fails = 0
    private var lockedUntil = 0L

    val store = JsonStore("private.json", 500)

    private fun gateFile(ctx: Context) = File(ctx.filesDir, "vault.json")

    private fun dir(ctx: Context): File = File(ctx.filesDir, "private").apply { mkdirs() }

    private fun readGate(ctx: Context): JSONObject = try {
        JSONObject(gateFile(ctx).readText())
    } catch (e: Throwable) {
        JSONObject()
    }

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 60000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun hasPin(ctx: Context): Boolean = readGate(ctx).optString("hash").isNotEmpty()

    @Synchronized
    fun setPin(ctx: Context, pin: String): Boolean {
        if (pin.length < 4 || pin.length > 32) return false
        if (hasPin(ctx)) return false
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val o = JSONObject()
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("hash", Base64.encodeToString(hash(pin, salt), Base64.NO_WRAP))
        gateFile(ctx).writeText(o.toString())
        unlocked = true
        return true
    }

    @Synchronized
    fun login(ctx: Context, pin: String): String {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return "locked:${(lockedUntil - now) / 1000 + 1}"
        if (!hasPin(ctx)) return "bad"
        val o = readGate(ctx)
        val salt = Base64.decode(o.optString("salt"), Base64.NO_WRAP)
        val expected = Base64.decode(o.optString("hash"), Base64.NO_WRAP)
        return if (MessageDigest.isEqual(expected, hash(pin, salt))) {
            fails = 0
            unlocked = true
            "ok"
        } else {
            fails += 1
            if (fails >= 5) {
                fails = 0
                lockedUntil = now + 30000
                "locked:30"
            } else {
                "bad"
            }
        }
    }

    fun lock() {
        unlocked = false
    }

    fun bioEnabled(ctx: Context): Boolean = readGate(ctx).optBoolean("bio")

    fun setBio(ctx: Context, on: Boolean): Boolean {
        if (!unlocked) return false
        val o = readGate(ctx)
        o.put("bio", on)
        gateFile(ctx).writeText(o.toString())
        return true
    }

    fun list(ctx: Context): JSONArray {
        val out = JSONArray()
        if (!unlocked) return out
        val src = store.read(ctx)
        for (i in 0 until src.length()) {
            val o = src.getJSONObject(i)
            val f = File(o.optString("path"))
            o.put("uri", Uri.fromFile(f).toString())
            o.put("exists", f.exists())
            out.put(o)
        }
        return out
    }

    fun move(ctx: Context, historyId: String): String {
        if (!unlocked) return "locked"
        val hist = FileHistory.store.read(ctx)
        var entry: JSONObject? = null
        for (i in 0 until hist.length()) {
            val o = hist.getJSONObject(i)
            if (o.optString("id") == historyId) entry = o
        }
        val e = entry ?: return "notfound"
        val uriStr = e.optString("uri")
        val ext = e.optString("filename").substringAfterLast('.', "mp4").take(5)
        val target = File(dir(ctx), "$historyId.$ext")
        try {
            val input = ctx.contentResolver.openInputStream(Uri.parse(uriStr)) ?: return "error"
            input.use { i -> target.outputStream().use { o -> i.copyTo(o) } }
            if (!target.exists() || target.length() == 0L) {
                target.delete()
                return "error"
            }
        } catch (x: Throwable) {
            target.delete()
            return "error"
        }
        val entryOut = JSONObject()
            .put("id", historyId)
            .put("title", e.optString("title"))
            .put("filename", e.optString("filename"))
            .put("format", e.optString("format"))
            .put("mime", e.optString("mime"))
            .put("quality", e.optString("quality"))
            .put("size", target.length())
            .put("date", e.optLong("date"))
            .put("duration", e.optInt("duration"))
            .put("thumbnail", e.optString("thumbnail"))
            .put("path", target.absolutePath)
        store.addFirst(ctx, entryOut)
        Storage.delete(ctx, uriStr)
        if (Storage.exists(ctx, uriStr)) {
            store.remove(ctx, historyId)
            target.delete()
            return "orig_kept"
        }
        FileHistory.store.remove(ctx, historyId)
        return "ok"
    }

    fun restore(ctx: Context, id: String): String {
        if (!unlocked) return "locked"
        val arr = store.read(ctx)
        var entry: JSONObject? = null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("id") == id) entry = o
        }
        val e = entry ?: return "notfound"
        val f = File(e.optString("path"))
        if (!f.exists()) {
            store.remove(ctx, id)
            return "notfound"
        }
        return try {
            val mime = e.optString("mime")
            val uri = Storage.saveDownload(ctx, f, e.optString("filename"), mime)
            FileHistory.add(
                ctx,
                JSONObject()
                    .put("id", id)
                    .put("title", e.optString("title"))
                    .put("filename", e.optString("filename"))
                    .put("format", e.optString("format"))
                    .put("quality", e.optString("quality"))
                    .put("size", f.length())
                    .put("date", e.optLong("date"))
                    .put("duration", e.optInt("duration"))
                    .put("uri", uri.toString())
                    .put("mime", mime)
                    .put("thumbnail", e.optString("thumbnail"))
                    .put("source", "")
            )
            f.delete()
            store.remove(ctx, id)
            "ok"
        } catch (x: Throwable) {
            "error"
        }
    }

    fun delete(ctx: Context, id: String) {
        val arr = store.read(ctx)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("id") == id) File(o.optString("path")).delete()
        }
        store.remove(ctx, id)
    }
}
