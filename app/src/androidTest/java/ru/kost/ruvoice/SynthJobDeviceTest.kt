package ru.kost.ruvoice

import android.content.Context
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Задача синтеза вне TTS-сервиса (как у плеера книги): свое состояние отмены, кэш фраз не трогает.
 * Prefs «ruvoice» и «ruvoice_profiles» возвращаются как были. */
@RunWith(AndroidJUnit4::class)
class SynthJobDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val live = ctx.getSharedPreferences("ruvoice", Context.MODE_PRIVATE)
    private val store = ctx.getSharedPreferences("ruvoice_profiles", Context.MODE_PRIVATE)
    private lateinit var liveSaved: Map<String, *>
    private lateinit var storeSaved: Map<String, *>

    private val TEN = "Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. Собака лаяла у сарая. " +
        "Хозяйка зажгла лампу на кухне. Сосед прошёл мимо с ведром. Часы на стене пробили девять. " +
        "Ветер шумел в саду. Кто-то постучал в окно. Смотритель вышел на крыльцо. Никого не было."

    /** PCM задачи в памяти (звук и тишина), сколько раз пришёл done(), когда был последний звук и done(). */
    private class MemSink : Sink {
        private val chunks = ArrayList<ShortArray>()
        @Volatile var done = 0
        @Volatile var errors = 0
        @Volatile var lastAudioAt = 0L
        @Volatile var doneAt = 0L
        val firstAudio = CountDownLatch(1)
        val pcm: ShortArray get() = synchronized(chunks) {
            val out = ShortArray(chunks.sumOf { it.size }); var at = 0
            for (c in chunks) { c.copyInto(out, at); at += c.size }
            out
        }
        override fun start(sampleRate: Int) = true
        override fun audio(pcm: ShortArray): Boolean {
            synchronized(chunks) { chunks += pcm }; lastAudioAt = SystemClock.elapsedRealtime(); firstAudio.countDown(); return true
        }
        override fun silence(samples: Int): Boolean { synchronized(chunks) { chunks += ShortArray(samples) }; return true }
        override fun range(sample: Long, start: Int, end: Int) {}
        override fun done() { doneAt = SystemClock.elapsedRealtime(); done++ }
        override fun error(code: Int) { errors++ }
    }

    /** Экранный чтец для запросов из своего uid (ScreenReaders.selfAs), как в GoldenSynthTest. */
    private val srCaller = ScreenReaders.Caller("ru.kost.synthjob.sr", "synthjob sr", true)

    @Before fun save() {
        liveSaved = HashMap(live.all); storeSaved = HashMap(store.all)
        assertFalse("выключите экранный чтец на время теста", ScreenReaders.anyActive(ctx))
        Prefs(ctx).apply { voice = "xenia"; setRule("en_proxy_books", false); setRule("en_proxy_sr", false) }
    }

    @After fun restore() { ScreenReaders.selfAs = null; restorePrefs(live, liveSaved); restorePrefs(store, storeSaved) }

    private fun bookRequest(text: String) = SynthRequest(text, null, null, 100, 100, Process.myUid(), null, player = true)

    /** Задача книги со своим пулом и AudioClock; две фразы экранного чтеца с QUEUE_FLUSH (вторая перебивает первую)
     * посреди нее отменяют только запрос сервиса: книга доходит до done(), и ее звук байт в байт как без помех.
     * Книга идет из того же uid, что и чтец (selfAs), — и чтецом не становится: паузы и lead_in у нее книжные. */
    @Test fun srInterruptCancelsOnlyServiceJob() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val clean = MemSink()
            SynthJob(ctx, null, pool, AudioClock()).run(bookRequest(TEN), clean)
            assertEquals("без помех done()", 1, clean.done)
            assertTrue("без помех нет звука", clean.pcm.isNotEmpty())

            ScreenReaders.selfAs = srCaller
            val ready = CountDownLatch(1); var status = -1
            val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.kost.ruvoice")
            try {
                assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
                assertEquals(TextToSpeech.SUCCESS, status)
                tts.setLanguage(Locale("ru", "RU"))
                val twoDone = CountDownLatch(1)
                val twoStart = AtomicLong()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { if (id == "two") twoStart.set(SystemClock.elapsedRealtime()) }
                    override fun onDone(id: String?) { if (id == "two") twoDone.countDown() }
                    @Deprecated("") override fun onError(id: String?) {}
                })
                val seq = SileroTtsService.journalSeq()
                val book = MemSink()
                val job = SynthJob(ctx, null, pool, AudioClock())
                val t = Thread { job.run(bookRequest(TEN), book) }.apply { start() }
                assertTrue("книга не дала звука", book.firstAudio.await(120, TimeUnit.SECONDS))
                val quiet = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }
                assertEquals(TextToSpeech.SUCCESS, tts.speak("Раз", TextToSpeech.QUEUE_FLUSH, quiet, "one"))
                assertEquals(TextToSpeech.SUCCESS, tts.speak("Два", TextToSpeech.QUEUE_FLUSH, quiet, "two"))
                t.join(300_000)
                assertFalse("задача книги не кончилась", t.isAlive)
                assertTrue("сервис не дочитал «Два»", twoDone.await(60, TimeUnit.SECONDS))
                // перебивание пришлось на середину книги: «Два» началось до done() книги, и книга после этого еще писала звук
                val twoStartAt = twoStart.get()
                assertTrue("«Два» началось после конца книги", twoStartAt in 1 until book.doneAt)
                assertTrue("после начала «Два» книга звука не писала", book.lastAudioAt > twoStartAt)
                // запрос сервиса шел веткой экранного чтеца
                var log = emptyList<String>()
                for (k in 0 until 50) { log = SileroTtsService.journalSince(seq); if (log.any { " запрос " in it && "(экранный чтец)" in it }) break; Thread.sleep(100) }
                assertTrue("запрос сервиса не как экранный чтец:\n" + log.joinToString("\n"), log.any { " запрос " in it && "(экранный чтец)" in it })
                assertFalse("задачу книги отменили", job.gone())
                assertEquals("книга done()", 1, book.done)
                assertEquals(0, book.errors)
                val a = clean.pcm; val b = book.pcm
                assertTrue("звук книги ${b.size} сэмплов, без помех ${a.size}: не совпал", a.contentEquals(b))
            } finally { tts.shutdown() }
        } finally { pool.shutdownNow() }
    }

    /** Запрос плеера мимо кэша фраз: «Да.» дважды не добавляет записей; тот же запрос не плеера — добавляет. */
    @Test fun playerRequestSkipsPhraseCache() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            SileroTtsService.phrases.clear()
            val before = SileroTtsService.phrases.size
            repeat(2) {
                val s = MemSink()
                SynthJob(ctx, null, pool, AudioClock()).run(bookRequest("Да."), s)
                assertEquals(1, s.done)
            }
            assertEquals("запрос плеера записал кэш фраз", before, SileroTtsService.phrases.size)
            // проверка самой проверки: без player тот же запрос кэш пишет
            val s = MemSink()
            SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest("Да.", null, null, 100, 100, Process.myUid(), null), s)
            assertEquals(1, s.done)
            assertEquals(before + 1, SileroTtsService.phrases.size)
        } finally { SileroTtsService.phrases.clear(); pool.shutdownNow() }
    }

    private fun pcmOf(req: SynthRequest): ShortArray {
        val pool = Executors.newSingleThreadExecutor()
        try { val s = MemSink(); SynthJob(ctx, null, pool, AudioClock()).run(req, s); assertEquals(1, s.done); return s.pcm } finally { pool.shutdownNow() }
    }

    /** rateOverride = 1 не зависит от prefs.rate: звук как при prefs.rate = 1. */
    @Test fun playerRateOverrideIgnoresPrefsRate() {
        val req = SynthRequest("Над рекой поднимался туман.", null, null, 100, 100, Process.myUid(), null, player = true, rateOverride = 1f)
        Prefs(ctx).rate = 1.4f
        val fast = pcmOf(req)
        Prefs(ctx).rate = 1.0f
        val base = pcmOf(req)
        assertTrue("prefs.rate повлиял на rateOverride", fast.contentEquals(base))
    }

    /** fastStart = true режет длинное первое предложение на куски: звук не тот, что при false. */
    @Test fun playerFastStartExplicit() {
        val long = "Поздним вечером старый смотритель запер ворота, потом долго стоял на крыльце и смотрел, как над рекой поднимается туман, а собака лаяла у сарая."
        assertTrue(long.length > 100)
        fun req(f: Boolean) = SynthRequest(long, null, null, 100, 100, Process.myUid(), null, player = true, fastStart = f, rateOverride = 1f)
        val on = pcmOf(req(true)); val off = pcmOf(req(false))
        assertFalse("fastStart не изменил звук", on.contentEquals(off))
    }

    /** Пока задача плеера держит модели (hold), выгрузка по простою ничего не делает; после unhold выгружает. */
    @Test fun holdBlocksIdleRelease() {
        val m = SileroModels(ctx)
        try {
            m.ensureLoaded()
            m.hold()
            assertFalse("выгрузили при hold", m.releaseIfIdle())
            assertTrue(m.loaded)
            m.unhold()
            assertTrue(m.releaseIfIdle())
            assertFalse(m.loaded)
        } finally { m.release() }
    }
}
