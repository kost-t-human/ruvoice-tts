package ru.kost.ruvoice

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookRecorder
import ru.kost.ruvoice.player.BookRecording
import ru.kost.ruvoice.player.PlacesFolder
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.RecordState
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import ru.kost.ruvoice.player.BookFiles

/** Разметка нескольких книг ([AccentQueue]), одна очередь за раз. Идет службой [AccentService], порядок держит [AccentRun], здесь -
 * права на файлы, модели и чья очередь к процессору. Выбранное переживает смерть процесса с первой минуты. */
object AccentBatch {
    /** [percent] - книги, которая размечается; [waiting] - ждет, пока книгу читают вслух. */
    data class State(val queue: AccentQueue, val running: Boolean, val percent: Int = 0, val waiting: Boolean = false)

    private val live = MutableLiveData<State?>()
    /** null - очереди нет. Законченная без неудач держится до смерти процесса. */
    val state: LiveData<State?> get() = live
    private val main = Handler(Looper.getMainLooper())
    /** Все, что меняет очередь, кроме самого прохода; пока он идет, она - его. */
    private val io = Executors.newSingleThreadExecutor { Thread(it, "accent-io").apply { isDaemon = true } }
    @Volatile private var queue: AccentQueue? = null
    private var loaded = false
    @Volatile internal var job: AccentRun? = null; private set
    /** Одни на все книги [job]: загрузка на A32 идет до полуминуты. */
    private var models: SileroModels? = null

    /** Мимо облачной копии: права на файлы есть только на этом телефоне. */
    private fun dir(app: Context) = File(app.noBackupFilesDir, "accent")

    // --- с любого потока, работа - на io ---

    /** Что осталось от прошлого раза, - на экран. */
    fun recall(ctx: Context) = change(ctx) { app -> load(app)?.let { if (it.next < 0 && it.failed.isEmpty() && dir(app).exists()) clean(app, it) else it } }

    /** Новая очередь вместо законченной; папка - потом ([start]). [outs] - имя книги -> имя копии. */
    fun pick(ctx: Context, uris: List<Uri>, look: BookAccent.Look, txt: Boolean, outs: (String?) -> Pair<String, String>) = change(ctx) { app ->
        load(app)?.let { clean(app, it) }
        AccentService.forget(app)
        val dir = dir(app)
        // список прошлой очереди мог не прочитаться, а готовая книга от нее под тем же номером ушла бы под чужим именем
        dir.deleteRecursively(); dir.mkdirs()
        val held = app.contentResolver.persistedUriPermissions.map { it.uri }.toSet()
        var room = BookFiles.room(app)
        val books = uris.distinct().map { u -> outs(name(app, u)).let { (name, out) -> AccentQueue.Item("$u", name, out, own = u !in held && room-- > 0) } }
        val q = AccentQueue(look, txt, books)
        try { q.save(dir) } catch (e: IOException) { return@change q.copy(stop = AccentQueue.Stop.NO_SPACE, books = books.map { it.copy(own = false) }) }   // раньше самих прав: процесс могут убить и здесь
        q.copy(books = books.mapIndexed { i, b ->
            val u = Uri.parse(b.uri)
            if (u in held || b.own && take(app, u, Intent.FLAG_GRANT_READ_URI_PERMISSION)) b else try {
                // права не дают насовсем, или их уже столько, что новое вытеснило бы чужое: тогда своя копия
                val f = File(dir, "$i.src"); app.contentResolver.openInputStream(u)!!.use { s -> f.outputStream().use { s.copyTo(it) } }
                b.copy(uri = "${Uri.fromFile(f)}", own = true)
            } catch (e: Exception) { AccentRun.reason(AccentRun.Unread(e)).let { b.copy(own = false, step = AccentQueue.Step.FAILED, why = it.first) } }
        }).also { it.save(dir) }
    }

    /** Начать или продолжить; [folder] - выбрали папку, [again] - и неудачные тоже. */
    fun start(ctx: Context, folder: Uri? = null, again: Boolean = false) = change(ctx) { app ->
        var q = load(app) ?: return@change null
        if (again) q = q.again()
        q = q.copy(stop = null)
        if (folder != null) q = move(app, q, folder)
        if (q.folder.isEmpty() || q.next < 0) return@change q
        q.save(dir(app)); launch(app, q)
        q
    }

    /** Убрать очередь; готовые копии остаются. */
    fun discard(ctx: Context) = change(ctx) { app -> AccentService.forget(app); load(app)?.let { clean(app, it) }; null }
    /** Папку не выбрали: нет и очереди, если она только что началась. */
    fun folderRefused(ctx: Context) = change(ctx) { app -> load(app)?.let { if (it.folder.isEmpty()) { clean(app, it); null } else it } }

    fun cancel() { job?.stop(AccentQueue.Stop.PAUSED) }

    /** Очередь меняется и запускается только на io: иначе служба, поднятая системой, пустила бы ту, которую как раз убирают. */
    private fun change(ctx: Context, work: (Context) -> AccentQueue?) { val app = ctx.applicationContext; io.execute {
        if (job != null) return@execute
        queue = try { work(app) } catch (e: IOException) { SileroTtsService.note("разметка книг: очередь не записана"); loaded = false; load(app)?.copy(stop = AccentQueue.Stop.NO_SPACE) }
        live.postValue(queue?.let { State(it, job != null) })
        if (job != null) main.post {   // после очереди: иначе короткая успела бы кончиться раньше, чем о ней сказали
            try { ContextCompat.startForegroundService(app, Intent(app, AccentService::class.java)) }
            catch (e: IllegalStateException) { job?.stop(AccentQueue.Stop.OTHER); run(app) {} }   // из фона не поднять
        }
    } }

    /** Процесс умер и поднялся: очередь с диска. */
    @VisibleForTesting internal fun restart() { queue = null; loaded = false; live.postValue(null) }

    @Synchronized private fun load(app: Context): AccentQueue? { if (!loaded) { queue = AccentQueue.read(dir(app)); loaded = true }; return queue }

    /** Система подняла службу заново после смерти процесса: [then] на главном потоке - проход по очереди, если ее никто не останавливал. */
    internal fun revive(ctx: Context, then: (AccentRun?) -> Unit) { val app = ctx.applicationContext; io.execute {
        if (job == null) load(app)?.takeIf { it.stop == null && it.folder.isNotEmpty() && it.next >= 0 }?.let { launch(app, it); live.postValue(State(it, true)) }
        main.post { then(job) }
    } }

    // --- служба, главный поток ---

    private fun launch(app: Context, q: AccentQueue) {
        val m = SileroModels(app); m.hold(); models = m
        lateinit var run: AccentRun
        run = AccentRun(dir(app), q, Folder(app, Uri.parse(q.folder)), { b, to -> mark(app, run, m, b, to) }, { drop(app, it) }, { live.postValue(State(it, true)) })
        job = run
    }

    /** Уже запущенный проход. Главный поток. */
    private var going: AccentRun? = null
    /** Проход на своем потоке, запускается один раз; [done] - на главном, когда [state] уже сменилось. */
    internal fun run(app: Context, done: (AccentQueue) -> Unit) {
        val j = job ?: return
        if (j === going) return
        going = j
        thread(name = "accent") {
            Process.setThreadPriority(NICE)
            var end = try { j.run() } finally { models?.release() }
            // копии уже в папке, держать больше нечего
            if (end.next < 0 && end.failed.isEmpty()) end = clean(app, end)
            SileroTtsService.note("разметка книг: готово ${end.done}, не вышло ${end.failed.size}, ждет ${end.books.count { it.step == AccentQueue.Step.WAIT }}" + (end.stop?.let { ", встала: $it" } ?: ""))
            main.post { queue = end; job = null; going = null; live.value = State(end, false); done(end) }
        }
    }

    // --- поток прохода ---

    private fun mark(app: Context, run: AccentRun, models: SileroModels, b: AccentQueue.Item, to: File): Boolean {
        val bytes = try { app.contentResolver.openInputStream(Uri.parse(b.uri))!!.use(::read) }
            catch (e: BookError) { throw e } catch (e: Exception) { throw AccentRun.Unread(e) }
        BookAccent.check(bytes, b.name)
        fun tell(percent: Int, waiting: Boolean) = State(run.q, true, percent, waiting).let { if (it != live.value) live.postValue(it) }
        // книга в плеере и речь чтеца важнее: между абзацами уступаем, а ждать долго - и модели из памяти
        fun yield(percent: Int): Boolean {
            val t = SystemClock.elapsedRealtime(); var freed = false
            while (run.halt == null && (PlayerService.reading || spoken(app))) {
                tell(percent, PlayerService.reading)
                if (!freed && SystemClock.elapsedRealtime() - t > FREE_MS) { models.release(); freed = true }
                Thread.sleep(POLL_MS)
            }
            tell(percent, false)
            return run.halt == null
        }
        if (!yield(0)) return false
        var paras = 0
        try {
            val fb2 = BookAccent.make(app, bytes, b.name.replace(bookExt, ""), run.q.look, models) { i, n -> paras = n; yield(if (n == 0) 100 else i * 100 / n) } ?: return false
            if (paras == 0) throw BookError(BookError.Reason.EMPTY)
            FileOutputStream(to).use { it.write((if (run.q.txt) BookAccent.txt(fb2) else fb2).toByteArray()); it.fd.sync() }
        } catch (e: Throwable) {
            if (e !is BookError) SileroTtsService.note("разметка книг: ${e.javaClass.simpleName}")   // в сообщении бывает текст книги
            throw e
        }
        return true
    }

    /** Файл целиком, но не больше четверти кучи: рядом может звучать экранный чтец. */
    private fun read(s: InputStream): ByteArray {
        val max = Runtime.getRuntime().maxMemory() / 4; val out = ByteArrayOutputStream(); val b = ByteArray(1 shl 16)
        while (true) { val n = s.read(b); if (n < 0) return out.toByteArray(); if (out.size() + n > max) throw BookError(BookError.Reason.TOO_BIG, "${max shr 20}"); out.write(b, 0, n) }
    }

    /** Моделью чтеца и читалок только что пользовались. */
    private fun spoken(app: Context) = SileroModels.shared(app).let { it.gate.spoken(QUIET_MS) || SystemClock.elapsedRealtime() - it.lastUseAt < QUIET_MS } ||
        SileroTtsService.otherSpoke(QUIET_MS)

    // --- права ---

    private fun take(app: Context, u: Uri, flag: Int) = try { app.contentResolver.takePersistableUriPermission(u, flag); true } catch (e: SecurityException) { false } catch (e: IllegalArgumentException) { false }
    private fun release(app: Context, u: Uri, flag: Int) { try { app.contentResolver.releasePersistableUriPermission(u, flag) } catch (e: SecurityException) { } }

    /** Нужна ли книга или папка [uri] незаконченной очереди, и после смерти процесса: право на нее тогда не отдают, отдаст сама очередь. */
    fun keeps(app: Context, uri: String): Boolean = (job?.q ?: load(app))?.let { q -> q.folder == uri || q.books.any { it.uri == uri && it.step != AccentQueue.Step.DONE } } == true

    /** Книга [u] разметке одной книги больше не нужна: право читать отдать, если она не в списке плеера и не в очереди. */
    fun giveBack(app: Context, u: Uri) {
        if (!keeps(app, "$u") && PlayerService.store(app).get("$u") == null) release(app, u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    /** Книга очереди больше не нужна. Право и не наше: из списка плеера ее могли убрать, пока она ждала ([keeps]). */
    private fun drop(app: Context, b: AccentQueue.Item, listed: Boolean = PlayerService.store(app).get(b.uri) != null) = Uri.parse(b.uri).let {
        if (it.scheme == "file") { if (b.own) File(it.path!!).delete() } else if (!listed) release(app, it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Папка, право читать которую взято только ради разметки, и после смерти процесса. */
    fun borrowed(app: Context): Uri? = AccentQueue.read(dir(app))?.takeIf { it.ownRead && !handed(app, it.folder) }?.let { Uri.parse(it.folder) }
    /** Папку [tree] взяла себе библиотека, пока очередь не закончена: право теперь ее. Рядом с очередью, а не в ней: ту на ходу пишет [AccentRun]. */
    fun handOver(app: Context, tree: Uri) { if (dir(app).isDirectory) runCatching { File(dir(app), HANDED).appendText("$tree\n") } }
    private const val HANDED = "handed"
    private fun handed(app: Context, folder: String) = try { folder in File(dir(app), HANDED).readLines() } catch (e: IOException) { false }

    /** Очередь [q] с папкой [to] вместо прежней. */
    private fun move(app: Context, q: AccentQueue, to: Uri): AccentQueue {
        if (q.folder != "$to") { leave(app, q); File(dir(app), HANDED).delete() }
        val mine = q.folder == "$to"; val held = app.contentResolver.persistedUriPermissions.filter { it.uri == to }
        var n = q.copy(folder = "$to", ownRead = mine && q.ownRead || held.none { it.isReadPermission },
            books = if (mine) q.books else q.books.map { it.copy(planned = "") })
        n.save(dir(app))
        n = n.copy(ownRead = n.ownRead && take(app, to, Intent.FLAG_GRANT_READ_URI_PERMISSION))
        take(app, to, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return n
    }
    /** Отдать папку: право могло тем временем понадобиться записи книги или общей папке с местами, а прежний хозяин - уйти, пока
     * папку держали мы ([keeps]). */
    private fun leave(app: Context, q: AccentQueue) {
        if (q.folder.isEmpty()) return
        val u = Uri.parse(q.folder)
        if (BookRecorder.keeps(app, q.folder)) return
        Library.giveBack(app, u, own = q.ownRead && !handed(app, q.folder))
        if (PlacesFolder.tree(app) != q.folder) release(app, u, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    /** Все, что держали и начали; возвращает ее же без прав. */
    private fun clean(app: Context, q: AccentQueue): AccentQueue {
        if (q.folder.isNotEmpty()) AccentRun(dir(app), q, Folder(app, Uri.parse(q.folder)), { _, _ -> false }).tidy()
        // и готовые: умереть могли между копией и правом
        val listed = PlayerService.store(app).all().map { it.uri }.toSet()
        for (b in q.books) drop(app, b, b.uri in listed)
        leave(app, q)
        dir(app).deleteRecursively()
        return q.copy(folder = "", ownRead = false, books = q.books.map { it.copy(own = false) })
    }

    // --- папка ---

    private class Folder(app: Context, private val tree: Uri) : AccentPlace {
        private val cr = app.contentResolver
        private val root by lazy { DocumentsContract.getTreeDocumentId(tree) }
        private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        override fun list(): Map<String, String> = (cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, root), arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID), null, null, null) ?: throw FileNotFoundException()).use { c ->
            // порядок колонок провайдер может дать и свой
            val name = c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME); val id = c.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            generateSequence { if (c.moveToNext()) c.getString(name).orEmpty() to c.getString(id) else null }.toMap()
        }
        override fun open(id: String): InputStream = cr.openInputStream(uri(id)) ?: throw FileNotFoundException()
        // тип общий: по нему папка не приписывает к имени свое расширение
        override fun create(name: String): String = DocumentsContract.getDocumentId(DocumentsContract.createDocument(cr, uri(root), "application/octet-stream", name) ?: throw FileNotFoundException())
        override fun write(id: String, from: File) = ParcelFileDescriptor.AutoCloseOutputStream(cr.openFileDescriptor(uri(id), "wt") ?: throw FileNotFoundException()).use { o ->
            from.inputStream().use { it.copyTo(o) }
            try { o.fd.sync() } catch (e: IOException) { }   // облако отдает трубу, а не файл
        }
        override fun rename(id: String, name: String): Boolean = try { DocumentsContract.renameDocument(cr, uri(id), name) != null } catch (e: Exception) { false }
        override fun delete(id: String) { DocumentsContract.deleteDocument(cr, uri(id)) }
    }

    /** Имя файла. Колонку искать по имени: провайдер вправе вернуть их все и в своем порядке. */
    fun name(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null }
    }.getOrNull()
    val bookExt = Regex("\\.(fb2\\.zip|fb2|epub|txt|zip)$", RegexOption.IGNORE_CASE)

    // --- слова ---

    /** Как идет очередь, для уведомления и вкладки. */
    fun text(res: Resources, s: State): String {
        val q = s.queue; val n = q.books.size
        if (s.running) return if (s.waiting) res.getString(R.string.accent_many_waiting)
            else res.getString(R.string.accent_many_progress, minOf(n - q.books.count { it.step == AccentQueue.Step.WAIT } + 1, n), n, q.books.getOrNull(q.next)?.name.orEmpty(), s.percent)
        if (q.next < 0) return listOfNotNull(res.getString(R.string.accent_many_done, q.done, n), q.failed.size.takeIf { it > 0 }?.let { res.getString(R.string.accent_many_failed, it) }).joinToString("\n")
        return listOfNotNull(res.getString(R.string.accent_many_stopped, q.done, n), when (q.stop) {
            AccentQueue.Stop.FOLDER -> res.getString(R.string.accent_many_no_folder)
            AccentQueue.Stop.NO_SPACE -> res.getString(R.string.accent_many_no_space)
            AccentQueue.Stop.TIME -> res.getString(R.string.accent_many_time)
            AccentQueue.Stop.PAUSED -> null
            AccentQueue.Stop.OTHER, null -> res.getString(if (q.folder.isEmpty()) R.string.accent_many_need_folder else R.string.accent_many_closed)
        }).joinToString("\n")
    }

    /** Почему книга не вышла. */
    fun reason(res: Resources, b: AccentQueue.Item): String = when (b.why) {
        AccentRun.OPEN -> res.getString(R.string.err_open_file)
        AccentRun.MANY -> res.getString(R.string.book_err_many)
        AccentRun.CLOSED -> res.getString(R.string.accent_many_crashed)
        // про PDF у плеера свои слова: ему хватило бы и новой версии Android
        BookError.Reason.UNSUPPORTED.name -> if (b.detail.isEmpty()) res.getString(R.string.book_err_unknown) else res.getString(R.string.book_err_format, b.detail)
        else -> BookError.Reason.values().firstOrNull { it.name == b.why }?.let { res.getString(BookError(it).text) } ?: res.getString(R.string.accent_many_other)
    }

    private const val POLL_MS = 200L
    /** Столько тишины после речи экранного чтеца: абзац размечается доли секунды. */
    private const val QUIET_MS = 2_000L
    private const val FREE_MS = 60_000L
    /** Как у задач плеера (SynthJob.PLAYER_NICE). */
    private const val NICE = 9
}
