package ru.kost.ruvoice.player

import android.content.Context
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.audio.AacClip
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.restorePrefs
import java.io.File

/** Звук книги впрок. Список книг и готовый звук - свои, в кэше; настройки возвращаются. Замер [cpu]: -e bench 1. */
@RunWith(AndroidJUnit4::class)
class AheadDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val live = ctx.getSharedPreferences("ruvoice", Context.MODE_PRIVATE)
    private val player = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    private lateinit var liveSaved: Map<String, *>
    private lateinit var playerSaved: Map<String, *>
    private val storeFile = File(ctx.cacheDir, "test-books.json")
    private val root = File(ctx.cacheDir, "test-ahead")
    private val p get() = PlayerPrefs(ctx)
    private val sr get() = Prefs(ctx).sampleRate
    private val URI = "test:book"

    @Before fun setUp() {
        liveSaved = HashMap(live.all); playerSaved = HashMap(player.all)
        Prefs(ctx).run { voice = "xenia"; setRule("en_proxy_books", false) }
        p.run { voice = ""; tempo = 1f; footnotes = true; aheadMinutes = 30 }
        storeFile.delete(); PlayerService.storeFileForTest = storeFile
        root.deleteRecursively(); Ahead.testRoot = root
    }
    @After fun tearDown() {
        restorePrefs(live, liveSaved); restorePrefs(player, playerSaved)
        PlayerService.storeFileForTest = null; storeFile.delete()
        Ahead.testRoot = null; root.deleteRecursively()
    }

    private fun doc(vararg text: String): BookDoc {
        var at = 0
        val paras = text.map { t -> val n = t.indexOf("[1]"); Para(ParaKind.TEXT, t, emptyList(), if (n < 0) emptyList() else listOf(NoteRef(n + 3, "n1", "[1]")), at).also { at += t.length + 1 } }
        return BookDoc("Туман", "Петров", "ru", listOf(Chapter("", paras)), mapOf("n1" to listOf(Para(ParaKind.TEXT, "Так называли сторожа.", emptyList(), emptyList(), 0))), null)
    }
    private val book = doc("Поздним вечером старый смотритель[1] запер ворота. Над рекой поднимался туман.", "— Кто там? — спросил он.", "Письмо пришло 15 мая.", "Собака лаяла у сарая.")

    private fun entry(position: Int = 0, change: (BookEntry) -> BookEntry = { it }) =
        PlayerService.store(ctx).put(change(BookEntry(URI, "Туман", "Петров", position, System.currentTimeMillis(), emptyList(), null, false, emptyList())))
    private fun make(d: BookDoc = book) = AheadMaker(ctx, URI to d).run()
    private fun ready() = root.walk().filter { it.isFile && it.name != Ahead.OWNER }.map { it.name.substringBefore('.').toInt() }.sorted().toList()
    private fun starts(d: BookDoc = book) = d.chapters[0].paras.map { it.start }

    /** Все, что отдал бы чтению [BookSynth], с места [from]. */
    private fun read(from: Int = 0, d: BookDoc = book, edits: List<ParaEdit> = emptyList(), saved: Boolean = true): List<Chunk> {
        val q = AudioQueue(Int.MAX_VALUE, sr)
        BookSynth(ctx, d, Prefs(ctx), sr, { p.footnotes }, { edits }, { null }, LoopStats(), ahead = if (saved) Ahead(root, d) else null).Run(q, from, fast = false).run()
        return generateSequence { q.take() }.toList()
    }
    /** Сколько раз считала модель, пока шел [f]. */
    private fun <T> mels(f: () -> T): Pair<T, Long> { val n = SileroModels.melCalls.get(); return f() to SileroModels.melCalls.get() - n }
    private fun marks(l: List<Chunk>) = l.map { listOf(it.speech, it.ranges, it.sourceStart, it.para, it.paraEnd, it.last, it.pcm.size) }

    /** С диска звучит то же самое, с теми же словами и местами, и модель не считает. */
    @Test fun sameAsSynth() {
        entry()
        val (want, n) = mels { read(saved = false) }; assertTrue(n > 0)
        assertFalse(make()); assertEquals(starts(), ready())
        val (got, m) = mels { read() }
        assertEquals("синтез запускался", 0L, m)
        assertEquals(marks(want), marks(got))
        assertTrue("слова есть", got.sumOf { it.ranges.size } > 15)
        assertEquals("готовое второй раз не считается", 0L, mels { make() }.second)
    }

    /** На диске сжатый звук, и он тот же и на том же месте: и целиком, и с середины. */
    @Test fun aacSoundsTheSame() {
        entry(); val want = read(saved = false); make(); val got = read()
        for ((a, b) in want.zip(got)) if (a.speech && a.pcm.size > 2000) assertTrue("${AacClip.alike(a.pcm, 0, b.pcm, 0, a.pcm.size)}", AacClip.alike(a.pcm, 0, b.pcm, 0, a.pcm.size) > 0.95)
        val t = Ahead.total(root); val perHour = t.bytes * 3600 / t.ms / 1000
        Log.i("AHEAD", "на час $perHour МБ"); assertTrue("на час $perHour МБ", perHour < 60)
        assertFalse("времянки", File(root.parentFile, "ahead.aac").exists())
    }

    /** Поток кончился раньше куска: ошибка, а не тишина вместо конца речи. */
    @Test fun shortStreamIsError() {
        val a = ShortArray(sr * 2) { (9000 * kotlin.math.sin(it * 0.03) * (1 + it % 7000 / 7000.0) / 2).toInt().toShort() }
        val c = AacClip.pack(listOf(a), sr, File(ctx.cacheDir, "short.aac"))!!
        assertTrue(AacClip.alike(a, 0, c.read(0, a.size), 0, a.size) > 0.95)
        val cut = AacClip(c.bytes.copyOf(c.bytes.size * 3 / 4), c.lag, sr)
        assertEquals(sr, cut.read(0, sr).size)
        assertTrue(runCatching { cut.read(sr, sr) }.exceptionOrNull() is java.io.IOException)
    }

    /** Предел мал - готово только ближнее; книгу забросили - ничего; удалили кнопкой - ничего, пока ее не слушают. */
    @Test fun limitAndAge() {
        entry(); p.aheadMb = 10; make(); assertEquals(starts(), ready())
        Ahead.trim(root, 1); assertEquals(starts().take(1), ready()); make()
        entry { it.copy(openedAt = System.currentTimeMillis() - 8 * 86_400_000L) }; p.aheadDays = 0; make(); assertEquals(starts(), ready())
        p.aheadDays = 7; assertFalse(make()); assertFalse(root.exists())
        entry(); make(); assertEquals(starts(), ready())
        var gone = false; AheadJob.drop(ctx) { gone = true }; val t = SystemClock.elapsedRealtime(); while (!gone && SystemClock.elapsedRealtime() - t < 5000) Thread.sleep(20)
        assertFalse(root.exists()); assertTrue(ctx.getSystemService(android.app.job.JobScheduler::class.java).allPendingJobs.none { it.id == AheadJob.ID || it.id == AheadJob.OLD })
    }

    /** Телефон не отдал сжатый кусок: дальше озвучивает само чтение, без дыры. */
    @Test fun spoiledClipIsRead() {
        entry(); make(); val want = read()
        val f = root.walk().single { it.isFile && it.name.startsWith("${starts()[0]}.") }; val b = f.readBytes()
        // кадры потока испорчены, а сумма верна
        val from = 4 + 4 + 4 + 4 + 4; val size = java.nio.ByteBuffer.wrap(b, 16, 4).int; for (i in from + size / 2 until from + size) b[i] = 0
        val crc = java.util.zip.CRC32().apply { update(b, 4, b.size - 4) }.value.toInt(); java.nio.ByteBuffer.wrap(b).putInt(crc); f.writeBytes(b)
        val (got, n) = mels { read() }
        assertTrue("считали: $n", n > 0); assertFalse("испорченный удален", f.exists())
        fun at(l: List<Chunk>) = l.flatMap { it.ranges.map { r -> r.second } }
        val note = at(want).groupBy { it }.filter { it.value.size > 1 }.keys   // у слов сноски место одно: испорченная посередине звучит с начала
        assertEquals(at(want).filter { it !in note }, at(got).filter { it !in note }); assertEquals(at(got).sorted(), at(got)); assertEquals(at(want).distinct(), at(got).distinct())
    }

    /** Что слышно, сменилось - готовое не подходит, а остальное цело. */
    @Test fun staleIsNotRead() {
        entry(); make()
        fun fresh(what: String, all: Boolean = true, edits: List<ParaEdit> = emptyList()) { val n = mels { read(edits = edits) }.second; assertTrue("$what: $n", if (all) n >= 4 else n in 1..3) }
        fresh("правка", all = false, edits = listOf(ParaEdit(starts()[3], 0, 6, "Кошка")))
        p.footnotes = false; fresh("сноски", all = false); p.footnotes = true
        val was = Prefs(ctx).voice; Prefs(ctx).voice = "aidar"; fresh("голос"); Prefs(ctx).voice = was
        assertEquals(0L, mels { read() }.second)
        root.walk().filter { it.isFile && it.name.startsWith("${starts()[1]}.") }.single().writeText("битый")
        fresh("битый файл", all = false)
    }

    /** Готовится от места чтения, прочитанное удаляется; уснул - от места, где уснул. */
    @Test fun fromPlaceOfReading() {
        entry(); make()
        entry(starts()[2] + 3); make(); assertEquals(starts().drop(2), ready())
        entry(starts()[2]) { it.copy(slept = starts()[1]..starts()[2], stoppedByTimer = true) }; p.resumeFromAsleep = true
        make(); assertEquals(starts().drop(1), ready())
        PlayerService.store(ctx).put(BookEntry(URI, "Мост", "", 0, System.currentTimeMillis() + 1, emptyList(), null, false, emptyList()))
        make(doc("Другая книга.")); assertEquals("прежней книги нет", listOf(0), ready())
        p.aheadMinutes = 0; assertFalse(make()); assertFalse("выключено - на диске пусто", root.exists())
    }

    /** Вернулись назад и почитали: досчитывается только то, чего нет, готовое впереди остается тем же файлом. */
    @Test fun backKeepsReady() {
        fun files() = root.walk().filter { it.isFile && it.name != Ahead.OWNER }.associate { it.name to it.lastModified() }
        entry(starts()[2]); make(); val was = files(); assertEquals(starts().drop(2), ready())
        entry(starts()[1] + 3); val (_, n) = mels { make() }
        assertEquals(starts().drop(1), ready()); assertEquals("прежние файлы целы", was, files().filterKeys { it in was })
        assertEquals("посчитан один абзац", mels { read(starts()[1], doc(*book.chapters[0].paras.map { it.text }.take(2).toTypedArray()), saved = false) }.second, n)
    }

    /** Остановили посреди абзаца: на диске только целые, следующий запуск доделывает. */
    @Test fun cancelLeavesNoHalf() {
        entry()
        val m = AheadMaker(ctx, URI to book); var n = 0
        SileroModels.beforeMel = { if (++n == 2) m.cancel() }
        try { assertTrue("есть что доделать", m.run()) } finally { SileroModels.beforeMel = null }
        assertTrue("$n", ready().size < starts().size)
        for (f in root.walk().filter { it.isFile && it.name != Ahead.OWNER }) assertFalse(f.name, f.name.endsWith(".tmp"))
        assertFalse(make()); assertEquals(starts(), ready())
    }

    /** Книгу убрали из списка, пока ее звук считался: на диске от нее ничего не остается. */
    @Test fun removedBookLeavesNothing() {
        entry(); var n = 0
        SileroModels.beforeMel = { if (++n == 3) { PlayerService.remove(ctx, android.net.Uri.parse(URI)); val t = SystemClock.elapsedRealtime(); while (PlayerService.store(ctx).get(URI) != null && SystemClock.elapsedRealtime() - t < 10_000) Thread.sleep(20); Thread.sleep(200) } }
        try { make() } finally { SileroModels.beforeMel = null }
        assertTrue("$n", n >= 3); assertNull(PlayerService.store(ctx).get(URI)); assertEquals(emptyList<String>(), root.walk().filter { it.isFile }.map { it.name }.toList())
    }

    /** С середины абзаца готовое тоже годится: со второго предложения те же слова и звук без счета. */
    @Test fun middleOfParagraph() {
        entry(); make(); val s = book.chapters[0].paras[0].text.indexOf("Над рекой")
        val whole = read(); val (got, n) = mels { read(s) }
        assertEquals("синтез запускался", 0L, n)
        val k = whole.indexOfFirst { it.sourceStart >= s }
        assertEquals(marks(whole.drop(k)), marks(got))
        assertTrue("не с начала предложения - сами", mels { read(s + 4) }.second > 0)
    }

    /** Начали читать книгу: недосчитанное предложение бросаем сразу, а не после него. */
    @Test fun givesWayToReading() {
        entry(); val m = AheadMaker(ctx, URI to book); var n = 0
        SileroModels.beforeMel = { if (++n == 2) { m.cancel(); AheadMaker.giveWay() } }
        try { m.run() } finally { SileroModels.beforeMel = null }
        assertTrue(ready().size <= 1); assertFalse(make()); assertEquals(starts(), ready())
        AheadMaker.giveWay()
    }

    /** Английский, который другой движок не отдал, по-русски на диск не ложится и работу по кругу не гоняет. Движок не выбран -
     * русское чтение обычное, оно сохраняется. */
    @Test fun missedEnglishIsNotSaved() {
        val en = EnglishProxy.suggest(ctx, ""); assumeTrue("нет английского движка", en != null)
        val d = doc("Собака лаяла.", "Он сказал: hello my dear friend, how are you.", "Стемнело."); val at = starts(d)
        Prefs(ctx).run { setRule("en_proxy_books", true); enEngine = en!!.pkg }
        val english = EnglishProxy.player(ctx); val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        entry()
        try {
            val m = AheadMaker(ctx, URI to d)
            SynthJob.toModel = { if ("темнело" in it.replace("+", "")) m.cancel() }
            english.fail(en!!.pkg); assertTrue("прервали на последнем", m.run()); assertEquals(at.take(1), ready())
            SynthJob.toModel = { said += it }
            english.fail(en.pkg); assertFalse(make(d)); assertEquals("только последний: $said", 1, said.size)
            assertEquals(listOf(at[0], at[2]), ready())
            english.fail(null); make(d); assertEquals("движок ожил", at, ready())
            Prefs(ctx).enEngine = ""; make(d); assertEquals("движка нет", at, ready())
        } finally { SynthJob.toModel = null; english.fail(null) }
    }

    /** Впрок считает другой движок, и сбой его не останавливает; заглянули в его настройки - готовое устарело. */
    @Test fun byOtherEngine() {
        assumeTrue(EnglishProxy.engines(ctx).any { it.pkg == EnglishProxy.GOOGLE }); entry()
        Prefs(ctx).run { fgEngine = EnglishProxy.GOOGLE; fgVoice = ""; fgOn = true }
        val e = EnglishProxy.foreign(ctx, java.util.Locale("ru", "RU"), true)
        try {
            e.fail(EnglishProxy.GOOGLE)
            assertEquals("модель не считала", 0L, mels { make() }.second); assertEquals(starts(), ready())
            val said = java.util.concurrent.CopyOnWriteArrayList<String>(); SynthJob.toModel = { said += it }
            assertTrue(read().sumOf { it.pcm.size } > sr * 5); assertEquals("звук с диска", emptyList<String>(), said)
            Prefs(ctx).fgEpoch++; read(); assertTrue("прежний голос с диска", said.isNotEmpty())
        } finally { SynthJob.toModel = null; e.fail(null); EnglishProxy.releasePlayer(ctx) }
    }

    /** Служба с настоящим планировщиком: поставлена с условием зарядки, выключили - снята. */
    @Test fun jobFollowsSetting() {
        val js = ctx.getSystemService(android.app.job.JobScheduler::class.java)
        fun job() = js.allPendingJobs.singleOrNull { it.id == AheadJob.ID }
        val was = job() != null
        try {
            AheadJob.plan(ctx); assertTrue(job()!!.isRequireCharging)
            p.aheadMinutes = 0; AheadJob.plan(ctx); assertNull(job())
        } finally { restorePrefs(player, playerSaved); if (was) AheadJob.plan(ctx) }
    }

    /** Сколько процессора берет чтение с диска и из синтеза: одна и та же книга по столько минут, звук выключен, темп 1. Сами модели в
     * обоих случаях загружены. Телефон отключить от зарядки, экран погасить:
     * am instrument -w -e bench 1 -e min 10 -e class ru.kost.ruvoice.player.AheadDeviceTest#cpu ..., ответ в журнале "AHEAD". */
    @Test fun cpu() {
        val args = InstrumentationRegistry.getArguments(); assumeTrue(args.getString("bench") == "1")
        val min = args.getString("min")?.toInt() ?: 10
        val text = "Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман, и лодки у причала было уже не различить. Собака лаяла у сарая. " +
            "Хозяйка зажгла лампу на кухне, поставила чайник и села у окна. Сосед прошел мимо с ведром. Часы на стене пробили девять."
        val d = doc(*Array(min * 4) { "$text $it." })
        entry(); p.aheadMinutes = min + 2
        val t0 = SystemClock.elapsedRealtime(); val c0 = Process.getElapsedCpuTime(); assertFalse(make(d))
        val total = Ahead.total(root)
        Log.i("AHEAD", "готовили ${total.ms / 1000} с звука: ${(SystemClock.elapsedRealtime() - t0) / 1000} с, процессор ${(Process.getElapsedCpuTime() - c0) / 1000} с, ${total.bytes shr 20} МБ, на час ${total.bytes * 3600 / total.ms / 1000} МБ")
        assertTrue("готово ${total.ms} мс", total.ms > min * 60_000L)
        for (disk in listOf(true, false)) {
            Ahead.testRoot = if (disk) root else File(root, "нет")
            val rec = SpeechLoopDeviceTest.Rec(); val loop = SpeechLoop(ctx, d, p, { emptyList() }, rec).apply { volume = 0f; screenOn = false; rec.loop = this }
            try {
                val n = SileroModels.melCalls.get(); val c = Process.getElapsedCpuTime()
                loop.play(0); Thread.sleep(min * 60_000L)
                Log.i("AHEAD", "${if (disk) "с диска" else "синтез"}: $min мин, процессор ${Process.getElapsedCpuTime() - c} мс, модель считала ${SileroModels.melCalls.get() - n} раз, недоборов ${loop.stats.underruns}, ошибок ${rec.errors}")
            } finally { loop.stop() }
        }
    }
}
