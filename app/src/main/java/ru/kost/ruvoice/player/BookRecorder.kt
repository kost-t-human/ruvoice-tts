package ru.kost.ruvoice.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.audio.Tempo
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.library.Library
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Одна запись: синтез тем же циклом, что чтение ([BookSynth.Run]), в m4a во временном файле, готовый файл копируется на место
 * [RecordRequest.target]. [open] - книга, если она открыта в плеере, иначе ее читает [run]; [voice] - голос на всю запись. */
class BookRecorder(private val app: Context, private val r: RecordRequest, private val open: BookDoc?, private val voice: String?,
                   private val onState: (RecordState) -> Unit) {
    @Volatile private var stopped = false
    @Volatile private var expired: RecordError? = null
    /** Название для уведомления; "" - книга еще открывается или без названия. */
    @Volatile var title = r.title; private set
    private var files = 0
    private var last: RecordState? = null
    private val stats = LoopStats()
    /** Свой: предложение, ждущее в нем конца чтения ([record]), не держит предложения книги. */
    private val pool = Executors.newSingleThreadExecutor { Thread(it, "record-pool").apply { isDaemon = true } }

    /** Поток, который разбирает закрытую книгу: его отмена прерывает. */
    private var opening: Thread? = null

    @Synchronized fun cancel() { stopped = true; opening?.interrupt() }
    /** Служба дальше не может ([why]): готовые главы остаются, это сбой, а не отмена. */
    fun expire(why: RecordError) { expired = why; cancel() }

    /** Все до конца, на своем потоке. Возвращает [RecordState.Done], [RecordState.Failed] или, после [cancel], [RecordState.Idle]. */
    fun run(): RecordState {
        val models = SileroModels.player(app); val engine = Prefs(app)
        val t = SystemClock.elapsedRealtime(); val place = Place(app, r)
        models.hold()
        try {
            tell(0, "", false)
            place.begin()
            check()
            val old = PlayerService.store(app).get(r.uri)
            val doc = open ?: load(old?.title)
            title = title.ifBlank { doc.title }
            check()
            val spans = BookRecording.spans(doc, r.chapters)
            val parts = if (r.split == RecordSplit.CHAPTERS || spans.isEmpty()) spans else listOf(BookRecording.Span(spans[0].chapter, spans[0].from, spans.last().until))
            // временный файл и он же на месте; главы копятся на месте, а временный за раз один
            parts.maxOfOrNull { size(it) }?.let(::room)
            place.folder(doc)
            val footnotes = PlayerPrefs(app).footnotes; val edits = old?.edits.orEmpty()
            val sr = engine.sampleRate
            val book = BookSynth(app, doc, engine, sr, { footnotes }, { edits }, { voice }, stats, pool)
            val total = parts.sumOf { (it.until - it.from).toLong() }; var before = 0L
            for (p in parts) {
                room(size(p))
                val tmp = File(dir(app), "part.m4a")
                if (record(book, doc, sr, p, tmp, before, total)) { place.put(tmp, BookRecording.fileName(doc, p.chapter), ::check); files++ }
                tmp.delete()
                before += p.until - p.from
            }
            if (files == 0) throw IOException("звука нет")
            return RecordState.Done(r, files)
        } catch (e: Throwable) {   // и нехватка памяти: рядом может быть экранный чтец
            if (stopped) return expired?.let { RecordState.Failed(r, it, files) } ?: RecordState.Idle
            Log.e(SileroModels.TAG, BookSynth.failure("запись", e))
            return RecordState.Failed(r, reason(e), files)
        } finally {
            place.clean(); pool.shutdown()
            models.unhold(); SpeechLoop.unloadLater(app, engine)
            if (!PlayerService.opened) EnglishProxy.player(app).release()   // как после закрытия книги
            SileroTtsService.note("запись: файлов $files, звук ${stats.audioMs} мс, синтез ${stats.synthMs} мс, всего ${SystemClock.elapsedRealtime() - t} мс")
        }
    }

    private fun load(title: String?): BookDoc {
        synchronized(this) { check(); opening = Thread.currentThread() }
        try { return BookFiles.load(app, Uri.parse(r.uri), title).run { close(); doc } }
        catch (e: Exception) { throw NoBook(e) }
        finally { synchronized(this) { opening = null; Thread.interrupted() } }   // дальше прерывание помешало бы уборке
    }
    /** Не открылась книга: место записи ни при чем. */
    private class NoBook(e: Exception) : IOException(e)

    private fun check() { if (stopped) throw CancellationException() }
    private fun size(s: BookRecording.Span) = BookRecording.bytes(s.until - s.from, r.tempo)
    private fun free() = testFree ?: app.noBackupFilesDir.usableSpace
    private class NoSpace : IOException()
    private fun room(bytes: Long) { if (free() < bytes * 2) throw NoSpace() }

    private fun reason(e: Throwable): RecordError = when {
        e is NoVoiceException -> RecordError.NO_VOICE
        e is NoSpace || free() < LOW_BYTES || generateSequence(e) { it.cause }.any { it is BookError && it.reason == BookError.Reason.NO_SPACE || it.message?.contains("ENOSPC") == true } -> RecordError.NO_SPACE
        e is SecurityException || e is FileNotFoundException -> RecordError.NO_ACCESS
        else -> RecordError.OTHER
    }

    private fun tell(percent: Int, chapter: String, waiting: Boolean) {
        val s = RecordState.Running(r, percent, chapter, waiting)
        if (s != last) { last = s; onState(s) }
    }

    /** Часть [p] книги в файл [f]; false - в ней ни звука. [before] из [total] - сколько знаков записи уже позади. */
    private fun record(book: BookSynth, doc: BookDoc, sr: Int, p: BookRecording.Span, f: File, before: Long, total: Long): Boolean {
        // запаса не копить: записи он ни к чему
        val queue = AudioQueue(1, sr)
        // синтез уступает книге перед загрузкой голоса и перед каждым предложением, дальше его не пускает и очередь. Отмену он узнает
        // по закрытой очереди, а не по stopped: задача к этому времени уже снята и голос не загрузит
        val synth = book.Run(queue, p.from, until = p.until, fast = false, strict = true, onSegment = { while (PlayerService.reading && !queue.closed) Thread.sleep(POLL_MS) })
        var at = p.from
        fun report(waiting: Boolean) = tell(((before + at - p.from) * 100 / total).toInt().coerceAtMost(99),
            doc.toc.lastOrNull { it.paras.isNotEmpty() && it.start <= at }?.title?.replace(Regex("\\s+"), " ")?.trim().orEmpty(), waiting)
        report(false)
        thread(name = "record-synth", isDaemon = true) { synth.run() }
        try {
            AacFile(f, sr).use { aac ->
                while (true) {
                    check()
                    if (PlayerService.reading) { report(true); Thread.sleep(POLL_MS); continue }
                    val c = queue.take()
                    if (c == null) { queue.awaitReady(0, 0, POLL_MS); continue }
                    c.error?.let { throw it }
                    if (c.last) break
                    if (maxOf(c.sourceStart, c.para) > at) at = maxOf(c.sourceStart, c.para)
                    report(false)
                    testPcm?.invoke(c)
                    aac.write(if (c.speech) Tempo.stretch(c.pcm, sr, r.tempo) else c.pcm)
                }
                if (aac.samples == 0L) return false
                aac.finish()
                return true
            }
        } finally { synth.cancel(); queue.close() }   // в этом порядке: закрытая очередь будит синтез
    }

    /** Куда идет готовое. Все, что в месте пользователя еще не готово, записано и в [JOB]: после смерти процесса уберет [cleanStale]. */
    private class Place(private val app: Context, private val r: RecordRequest) {
        private val cr = app.contentResolver
        private val tree = r.split == RecordSplit.CHAPTERS
        /** Пустой файл от системного окна - уже мусор, если запись сорвется; непустой выбрали, чтобы заменить, он цел, пока не
         * готов новый. */
        private var file: Uri? = null
        private var folder: Uri? = null
        /** В [folder] еще нет готовых глав. */
        private var empty = true
        /** Права, которые взяли мы, нам и отдавать. */
        private var write = false
        private var read = false

        fun begin() {
            synchronized(BookRecording) { cleanJob(app); dir(app).mkdirs() }   // cleanStale могла начать раньше
            // право от системного окна живет, пока жив экран, а запись дольше. Читать надо папку: пуста ли она
            val held = cr.persistedUriPermissions.filter { it.uri == r.target }
            write = held.none { it.isWritePermission }; read = tree && held.none { it.isReadPermission }
            save()   // раньше самих прав: процесс могут убить и здесь
            write = write && take(Intent.FLAG_GRANT_WRITE_URI_PERMISSION); read = read && take(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!tree && (cr.openAssetFileDescriptor(r.target, "r") ?: throw FileNotFoundException()).use { it.length } == 0L) file = r.target
            save()
        }
        private fun take(flag: Int) = try { cr.takePersistableUriPermission(r.target, flag); true } catch (e: SecurityException) { false } catch (e: IllegalArgumentException) { false }

        private fun left() = listOf(r.target.takeIf { write }, r.target.takeIf { read }, file, folder.takeIf { empty })
        private fun save() {
            val job = File(dir(app), JOB); val tmp = File(dir(app), "$JOB.tmp")
            tmp.writeText(left().joinToString("\n") { it?.toString().orEmpty() })
            if (!tmp.renameTo(job)) throw IOException("rename")
        }
        /** По памяти, а не по файлу: его могло не выйти записать. */
        fun clean() = clean(app, left())

        /** Папка книги, до синтеза: заодно видно, что писать дают. */
        fun folder(doc: BookDoc) {
            if (!tree) return
            val parent = DocumentsContract.buildDocumentUriUsingTree(r.target, DocumentsContract.getTreeDocumentId(r.target))
            folder = DocumentsContract.createDocument(cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, BookRecording.folderName(doc)) ?: throw FileNotFoundException()
            save()
        }

        /** Готовый файл [from] на место; имя [name] - в папке. [check] прерывает, а файл, выбранный человеком, - только пока не
         * открыт: прежнего в нем уже нет, и лучше дописать новый. */
        fun put(from: File, name: String, check: () -> Unit) {
            check()
            val to = if (tree) DocumentsContract.createDocument(cr, folder!!, "audio/mp4", name) ?: throw FileNotFoundException() else r.target
            if (tree) { file = to; save() }
            from.inputStream().use { i -> (cr.openOutputStream(to, "wt") ?: throw FileNotFoundException()).use { o ->
                file = to; save()   // прежний файл человека удалять можно, только когда он уже затерт
                testCopy?.invoke()
                val buf = ByteArray(1 shl 16)
                while (true) { if (tree) check(); val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n) }
            } }
            file = null; empty = false; save()
        }
    }

    companion object {
        /** Столько свободного места - уже нисколько. */
        private const val LOW_BYTES = 1L shl 20
        private const val POLL_MS = 200L
        private const val JOB = "job"
        /** Мимо облачной копии. */
        private fun dir(app: Context) = File(app.noBackupFilesDir, "record")

        /** Убрать недописанное: временный файл, начатый файл и пустую папку в месте пользователя, права на него. [left] - право
         * писать, право читать, файл, папка ([Place.left]). */
        private fun clean(app: Context, left: List<Uri?>) {
            val (write, read, file, folder) = left
            file?.let { delete(app, it) }
            folder?.let { if (empty(app, it)) delete(app, it) }
            read?.let { Library.giveBack(app, it) }
            write?.let { runCatching { app.contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
            dir(app).deleteRecursively()
        }
        private fun job(app: Context): List<Uri?> = ((try { File(dir(app), JOB).readLines() } catch (e: FileNotFoundException) { emptyList() }) + List(4) { "" })
            .map { it.takeIf(String::isNotEmpty)?.let(Uri::parse) }
        private fun cleanJob(app: Context) = clean(app, job(app))
        /** Папка, право читать которую взято только на время записи, и сейчас, и после смерти процесса. */
        fun borrowed(app: Context): Uri? = job(app)[1]
        private fun delete(app: Context, uri: Uri) {
            runCatching { if (uri.scheme == "file") File(uri.path!!).delete() else DocumentsContract.deleteDocument(app.contentResolver, uri) }
                .onFailure { SileroTtsService.note("запись: недописанный файл не удален: ${it.javaClass.simpleName}") }
        }
        /** Не узнать - не пустая: человек мог положить в нее свое. */
        private fun empty(app: Context, folder: Uri): Boolean = runCatching {
            app.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder)), null, null, null, null)!!.use { Library.whole(it) && it.count == 0 }
        }.getOrDefault(false)

        /** То же после смерти процесса посреди записи. */
        fun cleanStale(app: Context) = synchronized(BookRecording) { if (!BookRecording.running) cleanJob(app) }

        /** Сколько места свободно, вместо настоящего. */
        @VisibleForTesting @Volatile var testFree: Long? = null
        /** Каждый кусок перед темпом и кодировщиком. */
        @VisibleForTesting @Volatile var testPcm: ((Chunk) -> Unit)? = null
        /** Готовый файл начали копировать на место: прежнего там уже нет. */
        @VisibleForTesting @Volatile var testCopy: (() -> Unit)? = null
    }
}
