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
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.restorePrefs
import ru.kost.ruvoice.text.Layers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        Prefs(ctx).apply { voice = "xenia"; setRule("en_proxy_books", false) }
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
        val end = CountDownLatch(1)
        var loop: SpeechLoop? = null
        @Volatile var onWordHook: ((Int) -> Unit)? = null
        override fun onWord(bookStart: Int, bookEnd: Int) {
            synchronized(words) { words += Word(bookStart, bookEnd, SystemClock.elapsedRealtime()) }
            onWordHook?.invoke(bookStart)
        }
        override fun onSentence(bookStart: Int, bookEnd: Int) {}
        override fun onProgress(chars: Int, audioMs: Long) { synchronized(progress) { progress += audioMs to (loop?.lastChunkSamples ?: 0) } }
        override fun onEnd() { ends++; end.countDown() }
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

    @Test fun tempoChangesNextChunk() {
        val want = reference()
        val r = Rec(); val l = loop(three, r)
        r.onWordHook = { if (l.tempo == 1f) l.tempo = 3f }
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

    @Test fun chapterBoundaryNoGap() {
        val d = doc(listOf("Первая глава кончается здесь. Последняя фраза главы."), listOf("Вторая глава начинается так. И дальше идет."))
        val r = Rec(); val l = loop(d, r)
        l.play(0); r.await()
        val ch2 = d.chapters[1].start
        val ws = synchronized(r.words) { r.words.toList() }
        val last1 = ws.last { it.start < ch2 }; val first2 = ws.first { it.start >= ch2 }
        val gap = first2.at - last1.at
        val pauses = Prefs(ctx).sentencePauseMs + Prefs(ctx).paragraphPauseMs
        Log.i(TAG, "стык глав: ${gap} мс между словами, паузы $pauses мс, недоборов ${l.stats.underruns}, AudioTrack ${l.stats.tracks}")
        assertEquals(0, l.stats.underruns)
        assertEquals("AudioTrack не перезапускался", 1, l.stats.tracks)
        assertTrue("стык глав $gap мс", gap <= pauses + 1500)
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
        for (screen in listOf(true, false)) for (tempo in listOf(1f, 2f)) {
            System.gc(); Thread.sleep(1000)
            val r = Rec(); val l = loop(d, r)
            l.screenOn = screen; l.tempo = tempo
            val pss0 = Debug.getPss()
            var peak = pss0
            val t0 = SystemClock.elapsedRealtime()
            l.play(0)
            while (!r.end.await(2, TimeUnit.SECONDS)) {
                peak = maxOf(peak, Debug.getPss())
                assertTrue("замер не кончился за 15 минут", SystemClock.elapsedRealtime() - t0 < 15 * 60_000L)
            }
            val pssEnd = Debug.getPss()
            val s = l.stats
            val line = "BENCH screenOn=$screen tempo=$tempo: недоборов ${s.underruns}, первый звук ${s.firstAudioMs} мс, " +
                "звук ${s.audioMs} мс, синтез ${s.synthMs} мс, RTF %.3f, PSS %d -> пик %d, конец %d кБ (+%d пик), %d с".format(
                    s.synthMs.toDouble() / s.audioMs, pss0, peak, pssEnd, peak - pss0, (SystemClock.elapsedRealtime() - t0) / 1000)
            Log.i(TAG, line); println(line)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "$line\n") })
            if (s.underruns != 0) fails += "$screen/$tempo недоборов ${s.underruns}"
            if (s.firstAudioMs !in 0..2000) fails += "$screen/$tempo первый звук ${s.firstAudioMs}"
            if (peak - pss0 > 60 * 1024) fails += "$screen/$tempo PSS +${(peak - pss0) / 1024} МБ"
            l.stop()
        }
        assertTrue(fails.joinToString("; "), fails.isEmpty())
    }

    companion object {
        private const val TAG = "SpeechLoopTest"
        private var ref: List<Int>? = null
    }
}
