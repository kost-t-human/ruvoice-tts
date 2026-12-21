package ru.kost.ruvoice

import android.content.Context
import android.os.Bundle
import android.os.Process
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

    /** PCM задачи в памяти (звук и тишина), сколько раз пришёл done(). */
    private class MemSink : Sink {
        val chunks = ArrayList<ShortArray>()
        @Volatile var done = 0
        @Volatile var errors = 0
        val firstAudio = CountDownLatch(1)
        val samples get() = synchronized(chunks) { chunks.sumOf { it.size.toLong() } }
        override fun start(sampleRate: Int) = true
        override fun audio(pcm: ShortArray): Boolean { synchronized(chunks) { chunks += pcm }; firstAudio.countDown(); return true }
        override fun silence(samples: Int): Boolean { synchronized(chunks) { chunks += ShortArray(samples) }; return true }
        override fun range(sample: Long, start: Int, end: Int) {}
        override fun done() { done++ }
        override fun error(code: Int) { errors++ }
    }

    @Before fun save() {
        liveSaved = HashMap(live.all); storeSaved = HashMap(store.all)
        assertFalse("выключите экранный чтец на время теста", ScreenReaders.anyActive(ctx))
        Prefs(ctx).apply { voice = "xenia"; setRule("en_proxy_books", false); setRule("en_proxy_sr", false) }
    }

    @After fun restore() { restorePrefs(live, liveSaved); restorePrefs(store, storeSaved) }

    private fun bookRequest(text: String) = SynthRequest(text, null, null, 100, 100, Process.myUid(), null, player = true)

    /** Задача книги со своим пулом и AudioClock; две фразы сервиса с QUEUE_FLUSH (вторая перебивает первую) посреди нее
     * отменяют только запрос сервиса: книга доходит до done(), и звука столько же, сколько без помех. */
    @Test fun srInterruptCancelsOnlyServiceJob() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val clean = MemSink()
            SynthJob(ctx, null, pool, AudioClock()).run(bookRequest(TEN), clean)
            assertEquals("без помех done()", 1, clean.done)
            assertTrue("без помех нет звука", clean.samples > 0)

            val ready = CountDownLatch(1); var status = -1
            val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.kost.ruvoice")
            try {
                assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
                assertEquals(TextToSpeech.SUCCESS, status)
                tts.setLanguage(Locale("ru", "RU"))
                val twoDone = CountDownLatch(1)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { if (id == "two") twoDone.countDown() }
                    @Deprecated("") override fun onError(id: String?) {}
                })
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
                assertFalse("задачу книги отменили", job.gone())
                assertEquals("книга done()", 1, book.done)
                assertEquals(0, book.errors)
                val a = clean.samples; val b = book.samples
                assertTrue("звук книги $b, без помех $a", Math.abs(a - b) <= a / 100)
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
}
