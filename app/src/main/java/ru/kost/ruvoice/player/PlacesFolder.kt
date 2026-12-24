package ru.kost.ruvoice.player

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import androidx.annotation.VisibleForTesting
import org.json.JSONObject
import ru.kost.ruvoice.AccentBatch
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.library.Library
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Общая папка мест, закладок и правок произношения: у каждого телефона в ней свой файл ([BooksFile] без настроек), чужие читаются и вливаются
 * ([PlayerRules.Auto]). Переносит файлы не приложение, а Syncthing, облако или карта. Чужие файлы только читаются. */
object PlacesFolder {
    private const val EVERY_MS = 3 * 60_000L
    /** Плеер записывает место и отметку "дочитана" чуть позже, чем просит [push]. */
    private const val SOON_MS = 2_000L
    private const val WAIT_MS = 2_000L

    /** [id] - имя этого телефона в папке, [tree] - папка, "" - выключено, [name] - ее название, [sent] - что записано в последний раз,
     * [edits] - ходят ли через нее правки произношения и "не читать". */
    private class Setup(val id: String, val tree: String, val name: String, val sent: String, val edits: Boolean = true)

    private val io = Executors.newSingleThreadScheduledExecutor { Thread(it, "places") }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var setup: Setup? = null
    private var next: ScheduledFuture<*>? = null
    @Volatile private var sentAt: Long? = null
    /** Чужие файлы, влитые с запуска процесса: номер документа - время и размер. */
    private val seen = HashMap<String, String>()
    @Volatile private var unread: Int? = null
    @Volatile private var unwritten: Int? = null
    /** Почему места в папку не попадают (строка), null - все в порядке. */
    val trouble: Int? get() = unread ?: unwritten

    fun tree(ctx: Context): String = setup(ctx).tree
    /** Название папки, null - выключено. */
    fun name(ctx: Context): String? = setup(ctx).run { name.takeIf { tree.isNotEmpty() } }

    /** Папка из системного окна; первый обмен - сразу. [done] на главном потоке. */
    fun choose(ctx: Context, tree: Uri, done: (Result<Unit>) -> Unit) = job(ctx, done) { app ->
        app.contentResolver.takePersistableUriPermission(tree, RIGHTS)
        val old = setup(app)
        save(app, Setup(old.id, "$tree", Library.name(app.contentResolver, tree), "", old.edits))
        if (old.tree != "$tree") release(app, old.tree)
        exchange(app, old = true); send(app)
    }

    fun edits(ctx: Context): Boolean = setup(ctx).edits
    /** Выключили - из своего файла правки уходят, а взятые раньше остаются. */
    fun setEdits(ctx: Context, on: Boolean, done: (Result<Unit>) -> Unit) = job(ctx, done) { app ->
        val old = setup(app); save(app, Setup(old.id, old.tree, old.name, old.sent, on))
        exchange(app); send(app)
    }

    /** Файл в папке остается: он и на новом телефоне пригодится. */
    fun off(ctx: Context, done: (Result<Unit>) -> Unit) = job(ctx, done) { app ->
        val old = setup(app); save(app, Setup(old.id, "", "", "", old.edits)); release(app, old.tree)
    }

    private fun job(ctx: Context, done: (Result<Unit>) -> Unit, work: (Context) -> Unit) {
        val app = ctx.applicationContext
        io.execute { val r = runCatching { seen.clear(); unread = null; unwritten = null; work(app) }; main.post { done(r) } }
    }

    /** Прочесть чужие файлы и, если есть что, записать свой. [then] на главном потоке: изменился ли список книг. */
    fun pull(ctx: Context, then: (Boolean) -> Unit = {}): Future<*> {
        val app = ctx.applicationContext
        return io.submit {
            val news = exchange(app)
            main.post { then(news) }; push(app)
            // папка вернулась: очередь записи подошла бы через три минуты, и все это время висела бы строка "папки нет". Отдельной
            // задачей: чтения ждет открытие книги
            if (unread == null && unwritten != null) io.execute { send(app); if (unwritten == null) main.post { then(false) } }
        }
    }
    /** То же перед открытием книги: место с другого телефона нужно раньше, чем плеер возьмет здешнее. Облако может думать долго, книга
     * его не ждет. */
    fun pullFirst(ctx: Context) {
        if (tree(ctx).isEmpty()) return
        try { pull(ctx).get(WAIT_MS, TimeUnit.MILLISECONDS) } catch (e: TimeoutException) { }
    }

    /** Место сменилось: записать свой файл. Не чаще раза в три минуты, последняя просьба не теряется. */
    fun push(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            if (next?.isDone == false) return
            val wait = sentAt?.let { it + (everyForTest ?: EVERY_MS) - SystemClock.elapsedRealtime() } ?: 0
            // список читает сама запись: просьба, пришедшая посреди нее, - уже следующая
            next = io.schedule({ synchronized(this) { next = null }; send(app) }, maxOf(everyForTest ?: SOON_MS, wait), TimeUnit.MILLISECONDS)
        }
    }

    // --- поток папки ---

    /** [old] - и файлы, которых полгода никто не писал: папку только что выбрали, новому телефону нужен и такой. Дальше их не
     * читаем: метки о снятых закладках живут столько же ([PlayerRules.GONE_MS]), и файл проданного телефона возвращал бы снятое. */
    private fun exchange(app: Context, old: Boolean = false): Boolean {
        val s = setup(app); if (s.tree.isEmpty()) return false
        val cr = app.contentResolver; val tree = Uri.parse(s.tree)
        val docs = try { list(cr, tree).docs } catch (e: Exception) { unread = lost("чтение", e); return false }
        unread = null
        var news = false; var fixes = false
        for (d in docs.filter { foreign(it.name, file(s)) }) {
            val stamp = "${d.time} ${d.size}"
            if (d.time > 0 && (seen[d.id] == stamp || !old && System.currentTimeMillis() - d.time > PlayerRules.GONE_MS)) continue
            // файл бывает и недописан программой синхронизации: в другой раз
            val f = try { cr.openInputStream(uri(tree, d.id))?.use(BooksFile::read) } catch (e: Exception) { null } ?: continue
            val store = PlayerService.store(app); val open = PlayerService.heldUri
            try {
                if (store.merge(if (s.edits) f.books else f.books.map(BooksFile::bare), auto = true, open = open) > 0) { news = true; fixes = true }
                if (s.edits) for ((kind, there) in f.lines) if (lines(app, kind, there)?.second == true) fixes = true
            } catch (e: IOException) { lost("слияние", e); if (PlayerService.full(app, e)) unread = R.string.places_folder_full; continue }
            // место открытой книги не бралось: после закрытия файл нужен еще раз
            val held = open?.let(store::get)?.content
            if (held == null || f.books.none { it.content == held }) seen[d.id] = stamp
        }
        if (fixes) PlayerService.fixesCame()
        return news
    }

    /** null - тест со своей папкой, но с настоящими словарями человека, или наоборот. */
    private fun lines(app: Context, kind: Dicts.Kind, there: Fixes<String, String>? = null) =
        if ((fileForTest == null) != (Dicts.testRoot == null)) null
        else Prefs(app).run { val on = enabledDictFiles(kind).mapTo(HashSet(), Dicts::name); OwnLines.sync(app.filesDir, kind, fixDict(kind), there, on::contains) }

    private fun send(app: Context) {
        val s = setup(app); if (s.tree.isEmpty()) return
        try {
            val books = PlayerService.store(app).all(); val lists = if (s.edits) Dicts.Kind.values().associateWith { lines(app, it)?.first ?: Fixes(emptyMap()) } else emptyMap()
            val bytes = BooksFile.bytes(BooksFile.build(if (s.edits) books else books.map(BooksFile::bare), emptyMap<String, Any>(), emptyMap<String, Any>(), lists))
            val sum = BookFiles.hash(bytes); val cr = app.contentResolver; val tree = Uri.parse(s.tree)
            val all = list(cr, tree); val own = all.docs.firstOrNull { it.name == file(s) }
            // временный остался: прошлый раз сорвался на замене, основной может быть обрезан или удален, а целая копия только во временном
            val stale = all.docs.filter { it.name == file(s) + TMP }
            if (own != null && own.size != 0L && stale.isEmpty() && sum == s.sent) { unwritten = null; return }
            if (all.partial) return   // облако еще не все показало: своего файла может быть просто не видно
            if (stale.isEmpty()) write(cr, tree, own, file(s), bytes)
            else { if (own != null) put(cr, uri(tree, own.id), bytes) else fresh(cr, tree, file(s), bytes); for (d in stale) DocumentsContract.deleteDocument(cr, uri(tree, d.id)) }
            save(app, Setup(s.id, s.tree, s.name, sum, s.edits))
            sentAt = SystemClock.elapsedRealtime(); unwritten = null
        } catch (e: UserError) { unwritten = e.res } catch (e: Exception) { unwritten = lost("запись", e).let { if (PlayerService.full(app, e)) R.string.places_folder_full else it } }
    }

    /** Через временный файл: программа синхронизации половину не увезет. Не умеет провайдер переименовывать - запись целиком. */
    private fun write(cr: ContentResolver, tree: Uri, own: Doc?, name: String, bytes: ByteArray) {
        var there = own != null
        val tmp = fresh(cr, tree, name + TMP, bytes)   // нет места: прежний файл цел
        try {
            if (row(cr, tmp)!!.second and Document.FLAG_SUPPORTS_RENAME != 0) {
                if (there) there = !DocumentsContract.deleteDocument(cr, uri(tree, own!!.id))
                if (!there && DocumentsContract.renameDocument(cr, tmp, name) != null) return
            }
        } catch (e: Exception) { }
        if (there) put(cr, uri(tree, own!!.id), bytes) else fresh(cr, tree, name, bytes)   // не вышло и это - временный файл остается, прежнего уже может не быть
        runCatching { DocumentsContract.deleteDocument(cr, tmp) }
    }

    private fun put(cr: ContentResolver, to: Uri, bytes: ByteArray) = (cr.openOutputStream(to, "wt") ?: throw IOException("не открылся")).use { it.write(bytes) }
    /** Новый файл целиком; не вышло - его нет. */
    private fun fresh(cr: ContentResolver, tree: Uri, name: String, bytes: ByteArray): Uri {
        val made = DocumentsContract.createDocument(cr, uri(tree, DocumentsContract.getTreeDocumentId(tree)), "application/octet-stream", name) ?: throw IOException("не создан")
        try {
            if (row(cr, made)?.first != name) throw IOException("имя другое")   // иначе каждый раз появлялся бы новый
            put(cr, made, bytes)
        } catch (e: Exception) { runCatching { DocumentsContract.deleteDocument(cr, made) }; throw e }
        return made
    }

    private class Doc(val id: String, val name: String, val time: Long, val size: Long)
    /** [partial]: провайдер еще дочитывает список. */
    private class Docs(val docs: List<Doc>, val partial: Boolean)

    private fun list(cr: ContentResolver, tree: Uri): Docs = cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
        arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE), null, null, null)?.use { c ->
        // порядок и набор колонок провайдер может дать и свой
        val at = listOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE).map(c::getColumnIndex)
        val l = ArrayList<Doc>()
        while (c.moveToNext()) l += Doc(c.getString(at[0]), c.getString(at[1]).orEmpty(), if (at[2] < 0) 0 else c.getLong(at[2]), if (at[3] < 0) -1 else c.getLong(at[3]))
        Docs(l, c.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true)
    } ?: throw IOException("папка не ответила")
    /** Имя и флаги документа. */
    private fun row(cr: ContentResolver, uri: Uri): Pair<String, Int>? = cr.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_FLAGS), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)) to c.getInt(c.getColumnIndexOrThrow(Document.COLUMN_FLAGS)) else null }
    private fun uri(tree: Uri, id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private const val TMP = ".tmp"
    private val NAME = Regex("ruvoice-[0-9a-f]{8}\\.json")
    private fun file(s: Setup) = "ruvoice-${s.id}.json"
    @VisibleForTesting internal fun foreign(name: String, own: String) = name != own && NAME.matches(name)

    /** Путь папки и названия книг в журнал не идут. */
    private fun lost(what: String, e: Exception): Int { Log.w(SileroModels.TAG, "общая папка, $what: ${e.javaClass.simpleName}"); return R.string.places_folder_lost }

    // --- настройка ---

    private const val RIGHTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    /** Папку могли добавить и в библиотеку: право читать ее тогда остается. А в очередь разметки или под запись книги - остаются оба. */
    private fun release(app: Context, tree: String) {
        if (tree.isEmpty() || AccentBatch.keeps(app, tree) || BookRecorder.keeps(app, tree)) return
        try { app.contentResolver.releasePersistableUriPermission(Uri.parse(tree), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (e: SecurityException) { }
        if ("${BookRecorder.borrowed(app)}" != tree) Library.giveBack(app, Uri.parse(tree))   // по нему открывают последнюю запись
    }

    /** noBackupFilesDir: на новый телефон имя этого не переезжает, иначе оба писали бы в один файл. */
    private fun disk(ctx: Context) = fileForTest ?: File(ctx.noBackupFilesDir, "places-folder.json")
    private fun setup(ctx: Context): Setup = if (fileForTest == null && PlayerService.storeFileForTest != null) Setup("", "", "", "")   // книги тестов в настоящую папку не попадут
        else setup ?: synchronized(this) { setup ?: read(disk(ctx)).also { setup = it } }
    private fun read(f: File): Setup = try { JSONObject(f.readText()).run { Setup(getString("id"), getString("tree"), getString("name"), optString("sent"), optBoolean("edits", true)) } }
        catch (e: Exception) { Setup(UUID.randomUUID().toString().take(8), "", "", "") }
    private fun save(ctx: Context, s: Setup) {
        Dicts.replace(disk(ctx), JSONObject().put("id", s.id).put("tree", s.tree).put("name", s.name).put("sent", s.sent).put("edits", s.edits).toString())
        setup = s
    }

    private var fileForTest: File? = null
    private var everyForTest: Long? = null
    /** Будто процесс новый, а настройка в [file]; null - настоящая. [every] - вместо трех минут. Ждет, пока кончится прежняя работа. */
    @VisibleForTesting fun resetForTest(file: File?, every: Long? = null) {
        synchronized(this) { next?.cancel(false); next = null }
        io.submit { fileForTest = file; everyForTest = every; setup = null; sentAt = null; seen.clear(); unread = null; unwritten = null }.get()
    }
}
