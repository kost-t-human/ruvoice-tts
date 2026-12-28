package ru.kost.ruvoice.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.AccentBatch
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.audio.AdtsFile
import ru.kost.ruvoice.audio.Mp4Tags
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.audio.Tempo
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.book.BookImages
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.text.Signs
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Откуда взять звук. [RESUME] - прошлая запись с того места, где встала, туда же; [MOVE] - то же, но место в
 * [RecordRequest.target] выбрали сейчас, и непустой файл там - осознанная замена; [SAVE] - записанное как есть, без синтеза и книги. */
enum class RecordMode { NEW, RESUME, MOVE, SAVE }

/** Одна запись: синтез тем же циклом, что чтение ([BookSynth.Run]), в дописываемый поток [STREAM] с дневником [RecordLog], из него
 * m4a во временном файле, готовый копируется на место [RecordRequest.target]. [open] - книга, если она открыта в плеере; нет ее
 * или прочлась не вся - читает [run]; [voice] - голос на всю запись, у продолжения - прежний. */
class BookRecorder(private val app: Context, private val r: RecordRequest, private val open: BookDoc?, private val voice: String?,
                   private val mode: RecordMode = RecordMode.NEW, private val onState: (RecordState) -> Unit) {
    @Volatile private var stopped = false
    @Volatile private var expired: RecordError? = null
    /** Название для уведомления; "" - книга еще открывается или без названия. */
    @Volatile var title = r.title; private set
    private var files = 0
    /** Чем читают сейчас; у продолжения - чем начата запись. */
    private val fg = reader(app, Prefs(app))
    private var kbps = r.kbps
    private var skipped = 0
    /** Места непрочитанных предложений ([RecordLog.Mark.lost]). */
    private var lost = emptyList<IntRange>()
    private var last: RecordState? = null
    private val stats = LoopStats()
    /** Свой: предложение, ждущее в нем конца чтения ([record]), не держит предложения книги. */
    private val pool = Executors.newSingleThreadExecutor { Thread(it, "record-pool").apply { isDaemon = true } }

    /** Поток, который разбирает закрытую книгу: его отмена прерывает. */
    private var opening: Thread? = null

    /** Встать. Записанное остается, что с ним делать, решит человек. */
    @Synchronized fun cancel() { stopped = true; opening?.interrupt() }
    /** Служба дальше не может ([why]): это сбой, а не отмена. */
    fun expire(why: RecordError) { expired = why; cancel() }

    /** Все до конца, на своем потоке. Возвращает [RecordState.Done] или, если есть что продолжать, [RecordState.Stopped], а если нет -
     * [RecordState.Failed] и, после [cancel], [RecordState.Idle]. */
    fun run(): RecordState {
        val models = SileroModels.player(app); val engine = Prefs(app)
        val t = SystemClock.elapsedRealtime(); val place = Place(app, r); var log: RecordLog? = null; var keep = false
        models.hold()
        try {
            if (mode != RecordMode.NEW) log = left(app)
            log?.last?.let { files = it.files; tell(it.percent, it.chapter, false) } ?: tell(0, "", false)
            place.begin(log, mode == RecordMode.MOVE)
            check()
            if (mode == RecordMode.SAVE) log = save(log ?: throw IOException("нечего сохранять"), place) else write(engine, place, log) { log = it }
            if (files == 0) throw IOException("звука нет")
            val unread = RecordLog.unread(missed(app), log!!.head, log!!.last)
            if (unread == null) forgetMissed(app) else try { File(app.noBackupFilesDir, MISSED).let { it.mkdirs(); RecordLog.start(it, log!!.head, listOf(unread)) } }
                catch (e: IOException) { forgetMissed(app); SileroTtsService.note("запись: места пропусков не сохранены") }   // запись готова и без них, а прежний список открылся бы вместо ее
            place.leave()
            return RecordState.Done(r, files, skipped)
        } catch (e: Throwable) {   // и нехватка памяти: рядом может быть экранный чтец
            if (!stopped) Log.e(SileroModels.TAG, BookSynth.failure("запись", e))
            val why = if (stopped) expired else reason(e)
            keep = log?.worth == true
            return if (keep) stopped(log!!, why, r.target) else if (why != null) RecordState.Failed(r, why, files) else RecordState.Idle
        } finally {
            if (!keep) place.clean()
            pool.shutdown()
            models.unhold(); SpeechLoop.unloadLater(app, engine)
            if (!PlayerService.opened) EnglishProxy.releasePlayer(app)   // как после закрытия книги
            SileroTtsService.note("запись: файлов $files, не прочитано предложений $skipped, звук ${stats.audioMs} мс, синтез ${stats.synthMs} мс, всего ${SystemClock.elapsedRealtime() - t} мс")
        }
    }

    /** Запись с начала или, если есть [rest], дальше. [begun] - дневник, с этого места он свой. */
    private fun write(engine: Prefs, place: Place, rest: RecordLog?, begun: (RecordLog) -> Unit) {
        val old = PlayerService.store(app).get(r.uri)
        val loaded = if (open?.torn != false) load(old?.title) else null   // открытая прочлась не вся: испорчен файл или оборвался разбор, видно только по новому чтению
        val doc = loaded?.doc ?: open!!
        title = title.ifBlank { doc.title }
        check()
        val spans = BookRecording.spans(doc, r.chapters)
        val parts = if (r.split == RecordSplit.CHAPTERS || spans.isEmpty()) spans else listOf(BookRecording.Span(spans[0].chapter, spans[0].from, spans.last().until))
        val voice = if (rest != null) rest.head.voice else voice
        val now = RecordLog.Head(r.uri, r.chapters.first, r.chapters.last, r.split, r.tempo, "${r.target}", title, doc.author, voice, rest?.head?.rate ?: engine.sampleRate,
            loaded?.content ?: old?.content.orEmpty(), BookParser.VERSION, parts.size, kbps = rest?.head?.kbps ?: AacFile.best(r.kbps, engine.sampleRate), from = parts.firstOrNull()?.from ?: 0, fg = rest?.head?.fg ?: fg, toc = RecordLog.tocOf(doc))
        if (rest?.head?.fits(now) == false) throw Changed()
        kbps = now.kbps
        fun name(i: Int) = if (r.split == RecordSplit.CHAPTERS) BookRecording.fileName(doc, parts[i].chapter) else ""
        // m - докуда дошли; последняя, после всех файлов, - конец записанного
        fun start(i: Int, percent: Int) = parts.getOrNull(i).let { p -> RecordLog.Mark(p?.from ?: parts.lastOrNull()?.until ?: 0, 0, i, files, skipped, percent, p?.chapter ?: 0, false, if (p == null) "" else name(i), if (p == null) "" else chapter(doc, p.from).second, lost) }
        val m = rest?.let(::whereTo)?.also(::back) ?: start(0, 0)
        for ((i, p) in parts.withIndex()) if (i >= m.part && !(i == m.part && m.whole)) room(p, if (i == m.part) m.place else p.from)
        place.folder(BookRecording.folderName(title, doc.author), rest?.head, files)
        val log = RecordLog.start(dir(app), now.copy(folder = place.folder?.toString(), blank = place.blank), rest?.upTo(m) ?: listOf(m)).also(begun)
        cover(doc)
        val prefs = PlayerPrefs(app); val footnotes = prefs.footnotes; val edits = old?.edits.orEmpty(); val skips = old?.skips.orEmpty() + prefs.brackets
        val book = BookSynth(app, doc, engine, now.rate, { footnotes }, { edits }, { voice }, stats, pool, signs = { old?.signs ?: Signs() }) { skips }
        val total = parts.sumOf { (it.until - it.from).toLong() }; var before = 0L
        for ((i, p) in parts.withIndex()) {
            if (i >= log.last.part) {
                if (!log.last.whole) {
                    room(p, log.last.place)
                    AdtsFile(File(dir(app), STREAM), now.rate).use { it.cut(log.last.frames); if (log.last.place < p.until) record(book, doc, p, it, log, before, total) }
                }
                put(log, place) { log.add(start(i + 1, ((before + p.until - p.from) * 100 / total).toInt())) }
            }
            before += p.until - p.from
        }
    }

    /** Записанное, сколько есть, без книги: ее могли удалить. */
    private fun save(rest: RecordLog, place: Place): RecordLog {
        title = title.ifBlank { rest.head.title }
        val m = whereTo(rest)?.also(::back) ?: throw IOException("звука нет")
        if (!m.whole) AdtsFile(File(dir(app), STREAM), rest.head.rate).use { it.cut(m.frames) }
        place.folder(BookRecording.folderName(rest.head.title, rest.head.author), rest.head, files)
        val log = RecordLog.start(dir(app), rest.head.copy(target = "${r.target}", folder = place.folder?.toString(), blank = place.blank), rest.upTo(m))
        put(log, place) { log.add(m.copy(frames = 0, whole = false, part = m.part + 1, files = files)) }
        return log
    }

    /** Пропущенное дальше места [m] не в счет: его прочтут снова. */
    private fun back(m: RecordLog.Mark) { skipped = m.skipped; lost = m.lost }
    private fun whereTo(log: RecordLog): RecordLog.Mark? = if (log.last.whole) log.last else log.at(AdtsFile(File(dir(app), STREAM), log.head.rate).use { it.frames })

    /** Файл, поток которого готов, - собрать и на место; ни звука - пропустить. [next] переводит дневник дальше: раньше, чем файл
     * перестанет числиться начатым, иначе после обрыва он вышел бы второй раз. */
    private fun put(log: RecordLog, place: Place, next: () -> Unit) {
        val m = log.last; val stream = File(dir(app), STREAM); val part = File(dir(app), PART)
        if (m.frames == 0L && !m.whole) return next()
        if (!m.whole) {
            if (free() < stream.length()) throw NoSpace()
            part.delete()
            AdtsFile.toM4a(stream, log.head.rate, part, ::check)
            tag(log, part)
            RandomAccessFile(part, "rw").use { it.fd.sync() }   // потока за ним больше не будет
            log.add(m.copy(whole = true))
            stream.delete()   // копии нужно место, а продолжать теперь можно и с готового файла
        }
        if (m.whole && place.ready) { files++; next(); place.done() }   // прошлый раз умерли сразу после копирования
        else place.put(part, m.name, ::check) { files++; next() }
        part.delete()
    }

    /** Обложка - файлом рядом: сохраняют как есть уже без книги. */
    private fun cover(doc: BookDoc) {
        try { doc.cover?.let { BookImages.decode(it, COVER_PX, COVER_PX) }?.let { File(dir(app), COVER).writeBytes(BookImages.jpeg(it)) } }
        catch (e: OutOfMemoryError) { File(dir(app), COVER).delete() } catch (e: IOException) { File(dir(app), COVER).delete() }   // обойдется без нее
    }

    /** Название и главы в готовый файл. По главам альбом - книга, а название - глава. */
    private fun tag(log: RecordLog, part: File) {
        val h = log.head; val all = h.split == RecordSplit.CHAPTERS
        val chapters = log.chapters().mapIndexed { i, (ms, name) -> ms to name.ifEmpty { app.getString(R.string.reader_chapter_n, log.last.part + i + 1) } }
        val cover = try { File(dir(app), COVER).readBytes() } catch (e: FileNotFoundException) { null }
        val name = if (all) chapters[0].second else if (h.first == h.last) log.last.chapter.ifEmpty { h.title } else h.title
        if (!Mp4Tags.write(part, name, h.author, h.title, if (all) log.last.part + 1 to h.parts else null, if (h.fg.isNullOrEmpty()) BookRecording.license(app, h.voice) else "", cover, chapters.takeIf { it.size > 1 }.orEmpty()))
            SileroTtsService.note("запись: файл устроен иначе, он без названия и глав")
    }

    private fun load(title: String?): LoadedBook {
        synchronized(this) { check(); opening = Thread.currentThread() }
        // конца книги нет, а в открытой не было: главы выбирали по обрезку, и файл с ним сошел бы за всю книгу. В другой раз прочтется дальше.
        // И файл за это время могли подменить
        try { return BookFiles.load(app, Uri.parse(r.uri), title).also { it.close(); if (it.cut || open != null && it.doc != open) throw BookError(BookError.Reason.DAMAGED, "прочлась не вся") } }
        catch (e: Exception) { throw NoBook(e) }
        finally { synchronized(this) { opening = null; Thread.interrupted() } }   // дальше прерывание помешало бы уборке
    }
    /** Не открылась книга: место записи ни при чем. */
    private class NoBook(e: Exception) : IOException(e)

    private fun check() { if (stopped) throw CancellationException() }
    private fun free() = testFree ?: app.noBackupFilesDir.usableSpace
    private class NoSpace : IOException()
    private class Busy : IOException()
    private class Changed : IOException()
    /** Остаток потока и собранный из него файл, а потом, уже без потока, этот файл и он же на месте; главы копятся на месте. */
    private fun room(p: BookRecording.Span, from: Int) { if (free() < BookRecording.bytes(p.until - from, r.tempo, kbps) + BookRecording.bytes(p.until - p.from, r.tempo, kbps)) throw NoSpace() }

    private fun reason(e: Throwable): RecordError = when {
        e is NoVoiceException -> RecordError.NO_VOICE
        e is NoSpace || free() < LOW_BYTES || generateSequence(e) { it.cause }.any { it is BookError && it.reason == BookError.Reason.NO_SPACE || it.message?.contains("ENOSPC") == true } -> RecordError.NO_SPACE
        e is Busy -> RecordError.BUSY
        e is Changed -> RecordError.CHANGED
        e is SecurityException || e is FileNotFoundException -> RecordError.NO_ACCESS
        else -> RecordError.OTHER
    }

    private fun tell(percent: Int, chapter: String, waiting: Boolean) {
        val s = RecordState.Running(r, percent, chapter, waiting)
        if (s != last) { last = s; onState(s) }
    }

    /** Глава места [at]: индекс doc.toc и название. */
    private fun chapter(doc: BookDoc, at: Int): Pair<Int, String> = doc.toc.indexOfLast { it.paras.isNotEmpty() && it.start <= at }
        .let { i -> i to doc.toc.getOrNull(i)?.title?.replace(Regex("\\s+"), " ")?.trim().orEmpty() }

    /** Часть [p] книги с последнего места дневника в поток [out], его кадры до этого места уже там. [before] из [total] - сколько
     * знаков записи позади [p]. */
    private fun record(book: BookSynth, doc: BookDoc, p: BookRecording.Span, out: AdtsFile, log: RecordLog, before: Long, total: Long) {
        val m = log.last
        // запаса не копить: записи он ни к чему
        val queue = AudioQueue(1, out.sampleRate)
        // синтез уступает книге перед загрузкой голоса и перед каждым предложением, дальше его не пускает и очередь. Отмену он узнает
        // по закрытой очереди, а не по stopped: задача к этому времени уже снята и голос не загрузит
        val synth = book.Run(queue, m.place, until = p.until, fast = false, strict = true, onSegment = { while (PlayerService.reading && !queue.closed) Thread.sleep(POLL_MS) },
            // движок удалили, он обновляется или его сменили: остаток другим голосом не пишем, встаем
            fg = log.head.fg)
        var at = m.place
        fun percent(at: Int) = ((before + at - p.from) * 100 / total).toInt().coerceAtMost(99)
        fun report(waiting: Boolean) = tell(percent(at), chapter(doc, at).second, waiting)
        // синтез уже впереди: его сбои дальше места - не этого места
        fun mark(place: Int, frames: Long) = chapter(doc, minOf(place, p.until - 1)).let { (i, name) -> (m + synth.lost.filter { it.first < place }).copy(place = place, frames = frames, percent = percent(place), toc = i, chapter = name) }
        // места, кадры которых кодировщик еще не отдал; начатое предложение; был кусок, про который не узнать, чей он
        val due = ArrayDeque<RecordLog.Mark>(); var begun = m.place; var stray = false; var marked = 0L
        report(false)
        thread(name = "record-synth", isDaemon = true) { synth.run() }
        try {
            AacFile(out, kbps).use { aac ->
                while (true) {
                    check()
                    if (PlayerService.reading) { report(true); Thread.sleep(POLL_MS); continue }
                    val c = queue.take()
                    if (c == null) { queue.awaitReady(0, 0, POLL_MS); continue }
                    c.error?.let { throw it }
                    if (c.last) break
                    if (maxOf(c.sourceStart, c.para) > at) at = maxOf(c.sourceStart, c.para)
                    report(false)
                    val pcm = if (c.speech) Tempo.stretch(c.pcm, out.sampleRate, r.tempo) else c.pcm
                    if (c.speech && c.sourceStart < 0) { if (!c.part) stray = true }   // продолжение без слов места не теряет
                    else if (c.speech) {
                        // длинное предложение приходит несколькими кусками: место - только у первого. Нет перед ним тишины - место
                        // будет у следующего, но не дольше минуты
                        val s = book.sentenceStart(c.sourceStart)
                        if (s > begun) {
                            if (!stray) aac.edge(Pcm.silentEdges(pcm).first, anyway = aac.samples - marked > out.sampleRate * 60L)?.let { due += mark(s, it); marked = aac.samples }
                            begun = s
                        }
                        stray = false
                    }
                    testPcm?.invoke(c)
                    aac.write(pcm)
                    due.lastOrNull { it.frames <= out.frames }?.let { d -> out.sync(); log.add(d); due.removeAll { it.frames <= d.frames } }
                }
                if (aac.samples > 0) aac.finish()
            }
            out.sync()
            if (out.frames > 0) log.add(mark(p.until, out.frames))
        } finally { back(m + synth.lost); synth.cancel(); queue.close() }   // в этом порядке: закрытая очередь будит синтез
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
        val blank get() = file != null

        /** [old] - продолжить: поток с дневником остаются. [picked] - место выбрали сейчас. */
        fun begin(old: RecordLog?, picked: Boolean) {
            var was = List<Uri?>(5) { null }
            synchronized(BookRecording) {   // cleanStale могла начать раньше
                // места в дневнике и в [JOB] расходятся, если умерли сразу после переезда
                val j = job(app); val same = same("${r.target}", old?.head?.target, j.map { it?.toString() })
                if (same) was = j
                // права на то же место уже наши, а отданные второй раз не дадут
                else { clean(app, j, keep = old != null, next = r.target); was = j.take(2).map { u -> u?.takeIf { it == r.target } } + List(3) { null }; File(dir(app), HANDED).delete() }
                dir(app).mkdirs()
            }
            // прошлая запись была сюда же: право читать уже наше
            val mine = ready(app)[0] == r.target
            if (!mine) forget(app)
            // право от системного окна живет, пока жив экран, а запись дольше. Читать надо при уборке: пуста ли папка, наш ли файл
            val held = cr.persistedUriPermissions.filter { it.uri == r.target }; val writes = held.any { it.isWritePermission }; val reads = held.any { it.isReadPermission }
            write = was[0] != null || !writes; read = mine || was[1] != null || !reads
            folder = was[3]
            // начатый файл, а выбранный пустым - начатый и без записи в [JOB]: чужому в нем взяться можно было когда угодно. Дневник
            // о прежнем файле про новый этого не говорит, а о готовом - что в нем уже наше
            val begun = if (tree) was[2] else if (old == null || picked) null else was[2] ?: r.target.takeIf { old.head.blank && old.head.target == "$it" && old.last.part == 0 }
            // пуст ли выбранный, смотрим один раз и сразу: появится в нем что то позже - оно чужое, и [put] его не тронет
            file = begun ?: r.target.takeIf { !tree && void(app, it) }
            save()   // раньше самих прав: процесс могут убить и здесь
            testBegin?.invoke()
            if (mine) File(app.noBackupFilesDir, DONE).delete()   // право записано уже в [JOB]
            write = write && (writes || take(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)); read = read && (reads || take(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            begun?.let { f ->
                val c = copied(app, f)
                ready = c == true
                if (tree) { if (c == false) delete(app, f) }
                else if (c == null) throw Busy()   // в [JOB] он остается начатым: и после смерти процесса чужое в нем не затереть
                else if (c == false) cr.openOutputStream(f, "wt")!!.close()
            }
            // глава скопирована, а дневник о ней не знает: пока не узнает, помнить ее, иначе после нового обрыва она вышла бы второй раз.
            // А недописанная удалена, и один файл, если он готов, начатым уже не числится
            if (tree != ready) file = null
            save()
        }
        private fun take(flag: Int) = try { cr.takePersistableUriPermission(r.target, flag); true } catch (e: SecurityException) { false } catch (e: IllegalArgumentException) { false }

        private fun left() = listOf(r.target.takeIf { write }, r.target.takeIf { read && !handed(app, it) }, file, folder.takeIf { empty }, r.target)
        private fun save() {
            val job = File(dir(app), JOB); val tmp = File(dir(app), "$JOB.tmp")
            tmp.writeText(left().joinToString("\n") { it?.toString().orEmpty() })
            if (!tmp.renameTo(job)) throw IOException("rename")
        }
        /** По памяти, а не по файлу: его могло не выйти записать. */
        fun clean() = clean(app, left())

        /** Папка книги [name], до синтеза: заодно видно, что писать дают. Прежняя - если место то же, в ней уже [files] глав. */
        fun folder(name: String, old: RecordLog.Head?, files: Int) {
            if (!tree) return
            val own = old?.target == "${r.target}"
            val was = if (own) old?.folder?.let(Uri::parse) else folder   // переезд встал раньше дневника, а папку уже завел
            if (was != null && there(was)) { folder = was; if (own) empty = files == 0; save(); return }
            val parent = DocumentsContract.buildDocumentUriUsingTree(r.target, DocumentsContract.getTreeDocumentId(r.target))
            folder = DocumentsContract.createDocument(cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, name) ?: throw FileNotFoundException()
            save()
        }

        private fun there(uri: Uri) = runCatching { cr.query(uri, null, null, null, null)!!.use { it.count > 0 } }.getOrDefault(false)

        /** Готовый файл [from] на место; имя [name] - в папке. [check] прерывает, а файл, выбранный человеком, - только пока не
         * открыт: прежнего в нем уже нет, и лучше дописать новый. [copied] - уже там. */
        fun put(from: File, name: String, check: () -> Unit, copied: () -> Unit) {
            check()
            val to = if (tree) DocumentsContract.createDocument(cr, folder!!, "audio/mp4", name) ?: throw FileNotFoundException() else r.target
            if (tree) { file = to; save() }
            else if (file != null && !blank(app, to)) { file = null; save(); throw Busy() }   // выбрали пустым, а теперь там чужое
            from.inputStream().use { i -> (cr.openFileDescriptor(to, "wt") ?: throw FileNotFoundException()).let(ParcelFileDescriptor::AutoCloseOutputStream).use { o ->
                file = to; save()   // прежний файл человека удалять можно, только когда он уже затерт
                testCopy?.invoke()
                val buf = ByteArray(1 shl 16)
                while (true) { if (tree) check(); val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n) }
                runCatching { o.fd.sync() }   // исходник сейчас удалят; не каждая папка это умеет
            } }
            copied(); done()
        }
        /** Начатый файл готов. */
        fun done() { file = null; empty = false; save() }
        /** Готово все: право читать остается до следующей записи, иначе записанное не открыть и не отдать другой программе ([recorded]). */
        fun leave() { synchronized(BookRecording) {   // [handOver] или раньше и виден здесь, или позже и поправит [DONE]
            val f = File(app.noBackupFilesDir, DONE)
            // и чужое право, если хозяин за время записи ушел: отдавать его теперь нам
            try { f.writeText(listOf(r.target.takeIf { read && !handed(app, it) || orphan(app, it) }, folder ?: r.target).joinToString("\n") { it?.toString().orEmpty() }); read = false }
            catch (e: IOException) { f.delete() }   // места нет: право уйдет вместе с остальным
        } }
    }

    companion object {
        /** Кто читает вместо голоса RuVoice и чьим голосом; "" - никто, и когда выбранного движка на телефоне уже нет. */
        private fun reader(app: Context, p: Prefs) = if (EnglishProxy.reader(app, p) != null) SynthJob.who(p.fgEngine, p.fgVoice, p.fgQuoteVoice) else ""
        /** Столько свободного места - уже нисколько. */
        private const val LOW_BYTES = 1L shl 20
        private const val POLL_MS = 200L
        private const val JOB = "job"
        /** Папки, которые, пока запись не закончена, взяла себе библиотека: право читать их в [JOB] уже не наше. */
        private const val HANDED = "handed"
        private const val PART = "part.m4a"
        private const val STREAM = "stream.aac"
        private const val COVER = "cover"
        private const val COVER_PX = 1000
        /** Мимо облачной копии. */
        private fun dir(app: Context) = File(app.noBackupFilesDir, "record")

        /** Убрать недописанное: временный файл, начатый файл и пустую папку в месте пользователя, права на него. [left] - право
         * писать, право читать, файл, папка, выбранное место ([Place.left]). [keep] - место бросаем, а записанное нет.
         * [next] - куда сейчас начнут писать: этого не трогать. */
        private fun clean(app: Context, left: List<Uri?>, keep: Boolean = false, next: Uri? = null) {
            val (_, _, file, folder, target) = left; val alone = target?.takeIf { orphan(app, it) }
            val write = (left[0] ?: alone)?.takeIf { it != next }; val read = (left[1] ?: alone)?.takeIf { it != next }
            if (!keep) RecordLog.delete(dir(app))   // первым: умрем посреди уборки - ее закончит [cleanStale], а не предложат продолжить запись без звука
            file?.takeIf { it != next }?.let { if (copied(app, it) == false) delete(app, it) else SileroTtsService.note("запись: в начатом файле чужое или его не прочитать, не удален") }
            folder?.let { if (empty(app, it)) delete(app, it) }
            read?.takeIf { !AccentBatch.keeps(app, "$it") }?.let { Library.giveBack(app, it) }
            write?.takeIf { !AccentBatch.keeps(app, "$it") && PlacesFolder.tree(app) != "$it" }?.let { runCatching { app.contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
            if (keep) File(dir(app), JOB).delete() else dir(app).deleteRecursively()
        }
        /** Право на папку [u], взятое не нами, больше никому не нужно: ее убрали из библиотеки, разметки или общей папки, а нам оставили ([keeps]). */
        private fun orphan(app: Context, u: Uri) = !AccentBatch.keeps(app, "$u") && PlacesFolder.tree(app) != "$u" && !Library.needs(app, u)
        internal fun lines(f: File): List<String?> = ((try { f.readLines() } catch (e: FileNotFoundException) { emptyList() }) + List(5) { "" }).map { it.ifEmpty { null } }
        private fun uris(f: File): List<Uri?> = lines(f).map { it?.let(Uri::parse) }
        private fun job(app: Context) = uris(File(dir(app), JOB)).let { j -> j.mapIndexed { i, u -> u?.takeIf { i != 1 || !handed(app, it) } } }
        private fun handed(app: Context, u: Uri) = "$u" in lines(File(dir(app), HANDED))
        private fun cleanJob(app: Context) = clean(app, job(app))
        /** Куда пишут на самом деле: дневник с местом [log] отстает от [job] ([Place.left]), переезд мог встать раньше, чем его переписали.
         * До 1.2.1 выбранного места в [JOB] нет. */
        internal fun place(log: String, job: List<String?>) = job[4] ?: log
        /** Продолжают туда же: [job] - начатое в [target]. [log] null - запись новая, начатое прежней ей не нужно. */
        internal fun same(target: String, log: String?, job: List<String?>) = log != null && place(log, job) == target && (job[4] != null || job.take(2).all { it == null || it == target })
        /** Папка или файл, право читать которые взято только ради записи, и сейчас, и после смерти процесса. */
        fun borrowed(app: Context): Uri? = job(app)[1] ?: ready(app)[0]

        /** Последняя законченная запись: право читать, если его взяли мы, и сам файл или папка с главами. */
        private const val DONE = "recorded"
        /** Прочесть [DONE] и поменять. Не [BookRecording]: зовут и из-под замка библиотеки, а его берут под тем. */
        private val doneLock = Any()
        private fun ready(app: Context) = uris(File(app.noBackupFilesDir, DONE))
        /** Записанное больше не открывать: начата новая запись. */
        internal fun forget(app: Context) {
            // сначала забыть, потом отдать: иначе [takesOver] оставил бы право ей же
            val read = synchronized(doneLock) { ready(app)[0].also { File(app.noBackupFilesDir, DONE).delete() } }
            read?.takeIf { !AccentBatch.keeps(app, "$it") }?.let { Library.giveBack(app, it) }
        }
        /** Право читать [u] отпускает последний хозяин. Последняя законченная запись лежит там - оно теперь ее, уйдет вместе с ней ([forget]). */
        fun takesOver(app: Context, u: Uri): Boolean = synchronized(doneLock) { ready(app).let { (read, to) ->
            read == u || "$to".startsWith("$u/document/") && runCatching { File(app.noBackupFilesDir, DONE).writeText("$u\n$to") }.isSuccess
        } }
        /** Дневник последней законченной записи, если не все прочитано: его последнее место говорит, что, вместе с оставшимся от прежних
         * записей этой книги ([RecordLog.unread]). */
        private const val MISSED = "missed"
        fun missed(app: Context): RecordLog? = RecordLog.read(File(app.noBackupFilesDir, MISSED))
        internal fun forgetMissed(app: Context) { File(app.noBackupFilesDir, MISSED).deleteRecursively() }
        /** Папку [tree] взяла себе библиотека: право теперь ее, и у незаконченной записи тоже. Иначе [borrowed] не дал бы ей собрать папку из прав. */
        fun handOver(app: Context, tree: Uri): Unit = synchronized(BookRecording) {
            if (dir(app).isDirectory) runCatching { File(dir(app), HANDED).appendText("$tree\n") }
            synchronized(doneLock) { ready(app).let { if (it[0] == tree) runCatching { File(app.noBackupFilesDir, DONE).writeText("\n${it[1]}") } } }
        }
        /** Файлы последней законченной записи по порядку глав; пусто - их уже нет или читать не дают. Не на главном потоке. */
        fun recorded(app: Context): List<Uri> = runCatching {
            val to = ready(app)[1]!!; val cr = app.contentResolver
            if (cr.getType(to) != DocumentsContract.Document.MIME_TYPE_DIR) { cr.openAssetFileDescriptor(to, "r")!!.close(); return@runCatching listOf(to) }
            cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(to, DocumentsContract.getDocumentId(to)), null, null, null, null)!!.use { c ->
                fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)).orEmpty()
                generateSequence { if (c.moveToNext()) Triple(s(DocumentsContract.Document.COLUMN_DISPLAY_NAME), s(DocumentsContract.Document.COLUMN_MIME_TYPE), s(DocumentsContract.Document.COLUMN_DOCUMENT_ID)) else null }.toList()
            }.filter { (name, type) -> type.startsWith("audio/") || name.endsWith(".m4a", true) }   // рядом человек мог положить свое
                .sortedWith(compareBy(PlayerRules.naturalOrder) { it.first }).map { DocumentsContract.buildDocumentUriUsingTree(to, it.third) }
        }.getOrDefault(emptyList())
        /** Что в файле: false - пусто или начало временного, и только, true - он целиком: запись готова, процесс умер сразу после нее.
         * Null - чужое или не прочитать: пока запись шла, а тем более после смерти процесса, по этому uri мог появиться другой файл.
         * Временный поэтому удаляется после этой сверки. */
        private fun copied(app: Context, uri: Uri): Boolean? = runCatching {
            val part = File(dir(app), PART)
            (if (part.exists()) part.inputStream() else ByteArrayInputStream(ByteArray(0))).use { p -> app.contentResolver.openInputStream(uri)!!.use { f ->
                copied(p, f)
            } }
        }.getOrNull()
        /** То же про файл [f], в который копировали [part]. Чужое, которое длиннее, - EOFException. */
        internal fun copied(part: InputStream, f: InputStream): Boolean? {
            val p = DataInputStream(part); val a = ByteArray(1 shl 16); val b = ByteArray(a.size); var same = true; var some = false
            while (same) { val n = f.read(a); if (n < 0) break; some = true; p.readFully(b, 0, n); same = ByteBuffer.wrap(a, 0, n) == ByteBuffer.wrap(b, 0, n) }
            return if (same) some && p.read() < 0 else null
        }
        /** Пуст ли файл: чтением, длину знает не всякий провайдер. */
        private fun void(app: Context, uri: Uri): Boolean = (app.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()).use { it.read() < 0 }
        /** Не прочитать - не пуст. */
        private fun blank(app: Context, uri: Uri): Boolean = runCatching { void(app, uri) }.getOrDefault(false)
        private fun delete(app: Context, uri: Uri) {
            runCatching { if (uri.scheme == "file") File(uri.path!!).delete() else DocumentsContract.deleteDocument(app.contentResolver, uri) }
                .onFailure { SileroTtsService.note("запись: недописанный файл не удален: ${it.javaClass.simpleName}") }
        }
        /** Не узнать - не пустая: человек мог положить в нее свое. */
        private fun empty(app: Context, folder: Uri): Boolean = runCatching {
            app.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder)), null, null, null, null)!!.use { Library.whole(it) && it.count == 0 }
        }.getOrDefault(false)

        /** То же после смерти процесса посреди записи, если продолжать нечего; а есть что - дневник. */
        fun cleanStale(app: Context): RecordLog? = synchronized(BookRecording) { if (BookRecording.running) null else left(app)?.takeIf { it.worth } ?: run { cleanJob(app); null } }
        /** То же, как его показать: место - последнее выбранное. */
        internal fun recalled(app: Context): RecordState.Stopped? = cleanStale(app)?.let { stopped(it, null, Uri.parse(place(it.head.target, lines(File(dir(app), JOB))))) }
        /** Записанное не нужно. */
        fun discard(app: Context) = synchronized(BookRecording) { if (!BookRecording.running) cleanJob(app) }

        /** Что осталось от прошлой записи; null - ничего. */
        fun left(app: Context): RecordLog? = RecordLog.read(dir(app))
        /** В папку [target] пишется книга или запись в нее не закончена: права на нее не отдавать. */
        fun keeps(app: Context, target: String) = (job(app)[4]?.toString() ?: left(app)?.head?.target) == target || (BookRecording.state.value as? RecordState.Running)?.request?.target?.toString() == target
        /** [RecordLog.ask] о ней. */
        fun ask(app: Context): Boolean = RecordLog.ask(dir(app))
        internal fun stopped(log: RecordLog, why: RecordError?, target: Uri) =
            log.last.let { RecordState.Stopped(log.head.request().copy(target = target), it.percent, it.chapter, it.files, why) }

        /** Сколько места свободно, вместо настоящего. */
        @VisibleForTesting @Volatile var testFree: Long? = null
        /** Каждый кусок перед темпом и кодировщиком. */
        @VisibleForTesting @Volatile var testPcm: ((Chunk) -> Unit)? = null
        /** Место записано в [JOB], а начатое в нем еще не сверено. */
        @VisibleForTesting @Volatile var testBegin: (() -> Unit)? = null
        /** Готовый файл начали копировать на место: прежнего там уже нет. */
        @VisibleForTesting @Volatile var testCopy: (() -> Unit)? = null
    }
}
