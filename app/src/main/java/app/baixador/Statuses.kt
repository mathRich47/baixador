package app.baixador

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

object Statuses {

    private class Child(val docId: String, val name: String, val mime: String, val size: Long, val date: Long) {
        val isDir get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    }

    fun initialUri(): Uri? = try {
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Android/media/com.whatsapp/WhatsApp/Media/.Statuses"
        )
    } catch (e: Throwable) {
        null
    }

    private fun children(ctx: Context, tree: Uri, parentId: String): List<Child> {
        val out = ArrayList<Child>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        try {
            ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    out.add(Child(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3), c.getLong(4)))
                }
            }
        } catch (e: Throwable) {
            // pasta ilegível
        }
        return out
    }

    private fun mediaIn(ctx: Context, tree: Uri, parentId: String, depth: Int): List<Child> {
        val kids = children(ctx, tree, parentId)
        val media = kids.filter { !it.isDir && (it.mime.startsWith("video/") || it.mime.startsWith("image/")) }
        if (media.isNotEmpty() || depth >= 4) return media
        val wanted = setOf("whatsapp", "whatsapp business", "media", ".statuses")
        for (d in kids.filter { it.isDir && it.name.lowercase() in wanted }) {
            val found = mediaIn(ctx, tree, d.docId, depth + 1)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    fun list(ctx: Context): JSONArray {
        val out = JSONArray()
        val treeStr = Prefs.str(ctx, "statusUri")
        if (treeStr.isEmpty()) return out
        val tree = Uri.parse(treeStr)
        val root = DocumentsContract.getTreeDocumentId(tree)
        val items = mediaIn(ctx, tree, root, 0).sortedByDescending { it.date }.take(100)
        for (it in items) {
            out.put(
                JSONObject()
                    .put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, it.docId).toString())
                    .put("name", it.name)
                    .put("mime", it.mime)
                    .put("size", it.size)
                    .put("date", it.date)
            )
        }
        return out
    }

    private fun toDataUrl(bmp: Bitmap): String {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    fun thumb(ctx: Context, uriStr: String, mime: String): String {
        val uri = Uri.parse(uriStr)
        try {
            return toDataUrl(ctx.contentResolver.loadThumbnail(uri, Size(220, 220), null))
        } catch (e: Throwable) {
            // tenta os caminhos alternativos
        }
        try {
            if (mime.startsWith("video/")) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(ctx, uri)
                    val frame = r.getFrameAtTime(0)
                    if (frame != null) return toDataUrl(Bitmap.createScaledBitmap(frame, 220, 220 * frame.height / maxOf(1, frame.width), true))
                } finally {
                    r.release()
                }
            } else {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                ctx.contentResolver.openInputStream(uri)?.use { s ->
                    val bmp = BitmapFactory.decodeStream(s, null, opts)
                    if (bmp != null) return toDataUrl(bmp)
                }
            }
        } catch (e: Throwable) {
            // sem miniatura
        }
        return ""
    }

    fun save(ctx: Context, uriStr: String, name: String, mime: String): Boolean {
        val uri = Uri.parse(uriStr)
        val tmp = File(ctx.cacheDir, "st_${System.nanoTime()}")
        try {
            val input = ctx.contentResolver.openInputStream(uri) ?: return false
            input.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            val isVideo = mime.startsWith("video/")
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val path = if (isVideo) "Movies/Baixador/Status/" else "Pictures/Baixador/Status/"
            Storage.saveMedia(ctx, tmp, name, mime, collection, path)
            return true
        } catch (e: Throwable) {
            return false
        } finally {
            tmp.delete()
        }
    }
}
