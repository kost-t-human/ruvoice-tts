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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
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

    /** Фраза экранного чтеца, пока плеер читает книгу: «первый звук через» (журнал сервиса, от начала запроса до первой речи)
     * по медиане не больше чем на 20 % и не больше чем на 150 мс дольше, чем без книги. Кэш фраз чистим перед
     * каждой: фраза та же, и иначе звук пришел бы из кэша. */
    @Test fun srPhraseNotDelayedByBook() = srNotDelayed(List(12) { TEN }.joinToString(" "), "короткие предложения")

    private fun srNotDelayed(bookText: String, label: String) {
        val pool = Executors.newSingleThreadExecutor()
        ScreenReaders.selfAs = srCaller
        Prefs(ctx).setRule("sr_phrase_disk", false)
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.kost.ruvoice")
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            tts.setLanguage(Locale("ru", "RU"))
            var doneLatch = CountDownLatch(1)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { doneLatch.countDown() }
                @Deprecated("") override fun onError(id: String?) { doneLatch.countDown() }
            })
            val quiet = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }
            val first = Regex("первый звук через (\\d+) мс")
            fun srFirst(n: Int): Long {
                SileroTtsService.phrases.clear()
                val seq = SileroTtsService.journalSeq()
                doneLatch = CountDownLatch(1)
                assertEquals(TextToSpeech.SUCCESS, tts.speak("Кнопка. Настройки звука и вибрации", TextToSpeech.QUEUE_FLUSH, quiet, "sr$n"))
                assertTrue("фраза чтеца не дочитана", doneLatch.await(60, TimeUnit.SECONDS))
                var line: String? = null
                for (k in 0 until 50) { line = SileroTtsService.journalSince(seq).lastOrNull { " запрос " in it && "(экранный чтец)" in it }; if (line != null) break; Thread.sleep(100) }
                return first.find(line ?: "")?.groupValues?.get(1)?.toLong() ?: error("нет первого звука в журнале: $line")
            }
            srFirst(0)   // прогрев: данные, модель, акцентор
            val alone = (1..5).map { srFirst(it) }
            val book = MemSink()
            val job = SynthJob(ctx, null, pool, AudioClock())
            // книга с запасом (без гейта 4 x TEN кончались к третьей фразе), после замера отменяем
            val t = Thread { job.run(bookRequest(bookText), book) }.apply { start() }
            val withBook = ArrayList<Long>()
            try {
                assertTrue("книга не дала звука", book.firstAudio.await(120, TimeUnit.SECONDS))
                for (n in 6..12) {
                    assertEquals("книга кончилась раньше фраз чтеца", 0, book.done)
                    withBook += srFirst(n)
                    Thread.sleep(200)
                }
                assertEquals("книга кончилась раньше фраз чтеца", 0, book.done)
            } finally { job.cancel(); t.join(120_000) }
            val a = alone.sorted()[alone.size / 2]; val b = withBook.sorted()[withBook.size / 2]
            val msg = "$label: первый звук чтеца без книги $alone (медиана $a), с книгой $withBook (медиана $b, максимум ${withBook.max()})"
            android.util.Log.i("RuVoiceTest", msg)
            assertTrue(msg, b <= a * 1.2 && b - a <= 150)
        } finally { tts.shutdown(); pool.shutdownNow(); SileroTtsService.phrases.clear() }
    }

    /** Сервис остановили (onDestroy → SynthJob.shutdown), пока задача чтеца ждет свой сегмент в занятом пуле: задача
     * выходит, urgentBegin снят, книга плеера снова входит в гейт. Без отмены futures из shutdownNow get() ждал бы вечно. */
    @Test fun srJobReleasesUrgentOnPoolShutdown() {
        val pool = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue())
        val gate = SileroModels.shared(ctx).gate
        val busy = CountDownLatch(1)
        pool.submit { try { busy.await() } catch (_: InterruptedException) {} }   // пул занят: сегмент чтеца встанет в очередь
        ScreenReaders.selfAs = srCaller
        SileroTtsService.phrases.clear()
        var err: Throwable? = null
        val sr = Thread {
            try { SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest("Кнопка. Настройки звука", null, null, 100, 100, Process.myUid(), null), MemSink()) }
            catch (e: Throwable) { err = e }
        }.apply { start() }
        try {
            val end = SystemClock.elapsedRealtime() + 120_000
            while (pool.queue.isEmpty()) { assertTrue("сегмент чтеца не встал в пул", SystemClock.elapsedRealtime() < end); Thread.sleep(20) }
            assertEquals("чтец не выставил urgentBegin", 1, gate.urgentHeld)
            SynthJob.shutdown(pool)
            sr.join(30_000)
            assertFalse("задача чтеца висит после остановки пула", sr.isAlive)
            assertEquals("urgentBegin не снят (${err})", 0, gate.urgentHeld)
            assertEquals(1, gate.run(false) { 1 })
        } finally { busy.countDown(); pool.shutdownNow(); SileroTtsService.phrases.clear() }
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
