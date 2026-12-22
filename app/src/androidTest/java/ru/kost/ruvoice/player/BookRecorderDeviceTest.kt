package ru.kost.ruvoice.player

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.FileProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.library.Docs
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

    @Before fun setUp() { docs.start(); PlayerService.storeFileForTest = storeFile.also { it.delete() }; BookRecorder.testPcm = { chunks += it } }
    @After fun tearDown() {
        BookRecorder.testPcm = null; BookRecorder.testFree = null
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
    private fun recorder(r: RecordRequest, d: BookDoc = two, voice: String? = this.voice, onState: (RecordState.Running) -> Unit = {}) =
        BookRecorder(ctx, r, d, voice) { s -> states += s as RecordState.Running; onState(s) }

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
            assertEquals(1, x.trackCount)
            val f = x.getTrackFormat(0)
            assertEquals("audio/mp4a-latm", f.getString(MediaFormat.KEY_MIME)); assertEquals(sr, f.getInteger(MediaFormat.KEY_SAMPLE_RATE)); assertEquals(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            x.selectTrack(0)
            var n = 0
            while (x.sampleTime >= 0) { n++; if (!x.advance()) break }
            n * 1024 * 1000L / sr
        } finally { x.release() }
    }
    private fun ms(samples: Long) = samples * 1000 / sr
    private fun clean() {
        assertFalse("временное осталось", work.exists())
        assertTrue("право не отдано", ctx.contentResolver.persistedUriPermissions.none { it.uri.authority == Docs.AUTHORITY && it.isWritePermission })
    }
    private fun waitFor(what: String, ms: Long = 60_000, ok: () -> Boolean) {
        val t = SystemClock.elapsedRealtime()
        while (!ok()) { if (SystemClock.elapsedRealtime() - t > ms) fail("$what; ${states.lastOrNull()}"); Thread.sleep(5) }
    }
    private fun <T> onMain(f: () -> T): T { var r: T? = null; ins.runOnMainSync { r = f() }; @Suppress("UNCHECKED_CAST") return r as T }
    private fun out(line: String) { Log.i("BookRecorderTest", line); ins.sendStatus(0, Bundle().apply { putString("stream", "$line\n") }) }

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
        assertEquals("кусков речи", heard.size, speech.size)
        for ((i, c) in speech.withIndex()) assertArrayEquals("кусок $i", heard[i], c.pcm)
        val all = ms(chunks.sumOf { it.pcm.size.toLong() })
        val got = duration(target)
        out("файл $got мс, куски $all мс")
        assertTrue("файл $got мс, куски $all мс", got - all in 0..150)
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
        assertTrue("файлы $got мс, куски $want мс", got - want in -100..400)
        clean()
        assertEquals(RecordState.Done(r, 4), recorder(r, d).run())
        assertEquals("прежние целы", files, list(tree, dir)); assertEquals(names, list(tree, "$dir (1)").keys.sorted())
    }

    @Test fun cancelKeepsReadyChaptersOnly() {
        val tree = newFolder(); var rec: BookRecorder? = null
        val r = request(tree, RecordSplit.CHAPTERS)
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.cancel() }
        assertEquals(RecordState.Idle, rec.run())
        assertEquals("готовая глава", listOf("01 Вечер.m4a"), list(tree, "mem:out/Туман").keys.toList())
        assertTrue(duration(DocumentsContract.buildDocumentUriUsingTree(tree, "mem:out/Туман/01 Вечер.m4a")) > 3000)
        clean()
        // раньше первой главы: и папки нет
        rec = recorder(r) { if (it.chapter == "Вечер") rec!!.cancel() }
        assertEquals(RecordState.Idle, rec.run())
        assertEquals(setOf(".keep", "Туман"), list(tree, "mem:out").keys)
        // время службы вышло: готовое остается, но это сбой
        rec = recorder(r) { if (it.chapter == "Утро") rec!!.expire() }
        assertEquals(RecordState.Failed(r, RecordError.OTHER, 1), rec.run())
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
        assertEquals(RecordState.Failed(c, RecordError.NO_SPACE, 1), recorder(c) { if (it.chapter == "Вечер") BookRecorder.testFree = 1000 }.run().let { if (it is RecordState.Failed) it else error("$it") })
        assertEquals(setOf("01 Вечер.m4a"), list(tree, "mem:out/Туман").keys); clean()
        BookRecorder.testFree = null
        val again = newFile()
        assertEquals("пака нет", RecordState.Failed(r, RecordError.NO_VOICE, 0), recorder(r, voice = "net_takogo/paka").run())
        assertFalse(exists(again)); clean()
        val lost = newFile(); val gone = request(lost, RecordSplit.ONE).copy(uri = Uri.fromFile(File(ctx.cacheDir, "net.fb2")).toString())
        assertEquals("книги нет", RecordState.Failed(gone, RecordError.NO_ACCESS, 0), BookRecorder(ctx, gone, null, voice) {}.run())
        assertFalse(exists(lost)); clean()
        val late = newFile()
        assertEquals("передний план не дали", RecordState.Failed(r, RecordError.OTHER, 0), recorder(r).also { it.expire() }.run())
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
            work.mkdirs(); File(work, "part.m4a").writeText("x")
            ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            File(work, "job").writeText("$tree\n${uri(name.first)}\n${uri(name.second)}")
            BookRecorder.cleanStale(ctx); clean()
        }
        assertEquals(setOf(".keep", "Мост"), list(tree, "mem:out").keys); assertEquals(setOf("чужое.txt"), list(tree, "mem:out/Мост").keys)
    }

    @Suppress("DEPRECATION")   // свои сервисы отдает и сейчас
    private val foreground: Boolean get() = ctx.getSystemService(ActivityManager::class.java).getRunningServices(100)
        .any { it.service.className == RecordService::class.java.name && it.foreground }

    /** Книга из трех глав по два абзаца [text]. */
    private fun bookFile(text: String): Uri {
        books.mkdirs()
        File(books, "a.fb2").writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook><description><title-info><book-title>Туман</book-title><lang>ru</lang></title-info></description><body>" +
            (1..3).joinToString("") { "<section><title><p>Глава $it</p></title><p>$text</p><p>$text</p></section>" } + "</body></FictionBook>")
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
        assertTrue("файл $got мс, куски $all мс", got - all in 0..150)
        waitFor("служба ушла", 5000) { !foreground && notes.activeNotifications.none { it.id == 4 } }
        if (seen) assertTrue("о готовом сказано", notes.activeNotifications.any { it.id == 5 })

        val second = newFile(); chunks.clear()
        onMain { BookRecording.start(ctx, r.copy(target = second, title = "Свое название")) }
        waitFor("вторая запись") { chunks.size >= 2 }
        assertEquals("название от окна", "Свое название", onMain { BookRecording.job!!.title })
        onMain { ctx.startService(Intent(ctx, RecordService::class.java).setAction("cancel")) }
        waitFor("отменена", 5000) { now() is RecordState.Idle }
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
            RecordState.Failed(one, RecordError.NO_VOICE, 0) to s(R.string.rec_failed) + "\n" + s(R.string.rec_no_voice),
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
}
