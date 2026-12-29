package ru.kost.ruvoice.player

import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.audio.BookSound
import ru.kost.ruvoice.audio.ChapterSound
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.restorePrefs
import ru.kost.ruvoice.text.Layers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/** Цикл чтения книги на телефоне. Звук выключен (volume 0), фокус не берем. Prefs "ruvoice" и "player" как были.
 * Замер: -e bench 1 -e class ru.kost.ruvoice.player.SpeechLoopDeviceTest#benchmark. */
@RunWith(AndroidJUnit4::class)
class SpeechLoopDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val live = ctx.getSharedPreferences("ruvoice", Context.MODE_PRIVATE)
    private val player = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    private lateinit var liveSaved: Map<String, *>
    private lateinit var playerSaved: Map<String, *>
    private val loops = ArrayList<SpeechLoop>()
    private val sr get() = Prefs(ctx).sampleRate

    @Before fun save() {
        liveSaved = HashMap(live.all); playerSaved = HashMap(player.all)
        Prefs(ctx).apply { voice = "xenia"; rate = 1f; volume = 1f; setRule("en_proxy_books", false) }
        PlayerPrefs(ctx).apply { voice = ""; tempo = 1f }
    }

    @After fun restore() {
        loops.forEach { it.stop() }
        restorePrefs(live, liveSaved); restorePrefs(player, playerSaved)
    }

    class Word(val start: Int, val end: Int, val at: Long)

    open class Rec : SpeechListener {
        val words = ArrayList<Word>()
        val progress = ArrayList<Pair<Long, Int>>()   // звук до растяжки, мс; сэмплов после
        @Volatile var ends = 0
        @Volatile var end = CountDownLatch(1)
        var loop: SpeechLoop? = null
        @Volatile var onWordHook: ((Int) -> Unit)? = null
        /** Места кусков без слов (чисел) и пропуски. */
        val numbers = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val skips = java.util.concurrent.CopyOnWriteArrayList<Int>()
        override fun onSkip(bookStart: Int) { skips += bookStart }
        override fun onWord(bookStart: Int, bookEnd: Int) {
            if (bookStart == bookEnd) { numbers += bookStart; return }
            synchronized(words) { words += Word(bookStart, bookEnd, SystemClock.elapsedRealtime()) }
            onWordHook?.invoke(bookStart)
        }
        override fun onSentence(bookStart: Int, bookEnd: Int) {}
        override fun onProgress(chars: Int, audioMs: Long) { synchronized(progress) { progress += audioMs to (loop?.lastChunkSamples ?: 0) } }
        override fun onEnd() { ends++; end.countDown() }
        val error = CountDownLatch(1)
        @Volatile var errors = 0
        override fun onError(e: Throwable) { errors++; error.countDown() }
        fun starts() = synchronized(words) { words.map { it.start } }
        fun await(s: Long = 180) {
            if (end.await(s, TimeUnit.SECONDS)) return
            for ((t, st) in Thread.getAllStackTraces()) if (t.name.startsWith("player")) Log.e(TAG, "${t.name}:\n" + st.joinToString("\n") { "  at $it" })
            fail("книга не дошла до конца за $s с")
        }
    }

    private fun doc(vararg chapters: List<String>): BookDoc {
        var at = 0
        val ch = chapters.map { ps -> Chapter("", ps.map { t -> Para(ParaKind.TEXT, t, emptyList(), emptyList(), at).also { at += t.length + 1 } }) }
        return BookDoc("t", "a", "ru", ch, emptyMap(), null)
    }

    private fun loop(d: BookDoc, rec: Rec, capacityMs: Int = 45000) =
        SpeechLoop(ctx, d, PlayerPrefs(ctx), { emptyList() }, rec, capacityMs).also { it.volume = 0f; rec.loop = it; loops += it }

    private fun sentences(d: BookDoc, para: Int): List<Int> {
        val p = d.chapters.flatMap { it.paras }[para]
        return Sentences.starts(p.text, Prefs(ctx).rules(), Layers.RU).map { it + p.start }
    }

    private val P = listOf(
        "Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. Собака лаяла у сарая.",
        "Хозяйка зажгла лампу на кухне. Сосед прошел мимо с ведром. Часы на стене пробили девять.",
        "Ветер шумел в саду. Кто-то постучал в окно. Смотритель вышел на крыльцо.")
    private val three = doc(P)

    /** Слова книги three при обычном прогоне: эталон для "слова не пропущены". */
    private fun reference(): List<Int> = ref ?: run {
        val r = Rec(); loop(three, r).play(0); r.await(); r.starts().also { ref = it }
    }

    @Test fun playsAllParagraphsInOrder() {
        val r = Rec(); val l = loop(three, r)
        l.play(0); r.await()
        Thread.sleep(500)
        assertEquals("onEnd один раз", 1, r.ends)
        val s = r.starts()
        assertTrue("слов ${s.size}", s.size >= 25)
        assertEquals("по возрастанию", s.sorted().distinct(), s)
        for (p in three.chapters[0].paras) assertTrue("абзац ${p.start} прозвучал", s.any { it >= p.start && it < p.start + p.text.length })
        if (ref == null) ref = s
    }

    /** Смена сцены и картинка-украшение молчат, и шаг по предложениям их не замечает: назад - конец прошлого абзаца, а не то же предложение. */
    @Test fun sceneBreakSkipped() {
        val a = "Собака лаяла. Стемнело."; val b = "Утром пришел сосед."
        val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, a, emptyList(), emptyList(), 0),
            Para(ParaKind.SCENE, "", emptyList(), emptyList(), a.length + 1), Para(ParaKind.IMAGE, "", emptyList(), emptyList(), a.length + 2),
            Para(ParaKind.TEXT, b, emptyList(), emptyList(), a.length + 3)))), emptyMap(), null, mapOf(a.length + 2 to ImageRef("#u", "", decorative = true)))
        val last = sentences(d, 0).last(); val next = a.length + 3
        val l = loop(d, Rec())
        assertEquals(last, l.skipFrom(next, -1)); assertEquals(next, l.skipFrom(last, 1))
        val r = Rec(); loop(d, r).play(0); r.await()
        assertTrue("второй абзац не прозвучал: ${r.starts()}", r.starts().contains(next))
        assertFalse("слово на смене сцены", r.starts().any { it == a.length + 1 || it == a.length + 2 })
    }

    /** Картинкам велено молчать: читается и шагается мимо, а если на них просили постоять - страница доходит до нее и стоит. */
    @Test fun silentImage() {
        val a = "Собака лаяла."; val at = a.length + 1; val b = "Утром пришел сосед."
        val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, a, emptyList(), emptyList(), 0), Para(ParaKind.IMAGE, "", emptyList(), emptyList(), at),
            Para(ParaKind.TEXT, b, emptyList(), emptyList(), at + 1)))), emptyMap(), null, mapOf(at to ImageRef("#u", "Карта")))
        val p = PlayerPrefs(ctx).apply { imageWords = 2 }
        var l = loop(d, Rec()); assertEquals(at + 1, l.skipFrom(0, 1)); assertEquals(0, l.skipFrom(at + 1, -1))
        var r = Rec(); loop(d, r).play(0); r.await()
        assertTrue(r.starts().contains(at + 1)); assertFalse("картинка прозвучала", (r.starts() + r.numbers).contains(at))
        p.imageStop = 5; r = Rec(); l = loop(d, r); assertEquals(at, l.skipFrom(0, 1)); l.play(0); r.await()
        val gap = synchronized(r.words) { r.words.first { it.start > at }.at - r.words.last { it.start < at }.at }
        assertTrue("стоит $gap мс", gap > 4000); assertTrue("страница до картинки не дошла", r.numbers.contains(at))
        // перед главой за картинкой еще пауза: стоят все равно один раз
        val seen = AtomicInteger(); val eyes = object : Rec() { override fun onImage(waits: Boolean) { seen.incrementAndGet() } }
        val ch = d.chapters[0].paras
        loop(d.copy(chapters = listOf(Chapter("", ch.take(2)), Chapter("", ch.drop(2)))), eyes).play(0); eyes.await()
        assertEquals(1, seen.get()); assertTrue("страница до картинки не дошла", eyes.numbers.contains(at))
    }

    /** На картинке чтение стоит столько, сколько выбрано, или до resume, и идет дальше нее, а не снова с нее, хоть и простояло до
     * автостопа. Картинка в конце главы таймеру встать не мешает. */
    @Test fun standsAtImage() {
        val a = "Собака лаяла."; val at = a.length + 1; val b = "Утром пришел сосед."
        val paras = listOf(Para(ParaKind.TEXT, a, emptyList(), emptyList(), 0), Para(ParaKind.IMAGE, "", emptyList(), emptyList(), at), Para(ParaKind.TEXT, b, emptyList(), emptyList(), at + 1))
        fun doc(vararg ch: Chapter) = BookDoc("t", "a", "ru", ch.toList(), emptyMap(), null, mapOf(at to ImageRef("#u", "")))
        val one = doc(Chapter("", paras)); val p = PlayerPrefs(ctx)
        fun gap(r: Rec) = synchronized(r.words) { r.words.first { it.start > at }.at - r.words.last { it.start < at }.at }
        fun run(stop: Int): Long { p.imageStop = stop; val r = Rec(); loop(one, r).play(0); r.await(); return gap(r) }
        val usual = run(0); val five = run(5)
        assertTrue("$usual и $five мс", five - usual in 4000..7000)

        p.imageStop = -1
        class Eyes : Rec() { val seen = CountDownLatch(1); override fun onImage(waits: Boolean) { assertTrue(waits); seen.countDown() } }
        try {
            for (auto in listOf(false, true)) {
                if (auto) SpeechLoop.testAutoStopMs = 500
                val r = Eyes(); val l = loop(one, r); l.play(0)
                assertTrue(r.seen.await(60, TimeUnit.SECONDS)); assertEquals("место - картинка", at, l.pause()); Thread.sleep(1500)   // место сервис берет сразу, до автостопа
                assertTrue(l.waiting); assertEquals("дальше не читает", 2, r.starts().size)
                SpeechLoop.testAutoStopMs = null
                assertTrue(l.resume()); r.await(); assertEquals(listOf(at + 1), r.starts().drop(2).take(1)); assertEquals(1, r.numbers.count { it == at })
            }
        } finally { SpeechLoop.testAutoStopMs = null }

        val r = Rec(); val l = loop(doc(Chapter("", paras.take(2)), Chapter("", paras.drop(2))), r); l.stopAt = at + 1; l.play(0); r.await()
        assertTrue(l.waiting); assertEquals("встал перед главой", at + 1, l.pause())
    }

    /** Долгую паузу на картинке не пережидают ни пауза, ни таймер, ни смена настройки. После таймера место - следующее предложение,
     * даже если снова встать сразу после продолжения. */
    @Test fun longImagePauseIsNotWaitedOut() {
        val a = "Собака лаяла."; val at = a.length + 1; val b = "Утром пришел сосед."
        val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, a, emptyList(), emptyList(), 0), Para(ParaKind.IMAGE, "", emptyList(), emptyList(), at),
            Para(ParaKind.TEXT, b, emptyList(), emptyList(), at + 1)))), emptyMap(), null, mapOf(at to ImageRef("#u", "")))
        val p = PlayerPrefs(ctx).apply { imageWords = 0 }
        fun standing(what: String, run: (SpeechLoop, Rec) -> Unit) {
            p.imageStop = 60
            val seen = CountDownLatch(1); val r = object : Rec() { override fun onImage(waits: Boolean) { seen.countDown() } }
            val l = loop(d, r); l.play(0)
            assertTrue("$what: до картинки не дошла", seen.await(60, TimeUnit.SECONDS)); Thread.sleep(2500)
            assertTrue("$what: стоит", r.starts().none { it > at })
            run(l, r)
            assertEquals(what, 0, r.errors); l.stop()
        }
        standing("пауза") { l, r ->
            val t = SystemClock.elapsedRealtime(); assertEquals("место - картинка", at, l.pause())
            assertTrue("пауза сразу", SystemClock.elapsedRealtime() - t < 1000); assertTrue(l.waiting)
            val n = r.numbers.size + r.starts().size
            assertTrue(l.resume()); waitFor("снова звучит", 8000) { r.numbers.size + r.starts().size > n }
        }
        standing("таймер") { l, r ->
            l.stopAtSentenceEnd(); waitFor("таймер: встала", 5000) { r.ends == 1 }
            assertTrue(l.waiting); assertEquals(at + 1, l.pause())
            assertTrue(l.resume()); assertEquals("место не вернулось к картинке", at + 1, l.pause())
            r.end = CountDownLatch(1); assertTrue(l.resume()); r.await(60)
            assertEquals(at + 1, r.starts().first { it >= at }); assertEquals("картинка прочитана один раз", 1, r.numbers.count { it == at })
        }
        standing("настройку сменили") { l, r ->
            p.imageStop = 0; l.notesChanged(); waitFor("дальше", 8000) { r.starts().last() > at }
        }
    }

    /** Абзацы из одних знаков молчат, и шаг назад их проходит, а не возвращается к тому же предложению. Картинка без подписи - место. */
    @Test fun signsOnlyAreMuted() {
        PlayerPrefs(ctx).apply { imageWords = 0; imageStop = 0 }
        var at = 0
        val ps = listOf("Собака лаяла.", "* * *", "", "...", "Утром пришел сосед.").map { t ->
            Para(if (t.isEmpty()) ParaKind.IMAGE else ParaKind.TEXT, t, emptyList(), emptyList(), at).also { at += t.length + 1 } }
        val (first, stars, image, dots, last) = ps.map { it.start }
        val l = loop(BookDoc("t", "a", "ru", listOf(Chapter("", ps)), emptyMap(), null, mapOf(image to ImageRef("#u", ""))), Rec())
        assertEquals(listOf(false, true, false, true, false), listOf(first, stars, image, dots, last).map(l::muted))
        assertEquals("назад мимо точек", image, l.skipFrom(last, -1)); assertEquals("назад мимо звездочек", first, l.skipFrom(image, -1))
        assertEquals("вперед", image, l.skipFrom(first, 1)); assertEquals(last, l.skipFrom(first, 2))
        assertEquals("со звездочек назад", first, l.skipFrom(stars, -1))
    }

    @Test fun underrunWaitsAndResumes() {
        val want = reference()
        for (delay in listOf(0f, 1.2f)) {   // 1.2: синтез медленнее звука, недоборы на каждом куске
            val r = Rec(); val l = loop(three, r, capacityMs = 200)
            l.testSynthDelayFactor = delay
            l.play(0); r.await(300)
            Log.i(TAG, "capacity 200, задержка $delay: недоборов ${l.stats.underruns}")
            assertEquals(want, r.starts())
            if (delay > 0) assertTrue("недоборы были", l.stats.underruns > 0)
            l.stop()
        }
    }

    @Test fun resumeFromSentenceStart() {
        val s2 = sentences(three, 0)[1]
        val want = reference().first { it >= s2 }
        val r = Rec(); val l = loop(three, r)
        val second = CountDownLatch(1)
        r.onWordHook = { if (r.starts().count { it >= s2 } >= 2) second.countDown() }
        l.play(0)
        assertTrue(second.await(60, TimeUnit.SECONDS))
        assertEquals("pause вернул начало второго предложения", s2, l.pause())
        r.onWordHook = null
        val n = r.starts().size
        Thread.sleep(500)
        assertEquals("на паузе слов нет", n, r.starts().size)
        l.resume(); r.await()
        assertEquals("после продолжения первое слово - начало предложения", want, r.starts()[n])
    }

    /** Реплика одним куском (правило реплик выключено) и несколькими (включено): пауза на последнем куске. */
    @Test fun resumeLongQuoteSentence() { for (q in listOf(false, true)) quoteSentence(q) }

    private fun quoteSentence(quoteOn: Boolean) {
        Prefs(ctx).quoteOn = quoteOn   // включено: реплика режется по авторским вставкам на куски
        val text = "Он встал. — Пойдем, — сказал он, — нам пора и давно пора, все уже ушли. Они вышли."
        val d = doc(listOf(text))
        val s2 = sentences(d, 0)[1]
        val vse = text.indexOf("все уже")
        val r = Rec(); val l = loop(d, r)
        val hit = CountDownLatch(1)
        r.onWordHook = { if (it == vse) hit.countDown() }
        l.play(0)
        assertTrue("слово «все» прозвучало", hit.await(60, TimeUnit.SECONDS))
        assertEquals(s2, l.pause())
        r.onWordHook = null
        val n = r.starts().size
        val chunks = synchronized(r.progress) { r.progress.size }
        Log.i(TAG, "реплика quoteOn=$quoteOn: кусков до паузы $chunks")
        l.resume(); r.await(60)
        assertEquals("продолжение с «Пойдем»", text.indexOf("Пойдем"), r.starts()[n])
        l.stop()
    }

    /** Книга читает реплики голосом из общих настроек: та же реплика другой длины. */
    @Test fun quoteVoiceFromCommonPrefs() {
        val text = "— Куда же ты теперь пойдёшь, если все дороги давно закрыты?"
        val own = readQuote("", text)
        assertEquals("тот же голос", own, readQuote("xenia", text))
        assertNotEquals("реплика прежним голосом", own, readQuote("aidar", text))
    }

    /** Чтение со второго предложения реплики: дочитывает ее голос прямой речи, а слова автора - голос книги. */
    @Test fun quoteVoiceFromMiddleOfReply() {
        val second = "Все дороги давно закрыты, и поезда туда не ходят."
        val reply = "— Не ходи туда. $second"; val author = "Он постоял. $second"
        assertNotEquals("остаток реплики голосом книги", readQuote("", reply, reply.indexOf(second)), readQuote("aidar", reply, reply.indexOf(second)))
        assertEquals("слова автора чужим голосом", readQuote("", author, author.indexOf(second)), readQuote("aidar", author, author.indexOf(second)))
    }

    /** Сколько мс звука у абзаца [text] с места [from], когда голос реплик [voice]. */
    private fun readQuote(voice: String, text: String, from: Int = 0): Long {
        Prefs(ctx).apply { quoteOn = true; quoteVoice = voice }
        val r = Rec(); val l = loop(doc(listOf(text)), r)
        l.play(from); r.await(60)
        assertTrue("начали не с того места", r.starts().first() >= from)
        return l.stats.audioMs.also { l.stop() }
    }

    @Test fun tempoChangesNextChunk() {
        val want = reference()
        val r = Rec(); val l = loop(three, r)
        r.onWordHook = { if (l.tempo == 1f) { Log.i(TAG, "темп 3 с ${synchronized(r.progress) { r.progress.size }}-го куска"); l.tempo = 3f } }
        l.play(0); r.await()
        val ratios = synchronized(r.progress) { r.progress.map { (ms, n) -> n / (ms * sr / 1000.0) } }
        Log.i(TAG, "темп: доли длины по кускам $ratios")
        assertTrue("первый кусок без растяжки", ratios.first() > 0.9)
        assertTrue("после смены темп 3.0 короче вдвое и больше", ratios.last() < 0.5)
        assertTrue("кусков в темпе 3.0 ${ratios.count { it < 0.5 }}", ratios.count { it < 0.5 } >= ratios.size - 3)
        assertEquals("подсветка дошла до конца", want.last(), r.starts().last())
    }

    @Test fun serviceStillWorksWhilePlaying() {
        val r = Rec(); val l = loop(three, r)
        val first = CountDownLatch(1)
        r.onWordHook = { first.countDown() }
        l.play(0)
        assertTrue(first.await(60, TimeUnit.SECONDS))
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, ctx.packageName)
        try {
            assertTrue(ready.await(60, TimeUnit.SECONDS)); assertEquals(TextToSpeech.SUCCESS, status)
            val done = CountDownLatch(1); var err = false
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.countDown() }
                @Deprecated("") override fun onError(id: String?) { err = true; done.countDown() }
            })
            val f = File(ctx.cacheDir, "loop_check.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile("Проверка", Bundle(), f, "check"))
            assertTrue("сервис ответил во время книги", done.await(60, TimeUnit.SECONDS))
            assertFalse(err)
            assertTrue(f.length() > 1000)
            f.delete()
        } finally { tts.shutdown() }
        r.await()
        assertEquals(1, r.ends)
    }

    @Test fun hysteresisNoStutter() {
        for (delay in listOf(0.5f, 1f)) {   // 1.0: синтез на A32 медленнее звука
            val r = Rec(); val l = loop(three, r)
            l.testSynthDelayFactor = delay
            l.play(0); r.await(300)
            Log.i(TAG, "RTF +$delay: недоборов ${l.stats.underruns}, кусков ${r.progress.size}")
            assertTrue("RTF +$delay: пауз вывода ${l.stats.underruns} больше абзацев", l.stats.underruns <= 3)
            l.stop()
        }
    }

    @Test fun pauseKeepsQueue() {
        val r = Rec(); val l = loop(three, r)
        val third = CountDownLatch(1)
        r.onWordHook = { if (r.starts().size >= 3) third.countDown() }
        l.play(0)
        assertTrue(third.await(60, TimeUnit.SECONDS))
        r.onWordHook = null
        l.pause(); Thread.sleep(2000)
        l.resume()
        val t = SystemClock.elapsedRealtime()
        while (l.stats.resumeAudioMs < 0 && SystemClock.elapsedRealtime() - t < 5000) Thread.sleep(10)
        Log.i(TAG, "после паузы звук через ${l.stats.resumeAudioMs} мс")
        assertTrue("после паузы звук через ${l.stats.resumeAudioMs} мс", l.stats.resumeAudioMs in 0..299)
    }

    @Test fun firstAudioFast() {
        val w = Rec(); loop(doc(listOf("Прогрев модели.")), w).play(0); w.await()
        val d = doc(listOf("Ну что же. Пойдем. Пора уже давно домой, а то совсем стемнеет, станет холодно и сыро, и дорогу не найдем.",
            "Они встали и вышли."))
        val r = Rec(); val l = loop(d, r)
        l.play(0); r.await()
        Log.i(TAG, "первый звук ${l.stats.firstAudioMs} мс, 3000 мс звука накоплено за ${l.stats.fill3sMs} мс")
        assertTrue(l.stats.firstAudioMs >= 0 && l.stats.fill3sMs >= 0)
        assertTrue("старт на двух кусках раньше 3000 мс запаса", l.stats.firstAudioMs < l.stats.fill3sMs)
    }

    /** Длинные предложения в начале чтения идут частями: слова все, по порядку, место после паузы - начало предложения. */
    @Test fun longSentenceInParts() {
        val long = List(3) { "Когда над рекой поднялся густой туман, старый смотритель медленно запер ворота, за сараем долго лаяла собака, хозяйка поставила лампу на окно, а мимо дома прошел человек с пустым ведром, и часы на стене пробили девять." }
        val text = "Да. " + long.joinToString(" "); val d = doc(listOf(text))
        val r = Rec(); val l = loop(d, r); l.play(0)
        waitFor("второе длинное") { r.starts().any { it > 4 + long[0].length + 150 } }
        assertEquals(4 + long[0].length + 1, l.pause())
        val chunks = synchronized(r.progress) { r.progress.size }; assertTrue("$chunks", chunks > 3)
        val n = r.starts().size; l.resume(); r.await()
        assertEquals(Regex("[А-Яа-я]+").findAll(text).map { it.range.first }.toList().take(n), r.starts().take(n))
        assertEquals(Regex("[А-Яа-я]+").findAll(text).map { it.range.first }.filter { it > 4 + long[0].length }.toList(), r.starts().drop(n))
    }

    /** Стык абзацев внутри главы и стык глав с одинаковыми словами по краям: от начала последнего слова "конец" до
     * начала "Дальше". Внутри главы это само слово + настроенные паузы; стык глав не длиннее его больше чем на 300 мс. */
    @Test fun chapterBoundaryNoGap() {
        val d = doc(listOf("Первая часть кончилась вот так. Потом пришел конец.", "Дальше было утро. Потом пришел конец."),
            listOf("Дальше было утро. И снова настал день."))
        val r = Rec(); val l = loop(d, r)
        l.play(0); r.await()
        val ws = synchronized(r.words) { r.words.toList() }
        fun gap(next: Int) = ws.first { it.start >= next }.at - ws.last { it.start < next }.at
        val inChapter = gap(d.chapters[0].paras[1].start)
        val atChapter = gap(d.chapters[1].start)
        val pause = Prefs(ctx).paragraphPauseMs
        Log.i(TAG, "стык абзацев $inChapter мс, стык глав $atChapter мс, пауза абзаца $pause мс, недоборов ${l.stats.underruns}, AudioTrack ${l.stats.tracks}")
        assertEquals(0, l.stats.underruns)
        assertEquals("AudioTrack не перезапускался", 1, l.stats.tracks)
        // перед главой пауза вчетверо длиннее
        assertTrue("стык глав $atChapter мс против стыка абзацев $inChapter мс", atChapter - inChapter in 3 * pause - 300..3 * pause + 300)
    }

    /** Правка убрала точку: синтез читает два предложения одним куском, а Sentences видит два. Пауза во втором -
     * продолжение с начала куска, остаток не теряется. */
    @Test fun resumeWhenEditMergedSentences() {
        // первое предложение короткое: склеенное не первое в абзаце, fast_start его не режет
        val text = "Он встал. Поздним вечером старый смотритель запер ворота. Над рекой медленно поднимался густой белый туман. Собака спала."
        val d = doc(listOf(text))
        val dot = text.indexOf(". Над")
        val s2 = text.indexOf("Над")
        assertTrue(s2 in sentences(d, 0))
        val r = Rec()
        val l = SpeechLoop(ctx, d, PlayerPrefs(ctx), { listOf(ParaEdit(0, dot, dot + 1, ",")) }, r).also { it.volume = 0f; r.loop = it; loops += it }
        val second = CountDownLatch(1)
        r.onWordHook = { if (r.starts().count { it >= s2 } >= 2) second.countDown() }
        l.play(0)
        assertTrue(second.await(60, TimeUnit.SECONDS))
        l.pause(); r.onWordHook = null
        val n = r.starts().size
        Thread.sleep(300)
        l.resume(); r.await(60)
        val after = r.starts().drop(n)
        Log.i(TAG, "правка: после паузы слова с ${after.firstOrNull()}")
        assertTrue("повтор не позже начала второго предложения: ${after.first()}", after.first() <= s2)
        assertEquals("дочитано до конца", text.indexOf("спала"), after.last())
    }

    @Test fun refreshOnPauseStaysPaused() = staysPaused { it.refresh() }

    @Test fun seekOnPauseStaysPaused() = staysPaused { it.seekTo(three.chapters[0].paras[2].start) }

    /** Ровно со слова: и на ходу, и с паузы, дальше без пропусков; пауза и снова чтение к началу предложения не уводят. */
    @Test fun playsFromExactWord() {
        val at = three.chapters[0].paras[1].let { it.start + it.text.indexOf("прошел") }; val rest = reference().filter { it >= at }
        val r = Rec(); var l = loop(three, r); l.play(at, exact = true); r.await(); assertEquals("сразу", rest, r.starts())

        val r2 = Rec(); l = loop(three, r2); val third = CountDownLatch(1)
        r2.onWordHook = { if (r2.starts().size >= 3) third.countDown() }
        l.play(0); assertTrue(third.await(60, TimeUnit.SECONDS)); r2.onWordHook = null
        l.pause(); l.seekTo(at, exact = true); val n = r2.starts().size
        val first = CountDownLatch(1); r2.onWordHook = { first.countDown() }
        l.resume(); assertTrue(first.await(60, TimeUnit.SECONDS)); r2.onWordHook = null
        assertEquals("с паузы", at, r2.starts()[n])
        l.pause(); val k = r2.starts().size; l.resume(); r2.await(); assertEquals("после паузы", rest, r2.starts().drop(k))
    }

    private fun staysPaused(cmd: (SpeechLoop) -> Unit) {
        val r = Rec(); val l = loop(three, r)
        val third = CountDownLatch(1)
        r.onWordHook = { if (r.starts().size >= 3) third.countDown() }
        l.play(0)
        assertTrue(third.await(60, TimeUnit.SECONDS))
        r.onWordHook = null
        val at = l.pause()
        cmd(l)
        val n = r.starts().size
        Thread.sleep(2000)
        assertEquals("на паузе после команды звука нет", n, r.starts().size)
        val want = l.pause()   // начало, с которого пойдет resume
        assertTrue(want >= at)
        l.resume(); r.await()
        assertEquals("продолжение с места команды", reference().first { it >= want }, r.starts()[n])
    }

    /** AudioTrack не создался: ровно один onError, без onEnd, синтез встал, модели отпущены; следующий play читает. */
    @Test fun trackFailureReportsError() {
        val r = Rec(); val l = loop(three, r)
        val factory = l.trackFactory
        l.trackFactory = { throw IllegalStateException("тест: трек не создался") }
        l.play(0)
        assertTrue("onError", r.error.await(30, TimeUnit.SECONDS))
        val t = SystemClock.elapsedRealtime()
        fun synthAlive() = Thread.getAllStackTraces().keys.any { it.name == "player-synth" && it.isAlive }
        while (synthAlive() && SystemClock.elapsedRealtime() - t < 10_000) Thread.sleep(100)
        assertFalse("поток синтеза не встал", synthAlive())
        assertEquals(1, r.errors); assertEquals(0, r.ends)
        assertFalse("модели отпущены", l.holdsModels)
        l.trackFactory = factory
        l.play(0); r.await()
        assertEquals(1, r.ends); assertEquals(1, r.errors)
    }

    private class Late : Rec() {
        @Volatile var after = false
        @Volatile var late = 0
        override fun onWord(bookStart: Int, bookEnd: Int) { if (after) late++; super.onWord(bookStart, bookEnd) }
        override fun onSentence(bookStart: Int, bookEnd: Int) { if (after) late++ }
        override fun onProgress(chars: Int, audioMs: Long) { if (after) late++ }
        override fun onEnd() { if (after) late++; super.onEnd() }
    }

    /** stop из onWord: после него ни одного события старой сессии. */
    @Test fun stopFromOnWordSilencesSession() {
        val r = Late(); val l = loop(three, r)
        val done = CountDownLatch(1)
        r.onWordHook = { if (r.starts().size == 3 && !r.after) { l.stop(); r.after = true; done.countDown() } }
        l.play(0)
        assertTrue(done.await(60, TimeUnit.SECONDS))
        Thread.sleep(1500)
        assertEquals("события после stop", 0, r.late)
    }

    /** seek из onWord: дальше только новое место (слова и предложения не раньше p3, onProgress не больше самого p3: старых кусков нет). */
    @Test fun seekFromOnWordSilencesOldSession() {
        val p3 = three.chapters[0].paras[2].start
        val bad = java.util.concurrent.atomic.AtomicInteger(); val chars = java.util.concurrent.atomic.AtomicInteger()
        val seeked = AtomicBoolean()
        val r = object : Rec() {
            override fun onWord(bookStart: Int, bookEnd: Int) {
                if (seeked.get()) { if (bookStart < p3) bad.incrementAndGet() }
                super.onWord(bookStart, bookEnd)
            }
            override fun onSentence(bookStart: Int, bookEnd: Int) { if (seeked.get() && bookStart < p3) bad.incrementAndGet() }
            override fun onProgress(chars0: Int, audioMs: Long) { if (seeked.get()) chars.addAndGet(chars0) }
        }
        val l = loop(three, r)
        r.onWordHook = { if (r.starts().size == 3 && !seeked.get()) { l.seekTo(p3); seeked.set(true) } }
        l.play(0); r.await()
        assertEquals("события старой сессии после seek", 0, bad.get())
        assertTrue("прочитано знаков $chars", chars.get() in 1..three.chapters[0].paras[2].text.length)
        assertEquals(1, r.ends)
    }

    /** Вывод спит с полным буфером трека: stop и seek сразу ставят старый трек на паузу, не дожидаясь потока. */
    @Test fun closePausesTrackWhileOutputSleeps() {
        for (seek in listOf(false, true)) {
            val r = Rec(); val l = loop(three, r)
            val armed = AtomicBoolean()
            val napped = CountDownLatch(1); val release = CountDownLatch(1)
            l.testNapHook = { if (armed.getAndSet(false)) { napped.countDown(); release.await(10, TimeUnit.SECONDS) } }
            r.onWordHook = { if (napped.count > 0) armed.set(true) }
            l.play(0)
            assertTrue(napped.await(60, TimeUnit.SECONDS))
            val t = l.testTrack()!!
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, t.playState)
            if (seek) l.seekTo(three.chapters[0].paras[2].start) else l.stop()
            assertEquals("seek=$seek: старый трек на паузе до того, как вывод проснулся", AudioTrack.PLAYSTATE_PAUSED, t.playState)
            l.testNapHook = null; r.onWordHook = null
            release.countDown()
            if (seek) r.await()
            l.stop()
        }
    }

    /** AudioTrack с буфером [bufMs], который помнит последнюю громкость, речевые куски (массив, кадр начала с последнего
     * flush) и голову на первой паузе. */
    private class Tap(sr: Int, bufMs: Int) : AudioTrack(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
        AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        maxOf(getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), sr * 2 / 1000 * bufMs), MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE) {
        @Volatile var last = -1f
        @Volatile var pauseHead = -1L
        val speech = java.util.concurrent.CopyOnWriteArrayList<Pair<ShortArray, Long>>()
        private var cur: ShortArray? = null
        private var frames = 0L
        val head get() = playbackHeadPosition.toLong()
        override fun setVolume(gain: Float): Int { last = gain; return super.setVolume(gain) }
        override fun write(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, writeMode: Int): Int {
            if (audioData !== cur) { cur = audioData; if (audioData.any { it.toInt() != 0 }) speech += audioData to frames }
            return super.write(audioData, offsetInShorts, sizeInShorts, writeMode).also { if (it > 0) frames += it }
        }
        override fun pause() { super.pause(); if (pauseHead < 0) pauseHead = head }
        override fun flush() { super.flush(); cur = null; frames = 0 }
    }

    /** Следующий трек [l] - Tap. */
    private fun tap(l: SpeechLoop, bufMs: Int = 1000) = java.util.concurrent.atomic.AtomicReference<Tap>().also { made ->
        l.trackFactory = { sr -> Tap(sr, bufMs).also { made.set(it) } }
    }

    private fun waitFor(what: String, ms: Long = 60_000, ok: () -> Boolean) {
        val t = SystemClock.elapsedRealtime()
        while (!ok()) { assertTrue(what, SystemClock.elapsedRealtime() - t < ms); Thread.sleep(2) }
    }

    /** Приглушение ровно между громкостью трека и его публикацией не теряется. */
    @Test fun volumeSetWhileTrackPublishes() {
        val r = Rec(); val l = loop(three, r)   // громкость 0
        val made = tap(l)
        // смена из другого потока: успевает целиком или ждет публикации
        l.testBeforePublish = { Thread { l.volume = 0.2f }.apply { start(); join(500) } }
        val first = CountDownLatch(1)
        r.onWordHook = { first.countDown() }
        l.play(0)
        assertTrue(first.await(60, TimeUnit.SECONDS))
        assertEquals("громкость трека", 0.2f, made.get().last)
        l.stop()
    }

    private val timerText = "Да. Поздним вечером старый смотритель запер ворота и ушел. Собака лаяла у сарая."

    /** Экран погашен, вывод спит до 200 мс; таймер просит стоп из другого потока посреди сна, когда голова в [atMs] от
     * начала Б (второе предложение timerText). Возвращается после onEnd. */
    private fun timerDuringNap(atMs: Int, check: (SpeechLoop, Rec, Tap, Long) -> Unit) {
        val r = Rec(); val l = loop(doc(listOf(timerText)), r)
        val made = tap(l)
        l.screenOn = false
        val armed = AtomicBoolean()
        val askedAt = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)
        l.testNapHook = {
            val t = made.get()
            val b = t.speech.getOrNull(1)?.second
            if (b != null && !armed.get() && (b - t.head) * 1000 / sr <= 300) {
                armed.set(true)
                // сон начнется за 100 мс до Б и без побудки кончится через 100 мс после
                while ((b - t.head) * 1000 / sr > 100) Thread.sleep(2)
                Thread {
                    Thread.sleep(20)
                    while ((t.head - b) * 1000 / sr < atMs) Thread.sleep(1)
                    askedAt.set((t.head - b) * 1000 / sr)
                    l.stopAtSentenceEnd()
                }.start()
            }
        }
        l.play(0)
        assertTrue("onEnd", r.end.await(60, TimeUnit.SECONDS))
        l.testNapHook = null
        val t = made.get()
        val over = (t.pauseHead - t.speech[1].second) * 1000 / sr
        Log.i(TAG, "таймер во сне: просьба в ${askedAt.get()} мс от Б, пауза в $over мс от Б")
        assertTrue("просьба в ${askedAt.get()} мс от Б", if (atMs < 0) askedAt.get() < 0 else askedAt.get() >= 0)
        Thread.sleep(300)
        check(l, r, t, over)
    }

    /** resume после стопа таймера: первое слово [next], до конца книги, второй onEnd. */
    private fun resumesAt(l: SpeechLoop, r: Rec, next: Int, last: Int) {
        val n = r.starts().size
        r.end = CountDownLatch(1)
        l.resume(); r.await()
        assertEquals("первое слово после resume", next, r.starts()[n])
        assertEquals("до конца книги", last, r.starts().last())
        assertEquals(2, r.ends)
    }

    @Test fun timerRequestWakesNap() = timerDuringNap(-60) { l, r, _, over ->
        val b = timerText.indexOf("Поздним")
        assertEquals("resume с Б", b, l.pause())
        assertTrue("слов Б не было: ${r.starts()}", r.starts().none { it >= b })
        assertTrue("пауза в $over мс от начала Б", over in 0..50)
        resumesAt(l, r, b, timerText.indexOf("сарая"))
    }

    /** Б уже звучит (ни одного слова еще не отмечено): дочитывается Б, стоп перед третьим. */
    @Test fun timerRequestInsideNextSentenceReadsIt() = timerDuringNap(20) { l, r, _, _ ->
        val c = timerText.indexOf("Собака")
        assertEquals("resume с третьего", c, l.pause())
        assertEquals("Б дочитано", timerText.indexOf("ушел"), r.starts().last())
        resumesAt(l, r, c, timerText.indexOf("сарая"))
    }

    /** Экран включили, пока вывод спит: пересчет сна сразу (подсветка), а не через 200 мс. */
    @Test fun screenOnWakesNap() {
        val r = Rec(); val l = loop(three, r); tap(l)
        l.screenOn = false
        val first = CountDownLatch(1); val napped = CountDownLatch(1)
        val woke = java.util.concurrent.atomic.AtomicLong()
        r.onWordHook = { first.countDown() }
        l.testNapHook = { if (first.count == 0L) { if (napped.count > 0) napped.countDown() else woke.compareAndSet(0, SystemClock.elapsedRealtime()) } }
        l.play(0)
        assertTrue(napped.await(60, TimeUnit.SECONDS))
        Thread.sleep(30)
        val t = SystemClock.elapsedRealtime()
        l.screenOn = true
        waitFor("вывод проснулся", 5000) { woke.get() > 0 }
        Log.i(TAG, "screenOn: вывод проснулся через ${woke.get() - t} мс")
        assertTrue("вывод проснулся через ${woke.get() - t} мс", woke.get() - t in 0..80)
        l.stop()
    }

    /** Звучит второе предложение three. */
    private fun inSecond(run: (SpeechLoop, Rec, Int) -> Unit) {
        val s2 = sentences(three, 0)[1]
        val r = Rec(); val l = loop(three, r)
        val second = CountDownLatch(1)
        r.onWordHook = { if (it >= s2) second.countDown() }
        l.play(0)
        assertTrue(second.await(60, TimeUnit.SECONDS))
        run(l, r, s2)
    }

    /** Просьба таймера и пауза: пауза ее выполняет (onEnd один раз), resume читает дальше. */
    @Test fun pauseFulfilsTimerRequest() = inSecond { l, r, s2 ->
        l.stopAtSentenceEnd()
        assertEquals(s2, l.pause())
        assertEquals("onEnd на паузе", 1, r.ends)
        Thread.sleep(300)
        assertEquals("onEnd один раз", 1, r.ends)
        resumesAt(l, r, reference().first { it >= s2 }, reference().last())
    }

    @Test fun timerRequestOnPauseFulfilledAtOnce() = inSecond { l, r, s2 ->
        assertEquals(s2, l.pause())
        l.stopAtSentenceEnd()
        assertEquals("onEnd сразу, звука не ждет", 1, r.ends)
        Thread.sleep(300)
        assertEquals("onEnd один раз", 1, r.ends)
        resumesAt(l, r, reference().first { it >= s2 }, reference().last())
    }

    /** Просьба сразу после resume, звука еще нет: прерванное предложение дочитывается. */
    @Test fun timerRequestRightAfterResumeReadsSentence() = inSecond { l, r, s2 ->
        l.pause(); Thread.sleep(300)
        val n = r.starts().size
        l.resume(); l.stopAtSentenceEnd()
        assertTrue("onEnd", r.end.await(30, TimeUnit.SECONDS))
        val s3 = sentences(three, 0)[2]
        assertEquals("предложение прочитано", reference().filter { it in s2 until s3 }, r.starts().drop(n))
        assertEquals(s3, l.pause())
    }

    /** Глава начинается числом: у его куска слов нет. Пауза на числе - resume повторяет его и ничего не теряет. */
    @Test fun resumeRepeatsLeadingNumber() {
        for (ps in listOf(listOf("12", "Дальше было утро. Потом пришел конец."), listOf("12. Дальше было утро. Потом пришел конец."))) {
            val d = doc(listOf("Первая глава."), ps)
            val r = Rec(); val l = loop(d, r); val made = tap(l)
            val from = d.chapters[1].start
            l.play(from)
            waitFor("звук числа") { l.stats.firstAudioMs >= 0 }
            assertEquals(from, l.pause())
            assertTrue("слов еще не было", r.starts().isEmpty())
            val number = made.get().speech[0].first
            Thread.sleep(300)
            val n = made.get().speech.size
            l.resume(); r.await()
            Log.i(TAG, "число ${ps[0].take(4)}: кусок ${number.size * 1000L / sr} мс, до паузы кусков $n")
            assertSame("$ps: число повторено", number, made.get().speech[n].first)
            val at = d.chapters[1].paras.last().let { it.start + it.text.indexOf("Дальше") }
            assertEquals("$ps: после числа ничего не потеряно", at, r.starts().first())
            assertEquals("$ps", 6, r.starts().size)
            l.stop()
        }
    }

    /** Таймер на числе: следующее уже записано в трек, но не читается. */
    @Test fun timerOnLeadingNumberStopsAfterIt() {
        val d = doc(listOf("12", "Дальше было утро. Потом пришел конец."))
        val r = Rec(); val l = loop(d, r); val made = tap(l)
        l.play(0)
        waitFor("следующий кусок записан") { (made.get()?.speech?.size ?: 0) >= 2 }
        assertTrue("число еще звучит", made.get().head < made.get().speech[1].second)
        l.stopAtSentenceEnd()
        assertTrue("onEnd", r.end.await(30, TimeUnit.SECONDS))
        assertTrue("слов не было: ${r.starts()}", r.starts().isEmpty())
        assertEquals(d.chapters[0].paras[1].start, l.pause())
    }

    /** Таймер: короткое A звучит, начало длинного Б уже записано в трек. Стоп после A, слов Б нет, resume - с Б. */
    @Test fun stopAtSentenceEndStopsAfterHeardSentence() {
        val text = "Да. Поздним вечером старый смотритель запер ворота и долго стоял у калитки, глядя на темную дорогу. Потом ушел."
        val d = doc(listOf(text))
        val b = text.indexOf("Поздним")
        val r = Rec(); val l = loop(d, r)
        val asked = CountDownLatch(1)
        var heardBAtCall = true
        // первый сон вывода после того, как A записан целиком: пишется Б
        l.testNapHook = {
            if (asked.count > 0 && synchronized(r.progress) { r.progress.size } >= 1) {
                heardBAtCall = r.starts().any { it >= b }
                l.stopAtSentenceEnd(); asked.countDown()
            }
        }
        l.play(0)
        assertTrue(asked.await(60, TimeUnit.SECONDS))
        l.testNapHook = null
        assertFalse("стоп попросили до первого слова Б", heardBAtCall)
        assertTrue("onEnd", r.end.await(30, TimeUnit.SECONDS))
        Thread.sleep(1000)
        assertTrue("слов Б не было: ${r.starts()}", r.starts().none { it >= b })
        assertEquals("resume с Б", b, l.pause())
        val n = r.starts().size
        r.end = CountDownLatch(1)
        l.resume(); r.await()
        assertEquals("первое слово после resume", b, r.starts()[n])
        assertEquals(2, r.ends)
    }

    /** Таймер просил стоп, пауза пришла между последним звуком книги и ее концом: onEnd один, конец не теряется. */
    @Test fun pauseAtBookEndGivesOneOnEnd() {
        val d = doc(listOf("Раз и два. Три и четыре."))
        val r = Rec(); val l = loop(d, r)
        l.testBeforeEnd = { l.testBeforeEnd = null; l.stopAtSentenceEnd(); l.pause() }
        l.play(0); r.await()
        Thread.sleep(500)
        assertEquals("onEnd от паузы, второго нет", 1, r.ends)
        assertTrue("сессия на паузе жива", l.active)
        val n = r.starts().size
        r.end = CountDownLatch(1)
        assertTrue(l.resume()); r.await()
        assertEquals("последнее предложение повторено", d.chapters[0].paras[0].text.indexOf("Три"), r.starts()[n])
        assertEquals(2, r.ends)
        assertFalse(l.active)
        assertFalse("продолжать нечего", l.resume())
    }

    /** Движение, пока таймер ждет конца предложения: просьба снята, чтение идет до конца книги. */
    @Test fun cancelStopReadsOn() = inSecond { l, r, _ ->
        l.stopAtSentenceEnd(); l.cancelStop()
        r.await()
        assertEquals(1, r.ends)
        assertEquals(reference(), r.starts())
    }

    /** Фраза таймера звучит между абзацами, слова книги те же и по порядку; снятая фраза не звучит. */
    @Test fun timerPhraseBetweenParagraphs() {
        val want = reference()
        for (cancel in listOf(false, true)) {
            val r = Rec(); val l = loop(three, r); val made = tap(l)
            val p2 = three.chapters[0].paras[1].start
            val first = CountDownLatch(1)
            var before = -1   // кусков речи записано к первому слову второго абзаца
            r.onWordHook = { if (it >= p2 && before < 0) before = made.get().speech.size; first.countDown() }
            l.play(0)
            assertTrue(first.await(60, TimeUnit.SECONDS))
            l.warnTimer(true, if (cancel) 60_000 else 30_000)
            if (cancel) l.warnTimer(false)
            r.await()
            assertEquals(want, r.starts())
            val words = synchronized(r.words) { r.words.toList() }
            val gap = words.first { it.start >= p2 }.at - words.last { it.start < p2 }.at
            Log.i(TAG, "фраза таймера, снята=$cancel: между абзацами $gap мс, кусков $before")
            assertTrue("между абзацами $gap мс", if (cancel) gap < 2500 else gap > 2500)
            l.stop()
        }
    }

    /** Своя фраза посреди чтения: прерванное предложение звучит снова с начала, дальше книга как шла. Переход раньше фразы ее отменяет. */
    @Test fun tellInterruptsAndGoesOn() = readyTape { l, r ->
        val s = sentences(three, 0)[1]
        waitFor("второе предложение") { r.starts().last() > s }
        l.tell("Глава первая. Сорок процентов.")
        fun back() = synchronized(r.words) { r.words.zipWithNext().firstOrNull { (a, b) -> b.start <= a.start } }
        waitFor("снова то же предложение") { back() != null }
        val (last, again) = back()!!
        assertEquals("с начала", l.sentenceStart(last.start), again.start)
        assertTrue("между ними фраза: ${again.at - last.at} мс", again.at - last.at > 1500)
        l.tell("Глава первая."); l.seekTo(0); val m = r.starts().size
        r.await(); assertEquals("без повтора: фразу отменил переход", reference(), r.starts().drop(m).dropWhile { it != 0 })
    }

    /** На паузе фраза звучит своим треком, книга стоит и продолжает со своего места; "продолжить" посреди фразы ее обрывает. */
    @Test fun tellOnPauseStaysPaused() = readyTape { l, r ->
        val at = l.pause(); val made = tap(l); val n = r.starts().size
        val over = CountDownLatch(1); l.tell("Глава первая. Сорок процентов.") { over.countDown() }
        assertTrue(over.await(60, TimeUnit.SECONDS))
        assertTrue("звучала", made.get() != null); assertTrue(l.waiting); assertEquals(at, l.pause()); assertEquals("слов книги нет", n, r.starts().size)
        made.set(null); val cut = CountDownLatch(1); l.tell("Глава первая. Сорок процентов, до конца книги три часа двадцать минут.") { cut.countDown() }
        waitFor("заговорила") { made.get() != null }
        assertTrue(l.resume()); assertTrue("умолкла", cut.await(1500, TimeUnit.MILLISECONDS))
        r.await(); assertEquals("с того же места", at, r.starts()[n])
    }

    @Test fun sentenceArithmetic() {
        val l = loop(three, Rec())
        val a = sentences(three, 0); val b = sentences(three, 1)
        assertEquals(a[1], l.skipFrom(a[0] + 3, 1)); assertEquals(b[0], l.skipFrom(a[2] + 1, 1))
        assertEquals(a[2], l.skipFrom(b[0], -1)); assertEquals(a[0], l.skipFrom(b[1], -10))
        assertEquals(a[1] until a[2], l.sentenceAt(a[1] + 4))
        assertEquals("две назад через абзац", a[1], AwakeMarks.resumeOffset(b[0] + 2, l.startsBack(b[0] + 2, 2), 2))
        assertEquals("до начала книги", a[0], AwakeMarks.resumeOffset(a[1], l.startsBack(a[1], 5), 5))
        assertFalse(l.active)
    }

    /** Простой после чтения: выгружены тройка книги и ее английский клиент, модель чтеца на месте. Play до истечения
     * простоя выгрузку отменяет. То же после автостопа паузы и ошибки вывода. */
    @Test fun idleFreesBookModelsNotReaders() {
        val en = EnglishProxy.suggest(ctx, ""); assumeTrue("нет английского движка", en != null)
        Prefs(ctx).apply { setRule("en_proxy_books", true); enEngine = en!!.pkg; idleOn = true }
        val reader = SileroModels.shared(ctx).apply { ensureLoaded(null) }
        val mine = SileroModels.player(ctx); val english = EnglishProxy.player(ctx)
        val d = doc(listOf("Он сказал: hello my dear friend, how are you. Потом ушел.", P[0], P[1]))
        fun unloaded(what: String) {
            waitFor("$what: тройка книги выгружена", 20_000) { !mine.loaded }
            waitFor("$what: английский клиент книги освобожден", 5_000) { !english.connected }
            assertTrue("$what: модель чтеца на месте", reader.loaded)
        }
        SpeechLoop.testIdleMs = 1500
        try {
            val r = Rec(); val l = loop(d, r)
            fun reading() { l.play(0); waitFor("звучит, английский подключен") { english.connected && l.stats.firstAudioMs >= 0 } }
            reading(); l.stop(); unloaded("стоп")

            reading(); l.stop(); Thread.sleep(500)
            l.play(0); Thread.sleep(3000)
            assertTrue("play до истечения простоя: модель держится", mine.loaded)
            l.stop(); unloaded("стоп после play")

            SpeechLoop.testAutoStopMs = 300
            reading(); l.pause()
            waitFor("автостоп", 5000) { !l.holdsModels }
            unloaded("автостоп")

            val factory = l.trackFactory
            l.trackFactory = { Thread.sleep(3000); throw IllegalStateException("тест: трек не создался") }
            l.play(0)
            assertTrue("onError", r.error.await(30, TimeUnit.SECONDS))
            l.trackFactory = factory
            unloaded("ошибка вывода")
        } finally { SpeechLoop.testIdleMs = null; SpeechLoop.testAutoStopMs = null }
    }

    /** Простой: нулевая задержка посчитана, но моделью успели воспользоваться - выгрузка под ее монитором отказывает. */
    @Test fun idleUnloadRechecksUnderMonitor() {
        val w = Rec(); val l = loop(doc(listOf("Прогрев модели.")), w); l.play(0); w.await(); l.stop()
        val m = SileroModels.player(ctx)
        assertTrue(m.loaded)
        val idle = 60_000L
        val now = SystemClock.elapsedRealtime()
        m.lastUseAt = now - 2 * idle
        assertEquals(0L, SpeechLoop.unloadDelay(now, m.lastUseAt, idle))
        m.lastUseAt = SystemClock.elapsedRealtime()   // звучало между расчетом и выгрузкой
        assertFalse(m.releaseIfIdle(idle))
        assertTrue("модель осталась", m.loaded)
        m.lastUseAt = SystemClock.elapsedRealtime() - 2 * idle
        assertTrue("без свежего запроса выгружает", m.releaseIfIdle(idle))
        assertFalse(m.loaded)
    }

    /** Ничего не вышло прочитать: onError, не onEnd; модели отпущены. Текст книги из сообщения исключения в журнал не попал. */
    @Test fun synthErrorReportedNotEnd() {
        val r = Rec(); val l = loop(three, r)
        val seq = SileroTtsService.journalSeq(); val secret = "смотрительзаперворота${SystemClock.elapsedRealtime()}"
        SynthJob.beforePrepare = { throw IllegalStateException(secret) }
        try {
            l.play(0)
            assertTrue("onError", r.error.await(60, TimeUnit.SECONDS))
        } finally { SynthJob.beforePrepare = null }
        Thread.sleep(500)
        assertEquals("onEnd не было", 0, r.ends)
        assertTrue(r.starts().isEmpty()); assertFalse(l.holdsModels)
        assertTrue("журнал отчета", SileroTtsService.journalSince(seq).none { secret in it })
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "--pid=${android.os.Process.myPid()}", "-s", "${SileroModels.TAG}:*")).inputStream.bufferedReader().readLines()
        assertTrue("logcat пуст", log.any { "плеер: сбой" in it })
        assertEquals("logcat", emptyList<String>(), log.filter { secret in it })
    }

    private val shortText = "Он встал. Над рекой поднимался туман. Собака лаяла у сарая."
    /** Читать shortText и второй абзац; сбой [fault] на вызовах подготовки сегмента [bad] (с 1). [calls]: сколько их было. */
    private fun faulty(bad: IntRange, calls: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(),
                       fault: () -> Throwable = { IllegalStateException("test") }, run: (SpeechLoop, Rec, BookDoc, java.util.concurrent.atomic.AtomicReference<Tap>) -> Unit) {
        val d = doc(listOf(shortText, "Потом пришел сосед."))
        val r = Rec(); val l = loop(d, r); val made = tap(l)
        SynthJob.beforePrepare = { if (calls.incrementAndGet() in bad) throw fault() }
        try { l.play(0); run(l, r, d, made) } finally { SynthJob.beforePrepare = null; l.stop() }
    }
    private val shortWords by lazy {
        val r = Rec(); loop(doc(listOf(shortText, "Потом пришел сосед.")), r).play(0); r.await(); r.starts()
    }

    /** Один сбой: предложение считается снова, все слова один раз. */
    @Test fun failedSentenceRetriedOnce() {
        val want = shortWords
        faulty(2..2) { _, r, _, _ ->
            r.await()
            assertEquals(want, r.starts()); assertTrue(r.skips.isEmpty()); assertEquals(0, r.errors)
        }
    }

    /** Дважды подряд: предложение пропущено, книга идет дальше до конца. */
    @Test fun failedTwiceSkipsSentence() {
        val s2 = shortText.indexOf("Над"); val s3 = shortText.indexOf("Собака")
        val want = shortWords.filter { it !in s2 until s3 }
        faulty(2..3) { _, r, _, _ ->
            r.await()
            assertEquals(want, r.starts()); assertEquals(listOf(s2), r.skips.toList())
            assertEquals(0, r.errors); assertEquals(1, r.ends)
        }
    }

    /** Три предложения подряд: посчитанное доигрывается, звучит фраза об ошибке, один onError и ни одного onEnd. */
    @Test fun threeFailedInRowStop() {
        val s3 = shortText.indexOf("Собака")
        val want = shortWords.filter { it < s3 }
        val d = doc(listOf(shortText, "Потом пришел сосед.", "Он принес газету.", "Больше ничего не было."))
        val r = Rec(); val l = loop(d, r); val made = tap(l)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        SynthJob.beforePrepare = { if (calls.incrementAndGet() in 3..8) throw IllegalStateException("test") }
        try {
            l.play(0)
            assertTrue("onError", r.error.await(60, TimeUnit.SECONDS))
            Thread.sleep(500)
            assertEquals("посчитанное доиграно", want, r.starts())
            assertEquals(listOf(s3, d.chapters[0].paras[1].start, d.chapters[0].paras[2].start), r.skips.toList())
            assertEquals(1, r.errors); assertEquals(0, r.ends)
            assertTrue("фраза об ошибке: кусков речи ${made.get().speech.size}", made.get().speech.size > 2)
            assertFalse(l.active)
        } finally { SynthJob.beforePrepare = null }
    }

    /** Нехватка памяти (в подготовке и в forward): без повтора, посчитанное доиграно. */
    @Test fun outOfMemoryStopsAtOnce() {
        val want = shortWords.filter { it < shortText.indexOf("Над") }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        faulty(2..2, calls, { OutOfMemoryError("test") }) { _, r, _, _ ->
            assertTrue("onError", r.error.await(60, TimeUnit.SECONDS))
            assertEquals(want, r.starts()); assertEquals("повторов нет", 2, calls.get()); assertEquals(0, r.ends); assertEquals(1, r.errors)
        }
        val mels = java.util.concurrent.atomic.AtomicInteger()
        SileroModels.beforeMel = { if (mels.incrementAndGet() == 2) throw OutOfMemoryError("test") }
        try {
            val r = Rec(); loop(doc(listOf(shortText)), r).play(0)
            assertTrue("onError из forward", r.error.await(60, TimeUnit.SECONDS))
            assertEquals(want, r.starts()); assertEquals(2, mels.get())
        } finally { SileroModels.beforeMel = null }
    }

    /** Таймер сработал на последнем предложении перед обрывом: это остановка таймером, об ошибке скажет следующий play. */
    @Test fun timerBeforeBreakIsTimerStop() {
        val want = shortWords.filter { it < shortText.indexOf("Над") }
        faulty(2..9, fault = { OutOfMemoryError("test") }) { l, r, _, _ ->
            l.stopAtSentenceEnd()
            assertTrue("onEnd", r.end.await(60, TimeUnit.SECONDS))
            Thread.sleep(300)
            assertEquals(want, r.starts()); assertEquals(1, r.ends); assertEquals(0, r.errors); assertTrue(l.waiting)
            l.resume()
            assertTrue("onError", r.error.await(30, TimeUnit.SECONDS))
            assertEquals(1, r.errors); assertFalse(l.active)
        }
    }

    /** Свой звук между главами: тем же треком и только когда до главы дочитали подряд. На старте с главы, после перехода и без файла его нет,
     * а слова и места всегда те же, что без него. */
    @Test fun chapterSoundBetweenChapters() {
        val d = doc(listOf("Поздним вечером старый смотритель запер ворота."), listOf("Дальше было утро.", "Птицы пели."), listOf("И снова настал день."))
        val plain = Rec().also { loop(d, it).play(0); it.await() }.starts(); val (second, third) = d.chapters.drop(1).map { it.start }
        val last = plain.last { it < second }
        val dir = File(ctx.cacheDir, "test-sounds"); ChapterSound.testDir = dir
        try {
            val name = ChapterSound.publish(dir, "гонг.wav", ChapterSound.fit(FloatArray(sr * 2) { kotlin.math.sin(it * 0.06f) }, sr))
            PlayerPrefs(ctx).chapterSound = name
            val size = ChapterSound.load(File(dir, name), sr)!!.size
            fun read(what: String, from: Int, times: Int, whole: Boolean = false, run: (SpeechLoop, Rec, () -> Int) -> Unit = { _, _, _ -> }) {
                val r = Rec(); val l = loop(d, r); val made = java.util.concurrent.CopyOnWriteArrayList<Tap>(); l.loadChime()
                l.trackFactory = { sr -> Tap(sr, 200).also { made += it } }   // после перехода трек новый
                fun heard() = made.sumOf { t -> t.speech.count { it.first.size == size } }
                l.play(from); run(l, r, ::heard); r.await()
                assertEquals("$what: сколько раз", times, heard()); assertEquals(what, 0, r.errors); assertEquals("$what: до конца", plain.last(), r.starts().last())
                if (whole) { assertEquals("$what: слова все и по порядку", plain, r.starts()); assertEquals("$what: один трек", 1, l.stats.tracks) }
            }
            read("подряд", 0, 2, whole = true) { l, _, heard ->
                waitFor("звук") { heard() == 1 }; Thread.sleep(700)
                assertEquals("место прежнее", last, l.heardOffset)
            }
            read("с начала главы", second, 1)
            read("переход", 0, 0) { l, r, _ -> waitFor("слово") { r.starts().isNotEmpty() }; l.seekTo(third) }
            read("переход прямо со звука", 0, 1) { l, _, heard -> waitFor("звук") { heard() == 1 }; Thread.sleep(700); l.seekTo(third) }

            val r = Rec(); val l = loop(d, r); val made = tap(l, 200); l.loadChime(); l.play(0)
            fun heard() = made.get()?.speech?.count { it.first.size == size } ?: 0
            waitFor("звук") { heard() == 1 }; Thread.sleep(700)
            assertEquals("пауза на звуке - место в прошлой главе", 0, l.pause()); assertTrue(l.resume()); r.await()
            assertEquals("предложение и звук повторились", 3, heard()); assertEquals(plain.last(), r.starts().last())

            // еще два звука, все по очереди: у каждой главы свой, с третьей - снова первый
            for ((i, sec) in listOf(3, 4).withIndex()) ChapterSound.publish(dir, "ы$i.wav", ChapterSound.fit(FloatArray(sr * sec) { kotlin.math.sin(it * 0.06f) }, sr))
            val sizes = ChapterSound.list(dir).map { ChapterSound.load(File(dir, it), sr)!!.size }; assertEquals(3, sizes.toSet().size)
            PlayerPrefs(ctx).chapterSound = ChapterSound.ALL
            val five = doc(*(1..5).map { listOf("Глава номер $it.") }.toTypedArray()); val rr = Rec(); val ll = loop(five, rr); val t = tap(ll, 200); ll.loadChime(); ll.play(0); rr.await()
            assertEquals(sizes + sizes[0], t.get()!!.speech.map { it.first.size }.filter { it in sizes }.toList())
            PlayerPrefs(ctx).chapterSound = name; for (i in 0..1) File(dir, "ы$i.wav").delete()

            File(dir, name).writeText("не звук"); read("файл испорчен", 0, 0, whole = true)
            File(dir, name).delete(); read("файл пропал", 0, 0, whole = true)
        } finally { ChapterSound.testDir = null; dir.deleteRecursively() }
    }

    /** Таймер продлили на главу, когда доигрывался конец первой, а начало второй уже взято: встать перед третьей. */
    @Test fun chapterStopMovesWhileTailPlays() {
        val d = doc(listOf("Поздним вечером старый смотритель запер ворота."), listOf("Дальше было утро."), listOf("И снова настал день."))
        val r = Rec(); val l = loop(d, r); val last = d.chapters[0].paras[0].text.lastIndexOf(' ') + 1
        l.stopAt = d.chapters[1].start
        r.onWordHook = { if (it == last) l.stopAt = d.chapters[2].start }
        l.play(0); r.await()
        assertEquals(1, r.ends); assertTrue("вторая глава прозвучала", r.starts().any { it >= d.chapters[1].start })
        assertTrue("третья нет", r.starts().none { it >= d.chapters[2].start }); assertEquals(d.chapters[2].start, l.pause())
    }

    /** Встать перед предложением посреди абзаца, в том числе когда оно делит кусок звука с прошлым ("Да. Нет."): из него ни слова,
     * продолжение - с его начала. */
    @Test fun stopBeforeSentenceInsideParagraph() {
        val d = doc(listOf("Поздним вечером смотритель запер ворота. Да. Нет. Собака лаяла у сарая."))
        for (next in sentences(d, 0).drop(1)) {
            val r = Rec(); val l = loop(d, r)
            l.stopAt = next
            l.play(0)
            assertTrue("onEnd", r.end.await(60, TimeUnit.SECONDS)); Thread.sleep(300)
            assertEquals("слова до $next", d.chapters[0].paras[0].text.let { t -> t.indices.filter { it < next && t[it].isLetter() && (it == 0 || t[it - 1] == ' ') } }, r.starts())
            assertTrue(l.waiting); assertEquals(next, l.pause())
            r.end = CountDownLatch(1); l.resume(); r.await()
            assertEquals("продолжает с него", next, r.starts().first { it >= next })
        }
    }

    /** "До конца главы", а следующая глава обрывается на первом же предложении: глава дочитана, это остановка таймером. */
    @Test fun chapterEndBeforeBreakIsTimerStop() {
        val d = doc(listOf("Раз и два."), listOf("Дальше было утро."))
        val next = d.chapters[1].start
        val calls = java.util.concurrent.atomic.AtomicInteger()
        SynthJob.beforePrepare = { if (calls.incrementAndGet() > 1) throw OutOfMemoryError("test") }
        try {
            val r = Rec(); val l = loop(d, r)
            l.stopAt = next
            l.play(0)
            assertTrue("onEnd", r.end.await(60, TimeUnit.SECONDS))
            Thread.sleep(300)
            assertEquals(1, r.ends); assertEquals(0, r.errors); assertTrue(l.waiting)
            assertEquals("место - следующая глава", next, l.pause())
            l.resume()
            assertTrue("onError", r.error.await(30, TimeUnit.SECONDS))
        } finally { SynthJob.beforePrepare = null }
    }

    /** Нехватка памяти на фразе таймера: фразы нет, процесс жив. */
    @Test fun timerPhraseFailureIsQuiet() {
        val called = CountDownLatch(1)
        SynthJob.beforePrepare = { called.countDown(); throw OutOfMemoryError("test") }
        try {
            loop(three, Rec()).warnTimer(true)
            assertTrue(called.await(60, TimeUnit.SECONDS)); Thread.sleep(500)
        } finally { SynthJob.beforePrepare = null }
    }

    /** Подробный журнал включен, а книги в нем нет: ни как пришла, ни с ударениями. */
    @Test fun verboseLogHasNoBookText() {
        Prefs(ctx).setRule("verbose_log", true)
        val seq = SileroTtsService.journalSeq()
        val r = Rec(); loop(doc(listOf("Почтальон пришел.")), r).play(0); r.await()
        val log = SileroTtsService.journalSince(seq)
        assertTrue("журнал пуст", log.isNotEmpty())
        assertEquals(emptyList<String>(), log.filter { "очтал" in it || "ришел" in it || "ришёл" in it })
    }

    /** "До конца главы", а следующая начинается числом: ни звука ее до resume, resume начинает с числа. */
    @Test fun chapterEndBeforeNumberTitle() {
        val d = doc(listOf("Раз и два."), listOf("12", "Дальше было утро."))
        val next = d.chapters[1].start
        val r = Rec(); val l = loop(d, r)
        l.stopAt = next
        l.play(0)
        assertTrue("onEnd", r.end.await(60, TimeUnit.SECONDS))
        Thread.sleep(500)
        assertTrue(r.numbers.isEmpty())   // число звучало бы сюда
        assertEquals(next, l.pause())
        r.end = CountDownLatch(1)
        l.resume(); r.await()
        assertEquals(listOf(next), r.numbers.toList())
        assertEquals(d.chapters[1].paras[1].start, r.starts().first { it >= next })
    }

    /** Последнее слово книги без точки звучит один раз, и книга кончается. */
    @Test fun lastWordWithoutPeriod() {
        val d = doc(listOf("Собака лаяла у сарая.", "Потом все стихло"))
        val r = Rec(); loop(d, r).play(0); r.await()
        Thread.sleep(500)
        assertEquals(1, r.ends)
        val last = d.chapters[0].paras[1].let { it.start + it.text.indexOf("стихло") }
        assertEquals(1, r.starts().count { it == last }); assertEquals(last, r.starts().last())
    }

    /** Пауза на последней короткой фразе: после нее звука меньше буфера трека, а книга все равно договаривает и кончается. */
    @Test fun shortTailAfterResumeEnds() {
        val r = Rec(); val l = loop(doc(listOf("Да.")), r); tap(l, 3000)
        val first = CountDownLatch(1); r.onWordHook = { first.countDown() }
        l.play(0)
        assertTrue("звучит сразу", first.await(30, TimeUnit.SECONDS))
        l.pause(); l.resume()
        r.await(30)
        assertEquals(listOf(0, 0), r.starts()); assertEquals(1, r.ends)
    }

    /** Последняя короткая фраза посчитана через полторы секунды после недобора: трек снова ждет полного буфера, а она звучит. */
    @Test fun shortTailAfterUnderrunEnds() {
        val d = doc(listOf(P[0], "Да.")); val last = d.chapters[0].paras[1].start
        val r = Rec(); val l = loop(d, r); tap(l, 3000)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        SynthJob.beforePrepare = {
            if (calls.incrementAndGet() == 4) { waitFor("недобор", 60_000) { l.stats.underruns > 0 }; Thread.sleep(1500) }
        }
        try {
            l.play(0); r.await(90)
        } finally { SynthJob.beforePrepare = null }
        assertEquals("недобор перед последней фразой", 1, l.stats.underruns)
        assertEquals("последняя фраза прозвучала", last, r.starts().last()); assertEquals(1, r.ends)
    }

    /** Вывод встал: голова стоит, буфер на [bufMs] заполняется и больше не берет. */
    private class Stuck(sr: Int, bufMs: Int) : AudioTrack(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
        AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        sr * 2 * bufMs / 1000, MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE) {
        private var free = bufferSizeInFrames
        override fun getPlaybackHeadPosition() = 0
        override fun write(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, writeMode: Int) = minOf(free, sizeInShorts).also { free -= it }
    }

    /** Вывод встал на последнем хвосте: книга не висит, конец приходит. */
    @Test fun stuckTrackStillEnds() {
        val r = Rec(); val l = loop(doc(listOf("Да.")), r)
        l.trackFactory = { Stuck(it, 5000) }
        l.play(0); r.await(40)
        assertEquals(1, r.ends); assertEquals(0, r.errors)
    }

    /** Вывод встал посреди книги: ошибка, а не вечное ожидание с занятыми моделями и WakeLock. */
    @Test fun stuckTrackMidBookFails() {
        val r = Rec(); val l = loop(three, r)
        l.trackFactory = { Stuck(it, 500) }
        l.play(0)
        assertTrue("ошибка не пришла", r.error.await(40, TimeUnit.SECONDS))
        waitFor("модели отпущены", 5000) { !l.holdsModels }
        assertEquals(0, r.ends)
    }

    /** На темпе 3.0 звучит каждая короткая фраза, отдельным абзацем и подряд. */
    @Test fun shortPhrasesAtTripleTempo() {
        val d = doc(listOf("Да.", "Нет.", "Вы.", "Да. Нет. Вы."))
        val r = Rec(); val l = loop(d, r); val made = tap(l)
        l.tempo = 3f
        l.play(0); r.await()
        val ms = made.get().speech.map { (pcm, _) -> pcm.count { kotlin.math.abs(it.toInt()) > 300 } * 1000 / sr }
        Log.i(TAG, "короткие фразы, темп 3.0: слышно мс по кускам $ms")
        assertEquals("слова", 6, r.starts().size)
        assertEquals("куски", 6, ms.size)
        assertTrue("слышно мс по кускам $ms", ms.all { it >= 30 })
    }

    /** Пауза сводит громкость трека в ноль, продолжение возвращает ее, даже если менялась на паузе. */
    @Test fun pauseFadesAndResumeRestoresVolume() = inSecondTapped { l, made ->
        l.pause()
        assertEquals("перед паузой трека", 0f, made.get().last, 0f)
        l.volume = 0.001f
        val n = made.get().speech.size
        l.resume(); waitFor("звучит") { made.get().speech.size > n }
        assertEquals(0.001f, made.get().last, 0f)
        l.stop()
    }
    /** Громкость книги действует посреди звучащего куска: остаток того же куска пишется громче, сначала он не начинается. */
    @Test fun loudnessChangesInsideChunk() = inSecondTapped { l, made ->
        val tap = made.get(); val n = tap.speech.size; val (was, from) = tap.speech.last()
        l.sound = BookSound(3f)
        waitFor("громче") { tap.speech.size > n }
        val (now, at) = tap.speech[n]
        fun peak(a: ShortArray) = a.maxOf { kotlin.math.abs(it.toInt()) }
        assertEquals("тот же кусок", was.size, now.size); assertTrue("с того же места: $at", at in from + 1 until from + was.size)
        assertTrue("${peak(was)} и ${peak(now)}", peak(now) > peak(was)); assertTrue(peak(now) <= 32767 * 0.971)
        l.stop()
    }
    private fun inSecondTapped(run: (SpeechLoop, java.util.concurrent.atomic.AtomicReference<Tap>) -> Unit) {
        val r = Rec(); val l = loop(three, r); val made = tap(l)
        val first = CountDownLatch(1); r.onWordHook = { first.countDown() }
        l.volume = 0.0001f; l.play(0)
        assertTrue(first.await(60, TimeUnit.SECONDS))
        run(l, made)
    }

    /** Число отдельным предложением: слов у него нет, а место есть. Таймер в первом предложении встает до числа, resume - с
     * числа, пауза на числе - на нем же. */
    @Test fun numberSentenceHasPlace() {
        val text = "Собака лаяла у сарая. 12. Дальше было утро."
        val d = doc(listOf(text)); val at = text.indexOf("12")
        assertTrue("12 своим предложением", at in sentences(d, 0))
        val r = Rec(); val l = loop(d, r); val made = tap(l)
        val first = CountDownLatch(1)
        r.onWordHook = { first.countDown() }
        l.play(0)
        assertTrue(first.await(60, TimeUnit.SECONDS))
        l.stopAtSentenceEnd()
        assertTrue("onEnd", r.end.await(30, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals("стоп перед числом", at, l.pause())
        assertTrue("число не прозвучало", r.numbers.isEmpty())
        l.resume()
        waitFor("число") { r.numbers.isNotEmpty() }
        assertEquals(at, r.numbers[0]); assertEquals(at, l.heardOffset)
        assertEquals("пауза на числе", at, l.pause())
        Thread.sleep(300)
        val n = made.get().speech.size
        r.end = CountDownLatch(1)
        l.resume(); r.await()
        assertEquals("число повторено", 2, r.numbers.size)
        assertTrue(made.get().speech.size >= n + 2)
        assertEquals(text.indexOf("Дальше"), r.starts().first { it > at })
    }

    @Test fun staleRangeIgnoredAfterSeek() {
        val p3 = three.chapters[0].paras[2].start
        val want = reference().first { it >= p3 }
        val r = Rec(); val l = loop(three, r)
        val first = CountDownLatch(1)
        r.onWordHook = { first.countDown() }
        l.play(0)
        assertTrue(first.await(60, TimeUnit.SECONDS))
        l.seekTo(p3)
        val n = r.starts().size
        r.await()
        val after = r.starts().drop(n)
        assertEquals("после seek первое слово - начало абзаца", want, after.first())
        assertTrue("слова старой задачи после seek: $after", after.all { it >= p3 })
    }

    private val mels get() = SileroModels.melCalls.get()

    /** Книга [d] звучит с начала и посчитана до конца: дальше синтезу делать нечего. */
    private fun readyTape(d: BookDoc = three, run: (SpeechLoop, Rec) -> Unit) {
        val want = if (d === three) reference() else null
        val r = Rec(); val l = loop(d, r)
        l.play(0)
        waitFor("звучит") { r.starts().isNotEmpty() }
        waitFor("посчитано до конца") { Thread.getAllStackTraces().keys.none { it.name == "player-synth" && it.isAlive } }
        assertTrue("книга не кончилась раньше", want == null || r.starts().size < want.size)
        run(l, r)
        l.stop()
    }

    /** Переход [go], который должен зазвучать с ленты: сразу и без единого mel. Сколько слов было до него. */
    private fun fromTape(what: String, l: SpeechLoop, r: Rec, go: () -> Unit): Int {
        val m = mels; val g = l.generation
        go()
        val n = r.starts().size
        assertTrue("$what: поколение", l.generation > g)
        waitFor("$what: звук", 5000) { l.stats.firstAudioMs >= 0 }
        Log.i(TAG, "$what: звук через ${l.stats.firstAudioMs} мс, с ленты ${l.stats.fromTape}")
        assertTrue("$what: с ленты", l.stats.fromTape); assertEquals("$what: mel", m, mels)
        assertTrue("$what: звук через ${l.stats.firstAudioMs} мс", l.stats.firstAudioMs < 300)
        return n
    }

    /** Назад на 1 и 3 предложения и вперед на готовое: без синтеза, сразу; дальше до конца книги без повторов и дыр. */
    @Test fun movesAlongTape() = readyTape { l, r ->
        val m = mels
        for ((what, by) in listOf("вперед на 4" to 4, "назад на 1" to -1, "назад на 3" to -3, "вперед на 5" to 5, "назад на 2" to -2)) {
            val to = l.skipFrom(l.heardOffset, by)
            val n = fromTape(what, l, r) { l.play(to) }
            waitFor("$what: слова") { r.starts().size >= n + 2 }
            assertEquals(what, reference().filter { it >= to }.take(2), r.starts().drop(n).take(2))
        }
        val to = l.skipFrom(l.heardOffset, -2); val n = fromTape("последний", l, r) { l.play(to) }
        r.await()
        assertEquals("до конца без повторов и дыр", reference().filter { it >= to }, r.starts().drop(n))
        assertEquals("ничего не считалось заново", m, mels); assertEquals(1, r.ends); assertEquals(0, l.stats.underruns)
    }

    /** Переход из onWord (поток вывода, под замком): событий прежнего места нет, прочитано с новой цели до конца. */
    @Test fun moveFromOnWordAlongTape() = readyTape { l, r ->
        val last = sentences(three, 2)[0]
        val once = AtomicBoolean()
        r.onWordHook = { if (it >= last && !once.getAndSet(true)) l.play(0) }
        r.await()
        assertEquals(reference().filter { it <= reference().first { w -> w >= last } } + reference(), r.starts())
        assertTrue(l.stats.fromTape); assertEquals(1, r.ends)
    }

    /** На паузе (экран включен и погашен: запас ноль): переход без звука, resume с новой цели, без синтеза. */
    @Test fun moveOnPauseThenResume() {
        for (screen in listOf(true, false)) readyTape { l, r ->
            l.play(l.skipFrom(l.heardOffset, 4)); waitFor("слово") { l.stats.firstAudioMs >= 0 }
            l.screenOn = screen
            l.pause()
            val m = mels
            val to = l.skipFrom(l.heardOffset, -2)
            l.seekTo(to)
            val n = r.starts().size
            Thread.sleep(700)
            assertEquals("звука нет", n, r.starts().size); assertTrue(l.waiting); assertEquals("место паузы", to, l.pause())
            l.resume()
            waitFor("звук") { l.stats.resumeAudioMs >= 0 }
            Log.i(TAG, "переход на паузе, экран $screen: resume -> звук ${l.stats.resumeAudioMs} мс")
            // экран погашен: вывод спит до 200 мс, на столько же позже замечает уже идущий звук
            assertTrue("${l.stats.resumeAudioMs} мс", l.stats.resumeAudioMs < if (screen) 300 else 500)
            r.await()
            assertEquals(reference().filter { it >= to }, r.starts().drop(n)); assertEquals("mel", m, mels)
        }
    }

    /** После перехода назад: пауза повторяет предложение, таймер дочитывает то, что звучит, и resume идет дальше. */
    @Test fun pauseAndTimerAfterMoveBack() = readyTape { l, r ->
        val s2 = sentences(three, 0)[1]; val s3 = sentences(three, 0)[2]
        l.play(sentences(three, 1)[1]); waitFor("вперед") { l.stats.firstAudioMs >= 0 }
        var n = fromTape("назад", l, r) { l.play(s2) }
        waitFor("второе слово") { r.starts().size >= n + 2 }
        assertEquals("пауза в том же предложении", s2, l.pause())
        n = r.starts().size
        l.resume(); waitFor("повтор") { r.starts().size > n }
        l.stopAtSentenceEnd()
        assertTrue("onEnd", r.end.await(30, TimeUnit.SECONDS))
        assertEquals("предложение с начала до конца", reference().filter { it in s2 until s3 }, r.starts().drop(n))
        assertEquals(s3, l.pause())
        resumesAt(l, r, s3, reference().last())
    }

    /** "До конца главы" после возврата из следующей главы: стоп на той же границе. */
    @Test fun chapterEndAfterMoveBack() {
        val d = doc(listOf("Раз и два. Три и четыре."), listOf("Дальше было утро. Потом пришел день."))
        val next = d.chapters[1].start
        readyTape(d) { l, r ->
            l.play(next); waitFor("вторая глава") { l.heardOffset >= next && l.stats.firstAudioMs >= 0 }
            l.stopAt = next
            val n = fromTape("назад через главу", l, r) { l.play(d.chapters[0].paras[0].text.indexOf("Три")) }
            assertTrue("onEnd", r.end.await(30, TimeUnit.SECONDS))
            assertTrue("следующая глава не началась", r.starts().drop(n).all { it < next }); assertEquals(next, l.pause())
        }
    }

    /** Цель за краем посчитанного: прежнее чтение отменено, звучит сразу она, пропущенного не слышно. */
    @Test fun moveBeyondTapeStartsAnew() {
        val d = doc(List(12) { P[it % 3] })
        val r = Rec(); val l = loop(d, r, 3000)
        l.play(0); waitFor("звучит") { r.starts().isNotEmpty() }
        val to = d.chapters[0].paras[8].start; val m = mels
        l.play(to)
        val n = r.starts().size
        waitFor("слово цели") { r.starts().size > n }
        Log.i(TAG, "за край: звук через ${l.stats.firstAudioMs} мс, mel ${mels - m}")
        assertFalse(l.stats.fromTape)
        assertEquals("первое слово цели", to, r.starts()[n])
        assertTrue("промежуток не считался: mel ${mels - m}", mels - m <= 6)
        l.stop()
    }

    /** Десять быстрых "вперед": звучит только последняя цель, на промежуточные синтез не тратится. */
    @Test fun tenQuickForwards() {
        val d = doc(List(12) { P[it % 3] })
        val r = Rec(); val l = loop(d, r, 3000)
        l.play(0); waitFor("звучит") { r.starts().isNotEmpty() }
        val to = l.skipFrom(l.heardOffset, 10); val m = mels
        repeat(10) { l.play(l.skipFrom(l.heardOffset, 1)) }
        val n = r.starts().size
        assertEquals("цель", to, l.heardOffset)
        waitFor("слово цели") { r.starts().size > n }
        Log.i(TAG, "десять вперед: звук через ${l.stats.firstAudioMs} мс, mel ${mels - m}")
        assertTrue("первое слово ${r.starts()[n]} не раньше $to", r.starts()[n] in to until l.skipFrom(to, 1))
        assertTrue("лишний синтез: mel ${mels - m}", mels - m <= 6)
        l.stop()
    }

    /** Третье предложение считается ([hold] держит его), второе готово, звучит первое. */
    private fun thirdInWork(run: (SpeechLoop, Rec, java.util.concurrent.atomic.AtomicInteger, () -> Unit) -> Unit) {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val reached = CountDownLatch(1); val hold = CountDownLatch(1)
        val r = Rec(); val l = loop(doc(listOf(shortText, "Потом пришел сосед.")), r)
        SynthJob.beforePrepare = { if (calls.incrementAndGet() == 3) { reached.countDown(); hold.await(30, TimeUnit.SECONDS) } }
        try {
            l.play(0)
            assertTrue(reached.await(60, TimeUnit.SECONDS)); Thread.sleep(300)
            run(l, r, calls) { hold.countDown() }
        } finally { hold.countDown(); SynthJob.beforePrepare = null; l.stop() }
    }

    /** Вперед на предложение, которое уже считается: его ждут, а не считают заново. */
    @Test fun moveToSentenceInWorkWaits() {
        val want = shortWords.filter { it >= shortText.indexOf("Собака") }
        thirdInWork { l, r, calls, go ->
            l.play(shortText.indexOf("Собака"))
            val n = r.starts().size
            Thread.sleep(300); assertEquals("ждет", n, r.starts().size)
            go(); r.await()
            assertEquals(want, r.starts().drop(n)); assertEquals("предложений посчитано", 4, calls.get())
            assertFalse(l.stats.fromTape); assertEquals(1, r.ends)
        }
    }

    /** Ждали предложение, а оно дважды не вышло: чтение начинается с него заново само. Просьба таймера и отсчет задержки прежние. */
    @Test fun failedWhileWaitedKeepsTimer() {
        val s3 = shortText.indexOf("Собака"); val calls = java.util.concurrent.atomic.AtomicInteger()
        val reached = CountDownLatch(1); val hold = CountDownLatch(1)
        val d = doc(listOf(shortText, "Потом пришел сосед.")); val r = Rec(); val l = loop(d, r)
        SynthJob.beforePrepare = {
            val c = calls.incrementAndGet()
            if (c == 3) { reached.countDown(); hold.await(30, TimeUnit.SECONDS) }
            if (c in 3..4) throw IllegalStateException("test")
        }
        try {
            l.play(0)
            assertTrue(reached.await(60, TimeUnit.SECONDS)); Thread.sleep(300)
            val seq = SileroTtsService.journalSeq()
            l.play(s3); l.stopAtSentenceEnd()
            val n = r.starts().size
            Thread.sleep(1000); hold.countDown()
            assertTrue("onEnd", r.end.await(30, TimeUnit.SECONDS))
            assertEquals("прочитано только оно", shortWords.filter { it in s3 until d.chapters[0].paras[1].start }, r.starts().drop(n))
            assertEquals(d.chapters[0].paras[1].start, l.pause()); assertTrue(l.waiting)
            assertTrue("задержка от команды: ${l.stats.firstAudioMs} мс", l.stats.firstAudioMs >= 1000)
            assertEquals("строка перехода одна", 1, SileroTtsService.journalSince(seq).count { "плеер: переход" in it })
        } finally { hold.countDown(); SynthJob.beforePrepare = null; l.stop() }
    }

    /** Лента кончается внутри длинной сноски: следующее предложение не ждет, пока она досчитается. */
    @Test fun moveOverNoteInWorkDoesNotWait() {
        PlayerPrefs(ctx).footnotes = true
        val text = "Собака лаяла у сарая[1]. Потом ушла."; val at = text.indexOf("]") + 1
        val note = Para(ParaKind.TEXT, List(5) { P[it % 3] }.joinToString(" "), emptyList(), emptyList(), 0)
        val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, text, emptyList(), listOf(NoteRef(at, "n1", "[1]")), 0)))), mapOf("n1" to listOf(note)), null)
        val calls = java.util.concurrent.atomic.AtomicInteger(); val reached = CountDownLatch(1); val hold = CountDownLatch(1)
        val r = Rec(); val l = loop(d, r)
        SynthJob.beforePrepare = { if (calls.incrementAndGet() == 5) { reached.countDown(); hold.await(30, TimeUnit.SECONDS) } }
        try {
            l.play(0)
            assertTrue(reached.await(60, TimeUnit.SECONDS)); Thread.sleep(300)
            l.play(text.indexOf("Потом"))
            val n = r.starts().size
            hold.countDown(); r.await()
            assertEquals(listOf(text.indexOf("Потом"), text.indexOf("ушла")), r.starts().drop(n))
            assertTrue("сноска досчитывалась: ${calls.get()}", calls.get() <= 7)
        } finally { hold.countDown(); SynthJob.beforePrepare = null; l.stop() }
    }

    /** Последний готовый кусок: звучит сразу, хотя следующего нет; ожидаемый недобор за медленный синтез не считается. */
    @Test fun moveToLastReadyPlaysAtOnce() {
        val s2 = shortText.indexOf("Над"); val want = shortWords.filter { it >= s2 }
        thirdInWork { l, r, calls, go ->
            val n = fromTape("на край", l, r) { l.play(s2) }
            waitFor("предложение дочитано") { r.starts().size == n + 4 }; Thread.sleep(1500)
            go(); r.await()
            assertEquals(want, r.starts().drop(n)); assertEquals(4, calls.get()); assertEquals(0, l.stats.underruns)
        }
    }

    /** Пропущенное после сбоев: переход на него пробует снова, и теперь оно звучит. */
    @Test fun moveToSkippedTriesAgain() {
        val s2 = shortText.indexOf("Над"); val want = shortWords.filter { it >= s2 }
        faulty(2..3) { l, r, _, _ ->
            waitFor("пропуск") { r.skips.isNotEmpty() }
            l.play(s2)
            val n = r.starts().size
            r.await()
            assertEquals(want, r.starts().drop(n)); assertFalse(l.stats.fromTape)
        }
    }

    /** Правка склеила два предложения в один кусок: переход на второе - с его первого слова, без синтеза. После refresh с новой
     * правкой лента не годится. */
    @Test fun moveInsideChunkAndRefresh() {
        val text = "Он встал. Поздним вечером старый смотритель запер ворота. Над рекой медленно поднимался густой белый туман. Собака спала."
        val dot = text.indexOf(". Над"); val s2 = text.indexOf("Над")
        val edits = java.util.concurrent.atomic.AtomicReference(listOf(ParaEdit(0, dot, dot + 1, ",")))
        val r = Rec()
        val l = SpeechLoop(ctx, doc(listOf(text)), PlayerPrefs(ctx), { edits.get() }, r).also { it.volume = 0f; r.loop = it; loops += it }
        l.play(0); waitFor("звучит") { r.starts().isNotEmpty() }
        waitFor("посчитано") { Thread.getAllStackTraces().keys.none { it.name == "player-synth" && it.isAlive } }
        val n = fromTape("внутрь куска", l, r) { l.play(s2) }
        waitFor("слова") { r.starts().size >= n + 3 }
        assertEquals(listOf(s2, text.indexOf("рекой"), text.indexOf("медленно")), r.starts().drop(n).take(3))
        val m = mels; val seq = SileroTtsService.journalSeq()
        edits.set(emptyList()); l.refresh()
        val k = r.starts().size
        r.await()
        assertEquals("refresh не переход", 0, SileroTtsService.journalSince(seq).count { "плеер: переход" in it })
        assertTrue("посчитано заново", mels > m); assertFalse(l.stats.fromTape)
        assertEquals("с того же предложения", s2, r.starts()[k]); assertEquals(text.indexOf("спала"), r.starts().last())
    }

    /** Из сноски к тексту за ней: с ленты, сноска не повторяется. */
    @Test fun moveAfterNoteAlongTape() {
        PlayerPrefs(ctx).footnotes = true
        val text = "Собака лаяла у сарая. Потом ушла."; val at = "Собака".length
        val note = Para(ParaKind.TEXT, "Очень длинная сноска про старого смотрителя. В ней много предложений.", emptyList(), emptyList(), 0)
        val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, text, emptyList(), listOf(NoteRef(at, "n1", "")), 0)))), mapOf("n1" to listOf(note)), null)
        readyTape(d) { l, r ->
            waitFor("сноска звучит") { l.inNote == at }
            val n = fromTape("за сноску", l, r) { l.playAfterNote(at) }
            r.await()
            assertEquals(listOf("лаяла", "у", "сарая", "Потом", "ушла").map { text.indexOf(it) }, r.starts().drop(n))
        }
    }

    private val long = "Поздним вечером, когда над рекой уже поднимался густой белый туман и собаки в деревне наконец замолчали, старый смотритель " +
        "медленно обошел весь двор, запер тяжелые ворота, проверил замок и еще долго стоял у калитки, глядя на темную дорогу."
    private fun out(line: String) { Log.i(TAG, line); InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "$line\n") }) }

    /** Галку "читать сноски" сняли или поставили на ходу: звучащее предложение не прерывается, следующие уже по-новому. */
    @Test fun notesToggleKeepsSentence() {
        val text = "$long Потом сторож ушел. Кошка спала."; val a = long.length + 1; val mark = text.indexOf("сторож") + 6
        val note = Para(ParaKind.TEXT, "Имя старого сторожа.", emptyList(), emptyList(), 0)
        val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, text, emptyList(), listOf(NoteRef(mark, "n1", "")), 0)))), mapOf("n1" to listOf(note)), null)
        val p = PlayerPrefs(ctx)
        for (on in listOf(false, true)) {
            p.footnotes = !on
            readyTape(d) { l, r ->
                assertTrue("уже второе предложение", r.starts().last() < a)
                val g = l.generation; val m = mels
                p.footnotes = on; l.notesChanged(); r.await()
                val s = r.starts()
                assertEquals("чтение не начинали заново", g, l.generation); assertTrue("дальше посчитано заново", mels > m)
                assertEquals("слова подряд, без повторов: $s", s.sorted(), s)
                assertEquals("сноска: $on", on, mark in r.numbers); assertEquals(1, s.count { it == 0 })
                assertEquals(text.indexOf("спала"), s.last())
            }
        }
    }

    /** Голос сноски сменили на ходу: место и порядок слов прежние, посчитано заново, а ключ готового звука другой только у абзаца со сноской. */
    @Test fun noteVoiceOnTheGo() {
        val first = "Ночь прошла спокойно. Утром он подошёл к замку[1] и постучал. Ворота открыл старик."; val next = first.length + 1
        val d = BookDoc("", "", "ru", listOf(Chapter("", listOf(
            Para(ParaKind.TEXT, first, emptyList(), listOf(NoteRef(first.indexOf(']') + 1, "n", "[1]")), 0),
            Para(ParaKind.TEXT, "Во дворе лаяла собака.", emptyList(), emptyList(), next)))), mapOf("n" to listOf(Para(ParaKind.TEXT, "Замок стоял на горе.", emptyList(), emptyList(), 0))), null)
        val p = PlayerPrefs(ctx); p.footnotes = true; p.noteVoice = ""; p.noteTempo = 1f; p.notePitch = 1f
        val synth = BookSynth(ctx, d, Prefs(ctx), Prefs(ctx).sampleRate, { true }, { emptyList() }, { null }, LoopStats())
        val was = listOf(synth.key(0), synth.key(1))
        try {
            readyTape(d) { l, r ->
                val g = l.generation; val m = mels
                p.notePitch = 0.8f; p.noteTempo = 1.2f
                assertNotEquals(was[0], synth.key(0)); assertEquals("у абзаца без сносок ключ прежний", was[1], synth.key(1))
                l.notesChanged(); r.await(); val s = r.starts()
                assertEquals("чтение не начинали заново", g, l.generation); assertTrue("дальше посчитано заново", mels > m)
                assertEquals("слова подряд: $s", s.sorted(), s); assertTrue("сноска прочитана", first.indexOf(']') + 1 in r.numbers); assertEquals(next + "Во дворе лаяла ".length, s.last())
            }
        } finally { p.noteTempo = 1f; p.notePitch = 1f }
    }

    /** Свои паузы и высота вместо общих: сначала те же, что звучали; сменили на ходу - действуют со следующего предложения, чтение не
     * начинается заново, а готовый звук книги по прежним не годится. */
    @Test fun ownToneOnTheGo() {
        player.edit().remove("engineTone").remove("pitch").commit()
        val p = PlayerPrefs(ctx); val common = Prefs(ctx).tone
        p.engineTone = false; assertEquals("начинают с общих", common, p.tone)
        val synth = BookSynth(ctx, three, Prefs(ctx), Prefs(ctx).sampleRate, { false }, { emptyList() }, { null }, LoopStats())
        val was = synth.sound(); p.engineTone = true; assertEquals("звук тот же", was, synth.sound()); p.engineTone = false
        readyTape { l, r ->
            val g = l.generation; val p2 = three.chapters[0].paras[1].start
            p.pauseParagraph = 2500; p.pitch = 1.2f; assertNotEquals(was, synth.sound()); l.notesChanged(); r.await()
            assertEquals("слова книги все и по порядку", reference(), r.starts()); assertEquals("чтение не начинали заново", g, l.generation)
            val words = synchronized(r.words) { r.words.toList() }
            val gap = words.first { it.start >= p2 }.at - words.last { it.start < p2 }.at
            assertTrue("пауза после абзаца: $gap мс", gap > 2500)
        }
        p.engineTone = true; assertEquals("вернули общие", common, p.tone); p.engineTone = false; assertEquals("свои помнятся", 2500, p.pauseParagraph)
    }

    /** Двадцать секунд тишины после предложения: пауза, переход, таймер и смена самой паузы ее не пережидают, вывод не считает себя
     * вставшим, а следующая фраза к концу тишины готова. */
    @Test fun longPauseIsNotWaitedOut() {
        val all = reference(); val s = sentences(three, 0); val end = all.last { it < s[1] }
        val p = PlayerPrefs(ctx); p.engineTone = false
        fun silent(what: String, run: (SpeechLoop, Rec) -> Unit) {
            p.pauseSentence = PlayerPrefs.LONG_PAUSE
            val r = Rec(); val l = loop(three, r); l.play(0)
            waitFor("$what: первое предложение") { end in r.starts() }; Thread.sleep(3000)
            assertEquals("$what: тишина", end, r.starts().last()); assertEquals("$what: место прежнее", end, l.heardOffset)
            assertTrue("$what: следующая фраза готова", l.aheadMs > 500)
            run(l, r)
            assertEquals(what, 0, r.errors); assertEquals(what, 0, l.stats.underruns); l.stop()
        }
        silent("переход") { l, r -> l.seekTo(s[2]); waitFor("переход", 8000) { r.starts().last() >= s[2] } }
        silent("пауза") { l, r ->
            val n = r.starts().size; assertEquals("вернется к началу услышанного", s[0], l.pause()); assertTrue(l.waiting)
            assertTrue(l.resume()); waitFor("снова звучит", 8000) { r.starts().size > n }
        }
        silent("таймер") { l, r ->
            val n = r.starts().size; l.stopAtSentenceEnd(); waitFor("встала", 3000) { r.ends == 1 }; assertTrue(l.waiting)
            assertTrue(l.resume()); waitFor("дальше", 8000) { r.starts().size > n }; assertEquals("со следующего предложения", all.first { it >= s[1] }, r.starts()[n])
        }
        silent("паузу сменили") { l, r ->
            p.pauseSentence = 200; l.notesChanged(); waitFor("следующее предложение", 8000) { r.starts().last() >= s[1] }
            r.await(); assertEquals("слова книги все и по порядку", all, r.starts())
        }
    }

    /** Тишину длиннее, чем терпит сторож вывода, книга просто дослушивает. */
    @Test fun longPauseSounds() {
        val all = reference(); val s = sentences(three, 0)
        PlayerPrefs(ctx).run { engineTone = false; pauseSentence = 12_000; pauseParagraph = 0 }
        val d = doc(listOf(P[0].substring(0, s[2]).trim())); val r = Rec(); val l = loop(d, r); l.play(0); r.await()
        assertEquals(all.filter { it < s[2] }, r.starts()); assertEquals(0, r.errors); assertEquals(0, l.stats.underruns)
        val gap = synchronized(r.words) { r.words.first { it.start >= s[1] }.at - r.words.last { it.start < s[1] }.at }
        assertTrue("пауза $gap мс", gap in 12_000..16_000)
    }

    /** Знак книги сразу за меткой приклеен к последнему слову сноски: "вперед" из сноски, хоть с этого слова, его не повторяет. */
    @Test fun moveAfterNoteBeforeSign() {
        PlayerPrefs(ctx).footnotes = true
        val note = Para(ParaKind.TEXT, "Имя старого сторожа.", emptyList(), emptyList(), 0)
        for (text in listOf("Собака[1]. Потом ушла.", "Собака[1], потом ушла.", "«Собака[1]» потом ушла.", "Собака[1]... Потом ушла.", "(Собака[1]) потом ушла.")) {
            val at = text.indexOf("]") + 1
            val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, text, emptyList(), listOf(NoteRef(at, "n1", "[1]")), 0)))), mapOf("n1" to listOf(note)), null)
            val rest = listOf(text.lowercase().indexOf("потом"), text.indexOf("ушла"))
            for (tail in listOf(false, true)) readyTape(d) { l, r ->
                val n: Int
                if (tail) {
                    // слово с концом за меткой - последнее в сноске
                    val inside = java.util.concurrent.atomic.AtomicInteger(-1)
                    r.onWordHook = { if (it == at) { r.onWordHook = null; inside.set(l.inNote ?: -2); l.playAfterNote(at) } }
                    waitFor("конец сноски") { inside.get() != -1 }
                    assertEquals("$text: еще в сноске", at, inside.get())
                    n = r.starts().indexOf(at) + 1
                } else {
                    waitFor("сноска звучит") { l.inNote == at }
                    n = fromTape(text, l, r) { l.playAfterNote(at) }
                }
                r.await()
                assertEquals("$text, с последнего слова $tail", rest, r.starts().drop(n)); assertTrue(l.stats.fromTape)
            }
        }
    }

    /** Замер переходов: команда -> первый звук, на 1 назад и вперед и далеко за край ленты, короткие и длинные предложения.
     * Идет и со сборкой без ленты (сравнение "до"), как и [benchmarkTape]. -e bench 1 */
    @Test fun benchmarkMoves() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        for ((what, text) in listOf("короткие" to "Он встал. Над рекой поднимался туман. Собака спала. Часы пробили девять.", "длинные" to "$long $long")) {
            val d = doc(List(20) { text })
            val r = Rec(); val l = loop(d, r)
            fun sounded(): Long { waitFor("звук") { l.stats.firstAudioMs >= 0 }; return l.stats.firstAudioMs }
            l.play(0); sounded()
            Thread.sleep(15_000)
            // сначала вперед: сыгранное остается на ленте для "назад"
            for (way in listOf("вперед", "назад", "за край")) {
                val seq = SileroTtsService.journalSeq()
                val ms = List(5) { k ->
                    l.play(when (way) { "вперед" -> l.skipFrom(l.heardOffset, 1); "назад" -> l.skipFrom(l.heardOffset, -1)
                        else -> d.chapters[0].paras[if (k % 2 == 0) 18 else 9].start })
                    sounded().also { Thread.sleep(3000) }
                }
                val tape = SileroTtsService.journalSince(seq).count { "с ленты" in it }
                out("BENCH переход $what $way: медиана ${ms.sorted()[2]} мс, $ms, с ленты $tape из 5")
            }
            l.stop()
        }
    }

    /** Вперед к предложению, которое еще считается: части его начала ложатся в трек встык, без тишины между ними. */
    @Test fun edgePartsWithoutHole() {
        val one = "Старый смотритель медленно запер тяжелые ворота, потом поднял фонарь и долго смотрел на реку, над которой поднимался густой белый туман, а за сараем тоскливо лаяла соседская собака."
        val d = doc(List(9) { one })   // с запасом: готовые целиком абзацы - по куску, у конца книги трех кусков не набралось бы
        loop(d, Rec()).run { play(0); waitFor("разогрев") { stats.firstAudioMs >= 0 }; Thread.sleep(3000); stop() }
        val r = Rec(); val l = loop(d, r); val made = tap(l, 500)
        l.play(0); waitFor("звучит") { r.starts().isNotEmpty() }
        for (k in 1..4) {
            val n = made.get().speech.size
            l.seekTo(d.chapters[0].paras[k].start)
            waitFor("части") { made.get().speech.size >= n + 3 }
            // после перехода кадры с нуля: до него могла успеть еще одна часть прежнего
            val s = made.get().speech.drop(n).dropWhile { it.second != 0L }.take(2)
            // предложение звучит 11 с; пришло целиком - дальше уже следующий абзац, после своей паузы
            if (s.size == 2 && s[0].first.size < sr * 9) assertEquals("тишина в начале предложения $k, кадров", 0L, s[1].second - s[0].second - s[0].first.size)
        }
        l.stop()
    }

    /** Нетерпеливые переходы: книга из длинных предложений, "вперед" через секунду после каждого первого звука, пока впереди готового мало. -e bench 1 */
    @Test fun benchmarkEdge() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        val parts = listOf("когда над рекой поднялся густой белый туман", "старый смотритель медленно запер тяжелые ворота", "за сараем долго и тоскливо лаяла соседская собака",
            "хозяйка поставила лампу на подоконник и задернула занавеску", "мимо дома прошел человек с пустым ведром", "часы на стене пробили девять и сразу остановились",
            "ветер шумел в саду и стучал ветками по крыше", "на дороге показались огни какой то машины")
        val d = doc(List(30) { k -> listOf(8, 3, 9).joinToString(" ") { n -> List(n) { parts[(k * 3 + it * 5 + n) % parts.size] }.joinToString(", ").replaceFirstChar(Char::uppercase) + "." } })
        val moves = ArrayList<Long>(); val firsts = ArrayList<Long>(); var under = 0; val gaps = ArrayList<Long>()
        repeat(4) { k ->
            val r = Rec(); val l = loop(d, r)
            fun sounded(): Long { waitFor("звук") { l.stats.firstAudioMs >= 0 }; return l.stats.firstAudioMs }
            l.play(d.chapters[0].paras[k * 7].start); firsts += sounded()
            repeat(5) { Thread.sleep(1000); l.play(l.skipFrom(l.heardOffset, 1)); moves += sounded() }
            Thread.sleep(10_000); under += l.stats.underruns
            gaps += synchronized(r.words) { r.words.zipWithNext { a, b -> b.at - a.at } }.takeLast(10).max()
            l.stop(); Thread.sleep(1000)
        }
        out("BENCH край: старт $firsts, переходы медиана ${moves.sorted()[moves.size / 2]} мс, p95 ${moves.sorted()[moves.size * 95 / 100]} мс, $moves, недоборов $under, паузы в конце $gaps")
    }

    /** Проба темпа выше ×3: по 90 с на ×3, ×3,5 и ×4 с темпом RuVoice 1 и 1,5 (вместе не выше предела движка). Запас - секунд слушания
     * впереди; он тает - телефон не успевает. Ничего не требует, только меряет: потолок темпа решают по числам. -e bench 1 */
    @Test fun benchmarkFastTempo() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        val d = doc(List(200) { long })
        for (engine in listOf(1f, 1.5f)) for (tempo in listOf(3f, 3.5f, 4f)) {
            val pace = PlayerRules.pace(tempo, engine)
            val r = Rec(); val l = loop(d, r); l.tempo = pace
            l.play(0); waitFor("звучит") { r.starts().isNotEmpty() }
            val left = ArrayList<Float>()
            repeat(90) { Thread.sleep(1000); left += l.aheadMs / pace / 1000 }
            val s = l.stats
            out("BENCH темп $tempo × $engine = $pace: первый звук ${s.firstAudioMs} мс, недоборов ${s.underruns}, RTF %.3f, запас через 10/30/60/90 с: %.1f %.1f %.1f %.1f с, наименьший после 10 с %.1f с".format(
                s.synthMs.toDouble() / s.audioMs.coerceAtLeast(1), left[9], left[29], left[59], left[89], left.drop(10).min()))
            l.stop()
        }
    }

    /** Память и сборка мусора за 200 с чтения при screenOn = false: лента полна и назад, и вперед. -e bench 1 */
    @Test fun benchmarkTape() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        fun gc() = listOf("gc-count", "gc-time", "blocking-gc-count", "blocking-gc-time").map { Debug.getRuntimeStat("art.gc.$it").toLong() }
        fun heap(): Pair<Long, Int> { System.gc(); Thread.sleep(1000)
            return Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1024 } to Debug.getPss().toInt() }
        val r = Rec(); val l = loop(doc(List(60) { long }), r)
        l.play(0); waitFor("звучит") { r.starts().isNotEmpty() }
        val (h0, p0) = heap()
        l.screenOn = false
        val g = gc()
        Thread.sleep(200_000)
        val (n, ms, bn, bms) = gc().zip(g) { b, a -> b - a }
        out("BENCH мусор за 200 с: сборок $n, $ms мс, из них с остановкой $bn, $bms мс, недоборов ${l.stats.underruns}")
        val (h1, p1) = heap()
        l.stop(); Thread.sleep(2000)
        val (h2, p2) = heap()
        out("BENCH память: куча $h0 -> $h1 -> после stop $h2 кБ, PSS $p0 -> $p1 -> $p2 кБ (частота $sr)")
    }

    /** Замер на A32: 30 абзацев, темп 1.0 и 2.0, экран включен (запас 45 с) и screenOn = false (запас 120 с). */
    @Test fun benchmark() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        val pool = listOf(
            "Поздним вечером старый смотритель запер ворота.", "Над рекой поднимался туман.", "Собака лаяла у сарая.",
            "Хозяйка зажгла лампу на кухне.", "Сосед прошел мимо с ведром.", "Часы на стене пробили девять.",
            "Ветер шумел в саду, и ветки стучали по крыше.", "Кто-то постучал в окно.", "Смотритель вышел на крыльцо, но никого не было.",
            "Утром пошел дождь, дорогу развезло, и машины встали у моста.", "Почтальон пришел только к обеду.", "Он принес два письма и газету.")
        val d = doc(List(30) { k -> List(3) { pool[(k * 3 + it * 5 + k / 4) % pool.size] }.joinToString(" ") })
        val w = Rec(); loop(doc(listOf("Прогрев модели.")), w).play(0); w.await()
        val fails = ArrayList<String>()
        /** После сборки мусора: всего, dalvik, native PSS, кБ. */
        fun mem(): Triple<Int, Int, Int> {
            System.gc(); Thread.sleep(1000)
            val mi = Debug.MemoryInfo(); Debug.getMemoryInfo(mi)
            return Triple(mi.totalPss, mi.dalvikPss, mi.nativePss)
        }
        // (экран, темп, сколько раз подряд та же книга в одном SpeechLoop: возвращается ли PSS)
        for ((screen, tempo, rounds) in listOf(Triple(true, 1f, 1), Triple(true, 2f, 2), Triple(false, 1f, 1), Triple(false, 2f, 1))) {
            val r = Rec(); val l = loop(d, r)
            l.screenOn = screen; l.tempo = tempo
            for (round in 1..rounds) {
                r.end = CountDownLatch(1)
                val m0 = mem()
                val pss0 = m0.first
                var peak = pss0
                val t0 = SystemClock.elapsedRealtime()
                val u0 = l.stats.underruns
                l.play(0)
                while (!r.end.await(2, TimeUnit.SECONDS)) {
                    peak = maxOf(peak, Debug.getPss().toInt())
                    assertTrue("замер не кончился за 15 минут", SystemClock.elapsedRealtime() - t0 < 15 * 60_000L)
                }
                val sec = (SystemClock.elapsedRealtime() - t0) / 1000
                val m1 = mem()
                val s = l.stats
                val under = s.underruns - u0
                val line = "BENCH screenOn=$screen tempo=$tempo круг $round: недоборов $under, первый звук ${s.firstAudioMs} мс, " +
                    "звук ${s.audioMs} мс, синтез ${s.synthMs} мс (с начала SpeechLoop), RTF %.3f, PSS %d -> пик %d (+%d), после gc %d кБ (%+d); dalvik %d -> %d, native %d -> %d кБ, %d с".format(
                        s.synthMs.toDouble() / s.audioMs, pss0, peak, peak - pss0, m1.first, m1.first - pss0, m0.second, m1.second, m0.third, m1.third, sec)
                Log.i(TAG, line); println(line)
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "$line\n") })
                if (under != 0) fails += "$screen/$tempo/$round недоборов $under"
                if (s.firstAudioMs !in 0..2000) fails += "$screen/$tempo/$round первый звук ${s.firstAudioMs}"
                if (peak - pss0 > 60 * 1024) fails += "$screen/$tempo/$round PSS +${(peak - pss0) / 1024} МБ"
            }
            l.stop()
        }
        assertTrue(fails.joinToString("; "), fails.isEmpty())
    }

    companion object {
        private const val TAG = "SpeechLoopTest"
        private var ref: List<Int>? = null
    }
}
