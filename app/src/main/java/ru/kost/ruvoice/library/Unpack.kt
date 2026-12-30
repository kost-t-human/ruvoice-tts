package ru.kost.ruvoice.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.AccentBatch
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.book.BookOpen
import ru.kost.ruvoice.book.BookZip
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.BookRecorder
import ru.kost.ruvoice.player.PlacesFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/** Книги архива в папку телефона, папка - в библиотеку. Одна работа на процесс, в фоне ее держит [UnpackService]. */
object Unpack {
    enum class End(val text: Int) { DONE(0), STOPPED(R.string.archive_stopped), SPACE(R.string.archive_no_space), FOLDER(R.string.archive_no_folder), SOURCE(R.string.archive_no_source) }
    /** [all] 0 - архив еще копируется, [end] null - работа идет. */
    data class State(val done: Int, val was: Int, val failed: Int, val all: Int, val end: End? = null) {
        fun text(ctx: Context): String = if (end == null) { if (all == 0) ctx.getString(R.string.archive_copying) else ctx.getString(R.string.archive_progress, done + was + failed, all) }
            else listOfNotNull(end.text.takeIf { it != 0 }?.let(ctx::getString), ctx.getString(R.string.archive_done, done), was.takeIf { it > 0 }?.let { ctx.getString(R.string.archive_was, it) },
                failed.takeIf { it > 0 }?.let { ctx.getString(R.string.archive_failed, it) }).joinToString(". ")
    }
    /** Книга [path] архива - в папки и под имя [to]. */
    class Book(val path: String, val to: List<String>)

    @Volatile var state: State? = null
        private set
    val busy get() = state?.let { it.end == null } == true
    @Volatile private var stopped = false
    private val main = Handler(Looper.getMainLooper())
    /** Служба: ход и конец, на главном потоке. */
    @Volatile var watch: ((State) -> Unit)? = null

    fun stop() { stopped = true }

    /** [tree] - только что выбранная папка. [opened] - архив [source] открыт: экран, у которого право на него, можно закрывать. */
    @MainThread fun start(ctx: Context, source: Uri, tree: Uri, books: List<Book>, opened: () -> Unit) {
        if (busy) return
        val app = ctx.applicationContext
        stopped = false; state = State(0, 0, 0, 0)
        ctx.startService(Intent(ctx, UnpackService::class.java))
        thread(name = "unpack") {
            val end = try { rights(app, tree); work(app, source, tree, books) { main.post(opened) }; End.DONE }
                catch (e: Halt) { e.end }
                catch (e: BookError) { (e.cause as? Halt)?.end ?: if (e.reason == BookError.Reason.NO_SPACE) End.SPACE else End.SOURCE }   // архив оборачивает и нашу остановку
                catch (e: IOException) { End.SOURCE } catch (e: SecurityException) { End.SOURCE } catch (e: RuntimeException) { SileroTtsService.note("распаковка: ${e.javaClass.simpleName}"); End.SOURCE }
            main.post {
                val s = state!!.copy(end = end)
                fun over() { giveBack(app); state = s; watch?.invoke(s) }
                if (s.done + s.was > 0) Library.add(app, tree) { over() } else over()
            }
        }
    }

    private fun work(app: Context, source: Uri, tree: Uri, books: List<Book>, opened: () -> Unit) {
        val tmp = BookFiles.dir(app).apply { mkdirs() }; val zip = BookZip.temp("book", BookFiles.TMP, tmp)
        try {
            BookFiles.input(app, source).use { i -> opened(); BookZip.toFile(zip) { o -> pump(i, o) } }
            state = State(0, 0, 0, books.size)
            val to = Folder(app, tree)
            BookOpen.each(zip, books.map { it.path }, tmp) { n, found ->
                check()
                val s = state!!
                state = try { if (found == null) s.copy(failed = s.failed + 1) else if (to.put(found.first, found.second, books[n].to)) s.copy(done = s.done + 1) else s.copy(was = s.was + 1) }
                    catch (e: BookError) { s.copy(failed = s.failed + 1) }
                state!!.let { main.post { watch?.invoke(it) } }
            }
        } finally { zip.delete() }
    }

    private class Halt(val end: End) : RuntimeException()
    private fun check() { if (stopped) throw Halt(End.STOPPED) }
    private fun pump(i: InputStream, o: OutputStream) { val b = ByteArray(1 shl 16); while (true) { check(); val n = i.read(b); if (n < 0) break; o.write(b, 0, n) } }

    /** Папка [tree] и все под ней. Что в ней уже лежит, спрашивается раз на папку. */
    private class Folder(app: Context, private val tree: Uri) {
        private class File(val id: String, val size: Long, val dir: Boolean)
        private class Dir(val id: String, val files: HashMap<String, File>)
        private val cr = app.contentResolver
        private val dirs = HashMap<List<String>, Dir>()

        /** false - такая книга там уже есть. Другая под тем же именем остается, новая получает номер. */
        fun put(zip: BookZip, e: BookZip.Entry, to: List<String>): Boolean {
            val d = dir(to.dropLast(1)); val dot = to.last().lastIndexOf('.').let { if (it > 0) it else to.last().length }
            var name = to.last(); var k = 2
            while (true) {
                val old = d.files[name.lowercase()] ?: break
                if (!old.dir && (old.size == e.size || old.size < 0 || e.size < 0)) return false
                name = to.last().take(dot) + " (${k++})" + to.last().drop(dot)
            }
            // пишется под чужим именем: оборвут - половина книги не сойдет за целую
            d.files.remove((name + PART).lowercase())?.let { delete(it.id) }
            val part = create(d.id, OCTET, name + PART)
            try { write(part, zip, e) } catch (x: Throwable) { delete(part); throw x }
            if (!rename(part, name)) {
                delete(part); val id = create(d.id, OCTET, name)
                try { write(id, zip, e) } catch (x: Throwable) { delete(id); throw x }
            }
            d.files[name.lowercase()] = File("", e.size, false)
            return true
        }

        private fun dir(path: List<String>): Dir = dirs.getOrPut(path) {
            if (path.isEmpty()) return@getOrPut Dir(DocumentsContract.getTreeDocumentId(tree), HashMap()).also(::list)
            val up = dir(path.dropLast(1)); val old = up.files[path.last().lowercase()]
            if (old?.dir == true) Dir(old.id, HashMap()).also(::list) else Dir(create(up.id, Document.MIME_TYPE_DIR, path.last()), HashMap())
        }

        private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        private fun list(d: Dir) = asked {
            (cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, d.id), arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE), null, null, null) ?: throw IOException()).use { c ->
                // порядок колонок провайдер может дать и свой
                val name = c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME); val id = c.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val size = c.getColumnIndex(Document.COLUMN_SIZE); val mime = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) d.files[c.getString(name).orEmpty().lowercase()] =
                    File(c.getString(id), if (size < 0 || c.isNull(size)) -1 else c.getLong(size), mime >= 0 && c.getString(mime) == Document.MIME_TYPE_DIR)
            }
        }
        private fun create(dir: String, mime: String, name: String) = asked { DocumentsContract.getDocumentId(DocumentsContract.createDocument(cr, uri(dir), mime, name) ?: throw IOException()) }
        private fun write(id: String, zip: BookZip, e: BookZip.Entry) {
            val out = asked { FileOut(cr.openFileDescriptor(uri(id), "wt") ?: throw IOException()) }
            try { zip.copy(e, out) } catch (x: Throwable) { runCatching { out.close() }; throw x }
            asked { out.close() }
        }
        /** Ошибка записи не должна сойти за испорченную книгу. */
        private class FileOut(fd: ParcelFileDescriptor) : OutputStream() {
            private val o: FileOutputStream = ParcelFileDescriptor.AutoCloseOutputStream(fd)
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) { check(); asked { o.write(b, off, len) } }
            override fun close() = o.close()
        }
        private fun rename(id: String, name: String) = try { DocumentsContract.renameDocument(cr, uri(id), name) != null } catch (e: Exception) { false }
        private fun delete(id: String) { runCatching { DocumentsContract.deleteDocument(cr, uri(id)) } }
    }

    private inline fun <T> asked(f: () -> T): T = try { f() } catch (e: Halt) { throw e }
        catch (e: Exception) { SileroTtsService.note("распаковка: ${e.javaClass.simpleName}"); throw Halt(if ("$e".contains("ENOSPC")) End.SPACE else End.FOLDER) }

    // --- права на папку ---

    /** Права на папку, взятые здесь: процесс умрет - отдаст следующая распаковка. Строки: папка, читать, писать. */
    private fun note(app: Context) = File(app.noBackupFilesDir, "unpack")
    private fun rights(app: Context, tree: Uri) {
        giveBack(app)
        val held = app.contentResolver.persistedUriPermissions.filter { it.uri == tree }
        note(app).writeText("$tree\n${held.none { it.isReadPermission }}\n${held.none { it.isWritePermission }}")
        try { app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        catch (e: SecurityException) { throw Halt(End.FOLDER) }
    }
    /** Отдать свое, если папка не понадобилась другим. Чтение после [Library.add] - уже библиотеки. */
    @VisibleForTesting internal fun giveBack(app: Context) {
        val f = note(app); val (tree, read, write) = try { f.readLines().takeIf { it.size == 3 } } catch (e: IOException) { null } ?: return
        val u = Uri.parse(tree)
        if (!AccentBatch.keeps(app, tree) && !BookRecorder.keeps(app, tree)) {
            if (write == "true" && PlacesFolder.tree(app) != tree) try { app.contentResolver.releasePersistableUriPermission(u, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (e: SecurityException) { }
            if (read == "true") Library.giveBack(app, u)
        }
        f.delete()
    }

    private const val PART = ".ruvoice"
    private const val OCTET = "application/octet-stream"   // тип общий: по нему папка не приписывает к имени свое расширение
}
