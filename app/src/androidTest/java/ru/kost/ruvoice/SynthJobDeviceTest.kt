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
    private open class MemSink : Sink {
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

    /** `-e all_cores 1`: считать на всех ядрах, как на телефоне с одним кластером (замер, правило fast_cores выключено). */
    private val allCores = InstrumentationRegistry.getArguments().getString("all_cores") != null

    @Before fun save() {
        liveSaved = HashMap(live.all); storeSaved = HashMap(store.all)
        assertFalse("выключите экранный чтец на время теста", ScreenReaders.anyActive(ctx))
        Prefs(ctx).apply { voice = "xenia"; volume = 1f; setRule("en_proxy_books", false); setRule("en_proxy_sr", false); if (allCores) setRule("fast_cores", false) }
    }

    @After fun restore() { ScreenReaders.selfAs = null; restorePrefs(live, liveSaved); restorePrefs(store, storeSaved) }

    private fun bookRequest(text: String) = SynthRequest(text, null, null, 100, 100, Process.myUid(), null, player = true)

    /** Слушатель чужой читалки: стоит в audio(), пока впереди больше 500 мс, как плеер Android. */
    private class Listener : Sink {
        private var until = 0L
        /** Сколько слушали тишину, потому что звука не было, мс; сэмплов в каждом куске; когда отпустил audio(). */
        val holes = ArrayList<Long>(); val sizes = ArrayList<Int>(); val back = ArrayList<Long>()
        private var sr = 0
        override fun start(sampleRate: Int) = true.also { sr = sampleRate }
        private fun play(n: Int): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (until != 0L && now > until) holes += now - until
            until = maxOf(until, now) + n * 1000L / sr
            Thread.sleep(maxOf(0L, until - SystemClock.elapsedRealtime() - 500))
            return true
        }
        override fun audio(pcm: ShortArray): Boolean { sizes += pcm.size; return play(pcm.size).also { back += SystemClock.elapsedRealtime() } }
        override fun silence(samples: Int) = if (until == 0L) true else play(samples)
        override fun range(sample: Long, start: Int, end: Int) {}
        override fun done() {}
        override fun error(code: Int) {}
    }

    /** Читалка слушает по мере счета: следующее предложение считается, пока звучит это, и пауз между длинными предложениями нет. */
    @Test fun nextIsReadyWhileListening() {
        val text = List(3) { TEN.replace(". ", ", ").replaceFirstChar(Char::uppercase).take(230 - it) + "." }.joinToString(" ")
        val pool = Executors.newSingleThreadExecutor()
        try {
            fun run(sink: Sink, t: String) = SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest(t, null, null, 100, 100, Process.myUid(), null, rateOverride = 1f), sink)
            run(MemSink(), "Разогрев перед замером, чтобы скорость счета была известна.")
            val started = java.util.concurrent.CopyOnWriteArrayList<Long>()
            SynthJob.beforePrepare = { started += SystemClock.elapsedRealtime() }
            val sink = Listener(); run(sink, text)
            android.util.Log.i("RuVoice", "BENCH читалка: дыр ${sink.holes}, частей ${sink.sizes.size}, предложения начаты ${started.map { it - started[0] }}, части отданы ${sink.back.map { it - started[0] }}")
            assertTrue("второе начато, когда первое почти дослушали", started[1] < started[0] + (sink.back.last() - started[0]) / 4)
            assertTrue("паузы ${sink.holes}", sink.holes.sum() < 150)
        } finally { SynthJob.beforePrepare = null; pool.shutdownNow() }
    }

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

    /** Три предложения по 35-40 слов: forward такого куска на A32 - секунды, прервать его нельзя. С общей тройкой
     * фраза чтеца ждала его целиком (2,6 с против 0,4); у плеера своя тройка. */
    private val LONG = "Когда старый смотритель наконец добрался до ворот, над рекой уже сгустился холодный осенний туман, и он долго стоял " +
        "у ограды, прислушиваясь к далёкому лаю собак и думая о том, что зима в этом году придёт гораздо раньше, чем обычно. " +
        "Хозяйка, не дожидаясь мужа, зажгла на кухне старую керосиновую лампу, поставила на плиту тяжёлый медный чайник и села " +
        "у окна, откуда было видно, как по дороге медленно тянутся последние телеги с сеном из соседней деревни за рекой. " +
        "Ветер, который весь вечер шумел в саду и раскачивал голые ветки старых яблонь, к ночи вдруг стих, и в наступившей " +
        "тишине стало слышно, как где-то далеко за лесом протяжно гудит поезд, увозящий кого-то на юг."

    /** Замер, только с `-e bench 1` (3 минуты): первый звук чтеца поверх длинных предложений книги, числа в журнале RuVoiceTest.
     * Порога нет: он не отличал старый AAR от нового. A32, медиана с книгой от запуска к запуску 391-519 мс, с AAR без патча
     * 434-513, предел был 456-479. Сторож патча - [srBackboneNotBlockedByBook]. */
    @Test fun srPhraseNotDelayedByLongSentences() {
        org.junit.Assume.assumeTrue("замер только с -e bench 1", InstrumentationRegistry.getArguments().getString("bench") != null)
        srNotDelayed(List(8) { LONG }.joinToString(" "), "длинные предложения", limit = false)
    }

    /** Книга успевает на своей тройке: время синтеза к длине звука меньше 0,6 на длинных предложениях. */
    @Test fun playerRtf() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            SynthJob(ctx, null, pool, AudioClock()).run(bookRequest("Прогрев."), MemSink())
            val st = SynthJob(ctx, null, pool, AudioClock()).run(bookRequest(LONG), MemSink())!!
            val rtf = st.synthMs.toDouble() / st.audioMs
            android.util.Log.i("RuVoiceTest", "RTF плеера: синтез ${st.synthMs} мс, звук ${st.audioMs} мс, RTF %.2f, потоков ${SileroModels.threads}".format(rtf))
            assertTrue("RTF $rtf", rtf < 0.6)
        } finally { pool.shutdownNow() }
    }

    /** Forward бэкбона чтеца поверх идущих подряд длинных forward книги (nice 9): сколько занял сам бэкбон чтеца и сколько
     * в его начале оставалось до конца бэкбона книги; `-e nice 0` меняет приоритет книги (только замер, порог для nice 9). A32: без книги 160-184, с книгой
     * медиана 167-198, максимум 250-315. С AAR без tools/executorch-1.5.0.patch было 300-436 и до 1,6 с, тест на нем падает. */
    @Test fun srBackboneNotBlockedByBook() {
        val nice = InstrumentationRegistry.getArguments().getString("nice")?.toInt() ?: 9
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        p.release(); s.release()
        SileroModels.useThreads(ctx, if (allCores) Runtime.getRuntime().availableProcessors() else SileroModels.fastCores)
        fun synth(m: SileroModels, text: String): LongRange = synchronized(m) {
            m.ensureLoaded()
            val v = Speaker.resolve("xenia", m.data, emptyList())!!
            val seq = v.sym.sequence(text)
            m.synthesize(seq, v.id, 48000, FloatArray(seq.size) { 1f }, FloatArray(seq.size) { 1f }, LongArray(seq.size), LongArray(seq.size), emptyMap(), v.types)
            m.lastBackbone
        }
        fun ms(r: LongRange) = (r.last - r.first) / 1_000_000
        val phrase = "кнопка. настройки звука."; val long = LONG.substringBefore(". ").lowercase() + "."
        synth(s, phrase)
        val alone = List(20) { ms(synth(s, phrase)) }.sorted()
        synth(p, long)
        val bookAlone = List(3) { ms(synth(p, long)) }.sorted()
        val bookRuns = java.util.Collections.synchronizedList(ArrayList<LongRange>())
        var stop = false
        val book = Thread { Process.setThreadPriority(nice); while (!stop) bookRuns += synth(p, long) }.apply { start() }
        val sr = ArrayList<LongRange>()
        try { for (n in 0 until 40) { Thread.sleep(150L + n * 37 % 300); sr += synth(s, phrase) } } finally { stop = true; book.join(60_000) }
        val with = sr.map { ms(it) }.sorted()
        // чтец начал внутри бэкбона книги: сколько той оставалось и через сколько после ее конца кончил чтец
        val inside = sr.mapNotNull { r -> bookRuns.firstOrNull { r.first in it }?.let { b -> Triple(ms(r), (b.last - r.first) / 1_000_000, (r.last - b.last) / 1_000_000) } }
        val msg = "бэкбон чтеца, мс: без книги медиана ${alone[10]} макс ${alone.last()}; с книгой медиана ${with[20]} макс ${with.last()}; " +
            "бэкбон книги один ${bookAlone[1]}, под чтецом ${bookRuns.map { ms(it) }.sorted()}; начали внутри бэкбона книги ${inside.size} (чтец/оставалось книге/чтец после ее конца): $inside"
        msg.chunked(900).forEach { android.util.Log.i("RuVoiceTest", it) }
        if (nice == 9 && !allCores) assertTrue(msg, with[20] < alone[10] * 3 / 2 && with.last() < bookAlone[1] / 2)
    }

    /** Голос книги из пака ru_voices, чтец штатной xenia вперемешку с ней: каждая тройка загружена ровно один раз. */
    @Test fun twoPacksNoReload() {
        val packs = Packs.installed(ctx.filesDir)
        org.junit.Assume.assumeTrue("нет пака ru_voices на телефоне", packs.any { it.id == "ru_voices" })
        SileroModels.player(ctx).release(); SileroModels.shared(ctx).release()
        val pool = Executors.newSingleThreadExecutor()
        ScreenReaders.selfAs = srCaller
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
            val seq = SileroTtsService.journalSeq()
            val book = MemSink()
            val job = SynthJob(ctx, null, pool, AudioClock())
            val req = SynthRequest(List(4) { TEN }.joinToString(" "), Speaker.ttsName("ru_voices/kazbek", packs), null, 100, 100, Process.myUid(), null, player = true)
            val t = Thread { job.run(req, book) }.apply { start() }
            try {
                assertTrue("книга не дала звука", book.firstAudio.await(120, TimeUnit.SECONDS))
                val quiet = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }
                for (n in 1..3) {
                    SileroTtsService.phrases.clear()
                    doneLatch = CountDownLatch(1)
                    assertEquals(TextToSpeech.SUCCESS, tts.speak("Кнопка. Настройки звука $n", TextToSpeech.QUEUE_FLUSH, quiet, "sr$n"))
                    assertTrue("фраза чтеца не дочитана", doneLatch.await(60, TimeUnit.SECONDS))
                }
                assertEquals("книга кончилась раньше фраз чтеца", 0, book.done)
            } finally { job.cancel(); t.join(120_000) }
            val log = SileroTtsService.journalSince(seq)
            val loads = log.filter { "модель " in it && " загружена" in it }
            assertEquals(loads.joinToString("\n"), 1, loads.count { "модель плеера ru_voices загружена" in it })
            assertEquals(loads.joinToString("\n"), 1, loads.count { "модель v5_5_ru загружена" in it })
            assertEquals(loads.joinToString("\n"), 2, loads.size)
        } finally { tts.shutdown(); pool.shutdownNow(); SileroTtsService.phrases.clear() }
    }

    /** PSS процесса (dumpsys meminfo) с одной тройкой и с двумя, у каждой был forward 270 символов: вторая не дороже 150 МБ. */
    @Test fun pssSecondTriple() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        p.release(); s.release()
        fun pss(): Long {
            Runtime.getRuntime().gc(); Thread.sleep(1000)
            val out = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("dumpsys meminfo ru.kost.ruvoice")
                .let { fd -> android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText() }
            return Regex("TOTAL PSS:\\s+(\\d+)").find(out)?.groupValues?.get(1)?.toLong()
                ?: Regex("TOTAL\\s+(\\d+)").find(out)!!.groupValues[1].toLong()
        }
        fun warm(m: SileroModels) = synchronized(m) {
            m.ensureLoaded()
            val v = Speaker.resolve("xenia", m.data, emptyList())!!
            val seq = v.sym.sequence(LONG.lowercase().take(269) + ".")
            m.synthesize(seq, v.id, 48000, FloatArray(seq.size) { 1f }, FloatArray(seq.size) { 1f }, LongArray(seq.size), LongArray(seq.size), emptyMap(), v.types)
        }
        try {
            val none = pss()
            warm(s); val one = pss()
            warm(p); val two = pss()
            val msg = "PSS, КБ: без троек $none, одна тройка $one, две $two (вторая +${two - one})"
            android.util.Log.i("RuVoiceTest", msg)
            assertTrue(msg, two - one < 150 * 1024)
        } finally { p.release() }
    }

    /** Задача чтеца, отмененная, пока ждала гейт, после входа в него forward не запускает. */
    @Test fun cancelledInGateSkipsForward() {
        val gate = SileroModels.shared(ctx).gate
        val pool = Executors.newSingleThreadExecutor()
        ScreenReaders.selfAs = srCaller
        SileroTtsService.phrases.clear()
        val inGate = CountDownLatch(1); val letGo = CountDownLatch(1)
        val holder = Thread { gate.run(false) { inGate.countDown(); letGo.await() } }.apply { start() }
        try {
            assertTrue(inGate.await(10, TimeUnit.SECONDS))
            val job = SynthJob(ctx, null, pool, AudioClock())
            val sr = Thread { job.run(SynthRequest("Кнопка. Настройки звука", null, null, 100, 100, Process.myUid(), null), MemSink()) }.apply { start() }
            val end = SystemClock.elapsedRealtime() + 120_000
            while (gate.waitingUrgent == 0) { assertTrue("чтец не встал в гейт", SystemClock.elapsedRealtime() < end); Thread.sleep(20) }
            val before = SileroModels.melCalls.get()
            job.cancel(); letGo.countDown()
            sr.join(30_000)
            assertFalse(sr.isAlive)
            assertEquals("отмененная задача запустила mel", before, SileroModels.melCalls.get())
        } finally { letGo.countDown(); holder.join(10_000); pool.shutdownNow(); SileroTtsService.phrases.clear() }
    }

    /** Поток пула после задачи книги с тем же nice, что до нее. */
    @Test fun playerJobRestoresNice() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            fun nice() = pool.submit(java.util.concurrent.Callable { Process.getThreadPriority(Process.myTid()) }).get()
            val was = nice()
            SynthJob(ctx, null, pool, AudioClock()).run(bookRequest("Прогрев."), MemSink())
            assertEquals(was, nice())
        } finally { pool.shutdownNow() }
    }

    /** Задача книги, отмененная, пока ждала общий монитор на ударениях (чтец считает свою фразу), mel не запускает. */
    @Test fun cancelledWaitingStressSkipsForward() {
        val s = SileroModels.shared(ctx)
        var worker: Thread? = null
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r).also { worker = it } }
        val held = CountDownLatch(1); val letGo = CountDownLatch(1)
        val holder = Thread { synchronized(s) { held.countDown(); letGo.await() } }
        try {
            SynthJob(ctx, null, pool, AudioClock()).run(bookRequest("Прогрев."), MemSink())
            holder.start(); assertTrue(held.await(10, TimeUnit.SECONDS))
            val sink = MemSink(); val job = SynthJob(ctx, null, pool, AudioClock())
            val before = SileroModels.melCalls.get()
            val t = Thread { job.run(bookRequest("Поздним вечером старый смотритель запер ворота."), sink) }.apply { start() }
            val end = SystemClock.elapsedRealtime() + 60_000
            while (worker!!.state != Thread.State.BLOCKED) { assertTrue("книга не встала на мониторе", SystemClock.elapsedRealtime() < end); Thread.sleep(10) }
            job.cancel(); letGo.countDown()
            t.join(60_000); assertFalse(t.isAlive)
            assertEquals("отмененная задача запустила mel", before, SileroModels.melCalls.get())
            assertEquals(0, sink.errors); assertEquals(0, sink.pcm.count { it != 0.toShort() })
        } finally { letGo.countDown(); holder.join(10_000); pool.shutdownNow() }
    }

    /** Отмена перед mel: проход не запускается. */
    @Test fun cancelledBeforeMel() {
        val m = SileroModels.player(ctx)
        try {
            synchronized(m) {
                m.ensureLoaded()
                val v = Speaker.resolve("xenia", m.data, emptyList())!!; val seq = v.sym.sequence("прив+ет.")
                fun run(cancelled: () -> Boolean): Long {
                    val before = SileroModels.melCalls.get()
                    try {
                        m.synthesize(seq, v.id, 48000, FloatArray(seq.size) { 1f }, FloatArray(seq.size) { 1f }, LongArray(seq.size), LongArray(seq.size), emptyMap(), v.types, cancelled)
                        fail("не прервали")
                    } catch (_: java.util.concurrent.CancellationException) {}
                    return SileroModels.melCalls.get() - before
                }
                assertEquals("mel после отмены", 0, run { true })
            }
        } finally { m.release() }
    }

    /** Сбой forward на втором из трех предложений (исключение, нехватка памяти): задача плеера отдает звук первого и один
     * error() без done(), иначе плеер молча пропустил бы абзац. Для запроса сервиса все как было: сегмент пропущен, done(). */
    @Test fun forwardFailureIsErrorForPlayer() {
        val pool = Executors.newSingleThreadExecutor()
        val text = "Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. Собака лаяла у сарая."
        fun run(player: Boolean, fault: () -> Throwable): MemSink {
            var n = 0
            SileroModels.beforeMel = { if (++n == 2) throw fault() }
            return MemSink().also { SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest(text, null, null, 100, 100, Process.myUid(), null, player), it) }
        }
        try {
            Prefs(ctx).setRule("fast_start", false)
            for (fault in listOf({ OutOfMemoryError("test") }, { IllegalStateException("test") })) {
                val p = run(true, fault)
                assertEquals("плеер, ${fault()}: error", 1, p.errors); assertEquals("плеер, ${fault()}: done", 0, p.done)
                assertTrue("нет звука первого предложения", p.pcm.any { it != 0.toShort() })
                SileroTtsService.phrases.clear()
                val s = run(false, fault)
                assertEquals("сервис, ${fault()}: error", 0, s.errors); assertEquals("сервис, ${fault()}: done", 1, s.done)
                assertTrue("сервис не дочитал после сбоя", s.pcm.size > p.pcm.size)
                assertEquals("фраза без куска попала в кэш", 0, SileroTtsService.phrases.size)
            }
            // читать нечего: не сбой
            SileroModels.beforeMel = null
            val empty = MemSink(); SynthJob(ctx, null, pool, AudioClock()).run(bookRequest("***"), empty)
            assertEquals(0, empty.errors); assertEquals(1, empty.done)
            // сбой у уже отмененной задачи: это отмена
            val sink = MemSink(); val job = SynthJob(ctx, null, pool, AudioClock())
            SileroModels.beforeMel = { job.cancel(); throw IllegalStateException("test") }
            job.run(bookRequest(text), sink)
            assertEquals("отмена не ошибка", 0, sink.errors)
        } finally { SileroModels.beforeMel = null; SileroTtsService.phrases.clear(); pool.shutdownNow() }
    }

    /** Сбой подготовки текста (слой, разметка) у плеера: один error() без done(), как сбой forward, а не книга, "дочитанная"
     * молча. Сервис пропускает сегмент и доходит до done(); отмененная задача не сообщает ни того, ни другого. */
    @Test fun preparationFailureIsErrorForPlayer() {
        val pool = Executors.newSingleThreadExecutor()
        val text = "Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. Собака лаяла у сарая."
        fun run(player: Boolean) = MemSink().also { SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest(text, null, null, 100, 100, Process.myUid(), null, player), it) }
        try {
            Prefs(ctx).setRule("fast_start", false)
            SynthJob.beforePrepare = { throw IllegalStateException("test") }
            val all = run(true)
            assertEquals("плеер: error", 1, all.errors); assertEquals("плеер: done", 0, all.done)
            var n = 0
            SynthJob.beforePrepare = { if (++n == 2) throw IllegalStateException("test") }
            val second = run(true)
            assertEquals("плеер, второе предложение: error", 1, second.errors); assertEquals("плеер, второе предложение: done", 0, second.done)
            assertTrue("нет звука первого предложения", second.pcm.any { it != 0.toShort() })
            SileroTtsService.phrases.clear(); n = 0
            val s = run(false)
            assertEquals("сервис: error", 0, s.errors); assertEquals("сервис: done", 1, s.done)
            assertTrue("сервис не дочитал после сбоя", s.pcm.size > second.pcm.size)
            val sink = MemSink(); val job = SynthJob(ctx, null, pool, AudioClock())
            SynthJob.beforePrepare = { job.cancel(); throw IllegalStateException("test") }
            job.run(bookRequest(text), sink)
            assertEquals("отмена не ошибка", 0, sink.errors); assertEquals("отмененная задача не дочитана", 0, sink.done)
        } finally { SynthJob.beforePrepare = null; SileroTtsService.phrases.clear(); pool.shutdownNow() }
    }

    /** Заготовка считается по настройкам запроса, который её поставил: изменили правило посреди него — следующий кусок её не берёт. */
    @Test fun prefetchDroppedWhenSettingsChange() {
        val pool = Executors.newSingleThreadExecutor()
        val uid = Process.myUid(); val clock = AudioClock()
        fun second(change: () -> Unit): Int {
            val q = ReaderQueue()
            val id = SystemClock.elapsedRealtime()
            val a = "Первый кусок книги под номером $id, довольно длинный, чтобы кэш коротких фраз его не взял вместо счёта."
            val b = "Второй кусок книги под номером $id, он тоже длиннее восьмидесяти знаков и в кэш коротких фраз не попадёт."
            for (t in listOf(a, b)) q.settled(q.enqueue(uid, t, false), true)
            fun run(t: String, sink: MemSink): SynthStats { q.take(uid, t); return SynthJob(ctx, q, pool, clock).run(SynthRequest(t, null, null, 100, 100, uid, null), sink)!! }
            run(a, object : MemSink() { override fun start(sampleRate: Int): Boolean { change(); return true } })   // после чтения правил, до заготовки
            return run(b, MemSink()).fromPrefetch
        }
        try {
            Prefs(ctx).apply { auditNames = false; setRule("prefetch", true); setRule("exclaim", true) }
            assertTrue("заготовка не взята", second {} > 0)
            assertEquals("взята заготовка по старым правилам", -1, second { Prefs(ctx).setRule("exclaim", false) })
        } finally { pool.shutdownNow() }
    }

    /** Негодная длина паузы в разметке: абзац читается, а не падает. */
    @Test fun badBreakIsRead() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val sink = MemSink()
            assertNotNull(SynthJob(ctx, null, pool, AudioClock()).run(bookRequest("<speak>Первое.<break time=\"soon\"/> Второе.</speak>"), sink))
            assertEquals(0, sink.errors); assertEquals(1, sink.done)
        } finally { pool.shutdownNow() }
    }

    /** Холодный старт книги голосом украинского и белорусского пака: первый абзац уходит в модель тем же текстом, что второй,
     * с родом числа по морфологии пака. Паки берем те, что стоят на телефоне. */
    @Test fun coldPackBookUsesPackMorph() {
        val cases = listOf(Triple("cis_uk", "1 книга. 2 книги.", listOf("одна", "дві")), Triple("cis_be", "1 кніга. 2 кнігі.", listOf("адна", "дзве")))
            .mapNotNull { (id, t, w) -> Packs.find(ctx.filesDir, id)?.let { Triple(it, t, w) } }
        org.junit.Assume.assumeTrue("нет паков cis_uk и cis_be", cases.isNotEmpty())
        val pool = Executors.newSingleThreadExecutor()
        try {
            for ((pack, text, words) in cases) {
                Prefs(ctx).voice = "${pack.id}/${pack.defaultVoice ?: pack.speakers.keys.first()}"
                SileroModels.shared(ctx).releasePack(pack.id)
                fun model(): String {
                    val sent = java.util.concurrent.CopyOnWriteArrayList<String>(); val sink = MemSink()
                    SynthJob.toModel = { sent += it }
                    SynthJob(ctx, null, pool, AudioClock()).run(bookRequest(text), sink)
                    assertEquals(0, sink.errors); assertEquals(1, sink.done)
                    return sent.joinToString(" ").replace("+", "")
                }
                val first = model(); val second = model()
                assertEquals("${pack.id}: первый абзац не как второй", second, first)
                for (w in words) assertTrue("${pack.id}: нет «$w» в $first", w in first)
            }
        } finally { SynthJob.toModel = null; pool.shutdownNow(); SileroModels.player(ctx).release(); SileroModels.shared(ctx).release() }
    }

    private fun srNotDelayed(bookText: String, label: String, limit: Boolean = true) {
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
            // по 21 фразе с книгой и без, тремя чередующимися сериями по 7
            val alone = ArrayList<Long>(); val withBook = ArrayList<Long>()
            repeat(3) { round ->
                for (n in 1..7) alone += srFirst(round * 20 + n)
                val book = MemSink()
                val job = SynthJob(ctx, null, pool, AudioClock())
                // книга с запасом (без гейта 4 x TEN кончались к третьей фразе), после серии отменяем
                val t = Thread { job.run(bookRequest(bookText), book) }.apply { start() }
                // сбой книги не зовет done(): без этих проверок часть фраз замерилась бы без книги
                fun bookRuns() { assertEquals("сбой книги", 0, book.errors); assertTrue("книга кончилась раньше фраз чтеца", book.done == 0 && t.isAlive) }
                try {
                    assertTrue("книга не дала звука", book.firstAudio.await(120, TimeUnit.SECONDS))
                    for (n in 8..14) {
                        bookRuns()
                        withBook += srFirst(round * 20 + n)
                        Thread.sleep(200)
                    }
                    bookRuns()
                } finally { job.cancel(); t.join(120_000) }
                assertFalse("задача книги не кончилась", t.isAlive)
            }
            val a = alone.sorted()[alone.size / 2]; val b = withBook.sorted()[withBook.size / 2]
            val msg = "$label: первый звук чтеца без книги $alone (медиана $a), с книгой $withBook (медиана $b, максимум ${withBook.max()})"
            android.util.Log.i("RuVoiceTest", msg)
            if (limit) assertTrue(msg, b <= a * 1.2 && b - a <= 150)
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

    /** Сноске - свой голос, темп и высота, и реплике в ней тоже; слова книги до нее и после байт в байт прежние. */
    @Test fun playerNoteVoice() {
        val t = "Он подошёл к замку. Сноска. Замок стоял на горе. Конец сноски. Ворота были закрыты."
        val note = listOf(t.indexOf("Сноска")..t.indexOf(" Ворота"))
        val packs = Packs.installed(ctx.filesDir); val main = Voices.currentName(ctx)!!
        val same = Speaker.names(SileroModels.speakers(ctx), packs).filter { it != main && it.substringBefore('/', "") == main.substringBefore('/', "") }
        org.junit.Assume.assumeTrue("голос один", same.isNotEmpty())
        fun pcm(a: Aside?) = pcmOf(SynthRequest(t, null, null, 100, 100, Process.myUid(), null, player = true, rateOverride = 1f, aside = a))
        val base = pcm(Aside(note, "", 1f, 1f))
        assertTrue("голос другого пака звучит", base.contentEquals(pcm(Aside(note, "нет/такого", 1f, 1f))))
        fun loud(from: Int, to: Int) = (from until to).count { Math.abs(base[it].toInt()) > 300 }
        val quarter = Prefs(ctx).sampleRate / 4
        for ((what, a) in listOf("голос" to Aside(note, same[0], 1f, 1f), "темп" to Aside(note, "", 1.5f, 1f), "высота" to Aside(note, "", 1f, 0.8f))) {
            val own = pcm(a); val n = minOf(base.size, own.size)
            val head = (0 until n).firstOrNull { base[it] != own[it] } ?: n
            val tail = (0 until n).firstOrNull { base[base.size - 1 - it] != own[own.size - 1 - it] } ?: n
            assertTrue("$what: сноска прежняя", head + tail < n)
            assertTrue("$what: слова до сноски другие", loud(0, head) > quarter); assertTrue("$what: слова после сноски другие", loud(base.size - tail, base.size) > quarter)
            if (what == "темп") assertTrue("сноска не быстрее", own.size < base.size - quarter)
        }
    }

    /** Голос книги из пака, а реплики общими настройками отданы другому: голос из того же пака меняет только реплику, слова
     * автора байт в байт прежние. Голос другого пака не звучит. */
    @Test fun playerQuoteVoiceFromBookPack() {
        val packs = Packs.installed(ctx.filesDir); val speakers = packs.firstOrNull { it.id == "ru_voices" }?.speakers?.keys.orEmpty()
        org.junit.Assume.assumeTrue("нет пака ru_voices на телефоне", "kazbek" in speakers)
        val prefs = Prefs(ctx).apply { quoteOn = true; quoteRate = 1f; quotePitch = 1f }
        fun pcm(quote: String): ShortArray {
            prefs.quoteVoice = quote
            return pcmOf(SynthRequest("Она долго молчала.\n— Куда ты теперь пойдёшь?\nОн закрыл дверь.", Speaker.ttsName("ru_voices/kazbek", packs), null,
                100, 100, Process.myUid(), null, player = true, rateOverride = 1f))
        }
        val base = pcm("")
        assertTrue("зазвучал голос другого пака", base.contentEquals(pcm("aidar")))
        val quoted = pcm("ru_voices/" + speakers.first { it != "kazbek" })
        val n = minOf(base.size, quoted.size)
        val head = (0 until n).firstOrNull { base[it] != quoted[it] } ?: n
        val tail = (0 until n).firstOrNull { base[base.size - 1 - it] != quoted[quoted.size - 1 - it] } ?: n
        assertTrue("реплика прежним голосом", head + tail < n)
        fun loud(from: Int, to: Int) = (from until to).count { Math.abs(base[it].toInt()) > 300 }
        val quarter = Prefs(ctx).sampleRate / 4
        assertTrue("слова автора до реплики другие", loud(0, head) > quarter)
        assertTrue("слова автора после реплики другие", loud(base.size - tail, base.size) > quarter)
    }

    /** «Я – то есть брильянтщик» (жалоба 25.12.2026): «Я» слышно, оно не тянется, пауза на тире - по настройке. */
    @Test fun oneVowelBeforeDash() {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>(); SynthJob.toModel = { sent += it }
        val prefs = Prefs(ctx).apply { sampleRate = 24000 }
        fun pcm(dash: Int): ShortArray {
            prefs.dashPauseMs = dash; sent.clear()
            return pcmOf(SynthRequest("Я – то есть брильянтщик говорит.", null, null, 100, 100, Process.myUid(), null, player = true, rateOverride = 1f))
        }
        try {
            for (v in listOf("aidar", "baya", "kseniya", "eugene", "xenia")) {
                prefs.voice = v
                val a = pcm(400)
                assertTrue("$v: $sent", sent.single().contains("+я- – ", true))
                // громкость по 5 мс: первый звучащий кусок - «Я», за ним пауза тире
                val loud = a.toList().chunked(120) { c -> c.maxOf { Math.abs(it.toInt()) } > 600 }
                val from = loud.indexOf(true); var to = from; while (to < loud.size && loud.subList(to, minOf(loud.size, to + 20)).any { it }) to++
                val ms = (to - from) * 5
                android.util.Log.i("RuVoiceTest", "Я перед тире: $v $ms мс, всего ${a.size / 24} мс")
                assertTrue("$v: «Я» $ms мс", ms in 80..450)
                assertTrue("$v: пауза на тире не по настройке", a.size - pcm(100).size in 24 * 200..24 * 400)
            }
        } finally { SynthJob.toModel = null }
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
