package app.baixador

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

object Tasks {

    class Out(val uri: String, val name: String, val mime: String, val size: Long)

    class Job(val id: String, val kind: String, val title: String) {
        @Volatile var status = "working"
        @Volatile var progress = 0
        @Volatile var note = "Preparando…"
        @Volatile var error = ""
        @Volatile var cancelled = false
        val outputs = CopyOnWriteArrayList<Out>()

        fun toJson(): JSONObject {
            val outs = JSONArray()
            for (o in outputs) {
                outs.put(
                    JSONObject().put("uri", o.uri).put("name", o.name).put("mime", o.mime).put("size", o.size)
                )
            }
            return JSONObject()
                .put("id", id)
                .put("kind", kind)
                .put("status", status)
                .put("progress", progress)
                .put("note", note)
                .put("error", error)
                .put("outputs", outs)
        }
    }

    class Meta(val durationMs: Long, val hasVideo: Boolean)

    private val jobs = ConcurrentHashMap<String, Job>()
    private val pool = Executors.newSingleThreadExecutor()

    fun parseTime(raw: String): Double? {
        val s = raw.trim().replace(',', '.')
        if (s.isEmpty()) return null
        val parts = s.split(":")
        if (parts.size > 3) return null
        var total = 0.0
        for (p in parts) {
            if (!Regex("^\\d+(\\.\\d+)?$").matches(p)) return null
            total = total * 60 + p.toDouble()
        }
        return total
    }

    fun status(id: String): String {
        val job = jobs[id]
            ?: return JSONObject().put("status", "error").put("error", "Tarefa não encontrada.").toString()
        return job.toJson().toString()
    }

    fun cancel(id: String) {
        jobs[id]?.cancelled = true
    }

    private fun sec(v: Double): String = String.format(Locale.US, "%.3f", v)

    private fun baseName(title: String): String {
        val noExt = title.replace(Regex("\\.(mp4|mp3|m4a|webm|mkv|mov|3gp|aac|ogg|wav)$", RegexOption.IGNORE_CASE), "")
        return noExt.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().take(60).ifBlank { "video" }
    }

    private fun submit(ctx: Context, job: Job, work: (Context, Job) -> Unit): String {
        jobs[job.id] = job
        val app = ctx.applicationContext
        Engine.beginExtra(if (job.kind == "trim") "Cortando ${job.title}" else "Preparando ${job.title}")
        try {
            ctx.startForegroundService(Intent(ctx, DownloadService::class.java))
        } catch (e: Throwable) {
            // segue sem notificação
        }
        pool.execute {
            try {
                work(app, job)
                if (job.status == "working") job.status = "done"
                job.progress = 100
            } catch (e: Throwable) {
                job.status = "error"
                job.error = if (job.cancelled) "Cancelado." else (e.message ?: "Falha ao processar o vídeo.")
            } finally {
                Engine.endExtra()
            }
        }
        return job.id
    }

    fun trim(ctx: Context, uri: String, title: String, startSec: Double, endSec: Double, precise: Boolean): String {
        val job = Job(UUID.randomUUID().toString().replace("-", ""), "trim", title)
        return submit(ctx, job) { app, j -> runTrim(app, j, uri, startSec, endSec, precise) }
    }

    fun whatsapp(ctx: Context, uri: String, title: String, splitSec: Int, ratio: String): String {
        val job = Job(UUID.randomUUID().toString().replace("-", ""), "whatsapp", title)
        return submit(ctx, job) { app, j -> runWhatsapp(app, j, uri, splitSec, ratio) }
    }

    private fun copyInput(ctx: Context, uriStr: String, job: Job): File {
        val uri = Uri.parse(uriStr)
        val name = Storage.displayName(ctx, uri) ?: "arquivo"
        var ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty() || ext.length > 5) ext = "mp4"
        val file = File(ctx.cacheDir, "in_${job.id}.$ext")
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw IOException("Não foi possível abrir o arquivo.")
        input.use { i -> file.outputStream().use { o -> i.copyTo(o) } }
        return file
    }

    private fun probe(file: File): Meta {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            return Meta(dur, hasVideo)
        } finally {
            r.release()
        }
    }

    private fun addHistory(ctx: Context, id: String, title: String, filename: String, fmt: String, size: Long, uri: Uri, mime: String, quality: String) {
        FileHistory.add(
            ctx,
            JSONObject()
                .put("id", id)
                .put("title", title)
                .put("filename", filename)
                .put("format", fmt)
                .put("quality", quality)
                .put("size", size)
                .put("date", System.currentTimeMillis())
                .put("uri", uri.toString())
                .put("mime", mime)
                .put("thumbnail", "")
                .put("source", "")
        )
    }

    private fun mimeFor(ext: String, isAudio: Boolean): String = when (ext.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> if (isAudio) "audio/webm" else "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg", "opus" -> "audio/ogg"
        "wav" -> "audio/wav"
        else -> if (isAudio) "audio/mpeg" else "video/mp4"
    }

    private fun runTrim(ctx: Context, job: Job, uriStr: String, startSec: Double, endSec: Double, precise: Boolean) {
        if (!Ffmpeg.available(ctx)) throw IOException("O ffmpeg não está disponível neste aparelho.")
        val files = ArrayList<File>()
        try {
            job.note = "Copiando arquivo…"
            val input = copyInput(ctx, uriStr, job)
            files.add(input)
            val meta = probe(input)
            val totalSec = meta.durationMs / 1000.0
            val s = if (startSec > 0) startSec else 0.0
            val e = if (endSec > 0 && (totalSec <= 0 || endSec < totalSec)) endSec else totalSec
            if (e - s < 0.5) throw IllegalArgumentException("O trecho precisa ter pelo menos 0,5 segundo.")
            val isAudio = !meta.hasVideo
            val ext = if (precise) (if (isAudio) "mp3" else "mp4") else input.extension
            val out = File(ctx.cacheDir, "out_${job.id}.$ext")
            files.add(out)

            val args = ArrayList<String>()
            args.add("-y")
            if (!precise) {
                args.addAll(listOf("-ss", sec(s), "-to", sec(e), "-i", input.absolutePath, "-c", "copy", "-avoid_negative_ts", "make_zero"))
            } else if (isAudio) {
                args.addAll(listOf("-i", input.absolutePath, "-ss", sec(s), "-to", sec(e), "-vn", "-c:a", "libmp3lame", "-q:a", "2"))
            } else {
                args.addAll(
                    listOf(
                        "-i", input.absolutePath, "-ss", sec(s), "-to", sec(e),
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-pix_fmt", "yuv420p",
                        "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart"
                    )
                )
            }
            args.add(out.absolutePath)

            job.note = "Cortando…"
            val total = ((e - s) * 1000).toLong()
            val res = Ffmpeg.run(ctx, args, total, { p -> job.progress = p; Engine.extraPct = p }, { job.cancelled })
            if (job.cancelled) throw IOException("Cancelado.")
            if (res.code != 0 || !out.exists() || out.length() == 0L) {
                throw IOException("Não foi possível cortar o arquivo. ${res.log.takeLast(200)}")
            }

            job.note = "Salvando…"
            val mime = mimeFor(ext, isAudio)
            val filename = "${baseName(job.title)}_corte.$ext"
            val saved = Storage.saveDownload(ctx, out, filename, mime)
            val size = out.length()
            addHistory(ctx, job.id, "${baseName(job.title)} (corte)", filename, if (isAudio) "mp3" else "mp4", size, saved, mime, "corte")
            job.outputs.add(Out(saved.toString(), filename, mime, size))
            Metrics.record(ctx, "trim", if (isAudio) "mp3" else "mp4", "corte", "", size)
            job.note = "Corte salvo."
        } finally {
            files.forEach { it.delete() }
        }
    }

    private fun waArgs(input: File, outPattern: String, vf: String, split: Int, codec: List<String>): List<String> {
        val args = ArrayList<String>()
        args.addAll(listOf("-y", "-i", input.absolutePath, "-vf", vf))
        args.addAll(codec)
        args.addAll(listOf("-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2"))
        if (split > 0) {
            args.addAll(
                listOf(
                    "-force_key_frames", "expr:gte(t,n_forced*$split)",
                    "-f", "segment", "-segment_time", "$split", "-segment_format", "mp4",
                    "-segment_format_options", "movflags=+faststart", "-reset_timestamps", "1"
                )
            )
        } else {
            args.addAll(listOf("-movflags", "+faststart"))
        }
        args.add(outPattern)
        return args
    }

    private fun runWhatsapp(ctx: Context, job: Job, uriStr: String, splitSec: Int, ratio: String) {
        if (!Ffmpeg.available(ctx)) throw IOException("O ffmpeg não está disponível neste aparelho.")
        val files = ArrayList<File>()
        val dir = File(ctx.cacheDir, "wa_${job.id}")
        try {
            job.note = "Copiando arquivo…"
            val input = copyInput(ctx, uriStr, job)
            files.add(input)
            val meta = probe(input)
            if (!meta.hasVideo) throw IllegalArgumentException("Esse arquivo não tem vídeo. Escolha um vídeo.")
            val totalSec = meta.durationMs / 1000.0
            val split = if (splitSec > 0 && totalSec > splitSec + 1) splitSec else 0
            dir.mkdirs()

            val vf = if (ratio == "vertical") {
                "scale=720:1280:force_original_aspect_ratio=decrease,pad=720:1280:(ow-iw)/2:(oh-ih)/2:color=black,setsar=1,format=yuv420p"
            } else {
                "scale=w='if(gt(iw,ih),min(1280,iw),-2)':h='if(gt(iw,ih),-2,min(1280,ih))',format=yuv420p"
            }
            val x264 = listOf(
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-profile:v", "main",
                "-level", "4.0", "-maxrate", "5M", "-bufsize", "10M"
            )
            val mediaCodec = listOf("-c:v", "h264_mediacodec", "-b:v", "3M")
            val pattern = File(dir, if (split > 0) "part_%03d.mp4" else "part_001.mp4").absolutePath

            job.note = if (split > 0) "Convertendo e dividindo…" else "Convertendo…"
            val total = meta.durationMs
            var res = Ffmpeg.run(ctx, waArgs(input, pattern, vf, split, x264), total, { p -> job.progress = p; Engine.extraPct = p }, { job.cancelled })
            if (job.cancelled) throw IOException("Cancelado.")
            if (res.code != 0 && res.log.contains("libx264", ignoreCase = true)) {
                dir.listFiles()?.forEach { it.delete() }
                res = Ffmpeg.run(ctx, waArgs(input, pattern, vf, split, mediaCodec), total, { p -> job.progress = p; Engine.extraPct = p }, { job.cancelled })
                if (job.cancelled) throw IOException("Cancelado.")
            }
            val parts = dir.listFiles { f -> f.name.startsWith("part_") && f.length() > 0 }?.sortedBy { it.name } ?: emptyList()
            if (res.code != 0 || parts.isEmpty()) {
                throw IOException("Não foi possível converter o vídeo. ${res.log.takeLast(200)}")
            }

            job.note = "Salvando na galeria…"
            val base = baseName(job.title)
            parts.forEachIndexed { index, part ->
                val label = if (parts.size > 1) "parte${index + 1}de${parts.size}" else "status"
                val filename = "${base}_$label.mp4"
                val saved = Storage.saveMedia(
                    ctx, part, filename, "video/mp4",
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/Baixador/WhatsApp/"
                )
                val size = part.length()
                val histTitle = if (parts.size > 1) "$base · parte ${index + 1}/${parts.size}" else "$base · Status"
                addHistory(ctx, "${job.id}_$index", histTitle, filename, "mp4", size, saved, "video/mp4", "whatsapp")
                job.outputs.add(Out(saved.toString(), filename, "video/mp4", size))
            }
            Metrics.record(ctx, "whatsapp", "mp4", "status", "", parts.sumOf { it.length() })
            job.note = "Pronto."
        } finally {
            files.forEach { it.delete() }
            dir.deleteRecursively()
        }
    }
}
