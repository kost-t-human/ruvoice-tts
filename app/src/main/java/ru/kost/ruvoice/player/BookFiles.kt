package ru.kost.ruvoice.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.security.MessageDigest

object BookFiles {
    /** Постоянный доступ к книге: свой файл из filesDir/books/ отдается как есть, иначе берется persistable-право
     * на uri, а если его не дали (Telegram, почта, file://) - копия в filesDir/books/<sha1(uri)>.<расш>, ее file-uri. */
    /** Не на главном потоке: может скопировать файл книги. */
    fun persist(ctx: Context, uri: Uri): Uri {
        val dir = File(ctx.filesDir, "books")
        if (uri.scheme == "file" && uri.path?.let { File(it).canonicalFile.parentFile == dir.canonicalFile } == true) return uri
        if (uri.scheme == "content") {
            try {
                ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                return uri
            } catch (e: SecurityException) { /* права не дали - копия */ }
            catch (e: IllegalArgumentException) { }
        }
        dir.mkdirs()
        val sha = MessageDigest.getInstance("SHA-1").digest(uri.toString().toByteArray()).joinToString("") { "%02x".format(it) }
        val dst = File(dir, "$sha.${extension(ctx, uri)}")
        if (!dst.exists()) {
            val tmp = File.createTempFile("book", ".tmp", dir)
            try {
                (ctx.contentResolver.openInputStream(uri) ?: throw IOException("open $uri")).use { i -> tmp.outputStream().use { i.copyTo(it) } }
                if (!tmp.renameTo(dst)) throw IOException("rename ${tmp.path}")
            } catch (e: Exception) { tmp.delete(); throw e }
        }
        return Uri.fromFile(dst)
    }

    private fun extension(ctx: Context, uri: Uri): String {
        var name: String? = null
        if (uri.scheme == "content") try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) }
        } catch (e: Exception) { }
        val ext = (name ?: uri.lastPathSegment ?: "").substringAfterLast('.', "").lowercase()
        return if (ext.length in 1..5 && ext.all { it.isLetterOrDigit() }) ext else "bin"
    }
}
