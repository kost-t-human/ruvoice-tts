package ru.kost.ruvoice.library

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.book.BookHead
import ru.kost.ruvoice.book.checkStop
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask

/** Библиотека: папки, которые выбрал человек, и книги в них. Сами файлы только читаются. Вызовы и [Watcher] - главный поток,
 * вся работа - один свой поток с фоновым приоритетом: чтение вслух важнее. */
object Library {
    interface Watcher {
        /** Сменилось [index], [scanning] или [full]. */
        fun onIndex()
        /** Обход дошел до конца; [news] - о нем просили или книг стало не столько. */
        fun onScanned(news: Boolean)
    }

    @Volatile var index = LibIndex(); private set
    /** Индекс прочитан с диска: до этого [index] пуст, потому что его еще не читали. */
    @Volatile var loaded = false; private set
    @Volatile var scanning = false; private set
    /** Книг больше [LibRules.MAX], взяты не все. */
    @Volatile var full = false; private set
    /** Папка на экране: названия ее книг читаются первыми. */
    @Volatile var near = LibPlace("")

    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "library") }
    private val main = Handler(Looper.getMainLooper())
    private val watchers = LinkedHashSet<Watcher>()
    private var job: Future<*>? = null
    private var signal: CancellationSignal? = null
    private var asked = false

    fun watch(w: Watcher): () -> Unit { watchers += w; w.onIndex(); return { watchers -= w } }
    private fun tell() { main.post { watchers.toList().forEach { it.onIndex() } } }

    /** Прочесть индекс с диска, папки не обходить. */
    fun load(ctx: Context) { val app = ctx.applicationContext; io.execute { read(app); tell() } }

    /** Обойти папки заново и дочитать названия. [byUser] - человек ждет ответа, и сменившей обход просьбе он тоже достанется. */
    fun refresh(ctx: Context, byUser: Boolean = false) {
        stop()
        asked = asked || byUser
        val app = ctx.applicationContext; val s = CancellationSignal().also { signal = it }
        job = io.submit { try { work(app, s) } catch (e: InterruptedException) { } catch (e: Exception) { Log.e(SileroModels.TAG, "библиотека: обход: ${e.javaClass.simpleName}") } }
    }

    /** Экран закрыли: недосмотренное досмотрит следующий обход. */
    fun stop() { signal?.cancel(); signal = null; job?.cancel(true); job = null }

    /** Папка из системного окна. [done] - название папки, в которой эта уже лежит, null - добавлена, и обход начат. */
    fun add(ctx: Context, tree: Uri, done: (Result<String?>) -> Unit) {
        stop()
        val app = ctx.applicationContext
        io.execute {
            val r = runCatching {
                read(app)
                val id = DocumentsContract.getTreeDocumentId(tree); val old = index.holder("$tree", id)
                if (old != null && old.id != id) return@runCatching old.name
                // и у выбранной второй раз: право на нее могли отозвать
                app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (old == null) { index = index.add(LibFolder("$tree", id, name(app.contentResolver, tree, id))); save(app) }
                null
            }
            main.post { done(r); refresh(app, byUser = r.isSuccess) }
            tell()
        }
    }

    /** Убрать папку [tree] из библиотеки и отдать право на нее. Файлы целы, места в книгах тоже. */
    fun remove(ctx: Context, tree: String) {
        stop()
        val app = ctx.applicationContext
        io.execute {
            read(app)
            val f = index.folders.firstOrNull { it.tree == tree } ?: return@execute
            index = index.remove(tree); save(app)
            // и права на папки внутри нее, которые она забрала ([LibIndex.add]): до этого по ним открывались последние книги
            for (p in app.contentResolver.persistedUriPermissions) if (p.uri.authority == LibRules.authority(tree) && DocumentsContract.isTreeUri(p.uri) &&
                LibRules.inside(DocumentsContract.getTreeDocumentId(p.uri), f.id)) try { app.contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: SecurityException) { }
            tell(); main.post { refresh(app) }
        }
    }

    fun uri(b: LibBook): Uri = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(b.tree), b.id)

    /** [LibBook.file] документа [uri], через папку его открывали или выбором файла; null - это не документ. */
    fun file(uri: String): String? = try { Uri.parse(uri).let { if (it.scheme == "content") LibRules.file(it.authority.orEmpty(), DocumentsContract.getDocumentId(it)) else null } }
        catch (e: IllegalArgumentException) { null }

    // --- поток библиотеки ---

    private fun work(app: Context, s: CancellationSignal) {
        read(app)
        val was = index
        try {
            scanning = true; full = false; tell()
            var left = LibRules.MAX
            for (f in was.folders) {
                val found = scan(app.contentResolver, f, left, s)
                left -= found.books.size; full = left <= 0
                index = index.merge(f.tree, found); tell()
            }
            if (was.folders.isNotEmpty()) save(app)
        } finally { scanning = false; tell() }
        val news = was.books.mapTo(HashSet()) { it.file } != index.books.mapTo(HashSet()) { it.file } || was.folders != index.folders
        main.post { val a = asked; asked = false; watchers.toList().forEach { it.onScanned(a || news) } }
        titles(app)
    }

    private val COLS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    /** Книги папки [f] и всех вложенных, не больше [left]. На папку один запрос: DocumentFile делал бы их на каждый файл. */
    @VisibleForTesting internal fun scan(r: ContentResolver, f: LibFolder, left: Int, s: CancellationSignal): LibFound {
        class Dir(val id: String, val path: String, val depth: Int)
        val tree = Uri.parse(f.tree); val books = ArrayList<LibBook>(); val failed = ArrayList<String>()
        val dirs = ArrayDeque(listOf(Dir(f.id, "", 0))); val seen = hashSetOf(f.id)
        while (dirs.isNotEmpty()) {
            val d = dirs.removeFirst()
            checkStop()
            val whole = try {
                r.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, d.id), COLS, null, null, null, s)?.use { c ->
                    val (id, name, type, size, time) = COLS.map(c::getColumnIndex)
                    while (c.moveToNext()) {
                        val i = c.getString(id) ?: continue; val n = c.getString(name) ?: continue
                        if (c.getString(type) == Document.MIME_TYPE_DIR) {
                            if (!n.startsWith(".") && d.depth < LibRules.DEPTH && seen.add(i)) dirs += n.replace('/', '_').let { Dir(i, if (d.path.isEmpty()) it else "${d.path}/$it", d.depth + 1) }
                            continue
                        }
                        val bytes = if (size < 0 || c.isNull(size)) -1 else c.getLong(size)
                        if (!LibRules.isBook(n, bytes)) continue
                        if (books.size >= left) return LibFound(books, failed)
                        books += LibBook(f.tree, i, d.path, n, bytes, if (time < 0 || c.isNull(time)) -1 else c.getLong(time))
                    }
                    true
                } ?: false
            } catch (e: OperationCanceledException) { throw InterruptedException() }
            catch (e: RuntimeException) { false }   // права нет, папки нет, провайдер упал
            if (!whole) { if (d.id == f.id) return LibFound(emptyList(), lost = true); failed += d.path }
        }
        return LibFound(books, failed)
    }

    /** Дочитать названия книг, у которых их еще не искали. */
    private fun titles(app: Context) {
        val broken = HashSet<String>(); var saved = SystemClock.elapsedRealtime(); var dirty = false
        try {
            while (true) {
                val at = near
                val todo = index.books.filter { !it.read && it.file !in broken }.sortedByDescending { it.tree == at.tree && it.dir == at.dir }
                if (todo.isEmpty()) return
                val heads = HashMap<String, Pair<String, String>?>(); val until = SystemClock.elapsedRealtime() + 1500
                try {
                    for (b in todo) {
                        if (SystemClock.elapsedRealtime() > until) break
                        var shut = false
                        val h = BookHead.read({ try { app.contentResolver.openInputStream(uri(b)) ?: throw FileNotFoundException() } catch (e: Exception) { shut = true; throw e } }, b.name)
                        checkStop()   // прерванный ответ не запоминать
                        if (shut) broken += b.file else heads[b.file] = h?.let { it.title to it.author }   // не открылся - в другой раз
                    }
                } finally { if (heads.isNotEmpty()) { index = index.titled(heads); dirty = true; tell() } }
                if (SystemClock.elapsedRealtime() - saved > 15_000) { save(app); saved = SystemClock.elapsedRealtime(); dirty = false }
            }
        } finally { if (dirty) save(app) }
    }

    private fun name(r: ContentResolver, tree: Uri, id: String): String = try {
        r.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            c.getColumnIndex(Document.COLUMN_DISPLAY_NAME).takeIf { it >= 0 && c.moveToFirst() }?.let(c::getString) }
    } catch (e: RuntimeException) { null } ?: id.substringAfterLast('/').substringAfterLast(':').ifEmpty { id }

    /** noBackupFilesDir: названия книг и папок человека в облачную копию не идут. */
    private fun disk(app: Context) = fileForTest ?: File(app.noBackupFilesDir, "library.txt")

    private fun read(app: Context) {
        if (loaded) return
        val f = disk(app)
        index = try { if (f.exists()) f.useLines { LibIndex.parse(it) } else null } catch (e: IOException) { null } ?: LibIndex()
        loaded = true
    }

    private fun save(app: Context) {
        val f = disk(app); val tmp = File(f.path + ".tmp")
        try { tmp.writeText(index.text()); if (!tmp.renameTo(f)) throw IOException("rename") }
        catch (e: IOException) { tmp.delete(); Log.e(SileroModels.TAG, "библиотека: индекс не записан: ${e.javaClass.simpleName}") }   // в тексте ошибки бывает путь
    }

    private var fileForTest: File? = null
    /** Начать с индекса [file], будто процесс новый; null - настоящий. Ждет, пока кончится прежняя работа. */
    @VisibleForTesting fun resetForTest(file: File?) {
        FutureTask { stop() }.also(main::post).get()
        io.submit { fileForTest = file; index = LibIndex(); loaded = false; full = false }.get()
    }
}
