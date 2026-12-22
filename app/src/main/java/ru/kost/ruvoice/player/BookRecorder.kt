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
import ru.kost.ruvoice.audio.AdtsFile
import ru.kost.ruvoice.audio.Tempo
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.library.Library
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Одна запись: синтез тем же циклом, что чтение ([BookSynth.Run]), в дописываемый поток [STREAM] с дневником [RecordLog], из него
 * m4a во временном файле, готовый копируется на место [RecordRequest.target]. [open] - книга, если она открыта в плеере, иначе ее
 * читает [run]; [voice] - голос на всю запись. [resume] - с того места, где встала прошлая ([left]); другая книга, голос, темп или
 * главы - с начала. */
class BookRecorder(private val app: Context, private val r: RecordRequest, private val open: BookDoc?, private val voice: String?,
                   private val resume: Boolean = false, private val onState: (RecordState) -> Unit) {
    @Volatile private var stopped = false
    @Volatile private var expired: RecordError? = null
    /** Название для уведомления; "" - книга еще открывается или без названия. */
    @Volatile var title = r.title; private set
    private var files = 0
    private var skipped = 0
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
        val t = SystemClock.elapsedRealtime(); val place = Place(app, r); var keep = false
        models.hold()
        try {
            tell(0, "", false)
            val rest = if (resume) left(app) else null
            place.begin(rest)
            check()
            val old = PlayerService.store(app).get(r.uri)
            val loaded = if (open == null) load(old?.title) else null
            val doc = open ?: loaded!!.doc
            title = title.ifBlank { doc.title }
            check()
            val spans = BookRecording.spans(doc, r.chapters)
            val parts = if (r.split == RecordSplit.CHAPTERS || spans.isEmpty()) spans else listOf(BookRecording.Span(spans[0].chapter, spans[0].from, spans.last().until))
            val now = RecordLog.Head(r.uri, r.chapters.first, r.chapters.last, r.split, r.tempo, "${r.target}", title, voice, engine.sampleRate,
                loaded?.content ?: old?.content.orEmpty(), BookParser.VERSION)
            val was = rest?.takeIf { it.head.fits(now) }
            val sr = (was?.head ?: now).rate
            val stream = File(dir(app), STREAM)
            var m = was?.at(AdtsFile(stream, sr).use { it.frames }) ?: RecordLog.Mark(parts.firstOrNull()?.from ?: 0, 0, 0, 0, 0, 0, "")
            files = m.files; skipped = m.skipped
            for ((i, p) in parts.withIndex()) if (i >= m.part) room(p, if (i == m.part) m.place else p.from)
            place.folder(doc, was?.head?.takeIf { it.target == now.target }?.folder?.let(Uri::parse), files)
            val log = RecordLog.start(dir(app), now.copy(rate = sr, folder = place.folder?.toString()), m)
            val footnotes = PlayerPrefs(app).footnotes; val edits = old?.edits.orEmpty()
            val book = BookSynth(app, doc, engine, sr, { footnotes }, { edits }, { voice }, stats, pool)
            val total = parts.sumOf { (it.until - it.from).toLong() }; var before = 0L
            for ((i, p) in parts.withIndex()) {
                if (i >= m.part) {
                    room(p, m.place)
                    val sound = AdtsFile(stream, sr).use { it.cut(m.frames); if (m.place < p.until) record(book, doc, p, it, log, m, before, total); it.frames > 0 }
                    // дневник раньше, чем файл перестанет числиться начатым: иначе после обрыва он вышел бы второй раз
                    val next = { m = RecordLog.Mark(parts.getOrNull(i + 1)?.from ?: p.until, 0, i + 1, files, skipped, ((before + p.until - p.from) * 100 / total).toInt(), ""); log.add(m) }
                    if (sound) {
                        val tmp = File(dir(app), PART)
                        if (place.ready && m.frames > 0 && m.place == p.until) { files++; next() }   // умерли сразу после копирования
                        else { AdtsFile.toM4a(stream, sr, tmp, ::check); place.put(tmp, BookRecording.fileName(doc, p.chapter), ::check) { files++; next() } }
                        tmp.delete()
                    } else next()
                }
                before += p.until - p.from
            }
            if (files == 0) throw IOException("звука нет")
            return RecordState.Done(r, files, skipped)
        } catch (e: Throwable) {   // и нехватка памяти: рядом может быть экранный чтец
            if (stopped) return expired?.let { RecordState.Failed(r, it, files) } ?: RecordState.Idle
            Log.e(SileroModels.TAG, BookSynth.failure("запись", e))
            keep = e is Busy
            return RecordState.Failed(r, reason(e), files)
        } finally {
            place.clean(keep); pool.shutdown()
            models.unhold(); SpeechLoop.unloadLater(app, engine)
            if (!PlayerService.opened) EnglishProxy.player(app).release()   // как после закрытия книги
            SileroTtsService.note("запись: файлов $files, не прочитано предложений $skipped, звук ${stats.audioMs} мс, синтез ${stats.synthMs} мс, всего ${SystemClock.elapsedRealtime() - t} мс")
        }
    }

    private fun load(title: String?): LoadedBook {
        synchronized(this) { check(); opening = Thread.currentThread() }
        try { return BookFiles.load(app, Uri.parse(r.uri), title).also { it.close() } }
        catch (e: Exception) { throw NoBook(e) }
        finally { synchronized(this) { opening = null; Thread.interrupted() } }   // дальше прерывание помешало бы уборке
    }
    /** Не открылась книга: место записи ни при чем. */
    private class NoBook(e: Exception) : IOException(e)

    private fun check() { if (stopped) throw CancellationException() }
    private fun free() = testFree ?: app.noBackupFilesDir.usableSpace
    private class NoSpace : IOException()
    private class Busy : IOException()
    /** Остаток потока, готовый файл и он же на месте; главы копятся на месте, а остальное за раз одно. */
    private fun room(p: BookRecording.Span, from: Int) { if (free() < BookRecording.bytes(p.until - from, r.tempo) + 2 * BookRecording.bytes(p.until - p.from, r.tempo)) throw NoSpace() }

    private fun reason(e: Throwable): RecordError = when {
        e is NoVoiceException -> RecordError.NO_VOICE
        e is NoSpace || free() < LOW_BYTES || generateSequence(e) { it.cause }.any { it is BookError && it.reason == BookError.Reason.NO_SPACE || it.message?.contains("ENOSPC") == true } -> RecordError.NO_SPACE
        e is Busy -> RecordError.BUSY
        e is SecurityException || e is FileNotFoundException -> RecordError.NO_ACCESS
        else -> RecordError.OTHER
    }

    private fun tell(percent: Int, chapter: String, waiting: Boolean) {
        val s = RecordState.Running(r, percent, chapter, waiting)
        if (s != last) { last = s; onState(s) }
    }

    /** Часть [p] книги с места [m] в поток [out], его кадры до [m] уже там. [before] из [total] - сколько знаков записи позади [p]. */
    private fun record(book: BookSynth, doc: BookDoc, p: BookRecording.Span, out: AdtsFile, log: RecordLog, m: RecordLog.Mark, before: Long, total: Long) {
        // запаса не копить: записи он ни к чему
        val queue = AudioQueue(1, out.sampleRate)
        // синтез уступает книге перед загрузкой голоса и перед каждым предложением, дальше его не пускает и очередь. Отмену он узнает
        // по закрытой очереди, а не по stopped: задача к этому времени уже снята и голос не загрузит
        val synth = book.Run(queue, m.place, until = p.until, fast = false, strict = true, onSegment = { while (PlayerService.reading && !queue.closed) Thread.sleep(POLL_MS) })
        var at = m.place
        fun percent(at: Int) = ((before + at - p.from) * 100 / total).toInt().coerceAtMost(99)
        fun chapter(at: Int) = doc.toc.lastOrNull { it.paras.isNotEmpty() && it.start <= at }?.title?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        fun report(waiting: Boolean) = tell(percent(at), chapter(at), waiting)
        fun mark(place: Int, frames: Long) = RecordLog.Mark(place, frames, m.part, files, skipped + synth.skipped, percent(place), chapter(place))
        // места, кадры которых кодировщик еще не отдал; начатое предложение; был кусок, про который не узнать, чей он
        val due = ArrayDeque<RecordLog.Mark>(); var begun = m.place; var stray = false
        report(false)
        thread(name = "record-synth", isDaemon = true) { synth.run() }
        try {
            AacFile(out).use { aac ->
                while (true) {
                    check()
                    if (PlayerService.reading) { report(true); Thread.sleep(POLL_MS); continue }
                    val c = queue.take()
                    if (c == null) { queue.awaitReady(0, 0, POLL_MS); continue }
                    c.error?.let { throw it }
                    if (c.last) break
                    if (maxOf(c.sourceStart, c.para) > at) at = maxOf(c.sourceStart, c.para)
                    report(false)
                    if (c.speech && c.sourceStart < 0) stray = true
                    else if (c.speech) {
                        // длинное предложение приходит несколькими кусками: место - только у первого
                        val s = book.sentenceStart(c.sourceStart)
                        if (s > begun) { if (!stray) due += mark(s, aac.edge); begun = s }
                        stray = false
                    }
                    testPcm?.invoke(c)
                    aac.write(if (c.speech) Tempo.stretch(c.pcm, out.sampleRate, r.tempo) else c.pcm)
                    due.lastOrNull { it.frames <= out.frames }?.let { d -> out.sync(); log.add(d); due.removeAll { it.frames <= d.frames } }
                }
                if (aac.samples > 0) aac.finish()
            }
            out.sync()
            if (out.frames > 0) log.add(mark(p.until, out.frames))
        } finally { skipped += synth.skipped; synth.cancel(); queue.close() }   // в этом порядке: закрытая очередь будит синтез
    }

    /** Куда идет готовое. Все, что в месте пользователя еще не готово, записано и в [JOB]: после смерти процесса уберет [cleanStale]. */
    private class Place(private val app: Context, private val r: RecordRequest) {
        private val cr = app.contentResolver
        private val tree = r.split == RecordSplit.CHAPTERS
        /** Пустой файл от системного окна - уже мусор, если запись сорвется; непустой выбрали, чтобы заменить, он цел, пока не
         * готов новый. */
        private var file: Uri? = null
        var folder: Uri? = null; private set
        /** В [folder] еще нет готовых глав. */
        private var empty = true
        /** Права, которые взяли мы, нам и отдавать. */
        private var write = false
        private var read = false

        /** Прошлая запись умерла, когда файл был уже скопирован целиком. */
        var ready = false; private set

        /** [old] - продолжить: поток с дневником остаются, а место прежнее, если в [RecordRequest.target] то же самое. */
        fun begin(old: RecordLog?) {
            var was = List<Uri?>(4) { null }
            synchronized(BookRecording) {   // cleanStale могла начать раньше
                if (old == null) cleanJob(app) else if (old.head.target == "${r.target}") was = job(app) else clean(app, job(app), keep = true)
                dir(app).mkdirs()
            }
            // право от системного окна живет, пока жив экран, а запись дольше. Читать надо при уборке: пуста ли папка, наш ли файл
            val held = cr.persistedUriPermissions.filter { it.uri == r.target }
            write = was[0] != null || held.none { it.isWritePermission }; read = was[1] != null || held.none { it.isReadPermission }
            folder = was[3]
            file = was[2]
            save()   // раньше самих прав: процесс могут убить и здесь
            write = write && take(Intent.FLAG_GRANT_WRITE_URI_PERMISSION); read = read && take(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            was[2]?.let { f ->
                val c = copied(app, f)
                ready = c == true
                if (tree) { if (c == false) delete(app, f) }
                else if (c == null) { file = null; throw Busy() }   // выбирали пустым
                else if (c == false) cr.openOutputStream(f, "wt")!!.close()
                file = null
            }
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
        fun clean(keep: Boolean) = clean(app, left(), keep)

        /** Папка книги, до синтеза: заодно видно, что писать дают. [old] - прежняя, в ней уже [files] глав. */
        fun folder(doc: BookDoc, old: Uri?, files: Int) {
            if (!tree) return
            if (old != null && there(old)) { folder = old; empty = files == 0; save(); return }
            folder?.let { if (empty(app, it)) delete(app, it) }   // осталась от прошлой записи, а та не подошла
            val parent = DocumentsContract.buildDocumentUriUsingTree(r.target, DocumentsContract.getTreeDocumentId(r.target))
            folder = DocumentsContract.createDocument(cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, BookRecording.folderName(doc)) ?: throw FileNotFoundException()
            save()
        }

        private fun there(uri: Uri) = runCatching { cr.query(uri, null, null, null, null)!!.use { it.count > 0 } }.getOrDefault(false)

        /** Готовый файл [from] на место; имя [name] - в папке. [check] прерывает, а файл, выбранный человеком, - только пока не
         * открыт: прежнего в нем уже нет, и лучше дописать новый. [done] - скопирован. */
        fun put(from: File, name: String, check: () -> Unit, done: () -> Unit) {
            check()
            val to = if (tree) DocumentsContract.createDocument(cr, folder!!, "audio/mp4", name) ?: throw FileNotFoundException() else r.target
            if (tree) { file = to; save() }
            else if (file != null && !blank(app, to)) { file = null; throw Busy() }   // выбрали пустым, а теперь там чужое
            from.inputStream().use { i -> (cr.openOutputStream(to, "wt") ?: throw FileNotFoundException()).use { o ->
                file = to; save()   // прежний файл человека удалять можно, только когда он уже затерт
                testCopy?.invoke()
                val buf = ByteArray(1 shl 16)
                while (true) { if (tree) check(); val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n) }
            } }
            done()
            file = null; empty = false; save()
        }
    }

    companion object {
        /** Столько свободного места - уже нисколько. */
        private const val LOW_BYTES = 1L shl 20
        private const val POLL_MS = 200L
        private const val JOB = "job"
        private const val PART = "part.m4a"
        private const val STREAM = "stream.aac"
        /** Мимо облачной копии. */
        private fun dir(app: Context) = File(app.noBackupFilesDir, "record")

        /** Убрать недописанное: временный файл, начатый файл и пустую папку в месте пользователя, права на него. [left] - право
         * писать, право читать, файл, папка ([Place.left]). [keep] - готовой записи некуда лечь: поток и дневник остаются, без [JOB]. */
        private fun clean(app: Context, left: List<Uri?>, keep: Boolean = false) {
            val (write, read, file, folder) = left
            file?.let { if (copied(app, it) == false) delete(app, it) else SileroTtsService.note("запись: в начатом файле чужое или его не прочитать, не удален") }
            folder?.let { if (empty(app, it)) delete(app, it) }
            read?.let { Library.giveBack(app, it) }
            write?.let { runCatching { app.contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
            File(dir(app), PART).delete()
            File(dir(app), JOB).delete()   // последним: без него cleanStale оставшееся не уберет
            if (!keep) dir(app).deleteRecursively()
        }
        private fun job(app: Context): List<Uri?> = ((try { File(dir(app), JOB).readLines() } catch (e: FileNotFoundException) { emptyList() }) + List(4) { "" })
            .map { it.takeIf(String::isNotEmpty)?.let(Uri::parse) }
        private fun cleanJob(app: Context) = clean(app, job(app))
        /** Папка или файл, право читать которые взято только на время записи, и сейчас, и после смерти процесса. */
        fun borrowed(app: Context): Uri? = job(app)[1]
        /** Что в файле: false - пусто или начало временного, и только, true - он целиком: запись готова, процесс умер сразу после нее.
         * Null - чужое или не прочитать: пока запись шла, а тем более после смерти процесса, по этому uri мог появиться другой файл.
         * Временный поэтому удаляется после этой сверки. */
        private fun copied(app: Context, uri: Uri): Boolean? = runCatching {
            val part = File(dir(app), PART)
            DataInputStream(if (part.exists()) part.inputStream() else ByteArrayInputStream(ByteArray(0))).use { p -> app.contentResolver.openInputStream(uri)!!.use { f ->
                val a = ByteArray(1 shl 16); val b = ByteArray(a.size); var same = true; var some = false
                while (same) { val n = f.read(a); if (n < 0) break; some = true; p.readFully(b, 0, n); same = ByteBuffer.wrap(a, 0, n) == ByteBuffer.wrap(b, 0, n) }   // временный короче - EOFException
                if (same) some && p.read() < 0 else null
            } }
        }.getOrNull()
        /** Не прочитать - не пуст. */
        private fun blank(app: Context, uri: Uri): Boolean = runCatching { app.contentResolver.openInputStream(uri)!!.use { it.read() < 0 } }.getOrDefault(false)
        private fun delete(app: Context, uri: Uri) {
            runCatching { if (uri.scheme == "file") File(uri.path!!).delete() else DocumentsContract.deleteDocument(app.contentResolver, uri) }
                .onFailure { SileroTtsService.note("запись: недописанный файл не удален: ${it.javaClass.simpleName}") }
        }
        /** Не узнать - не пустая: человек мог положить в нее свое. */
        private fun empty(app: Context, folder: Uri): Boolean = runCatching {
            app.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder)), null, null, null, null)!!.use { Library.whole(it) && it.count == 0 }
        }.getOrDefault(false)

        /** То же после смерти процесса посреди записи. Без [JOB] прошлая запись прибрала за собой сама, а оставила то, чему не нашлось
         * места: до следующей записи. */
        fun cleanStale(app: Context) = synchronized(BookRecording) { if (!BookRecording.running && File(dir(app), JOB).exists()) cleanJob(app) }

        /** Что осталось от прошлой записи и что можно продолжить ([resume]); null - ничего. */
        fun left(app: Context): RecordLog? = RecordLog.read(dir(app))

        /** Сколько места свободно, вместо настоящего. */
        @VisibleForTesting @Volatile var testFree: Long? = null
        /** Каждый кусок перед темпом и кодировщиком. */
        @VisibleForTesting @Volatile var testPcm: ((Chunk) -> Unit)? = null
        /** Готовый файл начали копировать на место: прежнего там уже нет. */
        @VisibleForTesting @Volatile var testCopy: (() -> Unit)? = null
    }
}
