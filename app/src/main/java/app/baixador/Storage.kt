package app.baixador

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

object Storage {

    fun saveDownload(ctx: Context, file: File, name: String, mime: String): Uri {
        val tree = Prefs.str(ctx, "folderUri")
        if (tree.isNotEmpty()) {
            try {
                return saveToTree(ctx, Uri.parse(tree), file, name, mime)
            } catch (e: Throwable) {
                // pasta indisponível: cai para Downloads
            }
        }
        return saveMedia(ctx, file, name, mime, MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Download/")
    }

    fun saveMedia(ctx: Context, file: File, name: String, mime: String, collection: Uri, relativePath: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Não foi possível criar o arquivo no armazenamento.")
        try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("Não foi possível gravar o arquivo.")
            out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (x: Throwable) {
                // ignora
            }
            throw e
        }
        return uri
    }

    private fun saveToTree(ctx: Context, tree: Uri, file: File, name: String, mime: String): Uri {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val created = DocumentsContract.createDocument(ctx.contentResolver, parent, mime, name)
            ?: throw IOException("Não foi possível criar o arquivo na pasta escolhida.")
        val out = ctx.contentResolver.openOutputStream(created)
            ?: throw IOException("Não foi possível gravar na pasta escolhida.")
        out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
        return created
    }

    fun displayName(ctx: Context, uri: Uri): String? {
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (e: Throwable) {
            null
        }
    }

    fun treeName(ctx: Context, tree: Uri): String {
        return try {
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            displayName(ctx, doc) ?: "Pasta escolhida"
        } catch (e: Throwable) {
            "Pasta escolhida"
        }
    }

    fun exists(ctx: Context, uriStr: String): Boolean {
        if (uriStr.isEmpty()) return false
        return try {
            ctx.contentResolver.query(Uri.parse(uriStr), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { it.moveToFirst() } ?: false
        } catch (e: Throwable) {
            false
        }
    }

    fun delete(ctx: Context, uriStr: String): Boolean {
        val uri = Uri.parse(uriStr)
        return try {
            if (DocumentsContract.isDocumentUri(ctx, uri)) {
                DocumentsContract.deleteDocument(ctx.contentResolver, uri)
            } else {
                ctx.contentResolver.delete(uri, null, null) > 0
            }
        } catch (e: Throwable) {
            false
        }
    }

    fun openFolderIntent(ctx: Context): Intent {
        val tree = Prefs.str(ctx, "folderUri")
        val intent = if (tree.isNotEmpty()) {
            val t = Uri.parse(tree)
            val doc = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
            Intent(Intent.ACTION_VIEW).setDataAndType(doc, "vnd.android.document/directory")
        } else {
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
        }
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun openFolder(ctx: Context) {
        try {
            ctx.startActivity(openFolderIntent(ctx))
        } catch (e: Throwable) {
            // sem app para abrir a pasta
        }
    }
}
