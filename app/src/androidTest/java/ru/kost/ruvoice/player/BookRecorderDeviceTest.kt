package ru.kost.ruvoice.player

import android.app.ActivityManager
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import ru.kost.ruvoice.BookAccent
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.audio.AdtsFile
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookImages
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.reader.RecordedActivity
import ru.kost.ruvoice.restorePrefs
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Запись книги в m4a. Настройки человека только читаются, место записи - папка тестового пакета (TestDocs), список книг и
 * сама книга - в кэше. Замер: -e bench 1 */
@RunWith(AndroidJUnit4::class)
class BookRecorderDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val docs = Docs(ctx)
    private val books = File(ctx.cacheDir, "test-books")
    private val storeFile = File(ctx.cacheDir, "test-books.json")
    private val work = File(ctx.noBackupFilesDir, "record")
    private val chunks = CopyOnWriteArrayList<Chunk>()
    private val states = CopyOnWriteArrayList<RecordState.Running>()
    private val sr get() = Prefs(ctx).sampleRate
    private val voice get() = PlayerPrefs(ctx).voice.takeIf { it.isNotEmpty() && Voices.known(ctx, it) } ?: Voices.currentName(ctx)

    @Before fun setUp() {
        BookRecorder.left(ctx)?.let { check(it.head.uri == "test:book") { "на телефоне незаконченная запись человека, тест ее сотрет" } }
        docs.start(); PlayerService.storeFileForTest = storeFile.also { it.delete() }; BookRecorder.testPcm = { chunks += it }
    }
    @After fun tearDown() {
        drop(); BookRecorder.forget(ctx); BookRecorder.forgetMissed(ctx)
        BookRecorder.testPcm = null; BookRecorder.testFree = null; BookRecorder.testCopy = null; BookRecorder.testBegin = null
        packDir.deleteRecursively()
        PlayerService.storeFileForTest = null; storeFile.delete(); books.deleteRecursively()
        ctx.contentResolver.persistedUriPermissions.filter { it.uri.authority == Docs.AUTHORITY && it.isWritePermission }.forEach { ctx.contentResolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        docs.finish()
    }

    private fun doc(title: String, vararg chapters: Pair<String, List<String>>): BookDoc {
        var at = 0
        fun para(kind: ParaKind, t: String): Para {
            val n = t.indexOf("[1]")
            return Para(kind, t, emptyList(), if (n < 0) emptyList() else listOf(NoteRef(n + 3, "n1", "[1]")), at).also { at += t.length + 1 }
        }
        val ch = chapters.map { (name, ps) -> Chapter(name, (if (name.isEmpty()) emptyList() else listOf(para(ParaKind.TITLE, name))) + ps.map { para(ParaKind.TEXT, it) }) }
        return BookDoc(title, "Петров", "ru", ch, mapOf("n1" to listOf(Para(ParaKind.TEXT, "Так называли сторожа.", emptyList(), emptyList(), 0))), null)
    }
    private val two = doc("Туман",
        "Вечер" to listOf("Поздним вечером старый смотритель[1] запер ворота. Над рекой поднимался туман.", "— Кто там? — спросил он, и никто не ответил."),
        "Утро" to listOf("Утром туман ушел. Письмо пришло 15 мая."))

    private fun request(target: Uri, split: RecordSplit, d: BookDoc = two, tempo: Float = 1f) = RecordRequest("test:book", d.toc.indices, split, tempo, target)
    private fun recorder(r: RecordRequest, d: BookDoc = two, voice: String? = this.voice, mode: RecordMode = RecordMode.NEW, onState: (RecordState.Running) -> Unit = {}) =
        BookRecorder(ctx, r, d, voice, mode) { s -> states += s as RecordState.Running; onState(s) }

    /** Новый пустой файл, как его создает системное окно. */
    private fun newFile(text: String = "") = docs.run { write("out/Книга.m4a", text); pickToWrite("mem:out/Книга.m4a", tree = false) }
    private fun newFolder() = docs.run { write("out/.keep", ""); pickToWrite("mem:out", tree = true) }
    /** Имена в папке [id] с размером. */
    private fun list(tree: Uri, id: String): Map<String, Long> = ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), null, null, null, null)!!.use { c ->
        generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow("_display_name")) to c.getLong(c.getColumnIndexOrThrow("_size")) else null }.toMap()
    }
    private fun exists(uri: Uri) = try { ctx.contentResolver.openFileDescriptor(uri, "r")!!.close(); true } catch (e: java.io.FileNotFoundException) { false } catch (e: IllegalArgumentException) { false } catch (e: SecurityException) { false }

    /** Длительность записи по кадрам файла, мс; заодно файл открывается, и дорожка в нем та. */
    private fun duration(uri: Uri): Long = ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
        val x = MediaExtractor()
        try {
            x.setDataSource(fd.fileDescriptor)
            assertEquals("звук один", 1, (0 until x.trackCount).count { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") })   // рядом бывает дорожка глав
            val f = x.getTrackFormat(0)
            assertEquals("audio/mp4a-latm", f.getString(MediaFormat.KEY_MIME)); assertEquals(sr, f.getInteger(MediaFormat.KEY_SAMPLE_RATE)); assertEquals(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            x.selectTrack(0)
            var n = 0
            while (x.sampleTime >= 0) { n++; if (!x.advance()) break }
            n * 1024 * 1000L / sr
        } finally { x.release() }
    }
    private fun ms(samples: Long) = samples * 1000 / sr
    /** Право читать готовое держится до следующей записи ([readyIsHandedOut]): здесь его отдают, будто она началась. */
    private fun clean() {
        assertFalse("временное осталось", work.exists()); BookRecorder.forget(ctx)
        assertTrue("право не отдано", ctx.contentResolver.persistedUriPermissions.none { it.uri.authority == Docs.AUTHORITY })
    }
    private fun drop() = BookRecorder.discard(ctx)
    private fun isStopped(end: RecordState, why: RecordError?, files: Int) { assertEquals("$end", why to files, (end as? RecordState.Stopped)?.run { reason to this.files }) }
    private fun waitFor(what: String, ms: Long = 60_000, ok: () -> Boolean) {
        val t = SystemClock.elapsedRealtime()
        while (!ok()) { if (SystemClock.elapsedRealtime() - t > ms) fail("$what; ${states.lastOrNull()}"); Thread.sleep(5) }
    }
    private fun <T> onMain(f: () -> T): T { var r: T? = null; ins.runOnMainSync { r = f() }; @Suppress("UNCHECKED_CAST") return r as T }
    private fun out(line: String) { Log.i("BookRecorderTest", line); ins.sendStatus(0, Bundle().apply { putString("stream", "$line\n") }) }

    /** Что просили не читать, в файл не попадает, и между соседями молчащей строки одна обычная пауза. */
    @Test fun mutedIsNotRecorded() {
        val d = doc("Туман", "" to listOf("Она ушла в сад.", "Сайт книг", "Он (тихо) остался дома."))
        PlayerService.store(ctx).put(BookEntry("test:book", "Туман", "", 0, 1, emptyList(), null, false, emptyList(), skips = listOf(SkipRule.Line("Сайт книг"), SkipRule.Brackets(false))))
        val said = CopyOnWriteArrayList<String>(); SynthJob.toModel = { said += it.lowercase().replace("+", "") }
        try { recorder(request(newFile(), RecordSplit.ONE, d), d).run() } finally { SynthJob.toModel = null }
        val text = said.joinToString(" ")
        assertTrue(text, "ушла" in text && "остался" in text); assertFalse(text, "сайт" in text || "тихо" in text)
        val paras = d.chapters[0].paras
        assertEquals("паузы", listOf(paras[0].start, paras[2].start), chunks.filter { it.paraEnd }.map { it.para })
        assertEquals("обычной длины", sr * Prefs(ctx).paragraphPauseMs / 1000, chunks.first { it.paraEnd }.pcm.size)
    }

    /** Книгу пишет другой движок: минута паузы после сбоя записи не касается, и голос в файле один. Движка на телефоне нет - пропуск. */
    @Test fun byOtherEngine() {
        assumeTrue(EnglishProxy.engines(ctx).any { it.pkg == EnglishProxy.GOOGLE })
        val live = ctx.getSharedPreferences("ruvoice", android.content.Context.MODE_PRIVATE); val saved = HashMap(live.all)
        val said = CopyOnWriteArrayList<String>()
        try {
            Prefs(ctx).apply { fgEngine = EnglishProxy.GOOGLE; fgVoice = ""; fgStress = Prefs.FG_ACUTE; fgOn = true }
            val e = EnglishProxy.foreign(ctx, java.util.Locale("ru", "RU"), true)
            SynthJob.toModel = { said += it; if (said.size == 2) e.fail(EnglishProxy.GOOGLE) }
            val target = newFile()
            assertEquals(RecordState.Done(request(target, RecordSplit.ONE), 1), recorder(request(target, RecordSplit.ONE)).run())
            assertTrue("$said", said.none { "+" in it } && said.any { BookAccent.ACUTE in it })
            assertTrue("пропусков нет", chunks.none { it.skip }); assertTrue(duration(target) > 8000)
        } finally { SynthJob.toModel = null; restorePrefs(live, saved); EnglishProxy.foreign(ctx, java.util.Locale("ru", "RU"), true).fail(null); EnglishProxy.releasePlayer(ctx) }
    }

    /** Другого движка больше нет: остаток голосом RuVoice не пишем, запись встает, и ее можно продолжить. */
    @Test fun otherEngineGone() {
        assumeTrue(EnglishProxy.engines(ctx).any { it.pkg == EnglishProxy.GOOGLE })
        val live = ctx.getSharedPreferences("ruvoice", android.content.Context.MODE_PRIVATE); val saved = HashMap(live.all)
        try {
            Prefs(ctx).apply { fgEngine = EnglishProxy.GOOGLE; fgVoice = ""; fgOn = true }
            // пропал на заголовке второй главы: первая уже на месте
            SynthJob.toModel = { if ("утро" in it.lowercase().replace(BookAccent.ACUTE.toString(), "").replace("+", "")) Prefs(ctx).fgEngine = "no.such.engine" }
            isStopped(recorder(request(newFolder(), RecordSplit.CHAPTERS)).run(), RecordError.NO_VOICE, 1)
        } finally { SynthJob.toModel = null; restorePrefs(live, saved); EnglishProxy.releasePlayer(ctx) }
    }

    /** Другой движок посреди записи включили, выключили, сменили ему голос: остаток чужим голосом не пишется, запись встает и ждет, пока не
     * вернут как было. Сохранить ее как есть можно и так. */
    @Test fun otherEngineChanged() {
        assumeTrue(EnglishProxy.engines(ctx).any { it.pkg == EnglishProxy.GOOGLE })
        val live = ctx.getSharedPreferences("ruvoice", android.content.Context.MODE_PRIVATE); val saved = HashMap(live.all)
        fun on(set: Boolean, voice: String = "") { Prefs(ctx).apply { fgEngine = EnglishProxy.GOOGLE; fgVoice = ""; fgQuoteVoice = voice; fgOn = set } }
        try {
            for ((what, before, after) in listOf(Triple("включили", { on(false) }, { on(true) }), Triple("выключили", { on(true) }, { on(false) }), Triple("другой голос", { on(true) }, { on(true, "ru-ru-x-rud-local") }))) {
                val target = newFile(); val r = request(target, RecordSplit.ONE); before()
                SynthJob.toModel = { if ("утро" in it.lowercase().replace(BookAccent.ACUTE.toString(), "").replace("+", "")) after() }
                isStopped(recorder(r).run(), RecordError.NO_VOICE, 0); SynthJob.toModel = null
                val at = BookRecorder.left(ctx)!!.last.place; assertTrue("$what: $at", at > 0); chunks.clear()
                isStopped(recorder(r, mode = RecordMode.RESUME).run(), RecordError.NO_VOICE, 0)
                assertEquals(what, 0, chunks.count { it.speech }); assertEquals(what, at, BookRecorder.left(ctx)!!.last.place)
                if (what == "включили") assertEquals(what, RecordState.Done(r, 1), recorder(r, mode = RecordMode.SAVE).run())
                else { before(); assertEquals(what, RecordState.Done(r, 1), recorder(r, mode = RecordMode.RESUME).run()) }
                assertTrue(what, duration(target) > 2000); clean()
            }
        } finally { SynthJob.toModel = null; restorePrefs(live, saved); EnglishProxy.releasePlayer(ctx) }
    }

    /** Те же сэмплы речи, что уходят в AudioTrack при чтении, в том же порядке, и ничего кроме. */
    @Test fun samePcmAsReading() {
        val target = newFile()
        assertEquals(RecordState.Done(request(target, RecordSplit.ONE), 1), recorder(request(target, RecordSplit.ONE)).run())
        val heard = CopyOnWriteArrayList<ShortArray>()
        val end = CountDownLatch(1)
        val l = SpeechLoop(ctx, two, PlayerPrefs(ctx), { emptyList() }, object : SpeechListener {
            override fun onWord(bookStart: Int, bookEnd: Int) {}
            override fun onSentence(bookStart: Int, bookEnd: Int) {}
            override fun onProgress(chars: Int, audioMs: Long) {}
            override fun onEnd() { end.countDown() }
        })
        l.volume = 0f; l.tempo = 1f
        l.trackFactory = { rate -> object : AudioTrack(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
            AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(), rate, MODE_STREAM, 0) {
            private var cur: ShortArray? = null
            override fun write(a: ShortArray, off: Int, n: Int, mode: Int): Int {
                if (a !== cur) { cur = a; if (a.any { it.toInt() != 0 }) heard += a }
                return super.write(a, off, n, mode)
            }
        } }
        try { l.play(0); assertTrue("книга не дочитана", end.await(120, TimeUnit.SECONDS)) } finally { l.stop() }
        val speech = chunks.filter { it.speech }
        // начало чтения и длинные предложения плеер отдает по частям, запись - целиком
        fun flat(all: List<ShortArray>) = ShortArray(all.sumOf { it.size }).also { to -> var at = 0; for (a in all) { a.copyInto(to, at); at += a.size } }
        assertTrue("частей ${heard.size}, предложений ${speech.size}", heard.size >= speech.size)
        assertArrayEquals(flat(speech.map { it.pcm }), flat(heard))
        val all = ms(chunks.sumOf { it.pcm.size.toLong() })
        val got = duration(target)
        out("файл $got мс, куски $all мс")
        assertTrue("файл $got мс, куски $all мс", got - all in 0..200)
        assertTrue("процент растет: ${states.map { it.percent }}", states.map { it.percent }.let { it == it.sorted() && it.last() in 60..99 })
        assertEquals(listOf("", "Вечер", "Утро"), states.map { it.chapter }.distinct())
        clean()
    }

    /** По главам: папка с названием книги, номера, запрещенные знаки, темп; вторая запись прежнюю не трогает. */
    @Test fun chaptersToFolder() {
        val d = doc("Туман: том 1/2", "Да/нет?" to listOf("Поздним вечером смотритель запер ворота."), "Часть" to emptyList(), "" to listOf("Собака лаяла у сарая."), "Да/нет?" to listOf("Утром туман ушел."))
        val tree = newFolder()
        val r = request(tree, RecordSplit.CHAPTERS, d, 2f)
        assertEquals(RecordState.Done(r, 4), recorder(r, d).run())
        val dir = "mem:out/Туман том 1 2"
        val names = listOf("01 Да нет.m4a", "02 Часть.m4a", "03.m4a", "04 Да нет.m4a")
        val files = list(tree, dir)
        assertEquals(names, files.keys.sorted())
        val got = names.sumOf { duration(DocumentsContract.buildDocumentUriUsingTree(tree, "$dir/$it")) }
        val want = ms(chunks.sumOf { it.pcm.size.toLong() / if (it.speech) 2 else 1 })
        assertTrue("файлы $got мс, куски $want мс", got - want in -100..names.size * 130L)   // кодировщик добавляет до 5300 сэмплов на файл
        clean()
        assertEquals(RecordState.Done(r, 4), recorder(r, d).run())
        assertEquals("прежние целы", files, list(tree, dir)); assertEquals(names, list(tree, "$dir (1)").keys.sorted())
    }

    /** Что ушло системе по кнопке; сами чужие окна не открываются. */
    private fun handed(share: Boolean): Intent? {
        var got: Intent? = null
        val m = object : ActivityMonitor() { override fun onStartActivity(i: Intent) = if (i.action != Intent.ACTION_VIEW && i.action != Intent.ACTION_CHOOSER) null else ActivityResult(0, null).also { got = i } }
        ins.addMonitor(m)
        try { ActivityScenario.launch<RecordedActivity>(RecordedActivity.intent(ctx, share)).use { sc -> waitFor("экран ушел") { sc.state == Lifecycle.State.DESTROYED } } } finally { ins.removeMonitor(m) }
        return got?.let { if (share) IntentCompat.getParcelableExtra(it, Intent.EXTRA_INTENT, Intent::class.java) else it }
    }

    /** "Открыть" и "Поделиться": все главы по порядку, право только читать, работает и после смерти процесса, а новая запись его
     * отдает. Удалили - сказано, и ничего не упало. */
    @Test fun readyIsHandedOut() {
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION; val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        fun rights() = ctx.contentResolver.persistedUriPermissions.filter { it.uri.authority == Docs.AUTHORITY }.map { Triple(it.uri, it.isReadPermission, it.isWritePermission) }
        val target = newFile(); assertTrue(recorder(request(target, RecordSplit.ONE)).run() is RecordState.Done)
        assertEquals("остается только чтение", listOf(Triple(target, true, false)), rights()); assertFalse(work.exists())
        BookRecorder.cleanStale(ctx)   // процесс умер и поднялся
        handed(false)!!.let { assertEquals(Intent.ACTION_VIEW, it.action); assertEquals(target, it.data); assertEquals(read, it.flags and (read or write)) }
        handed(true)!!.let { assertEquals(Intent.ACTION_SEND, it.action); assertEquals(target, IntentCompat.getParcelableExtra(it, Intent.EXTRA_STREAM, Uri::class.java)); assertEquals(read, it.flags and (read or write)) }
        val tree = newFolder(); assertTrue(recorder(request(tree, RecordSplit.CHAPTERS)).run() is RecordState.Done)
        assertEquals("прежнее право отдано", listOf(Triple(tree, true, false)), rights())
        docs.write("out/Туман/заметка.txt", "чужое")
        val all = listOf("01 Вечер.m4a", "02 Утро.m4a").map { DocumentsContract.buildDocumentUriUsingTree(tree, "mem:out/Туман/$it") }
        assertEquals(all, BookRecorder.recorded(ctx)); assertEquals(all[0], handed(false)!!.data)
        handed(true)!!.let { assertEquals(Intent.ACTION_SEND_MULTIPLE, it.action); assertEquals(all, IntentCompat.getParcelableArrayListExtra(it, Intent.EXTRA_STREAM, Uri::class.java)) }
        // папку взяла библиотека: право ее, и следующая запись его не отдаст
        onMain { Library.add(ctx, tree) { } }; waitFor("добавлена") { Library.index.folders.any { it.tree == "$tree" } && BookRecorder.borrowed(ctx) == null }
        assertEquals(all, BookRecorder.recorded(ctx))
        docs.delete("out/Туман"); assertNull(handed(false)); assertNull(handed(true))
        BookRecorder.forget(ctx); assertEquals(listOf(tree), rights().map { it.first }); assertNull("записи не было", handed(true))
    }

    /** Вторая запись подряд в ту же папку: право читать не отдано ни на миг, оно по-прежнему наше, и новая запись в другое место его отдает. */
    @Test fun secondIntoSameFolderKeepsRight() {
        val read = { ctx.contentResolver.persistedUriPermissions.filter { it.uri.authority == Docs.AUTHORITY && it.isReadPermission }.map { it.uri } }
        val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS)
        for (i in 1..2) {
            docs.pickToWrite("mem:out", tree = true)
            assertEquals("$i", RecordState.Done(r, 2), recorder(r).run())
            assertEquals("$i", listOf(tree), read()); assertEquals("$i", tree, BookRecorder.borrowed(ctx)); assertEquals("$i", 2, BookRecorder.recorded(ctx).size)
        }
        val target = newFile(); assertTrue(recorder(request(target, RecordSplit.ONE)).run() is RecordState.Done); assertEquals(listOf(target), read()); clean()
    }

    /** Папку библиотеки, запись в которую не закончена, из библиотеки убрали: право остается, и запись дописывается, а после нее или вместе с
     * ней отдается. */
    @Test fun removedFromLibraryStaysWritable() { for (go in listOf(true, false)) {
        docs.delete("out"); val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); var rec: BookRecorder? = null
        onMain { Library.add(ctx, tree) { } }; waitFor("добавлена") { Library.index.folders.any { it.tree == "$tree" } }
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }; isStopped(rec.run(), null, 1)
        assertNull("право было и до записи", BookRecorder.borrowed(ctx))
        onMain { Library.remove(ctx, "$tree") }; docs.restart()   // ждет, пока библиотека управится
        assertTrue("убрана", Library.now(ctx).folders.none { it.tree == "$tree" })
        assertTrue("право отдано", ctx.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
        if (!go) { drop(); assertNull(rights(tree)); continue }
        assertEquals(RecordState.Done(r, 2), recorder(r, mode = RecordMode.RESUME).run()); assertEquals(setOf("01 Вечер.m4a", "02 Утро.m4a"), list(tree, "mem:out/Туман").keys)
        assertEquals("записанное еще открывают", true to false, rights(tree)); assertEquals(2, BookRecorder.recorded(ctx).size); clean()
    } }

    /** Папка осталась в библиотеке, сама или внутри добавленной: право на нее ни конец записи, ни удаление не трогают. */
    @Test fun libraryKeepsItsRight() {
        for (outer in listOf(false, true)) {
            docs.delete("out"); val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); var rec: BookRecorder? = null
            onMain { Library.add(ctx, tree) { } }; waitFor("добавлена") { Library.index.folders.any { it.tree == "$tree" } }
            if (outer) { val all = docs.pick("mem:"); onMain { Library.add(ctx, all) { } }; waitFor("внутри другой") { Library.index.folders.map { it.tree } == listOf("$all") } }
            rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }; isStopped(rec.run(), null, 1); drop(); assertEquals("$outer", true to false, rights(tree))
            docs.pickToWrite("mem:out", tree = true); assertEquals(RecordState.Done(r, 2), recorder(r).run()); BookRecorder.forget(ctx); assertEquals("$outer", true to false, rights(tree))
        }
    }

    /** Новая запись туда же, где незаконченная: пустой файл не удаляется перед самой записью, и права на место остаются за ней. */
    @Test fun newOverUnfinishedInSamePlace() {
        val target = newFile()
        for (again in listOf(false, true)) {
            val r = request(target, RecordSplit.ONE); var rec: BookRecorder? = null
            if (again) assertEquals(RecordState.Done(r, 1), recorder(r).run()) else { rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }; isStopped(rec.run(), null, 0) }
        }
        assertTrue(duration(target) > 3000); assertEquals(true to false, rights(target)); clean()
        val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); var rec: BookRecorder? = null
        rec = recorder(r) { if (it.chapter == "Вечер") rec!!.cancel() }; rec.run()
        docs.pickToWrite("mem:out", tree = true); rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }; isStopped(rec.run(), null, 1)
        assertEquals(RecordState.Done(r, 2), recorder(r).run()); assertEquals(true to false, rights(tree)); assertEquals(2, BookRecorder.recorded(ctx).size); clean()
    }

    @Test fun cancelKeepsReadyChaptersOnly() {
        val tree = newFolder(); var rec: BookRecorder? = null
        val r = request(tree, RecordSplit.CHAPTERS)
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }
        rec.run().let { assertEquals(RecordState.Stopped(r.copy(title = "Туман"), (it as RecordState.Stopped).percent, "Утро", 1, null), it); assertTrue("$it", it.percent in 50..80) }
        // пока не решили, право на папку у нас; удалили - готовая глава остается
        assertTrue(ctx.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }); drop()
        assertEquals("готовая глава", listOf("01 Вечер.m4a"), list(tree, "mem:out/Туман").keys.toList())
        assertTrue(duration(DocumentsContract.buildDocumentUriUsingTree(tree, "mem:out/Туман/01 Вечер.m4a")) > 3000)
        clean()
        // раньше первой главы: и папки нет
        rec = recorder(r) { if (it.chapter == "Вечер") rec!!.cancel() }
        assertEquals(RecordState.Idle, rec.run())
        assertEquals(setOf(".keep", "Туман"), list(tree, "mem:out").keys)
        // время службы вышло: готовое остается, но это сбой
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.expire(RecordError.TIME) }
        isStopped(rec.run(), RecordError.TIME, 1); drop()
        assertEquals(setOf("01 Вечер.m4a"), list(tree, "mem:out/Туман (1)").keys)
        clean()
    }

    @Test fun cancelOneFile() {
        for (old in listOf("", "прежняя запись")) {
            val target = newFile(old); var rec: BookRecorder? = null
            rec = recorder(request(target, RecordSplit.ONE)) { if (it.chapter == "Вечер") rec!!.cancel() }
            assertEquals(RecordState.Idle, rec.run())
            if (old.isEmpty()) assertFalse("пустой файл остался", exists(target))
            else assertEquals("выбранный на замену цел", old, ctx.contentResolver.openInputStream(target)!!.use { it.readBytes().decodeToString() })
            clean()
        }
    }

    @Test fun failures() {
        val target = newFile(); val r = request(target, RecordSplit.ONE)
        BookRecorder.testFree = 1000
        assertEquals(RecordState.Failed(r, RecordError.NO_SPACE, 0), recorder(r).run())
        assertFalse("пустой файл остался", exists(target)); clean()
        // места хватило на первую главу
        val tree = newFolder(); val c = request(tree, RecordSplit.CHAPTERS)
        BookRecorder.testFree = Long.MAX_VALUE
        // собрать первую главу негде: поток цел
        isStopped(recorder(c) { if (it.chapter == "Вечер") BookRecorder.testFree = 1000 }.run(), RecordError.NO_SPACE, 0)
        assertEquals(listOf("job", "log", "stream.aac"), work.list()!!.sorted()); assertEquals(emptySet<String>(), list(tree, "mem:out/Туман").keys)
        // собрали, а на вторую нет
        BookRecorder.testFree = Long.MAX_VALUE; BookRecorder.testCopy = { BookRecorder.testFree = 1000 }; val n = chunks.size
        isStopped(recorder(c, mode = RecordMode.RESUME).run(), RecordError.NO_SPACE, 1)
        assertEquals("первая уже была", n, chunks.size); assertEquals(setOf("01 Вечер.m4a"), list(tree, "mem:out/Туман").keys)
        BookRecorder.testCopy = null; BookRecorder.testFree = null
        assertEquals(RecordState.Done(c, 2), recorder(c, mode = RecordMode.RESUME).run()); assertEquals(setOf("01 Вечер.m4a", "02 Утро.m4a"), list(tree, "mem:out/Туман").keys); clean()
        val again = newFile()
        assertEquals("пака нет", RecordState.Failed(r, RecordError.NO_VOICE, 0), recorder(r, voice = "net_takogo/paka").run())
        assertFalse(exists(again)); clean()
        val lost = newFile(); val gone = request(lost, RecordSplit.ONE).copy(uri = Uri.fromFile(File(ctx.cacheDir, "net.fb2")).toString())
        assertEquals("книги нет", RecordState.Failed(gone, RecordError.OTHER, 0), BookRecorder(ctx, gone, null, voice) {}.run())
        assertFalse(exists(lost)); clean()
        val late = newFile()
        assertEquals("передний план не дали", RecordState.Failed(r, RecordError.OTHER, 0), recorder(r).also { it.expire(RecordError.OTHER) }.run())
        assertFalse(exists(late)); clean()
        docs.delete("out")
        assertEquals("папку удалили", RecordState.Failed(c, RecordError.NO_ACCESS, 0), recorder(c).run()); clean()
    }

    /** Процесс убили посреди копирования: недописанный файл и временное уходят, папка - только пустая. */
    @Test fun cleansAfterDeath() {
        val tree = newFolder()
        docs.write("out/Туман/01 Вечер.m4a", "половина"); docs.write("out/Мост/чужое.txt", "x"); docs.write("out/Мост/01.m4a", "половина")
        fun uri(path: String) = DocumentsContract.buildDocumentUriUsingTree(tree, "mem:out/$path").toString()
        for (name in listOf("Туман/01 Вечер.m4a" to "Туман", "Мост/01.m4a" to "Мост")) {
            work.mkdirs(); File(work, "part.m4a").writeText("половина и дальше")
            ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            File(work, "job").writeText("$tree\n$tree\n${uri(name.first)}\n${uri(name.second)}")
            BookRecorder.cleanStale(ctx); clean()
        }
        assertEquals(setOf(".keep", "Мост"), list(tree, "mem:out").keys); assertEquals(setOf("чужое.txt"), list(tree, "mem:out/Мост").keys)
    }

    private fun text(uri: Uri) = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }

    /** Пустой файл от системного окна тем временем заполнил кто-то другой: отмена и сбой его не трогают. */
    @Test fun filledFileStays() {
        for (fail in listOf(false, true)) {
            val target = newFile(); var rec: BookRecorder? = null
            rec = recorder(request(target, RecordSplit.ONE)) { if (it.chapter == "Вечер") { docs.write("out/Книга.m4a", "чужое"); if (fail) throw IllegalStateException("test") else rec!!.cancel() } }
            val end = rec.run(); assertTrue("$end", if (fail) end is RecordState.Failed else end is RecordState.Idle)
            assertEquals("чужое", text(target)); clean()
        }
    }

    /** То же, но запись дошла до конца: чужое не затирается ни сразу, ни когда продолжают туда же, а выбрали другой файл - готовое
     * уходит в него. */
    @Test fun filledFileIsNotOverwritten() {
        for (hidden in listOf(false, true)) {
            val target = newFile(); val r = request(target, RecordSplit.ONE)
            val end = recorder(r) { if (it.chapter == "Вечер") { if (hidden) docs.card(false) else docs.write("out/Книга.m4a", "чужое") } }.run()
            docs.card(true)
            isStopped(end, RecordError.BUSY, 0)
            assertEquals(if (hidden) "" else "чужое", text(target)); chunks.clear()
            fun kept() = work.list()!!.sorted() == listOf("job", "log", "part.m4a") && BookRecorder.cleanStale(ctx)!!.last.whole
            assertTrue("запись осталась", kept())
            if (hidden) assertEquals("файл снова виден, и он пуст", RecordState.Done(r, 1), recorder(r, mode = RecordMode.RESUME).run())
            else {
                isStopped(recorder(r, mode = RecordMode.RESUME).run(), RecordError.BUSY, 0); assertEquals("чужое", text(target)); assertTrue(kept())
                docs.write("out/Другая.m4a", ""); val other = docs.pickToWrite("mem:out/Другая.m4a", tree = false)
                assertEquals(RecordState.Done(r.copy(target = other), 1), recorder(r.copy(target = other), mode = RecordMode.MOVE).run())
                assertTrue(duration(other) > 3000); assertEquals("чужое", text(target))
            }
            assertEquals("синтезировать нечего", 0, chunks.size); clean()
        }
        val target = newFile(); assertTrue(recorder(request(target, RecordSplit.ONE)).run() is RecordState.Done); assertTrue(duration(target) > 3000); clean()
    }

    /** Выбранный пустым файл заполнили, едва запись началась или переехала в него: он чужой, и ни первая попытка, ни продолжение его не затирают. */
    @Test fun filledAtBeginIsNotOverwritten() {
        for (move in listOf(false, true)) {
            var target = newFile(); var path = "out/Книга.m4a"
            if (move) {
                val r = request(target, RecordSplit.ONE); var rec: BookRecorder? = null
                rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }; isStopped(rec.run(), null, 0)
                path = "out/Другая.m4a"; docs.write(path, ""); target = docs.pickToWrite("mem:$path", tree = false)
            }
            val r = request(target, RecordSplit.ONE); BookRecorder.testBegin = { docs.write(path, "чужое") }
            isStopped(recorder(r, mode = if (move) RecordMode.MOVE else RecordMode.NEW).run(), RecordError.BUSY, 0); BookRecorder.testBegin = null
            assertEquals("$move", "чужое", text(target)); assertTrue(BookRecorder.left(ctx)!!.run { head.blank && last.whole })
            isStopped(recorder(BookRecorder.recalled(ctx)!!.request, mode = RecordMode.RESUME).run(), RecordError.BUSY, 0); assertEquals("$move", "чужое", text(target))
            // а выбрали его же снова - это уже осознанная замена
            assertEquals(RecordState.Done(r, 1), recorder(r, mode = RecordMode.MOVE).run()); assertTrue(duration(target) > 3000); clean()
        }
    }

    /** Продолжают в другом месте: непустой файл там человек выбрал сам, чтобы заменить. */
    @Test fun moveReplacesPickedFile() {
        val first = newFile(); val r = request(first, RecordSplit.ONE); var rec: BookRecorder? = null
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }
        isStopped(rec.run(), null, 0); val n = chunks.size
        docs.write("out/Другая.m4a", "прежняя запись"); val other = docs.pickToWrite("mem:out/Другая.m4a", tree = false)
        assertEquals(RecordState.Done(r.copy(target = other), 1), recorder(r.copy(target = other), mode = RecordMode.MOVE).run())
        assertTrue(duration(other) > 3000); assertTrue("$n ${chunks.size}", chunks.size - n in 1 until n); assertFalse("прежний пустой файл убран", exists(first)); clean()
    }

    /** Выбрали другой файл, пустой или на замену, запись встала снова, раньше дневника, и процесс умер: поднимается она с новым местом, файл
     * цел, и записанное уходит в него. А если пустой тем временем заполнили, чужое не затирается, сколько ни продолжай. */
    @Test fun movedAndStoppedAgain() {
        for (old in listOf("", "прежняя запись")) for (mode in listOf(RecordMode.SAVE, RecordMode.RESUME, RecordMode.MOVE)) {
            val what = "$mode, \"$old\""; val first = newFile(); val other = movedTwice(first, old)
            val s = BookRecorder.recalled(ctx)!!; assertEquals(what, other to null, s.request.target to s.reason)
            assertTrue(what, BookRecorder.keeps(ctx, "$other")); assertFalse(what, BookRecorder.keeps(ctx, "$first"))
            assertEquals(what, old, text(other)); assertFalse("прежний пустой файл убран", exists(first))
            assertEquals(what, RecordState.Done(s.request, 1), recorder(s.request, mode = mode).run())
            assertTrue(what, duration(other) > 2000); clean()
        }
        val other = movedTwice(newFile(), ""); docs.write("out/Другая.m4a", "чужое")
        for (mode in listOf(RecordMode.RESUME, RecordMode.SAVE)) { isStopped(recorder(BookRecorder.recalled(ctx)!!.request, mode = mode).run(), RecordError.BUSY, 0); assertEquals("$mode", "чужое", text(other)) }
        drop(); assertEquals("чужое", text(other)); clean()
    }
    /** Запись в [first] отменена, потом встала при переезде в другой файл с текстом [old]: на диске то же, что после смерти процесса. */
    private fun movedTwice(first: Uri, old: String): Uri {
        val r = request(first, RecordSplit.ONE); var rec: BookRecorder? = null
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }; isStopped(rec.run(), null, 0)
        docs.write("out/Другая.m4a", old); val other = docs.pickToWrite("mem:out/Другая.m4a", tree = false)
        BookRecorder.testFree = 1000; val end = recorder(r.copy(target = other), mode = RecordMode.MOVE).run(); BookRecorder.testFree = null
        isStopped(end, RecordError.NO_SPACE, 0); assertEquals("дневник о прежнем", "$first", BookRecorder.left(ctx)!!.head.target)
        return other
    }

    private fun rights(uri: Uri) = ctx.contentResolver.persistedUriPermissions.filter { it.uri == uri }.map { it.isReadPermission to it.isWritePermission }.singleOrNull()

    /** Вторая запись в ту же папку умерла, пока право читать числилось и за ней, и за прошлой: оно остается у прошлой, и ее главы открываются. */
    @Test fun deathKeepsRightOfReadyOne() {
        val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); assertEquals(RecordState.Done(r, 2), recorder(r).run())
        docs.pickToWrite("mem:out", tree = true); ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        work.mkdirs(); File(work, "job").writeText("$tree\n$tree\n\n\n$tree")
        assertNull(BookRecorder.recalled(ctx)); assertFalse(work.exists())
        assertEquals("читать - прошлой, писать некому", true to false, rights(tree)); assertEquals(2, BookRecorder.recorded(ctx).size)
        docs.pickToWrite("mem:out", tree = true); assertEquals(RecordState.Done(r, 2), recorder(r).run()); assertEquals(true to false, rights(tree)); clean()
    }

    /** Умерла, когда все уже на месте, а свое не убрано: удалить - готовый файл и право на него целы, продолжить - итог без синтеза, а не "в файле чужое". */
    @Test fun deathAfterLastFile() {
        for (told in listOf(true, false)) for (go in listOf(false, true)) {
            val target = newFile(); val r = request(target, RecordSplit.ONE); var log: RecordLog? = null
            BookRecorder.testCopy = { log = BookRecorder.left(ctx) }; assertEquals(RecordState.Done(r, 1), recorder(r).run()); BookRecorder.testCopy = null
            val done = File(ctx.noBackupFilesDir, "recorded"); val length = duration(target); val what = "$told $go"
            if (!told) done.delete()   // раньше, чем запомнили готовое
            ctx.grantBack(target); work.mkdirs(); File(work, "job").writeText("$target\n$target\n\n\n$target")
            RecordLog.start(work, log!!.head, listOf(log!!.last.copy(frames = 0, whole = false, part = 1, files = 1)))
            val s = BookRecorder.recalled(ctx)!!; chunks.clear()
            if (go) assertEquals(what, RecordState.Done(s.request, 1), recorder(s.request, mode = RecordMode.RESUME).run()) else drop()
            assertEquals(what, 0, chunks.size); assertEquals(what, if (told || go) true to false else null, rights(target))
            if (told || go) { assertEquals(what, listOf(target), BookRecorder.recorded(ctx)); assertEquals(what, length, duration(target)) }
            clean()
        }
    }
    /** Право писать в готовый файл снова наше, как до конца записи; файл прежний. */
    private fun android.content.Context.grantBack(target: Uri) { docs.pickToWrite("mem:out/Книга.m4a", tree = false); contentResolver.takePersistableUriPermission(target, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }

    /** Записанное сохраняют как есть: без синтеза и без самой книги. */
    @Test fun savesAsIs() {
        val target = newFile(); val r = request(target, RecordSplit.ONE).copy(uri = Uri.fromFile(File(ctx.cacheDir, "net.fb2")).toString()); var rec: BookRecorder? = null
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }
        isStopped(rec.run(), null, 0); val all = ms(chunks.sumOf { it.pcm.size.toLong() }); chunks.clear()
        assertEquals(RecordState.Done(r, 1), BookRecorder(ctx, r, null, null, RecordMode.SAVE) {}.run())
        assertEquals(0, chunks.size); duration(target).let { assertTrue("$it из $all", it in all / 2..all + 150) }; clean()
    }

    /** Название, автор, обложка и лицензия в самом файле; по главам - номер, а альбом - книга. Файл цел и для декодера. Главы
     * сверяет ffprobe на компьютере: -e keep 1 оставляет файл в cache/test-tags.m4a. */
    @Test fun tagsInFile() {
        val png = java.io.ByteArrayOutputStream().also { Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray(); val d = two.copy(cover = png)
        fun tags(uri: Uri, vararg keys: Int) = MediaMetadataRetriever().run { try { setDataSource(ctx, uri); keys.map(::extractMetadata) to embeddedPicture?.let { BookImages.isJpeg(it) to BookImages.size(it) } } finally { release() } }
        val name = MediaMetadataRetriever.METADATA_KEY_TITLE; val author = MediaMetadataRetriever.METADATA_KEY_ARTIST; val album = MediaMetadataRetriever.METADATA_KEY_ALBUM; val track = MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER
        val pic = true to (300 to 400)
        val target = newFile(); val r = request(target, RecordSplit.ONE, d); assertEquals(RecordState.Done(r, 1), recorder(r, d).run())
        assertEquals(listOf("Туман", "Петров", "Туман") to pic, tags(target, name, author, album)); checkSeam(target, chunks.toList(), "с метками")
        if (InstrumentationRegistry.getArguments().getString("keep") != null) ctx.contentResolver.openInputStream(target)!!.use { i -> File(ctx.cacheDir, "test-tags.m4a").outputStream().use { i.copyTo(it) } }
        val tree = newFolder(); val c = request(tree, RecordSplit.CHAPTERS, d); assertEquals(RecordState.Done(c, 2), recorder(c, d).run())
        assertEquals(listOf("Утро", "Петров", "Туман", "2/2") to pic, tags(DocumentsContract.buildDocumentUriUsingTree(tree, "mem:out/Туман/02 Утро.m4a"), name, author, album, track)); clean()
    }

    /** После смерти процесса под прежним uri может лежать другой файл: удаляется только пустой и начало нашего. Совпал целиком - запись готова. */
    @Test fun otherFileStaysAfterDeath() {
        for ((there, part, stays) in listOf(Triple("чужое", null, true), Triple("чужое", "наше", true), Triple("наше и чужое", "наше", true), Triple("на", "наше", false), Triple("наше", "наше", true),
            Triple("", "наше", false), Triple("", null, false))) {
            val target = newFile(there)
            work.mkdirs(); part?.let { File(work, "part.m4a").writeText(it) }
            for (flag in listOf(Intent.FLAG_GRANT_WRITE_URI_PERMISSION, Intent.FLAG_GRANT_READ_URI_PERMISSION)) ctx.contentResolver.takePersistableUriPermission(target, flag)
            File(work, "job").writeText("$target\n$target\n$target\n")
            BookRecorder.cleanStale(ctx); clean()
            assertEquals("$there, $part", stays, exists(target)); if (stays) assertEquals(there, text(target))
        }
    }

    /** Звук файла. */
    private fun pcm(uri: Uri): ShortArray = decode(uri).second
    /** Звук файла, или, перемотав, последних [lastS] секунд, и с какого он сэмпла. */
    private fun decode(uri: Uri, lastS: Int? = null): Pair<Int, ShortArray> = ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
        val x = MediaExtractor(); x.setDataSource(fd.fileDescriptor); x.selectTrack(0)
        if (lastS != null) x.seekTo(x.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) - lastS * 1_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val from = (x.sampleTime * sr / 1_000_000).toInt()
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC); val out = java.io.ByteArrayOutputStream(); val info = MediaCodec.BufferInfo()
        try {
            c.configure(x.getTrackFormat(0), null, null, 0); c.start()
            var fed = false
            while (true) {
                if (!fed) c.dequeueInputBuffer(1000).let { i -> if (i >= 0) { val n = x.readSampleData(c.getInputBuffer(i)!!, 0); fed = n < 0
                    c.queueInputBuffer(i, 0, maxOf(n, 0), maxOf(x.sampleTime, 0), if (fed) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0); x.advance() } }
                val i = c.dequeueOutputBuffer(info, 1000); if (i < 0) continue
                out.write(ByteArray(info.size).also { c.getOutputBuffer(i)!!.get(it) }); c.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally { c.release(); x.release() }
        from to ShortArray(out.size() / 2).also { java.nio.ByteBuffer.wrap(out.toByteArray()).order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().get(it) }
    }

    /** Перемотали за десять секунд до конца: до самого конца звучит то же, что в файле [target], прочитанном подряд, и последним - абзац
     * [last]. Первым кадрам после перемотки не хватает соседей, а у кодека своя задержка: на них допуск. */
    private fun checkTail(target: Uri, last: Para, what: String) {
        val all = pcm(target); val (from, tail) = decode(target, 10)
        assertTrue("$what: перемотали на ${from / sr} с из ${all.size / sr}", from > sr && all.size - from in 9 * sr..11 * sr)
        fun loud(a: ShortArray, i: Int) = Math.sqrt((i until i + WIN).sumOf { a[it].toDouble() * a[it] } / WIN)
        fun like(i: Int, k: Int): Double { var xy = 0.0; for (n in 0 until WIN) xy += all[i + n].toDouble() * tail[k + n]; return xy / WIN / (loud(all, i) * loud(tail, k) + 1) }
        val places = 4 * WIN..tail.size - WIN step WIN / 2; val top = places.maxBy { loud(tail, it) }
        val lag = (-4096..4096).filter { from + top + it + WIN <= all.size }.maxBy { like(from + top + it, top) }
        val worst = places.filter { from + it + lag + WIN <= all.size }.filter { maxOf(loud(all, from + it + lag), loud(tail, it)) > 100 }.map { like(from + it + lag, it) to it }.minBy { it.first }
        val end = all.size - from - lag - tail.size
        out("ХВОСТ $what: ${tail.size * 1000L / sr} мс, сдвиг $lag, похоже не хуже ${worst.first} (${worst.second * 1000L / sr} мс), подряд длиннее на $end")
        assertTrue("$what: в хвосте другое, $worst", worst.first > 0.9); assertTrue("$what: конец, $end", end in -4096..4096)
        val said = chunks.filter { it.para == last.start }; assertTrue("$what: ${last.text}", said.any { it.speech })
        shifts(tail.copyOfRange(tail.size - said.sumOf { it.pcm.size } - 6144, tail.size), said, "$what, последняя фраза")
    }

    /** Готовый файл в чужом плеере: перемотка к концу доигрывает книгу до последней фразы. И когда запись продолжена за несколько секунд до
     * конца, так что стык тоже в хвосте. */
    @Test fun endSoundsAfterSeek() {
        val d = doc("Туман", "Вечер" to listOf("Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман.", "Хозяйка зажгла лампу на кухне, поставила чайник, села у окна и долго смотрела, как по дороге к мосту едут одна за другой тяжелые машины."),
            "Утро" to listOf("Утром туман ушел. Письмо пришло 15 мая. Сосед прошел мимо с ведром. Собака забилась под крыльцо.", "Фонарь погас."))
        val last = d.chapters[1].paras.last(); val seam = d.chapters[1].paras[1].let { it.start + it.text.indexOf("Собака") }
        val target = newFile(); val r = request(target, RecordSplit.ONE, d)
        assertEquals(RecordState.Done(r, 1), recorder(r, d).run()); checkTail(target, last, "без обрыва"); clean()
        val again = newFile(); val r2 = request(again, RecordSplit.ONE, d); var rec: BookRecorder? = null; chunks.clear()
        BookRecorder.testPcm = { chunks += it; if (it.speech && it.sourceStart >= seam) rec!!.cancel() }
        rec = recorder(r2, d); isStopped(rec.run(), null, 0); BookRecorder.testPcm = { chunks += it }
        assertTrue("оборвано в начале хвоста: ${BookRecorder.left(ctx)!!.last}", BookRecorder.left(ctx)!!.last.place in d.chapters[1].start..seam); chunks.clear()
        assertEquals(RecordState.Done(r2, 1), recorder(r2, d, mode = RecordMode.RESUME).run()); checkTail(again, last, "после обрыва"); clean()
    }

    /** На сколько сэмплов в записи [got] позже своего места каждый кусок речи из [want]: по самым громким 2048 сэмплам куска. Нет его
     * там (пропущен, другой, повторен прежний) - сбой. */
    private fun shifts(got: ShortArray, want: List<Chunk>, what: String): List<Int> {
        var from = 0; val out = ArrayList<Int>()
        for (c in want) {
            if (c.speech && c.pcm.size >= WIN) {
                val a = (0..c.pcm.size - WIN step WIN / 2).maxBy { s -> (s until s + WIN).sumOf { c.pcm[it].toDouble() * c.pcm[it] } }
                val e = Math.sqrt((a until a + WIN).sumOf { c.pcm[it].toDouble() * c.pcm[it] })
                val (lag, k) = (0..8192).filter { from + a + it + WIN <= got.size }.map { lag ->
                    var xy = 0.0; var yy = 1.0
                    for (i in 0 until WIN) { val y = got[from + a + lag + i].toDouble(); xy += y * c.pcm[a + i]; yy += y * y }
                    lag to xy / e / Math.sqrt(yy)
                }.maxByOrNull { it.second } ?: throw AssertionError("$what: запись кончилась раньше места ${c.sourceStart}")
                assertTrue("$what: на месте ${c.sourceStart} не то, $lag $k", k > 0.9)
                out += lag
            }
            from += c.pcm.size
        }
        return out
    }

    /** Запись оборвана и продолжена, вся речь [want] в ней по разу и по порядку. */
    private fun checkSeam(target: Uri, want: List<Chunk>, what: String) {
        val got = pcm(target); val s = shifts(got, want, what); val rest = got.size - want.sumOf { it.pcm.size }
        // сдвиг стыка и самое громкое в паузе вокруг него
        val i = (1 until s.size).firstOrNull { Math.abs(s[it] - s[it - 1]) > 2 }
        var peak = 0; val speech = want.filter { it.speech && it.pcm.size >= WIN }
        if (i != null) {
            fun start(c: Chunk) = want.takeWhile { it !== c }.sumOf { it.pcm.size }
            val a = start(speech[i - 1]) + speech[i - 1].pcm.let { it.size - Pcm.silentEdges(it).second } + s[i - 1]; val b = start(speech[i]) + Pcm.silentEdges(speech[i].pcm).first + s[i]
            for (k in a + 64 until b - 64) peak = maxOf(peak, Math.abs(got[k].toInt()))
        }
        out("СТЫК $what: сдвиги ${s.distinct()}, на стыке ${if (i == null) 0 else s[i] - s[i - 1]} сэмплов, пик в паузе $peak, лишнего в конце ${rest - s.last()}")
        assertTrue("$what: $s", s[0] in 1024..3000 && s.zipWithNext().count { (a, b) -> Math.abs(a - b) > 2 } <= 1 && s.all { it - s[0] in -2..4096 })
        assertTrue("$what: щелчок $peak", peak < 1000); assertTrue("$what: хвост $rest", rest - s.last() in 0..6144)
    }

    private val long = doc("Туман", "Вечер" to listOf("Поздним вечером старый смотритель[1] запер ворота. Над рекой поднимался туман.", "— Кто там? — спросил он, и никто не ответил. Собака забилась под крыльцо!"),
        "Утро" to listOf("Утром туман ушел. Письмо пришло 15 мая.", "Хозяйка зажгла лампу на кухне, поставила чайник, села у окна и долго смотрела, как по дороге к мосту едут одна за другой тяжелые машины. Сосед прошел мимо с ведром."))

    /** Все, что осталось бы на диске, умри процесс сейчас: файлы записи и начатый файл человека. */
    private inner class Disk(private val target: Uri, private val path: String) {
        private val files = work.listFiles()!!.associate { it.name to it.readBytes() }.toMutableMap()
        var there: ByteArray? = try { ctx.contentResolver.openInputStream(target)!!.use { it.readBytes() } } catch (e: java.io.FileNotFoundException) { null } catch (e: IllegalArgumentException) { null }
        fun change(name: String, f: (ByteArray) -> ByteArray) { files[name] = f(files[name]!!) }
        fun file(name: String) = files[name]!!
        fun back(tree: Uri? = null) {
            work.deleteRecursively(); work.mkdirs(); for ((n, b) in files) File(work, n).writeBytes(b)
            there?.let { b -> docs.write(path, ""); if (tree == null) docs.pickToWrite("mem:$path", tree = false); ctx.contentResolver.openOutputStream(target, "wt")!!.use { it.write(b) } }
            for (flag in listOf(Intent.FLAG_GRANT_WRITE_URI_PERMISSION, Intent.FLAG_GRANT_READ_URI_PERMISSION)) ctx.contentResolver.takePersistableUriPermission(tree ?: target, flag)
        }
    }

    /** Процесс убит в разных местах записи одним файлом: продолженная та же, что без обрыва. */
    @Test fun resumesAfterDeath() {
        val target = newFile(); val r = request(target, RecordSplit.ONE, long)
        assertEquals(RecordState.Done(r, 1), recorder(r, long).run()); clean()
        val whole = chunks.toList(); checkSeam(target, whole, "без обрыва")
        fun ends(b: ByteArray): List<Int> { val f = File(ctx.cacheDir, "test.aac").apply { writeBytes(b) }; var at = 0; return listOf(0) + ArrayList<Int>().also { l -> AdtsFile.read(f, sr) { _, n -> at += n; l += at; true } }.also { f.delete() } }
        fun marked(d: Disk) = String(d.file("log")).trimEnd().lines().last().split('\t').let { it[0].toInt() to it[1].toInt() }
        /** Умереть на куске речи [n] (или, без него, посреди копирования), испортить диск [harm] и продолжить. */
        fun die(what: String, n: Int?, change: (RecordRequest) -> RecordRequest = { it }, harm: (Disk) -> Unit = {}): RecordState {
            drop(); newFile(); chunks.clear(); var disk: Disk? = null; var rec: BookRecorder? = null
            fun now() { if (disk == null) { disk = Disk(target, "out/Книга.m4a"); rec!!.cancel() } }
            BookRecorder.testPcm = { c -> if (n != null && c.speech && chunks.count { it.speech } == n) now(); chunks += c }
            if (n == null) BookRecorder.testCopy = { now() }
            rec = recorder(r, long); rec.run(); BookRecorder.testCopy = null; BookRecorder.testPcm = { chunks += it }
            val first = chunks.toList(); harm(disk!!); disk!!.back(); chunks.clear()
            val left = BookRecorder.left(ctx)!!; val place = if (left.last.whole) left.last.place else left.at(ends(File(work, "stream.aac").readBytes()).size - 1L)!!.place
            assertEquals(r, left.head.request().copy(title = ""))
            val end = recorder(change(r), long, left.head.voice, mode = RecordMode.RESUME).run()
            if (end is RecordState.Done && change(r) == r) {
                val all = first.takeWhile { !(it.speech && it.sourceStart >= place) } + chunks
                assertEquals("$what: куски", whole.map { it.sourceStart to it.speech }, all.map { it.sourceStart to it.speech })
                for ((i, c) in whole.withIndex()) if (!c.pcm.contentEquals(all[i].pcm)) out("$what: кусок $i после продолжения другой: ${c.pcm.size} и ${all[i].pcm.size}")
                checkSeam(target, all, "$what, место $place"); clean()
            }
            return end
        }
        val done = RecordState.Done(r, 1)
        for (n in listOf(2, 4, 7)) assertEquals(done, die("звук дальше дневника, кусок $n", n))
        assertEquals(done, die("посреди кадра", 5) { d -> val e = ends(d.file("stream.aac")); val k = marked(d).second; d.change("stream.aac") { it.copyOf((e[k] + e[k + 1]) / 2) } })
        assertEquals(done, die("строка дневника не дописана", 6) { d -> d.change("log") { it + "999\t12".toByteArray() } })
        assertEquals(done, die("звука меньше, чем в дневнике", 6) { d -> val e = ends(d.file("stream.aac")); val k = marked(d).second; d.change("stream.aac") { it.copyOf(e[k - 1] + 3) } })
        assertEquals(done, die("до первого предложения", 0))
        assertEquals(done, die("посреди копирования", null) { d -> d.there = d.file("part.m4a").let { it.copyOf(it.size / 2) } }); assertEquals("синтеза не было", 0, chunks.size)
        assertEquals(done, die("сразу после копирования", null) { d -> d.there = d.file("part.m4a") }); assertEquals(0, chunks.size)
        // пустой файл тем временем заполнили
        isStopped(die("чужое", 3) { d -> d.there = "чужое".toByteArray() }, RecordError.BUSY, 0)
        assertEquals("чужое", text(target)); assertNotNull(BookRecorder.left(ctx)); assertEquals(0, chunks.size)
        // книга уже другая: дописывать нельзя, а записанное цело
        isStopped(die("другой темп", 6, { it.copy(tempo = 2f) }), RecordError.CHANGED, 0)
        assertEquals(0, chunks.size); assertTrue(BookRecorder.left(ctx)!!.worth); drop(); clean()
    }

    /** По главам: готовые не пишутся снова, недописанная продолжается в той же папке, скопированная второй раз не появляется. */
    @Test fun resumesChapters() {
        val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); val dir = "mem:out/Туман"
        fun doc(name: String) = DocumentsContract.buildDocumentUriUsingTree(tree, "$dir/$name")
        fun bytes(name: String) = ctx.contentResolver.openInputStream(doc(name))!!.use { it.readBytes() }
        for (what in listOf("посреди главы", "посреди копирования", "сразу после копирования")) {
            drop(); docs.delete("out"); newFolder(); chunks.clear(); states.clear(); var disk: Disk? = null; var rec: BookRecorder? = null
            fun now() { if (disk == null && states.last().chapter == "Утро") { disk = Disk(doc("02 Утро.m4a"), "out/Туман/02 Утро.m4a"); rec!!.cancel() } }
            if (what == "посреди главы") BookRecorder.testPcm = { c -> if (c.speech && c.sourceStart > two.chapters[1].start + 10) now(); chunks += c } else BookRecorder.testCopy = { now() }
            rec = recorder(r); isStopped(rec.run(), null, 1); BookRecorder.testCopy = null; BookRecorder.testPcm = { chunks += it }
            val ready = bytes("01 Вечер.m4a"); val n = chunks.size
            if (what != "посреди главы") disk!!.there = disk!!.file("part.m4a").let { if (what == "посреди копирования") it.copyOf(it.size / 3) else it }
            disk!!.back(tree); chunks.clear(); assertEquals(1, BookRecorder.left(ctx)!!.last.files)
            assertEquals(what, RecordState.Done(r, 2), recorder(r, mode = RecordMode.RESUME).run())
            assertEquals(what, setOf("01 Вечер.m4a", "02 Утро.m4a"), list(tree, dir).keys); assertEquals(setOf(".keep", "Туман"), list(tree, "mem:out").keys)
            assertArrayEquals(ready, bytes("01 Вечер.m4a")); assertTrue(duration(doc("02 Утро.m4a")) > 2000)
            if (what == "посреди главы") assertTrue("$n ${chunks.size}", chunks.size in 1 until n) else assertEquals(0, chunks.size)
            clean()
        }
    }

    /** По главам, оборвано дважды в одной и той же главе: она одна, целая и той же длины, готовая не тронута. */
    @Test fun resumesChapterTwice() {
        val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS, long); val dir = "mem:out/Туман"
        fun length(name: String) = duration(DocumentsContract.buildDocumentUriUsingTree(tree, "$dir/$name"))
        assertEquals(RecordState.Done(r, 2), recorder(r, long).run()); val want = length("02 Утро.m4a"); val one = length("01 Вечер.m4a"); clean()
        docs.delete("out/Туман"); var rec: BookRecorder? = null; val from = long.chapters[1]
        for ((i, at) in listOf(from.start + 10, from.paras.last().start).withIndex()) {
            BookRecorder.testPcm = { c -> if (c.speech && c.sourceStart > at) rec!!.cancel() }
            rec = recorder(r, long, mode = if (i == 0) RecordMode.NEW else RecordMode.RESUME); isStopped(rec.run(), null, 1)
        }
        BookRecorder.testPcm = { chunks += it }; chunks.clear()
        assertEquals(RecordState.Done(r, 2), recorder(r, long, mode = RecordMode.RESUME).run())
        assertEquals(setOf("01 Вечер.m4a", "02 Утро.m4a"), list(tree, dir).keys); assertEquals(setOf(".keep", "Туман"), list(tree, "mem:out").keys)
        assertTrue("дописан только остаток", chunks.none { it.sourceStart in 0 until from.paras.last().start })
        assertEquals(one, length("01 Вечер.m4a")); length("02 Утро.m4a").let { assertTrue("$it мс вместо $want", it - want in -100L..400L) }
        clean()
    }

    /** Настоящий kill -9, двумя запусками: -e kill die, потом -e kill go. */
    @Test fun realDeath() {
        val phase = InstrumentationRegistry.getArguments().getString("kill"); assumeTrue(phase != null)
        val target = newFile(); val r = request(target, RecordSplit.ONE, long)
        if (phase == "die") {
            BookRecorder.testPcm = { c -> if (c.speech) { chunks += c; if (chunks.size == 1) kotlin.concurrent.thread { Thread.sleep((500..6000).random().toLong()); android.os.Process.killProcess(android.os.Process.myPid()) } } }
            recorder(r, long).run(); fail("не умер")
        }
        val left = BookRecorder.left(ctx)!!; out("после смерти: ${left.last}, кадров ${AdtsFile(File(work, "stream.aac"), left.head.rate).use { it.frames }}")
        assertEquals(RecordState.Done(r, 1), recorder(r, long, left.head.voice, mode = RecordMode.RESUME).run()); chunks.clear()
        docs.write("out/Другая.m4a", ""); val other = docs.pickToWrite("mem:out/Другая.m4a", tree = false)
        assertTrue(recorder(r.copy(target = other), long).run() is RecordState.Done)
        checkSeam(target, chunks, "kill -9, место ${left.last.place}"); clean()
    }

    /** Копирование сорвалось, прежнее уже затерто: огрызок удаляется вместе с записью. */
    @Test fun tornCopyIsDeleted() {
        val target = newFile("прежняя запись"); BookRecorder.testCopy = { throw java.io.IOException("test") }
        isStopped(recorder(request(target, RecordSplit.ONE)).run(), RecordError.OTHER, 0); drop(); assertFalse(exists(target)); clean()
    }

    /** Предложение не вышло и со второго раза: запись идет дальше, а в итоге о нем сказано. Все подряд - сбой. */
    @Test fun skippedSentencesAreCounted() {
        val calls = java.util.concurrent.atomic.AtomicInteger(); val target = newFile(); val r = request(target, RecordSplit.ONE)
        try {
            SynthJob.beforePrepare = { if (calls.incrementAndGet() in 2..3) throw IllegalStateException("test") }   // 1 - заголовок
            assertEquals(RecordState.Done(r, 1, skipped = 1), recorder(r).run()); clean()
            assertTrue(SileroTtsService.journal().last { "запись:" in it }.contains("не прочитано предложений 1"))
            val p = two.chapters[0].paras[1]; val next = p.start + p.text.indexOf("Над"); val at = chunks.filter { it.speech }.map { it.sourceStart }
            assertTrue("$at", at.none { it in p.start until next } && next in at)
            SynthJob.beforePrepare = { throw IllegalStateException("test") }
            assertEquals(RecordState.Failed(r, RecordError.OTHER, 0), recorder(request(newFile(), RecordSplit.ONE)).run()); clean()
        } finally { SynthJob.beforePrepare = null }
    }

    private val gaps = doc("Туман", "Вечер" to listOf("Поздним вечером смотритель запер ворота. Собака забилась под крыльцо. Над рекой поднимался туман."),
        "Утро" to listOf("Утром туман ушел. Почтальон пришел к обеду. Хозяйка зажгла лампу на кухне. Сосед прошел мимо с ведром. Письмо лежало на столе."))
    /** Предложение книги [gaps] со словами [words]. */
    private fun gap(words: String) = gaps.chapters.flatMap { it.paras }.first { words in it.text }.let { p -> val i = p.text.indexOf(words); val end = p.text.indexOf('.', i) + 1
        p.start + i..p.start + (if (end < p.text.length) end else end - 1) }

    /** Два сбоя в разных главах, между ними запись оборвали и продолжили: в дневнике ровно два места. Звука оказалось меньше, и второй сбой
     * повторился: снова два, а не три. */
    @Test fun lostPlacesSurviveResume() {
        val target = newFile(); val r = request(target, RecordSplit.ONE, gaps); val one = gap("Собака забилась"); val two = gap("Почтальон пришел")
        val seen = CopyOnWriteArrayList<Pair<Int, List<IntRange>>>(); fun left() = BookRecorder.left(ctx)!!.last.run { skipped to lost }
        /** Писать, пока не станет [stop], и сразу встать. */
        fun until(mode: RecordMode, stop: () -> Boolean) {
            var rec: BookRecorder? = null
            BookRecorder.testPcm = { if (stop()) rec!!.cancel() }
            rec = recorder(r, gaps, mode = mode); isStopped(rec.run(), null, 0); BookRecorder.testPcm = null; seen += left()
        }
        try {
            SynthJob.toModel = { t -> t.lowercase().replace("+", "").let { if ("собака" in it || "почтальон" in it) throw IllegalStateException("test") } }
            until(RecordMode.NEW) { left().first == 1 }
            until(RecordMode.RESUME) { left().first == 2 }
            assertEquals(listOf(1 to listOf(one), 2 to listOf(one, two)), seen.toList())
            // последние кадры до диска не дошли: место раньше второго сбоя
            val log = BookRecorder.left(ctx)!!; val before = (log.last.frames downTo 0).first { log.at(it)!!.lost.size == 1 }
            AdtsFile(File(work, "stream.aac"), log.head.rate).use { it.cut(before) }
            assertEquals(RecordState.Done(r, 1, skipped = 2), recorder(r, gaps, mode = RecordMode.RESUME).run())
            // список переживает и смерть процесса
            BookRecorder.cleanStale(ctx); BookRecorder.missed(ctx)!!.let { assertEquals(2 to listOf(one, two), it.last.run { skipped to lost }); assertEquals("test:book", it.head.uri) }; clean()
        } finally { SynthJob.toModel = null }
    }

    /** Главу из списка записали заново: ее мест в нем больше нет, остальные ждут. Отмена, сбой и начало новой записи список не трогают, а
     * сохраненное как есть убирает только места до обрыва. */
    @Test fun lostPlacesOutliveNextRecording() {
        val one = gap("Собака забилась"); val two = gap("Почтальон пришел"); val three = gap("Письмо лежало")
        fun part(i: IntRange) = request(newFile(), RecordSplit.ONE, gaps).copy(chapters = i)
        fun list() = BookRecorder.missed(ctx)?.last?.run { skipped to lost }
        fun fail(vararg words: String) { SynthJob.toModel = { t -> t.lowercase().replace("+", "").let { s -> if (words.any { it in s }) throw IllegalStateException("test") } } }
        val all = 3 to listOf(one, two, three)
        try {
            fail("собака", "почтальон", "письмо"); part(0..1).let { assertEquals(RecordState.Done(it, 1, skipped = 3), recorder(it, gaps).run()) }; assertEquals(all, list()); clean()
            fail(); var rec: BookRecorder? = null
            rec = recorder(part(0..0), gaps) { rec!!.cancel() }; assertEquals(RecordState.Idle, rec.run()); assertEquals("отмена", all, list()); clean()
            BookRecorder.testFree = 0; recorder(part(0..0), gaps).run().let { assertTrue("$it", it is RecordState.Failed) }; BookRecorder.testFree = null; assertEquals("сбой", all, list()); clean()
            val r = part(1..1); BookRecorder.testPcm = { if (it.speech && it.sourceStart >= three.first) rec!!.cancel() }
            rec = recorder(r, gaps); isStopped(rec.run(), null, 0); BookRecorder.testPcm = null; assertEquals("ждет решения", all, list())
            assertTrue(BookRecorder.left(ctx)!!.last.place in two.last..three.first)
            assertEquals(RecordState.Done(r, 1), recorder(r, gaps, mode = RecordMode.SAVE).run()); assertEquals("как есть", 2 to listOf(one, three), list()); clean()
            part(0..0).let { assertEquals("итог только о ней", RecordState.Done(it, 1), recorder(it, gaps).run()) }; assertEquals(1 to listOf(three), list()); clean()
            // другую книгу начали и бросили - список прежний, записали - он ее
            fun other() = r.copy(uri = r.uri + "2", target = newFile(), chapters = 0..0)   // пустой файл отмененной записи удаляется
            rec = recorder(other(), gaps) { rec!!.cancel() }; assertEquals(RecordState.Idle, rec.run()); assertEquals("другую отменили", 1 to listOf(three), list()); clean()
            BookRecorder.testFree = 0; assertTrue(recorder(other(), gaps).run() is RecordState.Failed); BookRecorder.testFree = null; assertEquals("другой нет места", 1 to listOf(three), list()); clean()
            other().let { assertEquals(RecordState.Done(it, 1), recorder(it, gaps).run()) }; assertNull("другая готова", BookRecorder.missed(ctx)); clean()
            fail("письмо"); part(1..1).let { recorder(it, gaps).run() }; assertEquals(1 to listOf(three), list()); fail(); clean()
            part(1..1).let { recorder(it, gaps).run() }; assertNull(BookRecorder.missed(ctx)); clean()
        } finally { SynthJob.toModel = null }
    }

    /** Заглянуть в папку нельзя - не удаляем: в ней может быть чужое. */
    @Test fun unknownFolderStays() {
        docs.write("blind/Мост/чужое.txt", "x")
        val blind = docs.pickToWrite("mem:blind", tree = true, read = false)
        ctx.contentResolver.takePersistableUriPermission(blind, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        work.mkdirs(); File(work, "job").writeText("$blind\n\n\n${DocumentsContract.buildDocumentUriUsingTree(blind, "mem:blind/Мост")}")
        BookRecorder.cleanStale(ctx); clean()
        docs.pickToWrite("mem:blind", tree = true); assertEquals(setOf("чужое.txt"), list(blind, "mem:blind/Мост").keys)
        // облако отдало еще не весь список
        docs.loading(true)
        ctx.contentResolver.takePersistableUriPermission(blind, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        work.mkdirs(); File(work, "job").writeText("$blind\n\n\n${DocumentsContract.buildDocumentUriUsingTree(blind, "mem:blind/Мост")}")
        BookRecorder.cleanStale(ctx); docs.loading(false); clean()
        assertEquals(setOf("чужое.txt"), list(blind, "mem:blind/Мост").keys)
    }

    /** Право читать папку на время записи: в библиотеку она из-за него не попадает, а взятое не нами остается. */
    @Test fun readRightIsBorrowed() {
        val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS)
        fun right() = ctx.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
        fun library() = Library.index.folders.filter { it.tree == "$tree" }.map { it.id }
        var looked = false
        // индекса у того, кто библиотеку не открывал, нет: папки собираются из прав
        assertTrue(recorder(r) { if (it.chapter == "Вечер" && !looked) {
            looked = true; assertTrue("право взято", right())
            docs.loseIndex(); onMain { Library.load(ctx) }; waitFor("с диска") { Library.loaded }; assertEquals(emptyList<String>(), library())
        } }.run() is RecordState.Done)
        assertTrue(looked); clean()
        // папку добавили в библиотеку посреди записи
        var added = false
        assertTrue(recorder(r) { if (it.chapter == "Вечер" && !added) { added = true; onMain { Library.add(ctx, tree) { } }; waitFor("добавлена") { library() == listOf("mem:out") } } }.run() is RecordState.Done)
        assertTrue("право библиотеки отдано", right()); assertNull("право уже не наше", BookRecorder.borrowed(ctx)); assertEquals(2, BookRecorder.recorded(ctx).size)
        // право было до записи: это папка библиотеки, она остается ею и без индекса
        looked = false
        assertTrue(recorder(r) { if (it.chapter == "Вечер" && !looked) {
            looked = true; docs.loseIndex(); onMain { Library.load(ctx) }; waitFor("с диска") { Library.loaded }; assertEquals(listOf("mem:out"), library())
        } }.run() is RecordState.Done)
        assertTrue(looked); assertTrue(right())
    }

    /** Папку, право на которую взяла запись, добавили в библиотеку, когда та стоит незаконченная, и индекс потеряли: папка в библиотеке остается, а
     * право на нее не уходит ни с удалением записи, ни с ее концом. */
    @Test fun addedToLibraryWhileUnfinished() { for (go in listOf(false, true)) {
        docs.delete("out"); val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); var rec: BookRecorder? = null
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }; isStopped(rec.run(), null, 1); assertEquals(tree, BookRecorder.borrowed(ctx))
        var added = false; onMain { Library.add(ctx, tree) { added = true } }; waitFor("добавлена") { onMain { added } }; assertNull(BookRecorder.borrowed(ctx))
        docs.loseIndex(); assertTrue("папка пропала из библиотеки", Library.now(ctx).folders.any { it.tree == "$tree" })
        if (go) assertEquals(RecordState.Done(r, 2), recorder(r, mode = RecordMode.RESUME).run()) else drop()
        BookRecorder.forget(ctx); assertEquals("$go", true to false, rights(tree)); assertNull(BookRecorder.borrowed(ctx))
        docs.finish(); docs.start()   // без обхода: в собранном из прав индексе и настоящие папки телефона
    } }

    /** Папку убрали из библиотеки, когда запись в ней уже готова: записанное открывается, пока не запишут другое. Записи там нет - право уходит сразу. */
    @Test fun removedFromLibraryAfterDone() { for (last in listOf(true, false)) {
        docs.delete("out"); val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); var done = false
        onMain { Library.add(ctx, tree) { done = true } }; waitFor("добавлена") { onMain { done } }
        assertEquals(RecordState.Done(r, 2), recorder(r).run()); assertNull(BookRecorder.borrowed(ctx)); if (!last) BookRecorder.forget(ctx)
        assertEquals("папка библиотеки", true to false, rights(tree)); onMain { Library.remove(ctx, "$tree") }; docs.restart()
        assertEquals(if (last) true to false else null, rights(tree)); assertEquals(if (last) 2 else 0, BookRecorder.recorded(ctx).size); clean()
    } }

    /** Общую папку с местами выключили, а последняя запись лежит в ней же: право читать остается, по нему записанное открывают. */
    @Test fun placesFolderLeavesRightToReady() {
        val setup = File(ctx.cacheDir, "test-places-setup.json").also { it.delete() }; PlacesFolder.resetForTest(setup)
        fun wait(run: ((Result<Unit>) -> Unit) -> Unit) { val end = CountDownLatch(1); var got: Result<Unit>? = null; onMain { run { got = it; end.countDown() } }; assertTrue(end.await(20, TimeUnit.SECONDS)); got!!.getOrThrow() }
        try {
            val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); assertEquals(RecordState.Done(r, 2), recorder(r).run())
            docs.pickToWrite("mem:out", tree = true); wait { PlacesFolder.choose(ctx, tree, it) }; assertEquals(true to true, rights(tree))
            wait { PlacesFolder.off(ctx, it) }; assertEquals(true to false, rights(tree)); assertEquals(2, BookRecorder.recorded(ctx).size); clean()
            // право было у общей папки и до записи: теперь оно записи, и уходит со следующей
            docs.pickToWrite("mem:out", tree = true); wait { PlacesFolder.choose(ctx, tree, it) }; assertEquals(RecordState.Done(r, 2), recorder(r).run()); assertNull(BookRecorder.borrowed(ctx))
            wait { PlacesFolder.off(ctx, it) }; assertEquals(true to false, rights(tree)); assertEquals(tree, BookRecorder.borrowed(ctx)); assertEquals(2, BookRecorder.recorded(ctx).size)
            val next = newFile(); assertTrue(recorder(request(next, RecordSplit.ONE)).run() is RecordState.Done); assertNull(rights(tree)); clean()
        } finally { PlacesFolder.resetForTest(null); setup.delete() }
    }

    /** Журнал уборки потерян посреди записи: убирается и так. */
    @Test fun cleansWithoutJobFile() {
        val tree = newFolder(); val r = request(tree, RecordSplit.CHAPTERS); var broken = false
        assertTrue(recorder(r) { if (it.chapter == "Вечер" && !broken) { broken = true; work.deleteRecursively(); work.writeText("x") } }.run() is RecordState.Failed)
        assertTrue(broken); assertEquals(setOf(".keep"), list(tree, "mem:out").keys); clean()
    }

    /** Отмена, когда прежний файл человека уже затерт: новый дописывается. В папке недописанная глава удаляется. */
    @Test fun cancelWhileCopying() {
        val target = newFile("прежняя запись"); val r = request(target, RecordSplit.ONE); var rec: BookRecorder? = null
        BookRecorder.testCopy = { rec!!.cancel() }
        rec = recorder(r)
        assertEquals(RecordState.Done(r, 1), rec.run()); assertTrue(duration(target) > 3000); clean()
        val tree = newFolder(); rec = recorder(request(tree, RecordSplit.CHAPTERS))
        isStopped(rec.run(), null, 0); drop(); assertFalse("Туман" in list(tree, "mem:out")); clean()
    }

    /** Открытая книга - обрезок, а теперь файл прочелся дальше: главы выбирали по обрезку, записи нет. */
    @Test fun cutBookIsNotRecorded() {
        val uri = bookFile("Поздним вечером старый смотритель запер ворота. ", 1); val r = request(newFile(), RecordSplit.ONE).copy(uri = "$uri")
        assertEquals(RecordState.Failed(r, RecordError.OTHER, 0), BookRecorder(ctx, r, two.copy().also { it.torn = true }, voice) {}.run()); clean()
        val b = BookFiles.load(ctx, uri, null); b.close()
        // файл испорчен, но тот же - пишем; подменили другим той же длины - нет
        val one = r.copy(target = newFile()); assertEquals(RecordState.Done(one, 1), BookRecorder(ctx, one, b.doc.copy().also { it.torn = true }, voice) {}.run()); clean()
        val other = b.doc.copy(chapters = b.doc.chapters.map { c -> c.copy(paras = c.paras.map { it.copy(text = it.text.replace("вечером", "полднем")) }) }).also { it.torn = true }; assertEquals(b.doc.length, other.length)
        assertEquals(RecordState.Failed(r, RecordError.OTHER, 0), BookRecorder(ctx, r, other, voice) {}.run()); clean()
        BookFiles.delete(ctx, b.uri)   // копия, которую сделала запись
    }

    /** Отмена, пока разбирается закрытая книга. */
    @Test fun cancelWhileOpening() {
        val uri = bookFile("Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. ".repeat(20), 3000)
        val rec = BookRecorder(ctx, request(newFile(), RecordSplit.ONE).copy(uri = "$uri"), null, voice) {}
        var end: RecordState? = null; val th = kotlin.concurrent.thread { end = rec.run() }
        Thread.sleep(1500); assertNull("книга успела открыться", end)
        val t = SystemClock.elapsedRealtime(); rec.cancel(); th.join(60_000); val ms = SystemClock.elapsedRealtime() - t
        out("отмена при открытии книги: $ms мс"); assertEquals(RecordState.Idle, end); assertTrue("$ms мс", ms < 3000); clean()   // разбор смотрит на отмену между частями: от 20 мс до 1,6 с
    }

    /** Свой голос у записи книги, а без него - голос книг из настроек. */
    @Test fun voiceOfRecordedBook() {
        val usual = voice; val own = Voices.voiceNames(ctx).first { it != usual }
        fun entry(uri: String, voice: String) = BookEntry(uri, "Туман", "", 0, 1, emptyList(), null, false, emptyList(), voice = voice)
        PlayerService.store(ctx).run { put(entry("test:own", own)); put(entry("test:plain", "")); put(entry("test:lost", "net_takogo/paka")) }
        assertEquals(own, onMain { BookRecording.voice(ctx, "test:own") })
        for (uri in listOf("test:plain", "test:lost", "test:none")) assertEquals(uri, usual, onMain { BookRecording.voice(ctx, uri) })
    }

    private val packDir = File(ctx.filesDir, "packs/zz_record")
    /** Свой пак с голосом "zz_record/ru_aigul": [good] - модели штатные, иначе не загрузятся. */
    private fun pack(good: Boolean): String {
        packDir.deleteRecursively(); packDir.mkdirs()
        for (n in Packs.MODEL_FILES) File(packDir, n).outputStream().use { o -> if (good) ctx.assets.open("silero/$n").use { it.copyTo(o) } }
        File(packDir, "pack.json").writeText(JSONObject(ins.context.assets.open("golden_pack.json").bufferedReader().readText()).getJSONObject("pack").put("id", packDir.name).toString())
        return "zz_record/ru_aigul".also { assertTrue(Voices.known(ctx, it)) }
    }

    /** Пак есть, а не грузится: чужим голосом книгу не пишем. */
    @Test fun brokenPackIsNoVoice() {
        val target = newFile(); val r = request(target, RecordSplit.ONE)
        assertEquals(RecordState.Failed(r, RecordError.NO_VOICE, 0), recorder(r, voice = pack(good = false)).run())
        assertFalse(exists(target)); clean()
    }

    /** Книгу читают одним паком, а запись другим: тройку книги запись не трогает, пока чтение не встанет. */
    @Test fun otherPackWaitsForReading() {
        val other = pack(good = true); val models = SileroModels.player(ctx)
        // книга недолгая: досчитается раньше, чем дозвучит, и монитор тройки будет свободен
        inPlayer("Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. Собака лаяла у сарая.") { controller, live ->
            firstWord(live) { controller.play() }
            val mine = models.loadedPack; assertNotEquals(packDir.name, mine)
            fun untouched(ms: Long) { val t = SystemClock.elapsedRealtime(); while (SystemClock.elapsedRealtime() - t < ms) { assertEquals("тройка книги выгружена", mine, models.loadedPack); Thread.sleep(20) } }
            // отмена посреди чтения: поток синтеза, ждавший его конца, тоже ничего не грузит. Кто из двух потоков записи проснется
            // раньше - случай: отмена приходит в разные места их 200 мс
            for (i in 0..9) {
                states.clear(); var end: RecordState? = null; val r = request(newFile(), RecordSplit.ONE)
                val rec = recorder(r, voice = other); val th = kotlin.concurrent.thread { end = rec.run() }
                waitFor("ждет") { states.lastOrNull()?.waiting == true }; Thread.sleep(20L * i)
                val t = SystemClock.elapsedRealtime(); if (i == 0) rec.expire(RecordError.TIME) else rec.cancel()
                th.join(10_000); val ms = SystemClock.elapsedRealtime() - t; assertTrue("$ms мс", ms < 1000)
                assertEquals(if (i == 0) RecordState.Failed(r, RecordError.TIME, 0) else RecordState.Idle, end)
                untouched(1000)
            }
            states.clear()
            val rec = recorder(request(newFile(), RecordSplit.ONE), voice = other); val th = kotlin.concurrent.thread { rec.run() }
            try {
                waitFor("ждет") { states.lastOrNull()?.waiting == true }
                untouched(8000)
                assertTrue("книга дочитана раньше", PlayerService.reading)
                onMain { controller.pause() }
                waitFor("пак записи") { models.loadedPack == packDir.name }
            } finally { rec.cancel(); th.join(30_000); drop() }
        }
        clean()
    }

    @Suppress("DEPRECATION")   // свои сервисы отдает и сейчас
    private val foreground: Boolean get() = ctx.getSystemService(ActivityManager::class.java).getRunningServices(100)
        .any { it.service.className == RecordService::class.java.name && it.foreground }

    /** Книга из трех глав, в каждой абзац [text] [n] раз. */
    private fun bookFile(text: String, n: Int = 2): Uri {
        books.mkdirs()
        File(books, "a.fb2").writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook><description><title-info><book-title>Туман</book-title><lang>ru</lang></title-info></description><body>" +
            (1..3).joinToString("") { "<section><title><p>Глава $it</p></title>${"<p>$text</p>".repeat(n)}</section>" } + "</body></FictionBook>")
        return FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", File(books, "a.fb2"))
    }

    /** Книга [text] открыта в плеере без звука; [run] - плеер и его состояния. */
    private fun inPlayer(text: String, run: (MediaController, List<LiveState>) -> Unit) {
        val live = CopyOnWriteArrayList<LiveState>()
        val had = File(ctx.filesDir, "books").listFiles().orEmpty().toSet()
        PlayerService.testMute = true
        val unwatch = PlayerService.watch { live += it }
        val controller = MediaController.Builder(ctx, SessionToken(ctx, ComponentName(ctx, PlayerService::class.java))).buildAsync().get(30, TimeUnit.SECONDS)
        try {
            PlayerService.open(ctx, bookFile(text), null, false)
            waitFor("книга открыта") { live.lastOrNull()?.uri != null }
            run(controller, live)
        } finally {
            onMain { BookRecording.cancel(ctx); controller.stop(); controller.release() }
            waitFor("запись встала", 20_000) { !BookRecording.running }
            ctx.stopService(Intent(ctx, PlayerService::class.java))
            waitFor("сервис остановлен", 10_000) { !PlayerService.runningForTest }
            unwatch(); PlayerService.testMute = false
            ctx.getSystemService(NotificationManager::class.java).cancel(5)
            (File(ctx.filesDir, "books").listFiles().orEmpty().toSet() - had).forEach { it.delete() }
            assertFalse("служба осталась", foreground)
        }
    }
    /** play и ждать первого слова, мс. */
    private fun firstWord(live: List<LiveState>, play: () -> Unit): Long {
        val t = SystemClock.elapsedRealtime(); val from = live.size
        onMain(play)
        waitFor("первое слово") { live.drop(from).any { it.playing && it.wordEnd > it.offset } }
        return SystemClock.elapsedRealtime() - t
    }

    /** Служба целиком: ход, книгу включили и поставили на паузу посреди записи, отмена кнопкой уведомления. */
    @Test fun serviceWaitsWhileBookIsRead() = inPlayer("Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. Собака лаяла у сарая. Хозяйка зажгла лампу на кухне. Сосед прошел мимо с ведром.") { controller, live ->
        fun now() = BookRecording.state.value
        val target = newFile()
        val r = RecordRequest(live.last().uri!!, 0..2, RecordSplit.ONE, 1f, target)
        onMain { BookRecording.start(ctx, r); BookRecording.start(ctx, r.copy(tempo = 3f)) }
        waitFor("запись идет") { chunks.count { it.speech } >= 3 }
        assertTrue("служба на переднем плане", foreground)
        val notes = ctx.getSystemService(NotificationManager::class.java)
        // без разрешения человека уведомлений нет, и выдать его за него нельзя
        val seen = notes.areNotificationsEnabled(); out("уведомления разрешены: $seen")
        if (seen) assertTrue("уведомление с кнопкой", notes.activeNotifications.any { it.id == 4 && it.notification.actions?.singleOrNull()?.title == ctx.getString(R.string.rec_cancel) && it.notification.extras.getString("android.title") == "Туман" })
        assertEquals("название из книги", "Туман", onMain { BookRecording.job!!.title })

        out("книгу включили посреди записи: первое слово через ${firstWord(live) { controller.play() }} мс")
        waitFor("ждет") { (now() as? RecordState.Running)?.waiting == true }
        val n = chunks.size
        Thread.sleep(8000)
        assertEquals("пока книгу читают, запись стоит", n, chunks.size)
        assertEquals("недоборы", 0, PlayerService.selfForTest!!.loop!!.stats.underruns)
        onMain { controller.pause() }
        waitFor("запись пошла дальше", 10_000) { chunks.size > n }
        waitFor("готово", 120_000) { now() !is RecordState.Running }
        assertEquals(RecordState.Done(r, 1), now())
        val all = ms(chunks.sumOf { it.pcm.size.toLong() }); val got = duration(target)
        assertTrue("файл $got мс, куски $all мс", got - all in 0..200)
        waitFor("служба ушла", 5000) { !foreground && notes.activeNotifications.none { it.id == 4 } }
        if (seen) assertEquals("о готовом сказано, с кнопками", listOf(R.string.rec_open, R.string.rec_share).map { ctx.getString(it) }, notes.activeNotifications.first { it.id == 5 }.notification.actions?.map { it.title.toString() })

        val second = newFile(); chunks.clear()
        onMain { BookRecording.start(ctx, r.copy(target = second, title = "Свое название")) }
        waitFor("вторая запись") { chunks.size >= 2 }
        assertEquals("название от окна", "Свое название", onMain { BookRecording.job!!.title })
        onMain { ctx.startService(Intent(ctx, RecordService::class.java).setAction("cancel")) }
        waitFor("отменена", 5000) { now() !is RecordState.Running }
        onMain { if (now() is RecordState.Stopped) BookRecording.discard(ctx) }; assertEquals(RecordState.Idle, now()); waitFor("удалена", 5000) { !work.exists() }
        assertFalse(exists(second)); clean()
    }

    /** Уведомление говорит теми же строками, что окно записи. */
    @Test fun noteText() {
        fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)
        val one = request(Uri.EMPTY, RecordSplit.ONE); val many = one.copy(split = RecordSplit.CHAPTERS)
        for ((state, want) in listOf(
            RecordState.Idle to "",
            RecordState.Running(one, 35, "Вечер", false) to s(R.string.rec_percent, 35) + "\nВечер",
            RecordState.Running(one, 0, "", false) to s(R.string.rec_percent, 0),
            RecordState.Running(one, 35, "Вечер", true) to s(R.string.rec_waiting),
            RecordState.Done(one, 1) to s(R.string.rec_done),
            RecordState.Done(many, 2) to ctx.resources.getQuantityString(R.plurals.rec_done_files, 2, 2),
            RecordState.Done(one, 1, 3) to s(R.string.rec_done) + "\n" + s(R.string.rec_skipped, 3),
            RecordState.Failed(one, RecordError.NO_VOICE, 0) to s(R.string.rec_failed) + "\n" + s(R.string.rec_no_voice),
            RecordState.Failed(one, RecordError.BUSY, 0) to s(R.string.rec_failed) + "\n" + s(R.string.rec_busy),
            RecordState.Failed(one, RecordError.TIME, 0) to s(R.string.rec_failed) + "\n" + s(R.string.rec_time),
            RecordState.Stopped(one, 35, "Вечер", 0, null) to s(R.string.rec_failed) + "\n" + s(R.string.rec_until, 35, "Вечер"),
            RecordState.Stopped(one, 35, "", 0, RecordError.CHANGED) to s(R.string.rec_failed) + "\n" + s(R.string.rec_changed) + "\n" + s(R.string.rec_percent, 35),
            RecordState.Stopped(many, 35, "Утро", 1, RecordError.TIME) to s(R.string.rec_failed) + "\n" + s(R.string.rec_time) + "\n" + s(R.string.rec_until, 35, "Утро") + "\n" + s(R.string.rec_ready, 1),
            RecordState.Failed(many, RecordError.NO_SPACE, 2) to s(R.string.rec_failed) + "\n" + s(R.string.rec_no_space) + "\n" + s(R.string.rec_ready, 2)))
            assertEquals(want, RecordService.message(ctx, state))
    }

    /** Отмена, пока книгу читают: запись стоит, но отменяется сразу. */
    @Test fun cancelWhileWaiting() = inPlayer("Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман.") { controller, live ->
        val target = newFile()
        firstWord(live) { controller.play() }
        onMain { BookRecording.start(ctx, RecordRequest(live.last().uri!!, 0..2, RecordSplit.ONE, 1f, target)) }
        waitFor("ждет") { (BookRecording.state.value as? RecordState.Running)?.waiting == true }
        Thread.sleep(1000)
        assertEquals("записано при чтении", 0, chunks.size)
        onMain { BookRecording.cancel(ctx) }
        waitFor("отменена", 2000) { BookRecording.state.value is RecordState.Idle }
        assertFalse(exists(target)); clean()
    }

    /** Насколько запись задерживает первое слово книги: длинные предложения, без записи и посреди нее. -e bench 1 */
    @Test fun benchmarkPlayDuringRecording() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        val long = "Поздним вечером, когда над рекой уже поднимался густой белый туман и на том берегу один за другим гасли огни, старый смотритель запер тяжелые ворота, проверил замок и медленно пошел по мокрой дорожке к дому, где его давно ждали."
        inPlayer("$long $long $long") { controller, live ->
            val offs = live.last().let { PlayerService.doc!!.chapters.map { c -> c.paras[1].start } }
            // переход и play разом: на паузе новое место посчиталось бы заранее
            fun measure() = List(5) { k -> Thread.sleep(3000)
                firstWord(live) { PlayerService.open(ctx, Uri.parse(live.last().uri), offs[k % 3], true) }.also { onMain { controller.pause() } } }
            val alone = measure()
            onMain { BookRecording.start(ctx, RecordRequest(live.last().uri!!, 0..2, RecordSplit.ONE, 1f, newFile())) }
            waitFor("запись идет") { chunks.size >= 2 }
            val both = measure(); assertTrue("запись кончилась раньше замера", BookRecording.running)
            out("BENCH первое слово, длинные предложения: без записи ${alone.sorted()[2]} мс $alone, посреди записи ${both.sorted()[2]} мс $both")
        }
    }

    /** Качество: каждое, что телефон обещает, пишется на обеих частотах голоса, файл открывается, и звука в нем столько же, а байт - по битрейту. Шум вместо
     * речи: тишину и паузы кодировщик сжимает сильнее. */
    @Test fun qualityGivesSize() {
        for (rate in listOf(24000, 48000)) {
            val able = AacFile.able(rate); out("BENCH кодировщик на $rate Гц берет $able кбит/с"); assertTrue(able.containsAll(listOf(48, 64)))
            val rnd = java.util.Random(1); val noise = ShortArray(rate) { (rnd.nextGaussian() * 4000).toInt().toShort() }
            for (k in able) {
                val s = File(ctx.cacheDir, "q.aac").also { it.delete() }; val m4a = File(ctx.cacheDir, "q.m4a")
                try {
                    AdtsFile(s, rate).use { o -> AacFile(o, k).use { a -> repeat(20) { a.write(noise) }; a.finish() }; assertEquals("$k на $rate: секунд", 20.0, o.frames * 1024.0 / rate, 0.3) }
                    AdtsFile.toM4a(s, rate, m4a) {}
                    val got = m4a.length() * 8 / 20_000.0; out("BENCH $k кбит/с на $rate Гц: вышло %.1f".format(got)); assertEquals("$k на $rate", k.toDouble(), got, k * 0.15)
                } finally { s.delete(); m4a.delete() }
            }
            assertEquals(able.last(), AacFile.best(128, rate)); assertEquals(48, AacFile.best(48, rate))
        }
    }

    /** Запись не в 64 кбит/с: качество в дневнике, и продолжают с ним, что бы ни просили теперь. */
    @Test fun qualityKeptOnResume() {
        val target = newFile(); val r = request(target, RecordSplit.ONE).copy(kbps = 48); var rec: BookRecorder? = null
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }
        assertTrue(rec.run() is RecordState.Stopped); assertEquals(48, BookRecorder.left(ctx)!!.head.kbps)
        assertTrue(recorder(r.copy(kbps = 64), mode = RecordMode.RESUME).run() is RecordState.Done); assertTrue(duration(target) > 0)
        clean()
    }

    /** Минуты звука за минуту. -e bench 1 */
    @Test fun benchmark() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        val pool = listOf("Поздним вечером старый смотритель запер ворота и вышел к реке, где у самого берега качалась на привязи лодка.", "Над рекой поднимался туман.",
            "Хозяйка зажгла лампу на кухне, поставила чайник и долго смотрела в окно.", "Сосед прошел мимо с ведром.", "— Кто там? — спросил он и прислушался.",
            "Ветер шумел в саду, и ветки стучали по крыше так громко, что собака забилась под крыльцо.", "Утром пошел дождь, дорогу развезло, и машины встали у моста.", "Почтальон пришел только к обеду.")
        val d = doc("Замер", "Глава" to List(40) { k -> List(4) { pool[(k * 3 + it * 5 + k / 4) % pool.size] }.joinToString(" ") })
        BookRecorder.testPcm = null
        val target = newFile(); val r = request(target, RecordSplit.ONE, d)
        val t = SystemClock.elapsedRealtime()
        assertTrue(recorder(r, d).run() is RecordState.Done)
        val wall = SystemClock.elapsedRealtime() - t; val got = duration(target); val size = ctx.contentResolver.openFileDescriptor(target, "r")!!.use { it.statSize }
        val (ms, bytes) = BookRecording.estimate(d, 0..0, 1f)
        out("BENCH запись: звук $got мс за $wall мс, RTF %.3f, минут звука в минуту %.1f; файл $size байт (%.0f бит/с); оценка $ms мс и $bytes байт; знаков ${d.length}, в минуту ${d.length * 60_000L / got}; %s"
            .format(wall.toDouble() / got, got.toDouble() / wall, size * 8000.0 / got, SileroTtsService.journal().last { "запись:" in it }))
    }

    private companion object { const val WIN = 2048 }
}
