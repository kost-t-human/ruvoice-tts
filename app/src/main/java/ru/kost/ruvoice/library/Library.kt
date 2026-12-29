package ru.kost.ruvoice.library

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.AccentBatch
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.book.BookHead
import ru.kost.ruvoice.book.checkStop
import ru.kost.ruvoice.player.BookRecorder
import ru.kost.ruvoice.player.PlacesFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask

/** Библиотека: папки, которые выбрал человек, и книги в них. Сами файлы только читаются. Вызовы и [Watcher] - главный поток,
 * вся работа - один свой поток с фоновым приоритетом: чтение вслух важнее. */
object Library {
    /** Ход долгой работы: в папке [folder] ищут книги, найдено [found]; [all] не 0 - читаются названия, прочитано [found] из [all]. */
    class Progress(val folder: String, val found: Int, val all: Int = 0) {
        fun text(ctx: Context): String = if (all == 0) ctx.getString(R.string.library_progress, ctx.resources.getQuantityString(R.plurals.library_books, found, found), folder)
            else ctx.getString(R.string.library_titles, found, all, found * 100L / all)
    }

    interface Watcher {
        /** Сменилось [index], [scanning] или [full]. */
        fun onIndex()
        /** Обход дошел до конца; [news] - о нем просили или книг стало не столько. */
        fun onScanned(news: Boolean)
        /** Сменилось [progress] или [busy]. */
        fun onProgress() {}
    }

    @Volatile var index = LibIndex(); private set
    /** Индекс прочитан с диска: до этого [index] пуст, потому что его еще не читали. */
    @Volatile var loaded = false; private set
    @Volatile var scanning = false; private set
    /** null - работы нет или она быстрая. */
    @Volatile var progress: Progress? = null; private set
    /** Книг больше [LibRules.MAX], взяты не все. */
    @Volatile var full = false; private set
    /** Вложенные папки, которые последний обход не прочел, с именем выбранной впереди. */
    @Volatile var failed = emptyList<String>(); private set
    /** Папка на экране: названия ее книг читаются первыми. */
    @Volatile var near = LibPlace("")

    /** Право на папку и ее место в [index] меняются вместе: [giveBack] зовут с чужого потока. */
    private val rights = Any()
    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "library") }
    private val main = Handler(Looper.getMainLooper())
    private val watchers = LinkedHashSet<Watcher>()
    private var job: Future<*>? = null
    private var signal: CancellationSignal? = null
    private var asked = false
    /** Обход кончился, читаются названия. */
    @Volatile private var naming = false
    private var since = 0L
    /** Идет обход или чтение названий. */
    val busy get() = signal != null
    /** Сколько мс идет работа. */
    val busyMs get() = if (busy) SystemClock.elapsedRealtime() - since else 0

    fun watch(w: Watcher): () -> Unit { watchers += w; w.onIndex(); return { watchers -= w } }
    private fun tell() { main.post { watchers.toList().forEach { it.onIndex() } } }
    private fun tellProgress() { main.post { watchers.toList().forEach { it.onProgress() } } }

    /** Прочесть индекс с диска, папки не обходить. */
    fun load(ctx: Context) { val app = ctx.applicationContext; io.execute { read(app); tell() } }

    /** Индекс, хотя бы с диска. Не на главном потоке. */
    fun now(ctx: Context): LibIndex { read(ctx.applicationContext); return index }

    /** Обойти папки заново и дочитать названия. [byUser] - человек ждет ответа, и сменившей обход просьбе он тоже достанется.
     * Без просьбы идущий обход не начинается заново: на большой библиотеке он так и не дошел бы до конца. */
    fun refresh(ctx: Context, byUser: Boolean = false) {
        if (busy && !naming && !byUser) return
        stop()
        asked = asked || byUser
        val app = ctx.applicationContext; val s = CancellationSignal().also { signal = it }; since = SystemClock.elapsedRealtime(); naming = false
        job = io.submit { try { work(app, s) } catch (e: InterruptedException) { } catch (e: Exception) { Log.e(SileroModels.TAG, "библиотека: обход: ${e.javaClass.simpleName}") }
            finally { progress = null; main.post { if (signal === s) { signal = null; job = null }; tellProgress() } } }
    }

    /** Бросить работу: недосмотренное досмотрит следующий обход. */
    fun stop() { if (busy) tellProgress(); signal?.cancel(); signal = null; job?.cancel(true); job = null }

    /** Папка из системного окна. [done] - название папки, в которой эта уже лежит, null - добавлена, и обход начат. */
    fun add(ctx: Context, tree: Uri, done: (Result<String?>) -> Unit) {
        stop()
        val app = ctx.applicationContext
        io.execute {
            val r = runCatching {
                read(app)
                val id = DocumentsContract.getTreeDocumentId(tree); val old = index.holder("$tree", id)
                // право на внешнюю могли отозвать: тогда эта нужна сама по себе
                if (old != null && old.id != id && app.contentResolver.persistedUriPermissions.any { it.isReadPermission && "${it.uri}" == old.tree }) return@runCatching old.name
                val f = old?.takeIf { it.id == id } ?: LibFolder("$tree", id, name(app.contentResolver, tree, id))
                synchronized(rights) { app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); index = index.add(f) }
                save(app)
                BookRecorder.handOver(app, tree); AccentBatch.handOver(app, tree)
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
            val was = index; index = index.remove(tree); save(app); forget(app, was)
            // и права на папки внутри нее, которые она забрала ([LibIndex.add]): до этого по ним открывались последние книги.
            // Право папки, добавленной отдельно, остается у нее, а той, куда пишется книга, - у записи, пока та не закончена
            for (t in granted(app)) { val id = DocumentsContract.getTreeDocumentId(t)
                if ("$t" != PlacesFolder.tree(app) && !AccentBatch.keeps(app, "$t") && t != BookRecorder.borrowed(app) && !BookRecorder.keeps(app, "$t") && t.authority == LibRules.authority(tree) && LibRules.inside(id, f.id) && ("$t" == tree || index.holder("$t", id) == null))
                letGo(app, t)
            }
            tell(); main.post { refresh(app) }
        }
    }

    /** Отдать право читать [tree], взятое не библиотекой: человек мог тем временем добавить папку и в нее, тогда право остается. [own] нет -
     * взял не тот, кто отдает: остается и у папки внутри добавленной, см. [remove], и когда индекс не прочесть. */
    fun giveBack(app: Context, tree: Uri, own: Boolean = true) = synchronized(rights) {
        val i = known(app)
        if ("$tree" != PlacesFolder.tree(app) && i?.folders.orEmpty().none { it.tree == "$tree" } && (own || i != null && i.holder("$tree", DocumentsContract.getTreeDocumentId(tree)) == null)) letGo(app, tree)
    }
    /** Право читать [u] больше не нужно никому, кроме, может быть, последней записи книги: тогда оно ее. */
    private fun letGo(app: Context, u: Uri) { if (!BookRecorder.takesOver(app, u)) try { app.contentResolver.releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: SecurityException) { } }

    private fun known(app: Context) = if (loaded) index else try { disk(app).useLines { LibIndex.parse(it) } } catch (e: IOException) { null }

    /** Держит ли библиотека право читать [u]: папка ее или внутри ее. Индекс не прочесть или это не папка - считаем, что держит. */
    fun needs(app: Context, u: Uri): Boolean = !isTree(u) || synchronized(rights) { known(app)?.let { it.holder("$u", DocumentsContract.getTreeDocumentId(u)) != null } ?: true }
    private fun isTree(u: Uri) = u.pathSegments.run { size == 2 && get(0) == "tree" }

    /** Папки, которые есть постоянное право читать. isTreeUri только с Android 7. */
    private fun granted(app: Context) = app.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.filter(::isTree)

    fun uri(b: LibBook): Uri = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(b.tree), b.id)

    /** [LibBook.file] документа [uri], через папку его открывали или выбором файла; null - это не документ. */
    fun file(uri: String): String? = try { Uri.parse(uri).let { if (it.scheme == "content") LibRules.file(it.authority.orEmpty(), DocumentsContract.getDocumentId(it)) else null } }
        catch (e: IllegalArgumentException) { null }

    // --- поток библиотеки ---

    private fun work(app: Context, s: CancellationSignal) {
        read(app)
        val was = index; val had = was.books.mapTo(HashSet()) { it.file }; val began = SystemClock.elapsedRealtime()
        var put = began; var saved = began; var said = began; var dirty = false
        try {
            scanning = true; full = false; tell()
            var left = LibRules.MAX; val bad = ArrayList<String>()
            for (f in was.folders) {
                var seen = 0; var fresh = 0
                val found = scan(app.contentResolver, f, left, s) { path, books ->
                    val now = SystemClock.elapsedRealtime()
                    while (seen < books.size) if (books[seen++].file !in had) fresh++
                    // книги видны, пока обход идет; "" - не прочлось пока ничего: прежние книги остаются
                    if (fresh >= PART || fresh > 0 && now - put > 1500) {
                        index = index.merge(f.tree, LibFound(books, listOf(""))); fresh = 0; put = now; dirty = true; tell()
                        if (now - saved > 15_000) { save(app); saved = now; dirty = false }
                    }
                    if (now - began > (if (had.isEmpty()) 800 else 3000) && now - said > 400) { said = now; progress = Progress(path.substringAfterLast('/').ifEmpty { f.name }, LibRules.MAX - left + books.size); tellProgress() }
                }
                found.failed.mapTo(bad) { "${f.name}/$it" }; failed = bad.toList(); left -= found.books.size; full = left <= 0
                index = index.merge(f.tree, found); tell()
            }
            if (was.folders.isNotEmpty()) { save(app); forget(app, was); dirty = false }
        } finally { scanning = false; progress = null; if (dirty) save(app); tell() }
        naming = true
        val news = had != index.books.mapTo(HashSet()) { it.file } || was.folders != index.folders
        main.post { val a = asked; asked = false; watchers.toList().forEach { it.onScanned(a || news) } }
        titles(app)
    }

    private val COLS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    /** Список папки пришел весь: облако отдает сначала то, что уже знает. */
    fun whole(c: Cursor): Boolean = c.extras?.run { getBoolean(DocumentsContract.EXTRA_LOADING) || getString(DocumentsContract.EXTRA_ERROR) != null } != true

    /** Книги папки [f] и всех вложенных, не больше [left]. На папку один запрос: DocumentFile делал бы их на каждый файл.
     * [tick] - в какой папке ищут (путь) и что нашлось к этому времени, на каждый файл. */
    @VisibleForTesting internal fun scan(r: ContentResolver, f: LibFolder, left: Int, s: CancellationSignal, tick: (String, List<LibBook>) -> Unit = { _, _ -> }): LibFound {
        class Dir(val id: String, val path: String, val depth: Int)
        val tree = Uri.parse(f.tree); val books = ArrayList<LibBook>(); val failed = ArrayList<String>()
        val dirs = ArrayDeque(listOf(Dir(f.id, "", 0))); val seen = hashSetOf(f.id)
        while (dirs.isNotEmpty()) {
            val d = dirs.removeFirst()
            checkStop(); tick(d.path, books)
            val whole = try {
                r.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, d.id), COLS, null, null, null, s)?.use { c ->
                    if (!whole(c)) return@use false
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
                        books += LibBook(f.tree, i, d.path, n, bytes, if (time < 0 || c.isNull(time)) -1 else c.getLong(time)); tick(d.path, books)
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
        if (about(app).lost()) { index = index.unread(); if (save(app)) about(app).again() }
        try {
            while (true) {
                val at = near
                val todo = index.books.filter { !it.read && it.file !in broken }.sortedByDescending { it.tree == at.tree && it.dir == at.dir }
                if (todo.isEmpty()) return
                if (todo.size > 50 || progress != null) { progress = Progress("", index.books.size - todo.size, index.books.size); tellProgress() }
                val heads = HashMap<String, BookHead.Head?>(); val until = SystemClock.elapsedRealtime() + 1500
                try {
                    for (b in todo) {
                        if (SystemClock.elapsedRealtime() > until) break
                        var shut = false
                        fun <T> file(f: () -> T): T = try { f() } catch (e: Exception) { shut = true; throw e }
                        val h = BookHead.read({ val i = file { AutoCloseInputStream(app.contentResolver.openFileDescriptor(uri(b), "r") ?: throw FileNotFoundException()) }   // у него skip - переход по файлу
                            object : FilterInputStream(i) {
                                override fun read() = file { `in`.read() }
                                override fun read(b: ByteArray, off: Int, len: Int) = file { `in`.read(b, off, len) }
                                override fun skip(n: Long) = file { `in`.skip(n) }
                            } }, b.name)
                        checkStop()   // прерванный ответ не запоминать
                        if (shut) broken += b.file else heads[b.file] = h   // не прочелся (вынули карту) - в другой раз
                    }
                } finally { if (heads.isNotEmpty()) { about(app).put(heads.mapValues { it.value?.about.orEmpty() }); index = index.titled(heads); dirty = true; tell() } }
                if (SystemClock.elapsedRealtime() - saved > 15_000) { save(app); saved = SystemClock.elapsedRealtime(); dirty = false }
            }
        } finally { if (dirty) save(app) }
    }

    internal fun name(r: ContentResolver, tree: Uri, id: String = DocumentsContract.getTreeDocumentId(tree)): String = try {
        r.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            c.getColumnIndex(Document.COLUMN_DISPLAY_NAME).takeIf { it >= 0 && c.moveToFirst() }?.let(c::getString) }
    } catch (e: RuntimeException) { null } ?: id.substringAfterLast('/').substringAfterLast(':').ifEmpty { id }

    /** noBackupFilesDir: названия книг и папок человека в облачную копию не идут. */
    private fun disk(app: Context) = fileForTest ?: File(app.noBackupFilesDir, "library.txt")

    private var abouts: LibAbout? = null
    /** Описания книг. Не на главном потоке. */
    fun about(ctx: Context): LibAbout = synchronized(rights) { abouts ?: LibAbout(File(disk(ctx.applicationContext).path + ".about")).also { abouts = it } }
    /** Книг, которые были в [was], больше нет - и описания их не нужны. */
    private fun forget(app: Context, was: LibIndex) { val now = index.books.mapTo(HashSet()) { it.file }; about(app).drop(was.books.mapNotNullTo(HashSet()) { b -> b.file.takeIf { it !in now } }) }

    private fun read(app: Context) { synchronized(rights) {
        if (loaded) return
        val f = disk(app)
        // файл пропал или испорчен: папки остались в правах, книги найдет обход. Право, взятое на время записи книги, не в счет;
        // о нем записано раньше, чем оно взято, поэтому сначала права, потом запись
        index = try { if (f.exists()) f.useLines { LibIndex.parse(it) } else null } catch (e: IOException) { null }
            ?: granted(app).let { all -> all - setOfNotNull(BookRecorder.borrowed(app), AccentBatch.borrowed(app), Uri.parse(PlacesFolder.tree(app))) }.fold(LibIndex()) { i, t -> val id = DocumentsContract.getTreeDocumentId(t); if (i.holder("$t", id) != null) i else i.add(LibFolder("$t", id, name(app.contentResolver, t, id))) }
        loaded = true
    } }

    private fun save(app: Context): Boolean {
        val f = disk(app); val tmp = File(f.path + ".tmp")
        try { tmp.outputStream().use { it.write(index.text().toByteArray()); it.fd.sync() }; if (!tmp.renameTo(f)) throw IOException("rename"); return true }
        catch (e: IOException) { tmp.delete(); Log.e(SileroModels.TAG, "библиотека: индекс не записан: ${e.javaClass.simpleName}"); return false }   // в тексте ошибки бывает путь
    }

    /** По сколько новых книг показывать. */
    private const val PART = 250

    private var fileForTest: File? = null
    /** Начать с индекса [file], будто процесс новый; null - настоящий. Ждет, пока кончится прежняя работа. */
    @VisibleForTesting fun resetForTest(file: File?) {
        FutureTask { stop() }.also(main::post).get()
        io.submit { synchronized(rights) { abouts?.close(); abouts = null }; fileForTest = file; index = LibIndex(); loaded = false; full = false; failed = emptyList() }.get()
    }
}
