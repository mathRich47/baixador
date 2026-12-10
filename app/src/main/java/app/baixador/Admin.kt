package app.baixador

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object Admin {
    @Volatile
    var unlocked = false

    private var fails = 0
    private var lockedUntil = 0L

    private fun file(ctx: Context) = File(ctx.filesDir, "admin.json")

    private fun read(ctx: Context): JSONObject = try {
        JSONObject(file(ctx).readText())
    } catch (e: Throwable) {
        JSONObject()
    }

    private fun write(ctx: Context, o: JSONObject) {
        file(ctx).writeText(o.toString())
    }

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 60000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun hasPin(ctx: Context): Boolean = read(ctx).optString("hash").isNotEmpty()

    private fun matches(ctx: Context, pin: String): Boolean {
        val o = read(ctx)
        val salt = Base64.decode(o.optString("salt"), Base64.NO_WRAP)
        val expected = Base64.decode(o.optString("hash"), Base64.NO_WRAP)
        return MessageDigest.isEqual(expected, hash(pin, salt))
    }

    @Synchronized
    fun setPin(ctx: Context, pin: String): Boolean {
        if (pin.length < 4 || pin.length > 32) return false
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val o = read(ctx)
        o.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
        o.put("hash", Base64.encodeToString(hash(pin, salt), Base64.NO_WRAP))
        write(ctx, o)
        unlocked = true
        return true
    }

    @Synchronized
    fun login(ctx: Context, pin: String): String {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return "locked:${(lockedUntil - now) / 1000 + 1}"
        if (!hasPin(ctx)) return "bad"
        return if (matches(ctx, pin)) {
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

    @Synchronized
    fun changePin(ctx: Context, old: String, new: String): String {
        if (!unlocked) return "locked"
        if (!matches(ctx, old)) return "bad"
        return if (setPin(ctx, new)) "ok" else "short"
    }

    fun lock() {
        unlocked = false
    }

    fun getUrl(ctx: Context): String = if (unlocked) read(ctx).optString("panelUrl") else ""

    fun setUrl(ctx: Context, url: String): Boolean {
        if (!unlocked) return false
        val u = url.trim()
        if (u.isNotEmpty() && !u.startsWith("https://")) return false
        val o = read(ctx)
        o.put("panelUrl", u)
        write(ctx, o)
        return true
    }
}
