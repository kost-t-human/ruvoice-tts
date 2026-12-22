package ru.kost.ruvoice.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.book.BookCache
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.BookParser
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/** Открытая книга: [uri] - постоянный (его и хранить), [images] - картинки, null у книги без них. */
class LoadedBook(val uri: Uri, val doc: BookDoc, val images: BookImageSource?, private val tmp: File?) : Closeable {
    override fun close() { images?.close(); tmp?.delete() }
}

/** Файлы книг. Не на главном потоке: копирует, читает и разбирает книгу. */
object BookFiles {
    /** Постоянный доступ к книге: свой файл из filesDir/books/ отдается как есть (открытие из списка последних книг),
     * иначе берется persistable-право на uri, а если его не дали (Telegram, почта, file://) - копия в
     * filesDir/books/<sha1(uri)>.<расш>, ее file-uri. Копируется каждый раз: по тому же uri может лежать уже другая
     * книга. Файл с тем же содержимым остается прежним, с его временем живы кэш разбора и место в книге. */
    fun persist(ctx: Context, uri: Uri): Uri {
        if (own(ctx, uri) != null) return uri
        if (uri.scheme == "content") {
            try {
                ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                return uri
            } catch (e: SecurityException) { /* права не дали - копия */ }
            catch (e: IllegalArgumentException) { }
        }
        val dir = dir(ctx).apply { mkdirs() }
        val dst = File(dir, "${hex(sha1().digest(uri.toString().toByteArray()))}.${extension(name(ctx, uri))}")
        val tmp = File.createTempFile("book", ".tmp", dir)
        try {
            input(ctx, uri).use { i -> tmp.outputStream().use { i.copyTo(it) } }
            if (dst.exists() && dst.length() == tmp.length() && hash(dst) == hash(tmp)) tmp.delete()
            else if (!tmp.renameTo(dst)) throw IOException("rename ${tmp.path}")
        } catch (e: Exception) { tmp.delete(); throw e }
        return Uri.fromFile(dst)
    }

    /** Открыть книгу: [persist], разбор или кэш разбора. [title] - название из списка последних книг: у копии txt имя
     * файла - хеш, а название txt берется из имени. */
    fun load(ctx: Context, source: Uri, title: String?): LoadedBook {
        val name = own(ctx, source)?.takeIf { title != null }?.let { "$title.${it.extension}" } ?: name(ctx, source)
        val uri = persist(ctx, source)
        val cache = cacheFile(ctx, uri)
        val doc = cache?.let { BookCache.read(it) } ?: BookParser.parse(input(ctx, uri).use { it.readBytes() }, name).also { d ->
            cache?.runCatching { BookCache.write(d, this) }?.onFailure { Log.w(SileroModels.TAG, "кэш книги не записан", it) }
        }
        // BookImageSource читает файл, а не uri: книге по чужому uri нужна копия, пока она открыта
        val tmp = if (doc.images.isEmpty() || own(ctx, uri) != null) null else try { local(ctx, uri) } catch (e: IOException) { null }
        val images = if (doc.images.isEmpty()) null else (own(ctx, uri) ?: tmp)?.let { try { BookImageSource(it) } catch (e: IOException) { null } }
        return LoadedBook(uri, doc, images, tmp)
    }

    /** Книгу убрали из списка: удалить ее копию и кэш или отдать право на uri. Исходный файл не трогается. */
    fun delete(ctx: Context, uri: Uri) {
        cacheFile(ctx, uri)?.delete()
        own(ctx, uri)?.let { it.delete(); return }
        try { ctx.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: SecurityException) { }
    }

    /** Файл кэша разбора; null: провайдер не сказал размер или время файла, подмену книги по кэшу не заметить. */
    fun cacheFile(ctx: Context, uri: Uri): File? {
        val f = own(ctx, uri)
        val size = f?.length() ?: column(ctx, uri, OpenableColumns.SIZE)?.toLongOrNull() ?: return null
        val modified = f?.lastModified() ?: column(ctx, uri, DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.toLongOrNull() ?: return null
        return File(ctx.cacheDir, "books/${BookCache.key(uri.toString(), size, modified)}.bin")
    }

    private fun dir(ctx: Context) = File(ctx.filesDir, "books")

    /** Файл своей копии или null, если uri не из filesDir/books/. */
    private fun own(ctx: Context, uri: Uri): File? =
        uri.takeIf { it.scheme == "file" }?.path?.let(::File)?.takeIf { it.canonicalFile.parentFile == dir(ctx).canonicalFile }

    /** Имя времянки то же, что у самой BookImageSource: осталась после смерти процесса - уберет ее cleanupStale. */
    private fun local(ctx: Context, uri: Uri): File {
        val f = File.createTempFile("book", ".fb2")
        try { input(ctx, uri).use { i -> f.outputStream().use { i.copyTo(it) } } } catch (e: IOException) { f.delete(); throw e }
        return f
    }

    private fun input(ctx: Context, uri: Uri): InputStream = ctx.contentResolver.openInputStream(uri) ?: throw IOException("open $uri")
    private fun name(ctx: Context, uri: Uri): String = column(ctx, uri, OpenableColumns.DISPLAY_NAME) ?: uri.lastPathSegment ?: ""
    private fun column(ctx: Context, uri: Uri, name: String): String? = if (uri.scheme != "content") null else try {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c -> c.getColumnIndex(name).takeIf { it >= 0 && c.moveToFirst() }?.let(c::getString) }
    } catch (e: Exception) { null }

    private fun extension(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext.length in 1..5 && ext.all { it.isLetterOrDigit() }) ext else "bin"
    }

    private fun sha1() = MessageDigest.getInstance("SHA-1")
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun hash(f: File): String {
        val md = sha1(); val buf = ByteArray(1 shl 16)
        DigestInputStream(f.inputStream(), md).use { while (it.read(buf) >= 0) Unit }
        return hex(md.digest())
    }
}
