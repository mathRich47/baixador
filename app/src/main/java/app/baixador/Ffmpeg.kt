package app.baixador

import android.content.Context
import java.io.File

object Ffmpeg {

    class Result(val code: Int, val log: String)

    private val progressLine = Regex("^[a-z_0-9]+=\\S*$")

    fun binary(ctx: Context): File = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    fun available(ctx: Context): Boolean = binary(ctx).exists()

    private fun libPath(ctx: Context): String {
        val packages = File(File(ctx.noBackupFilesDir, "youtubedl-android"), "packages")
        return listOf("python", "ffmpeg", "aria2c")
            .joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
    }

    fun run(
        ctx: Context,
        args: List<String>,
        totalMs: Long,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): Result {
        val cmd = ArrayList<String>()
        cmd.add(binary(ctx).absolutePath)
        cmd.addAll(listOf("-hide_banner", "-nostdin", "-progress", "pipe:1", "-nostats"))
        cmd.addAll(args)

        val builder = ProcessBuilder(cmd).redirectErrorStream(true)
        builder.environment()["LD_LIBRARY_PATH"] = libPath(ctx)
        builder.environment()["TMPDIR"] = ctx.cacheDir.absolutePath
        val process = builder.start()

        val tail = ArrayDeque<String>()
        process.inputStream.bufferedReader().useLines { lines ->
            for (raw in lines) {
                if (isCancelled()) {
                    process.destroy()
                    break
                }
                val line = raw.trim()
                if (line.startsWith("out_time_us=") || line.startsWith("out_time_ms=")) {
                    val micros = line.substringAfter('=').toLongOrNull()
                    if (micros != null && micros >= 0 && totalMs > 0) {
                        val pct = ((micros / 1000.0) / totalMs * 100.0).toInt().coerceIn(0, 99)
                        onProgress(pct)
                    }
                } else if (line.isNotEmpty() && !progressLine.matches(line)) {
                    tail.addLast(line)
                    if (tail.size > 25) tail.removeFirst()
                }
            }
        }
        val code = process.waitFor()
        return Result(code, tail.joinToString("\n"))
    }
}
