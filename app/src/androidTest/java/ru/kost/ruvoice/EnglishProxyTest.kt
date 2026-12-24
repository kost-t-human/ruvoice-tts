package ru.kost.ruvoice

import android.os.Bundle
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
import ru.kost.ruvoice.text.Rules
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * «Английский другим движком» на живом телефоне: движки видны (queries в манифесте), свой пакет в списке
 * не значится, чужой движок отдаёт звук, сервис заявляет английский и читает смешанный текст до конца.
 * Без другого движка с английским (эмулятор без Google TTS) тесты пропускаются, а не падают.
 * Настройки меняет на время теста и возвращает.
 */
@RunWith(AndroidJUnit4::class)
class EnglishProxyTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = Prefs(ctx)
    private var savedOff = emptySet<String>(); private var savedEngine = ""

    @Before fun save() { savedOff = prefs.rulesOff; savedEngine = prefs.enEngine; EnglishProxy.forget() }
    @After fun restore() { prefs.rulesOff = savedOff; prefs.enEngine = savedEngine }

    private fun engine(): EnglishProxy.Engine? = EnglishProxy.suggest(ctx, "")

    @Test fun enginesExcludeSelf() {
        assertTrue(EnglishProxy.engines(ctx).none { it.pkg == ctx.packageName })
    }

    @Test fun chosenIsStrict() {
        assertNull(EnglishProxy.chosen(ctx, ""))
        assertNull(EnglishProxy.chosen(ctx, "com.example.not.installed"))
        val e = engine(); assumeTrue("нет другого движка", e != null)
        assertEquals(e, EnglishProxy.chosen(ctx, e!!.pkg))
    }

    @Test fun proxySynthesizesEnglish() {
        val e = engine(); assumeTrue("нет другого движка", e != null)
        val p = EnglishProxy.create(ctx)
        try {
            val voices = p.voices(e!!.pkg)
            assumeTrue("у движка нет английского", !voices.isNullOrEmpty())
            Log.i("RuVoiceTest", "голоса ${e.pkg}: ${voices!!.joinToString { "${it.name}${if (it.offline) "" else " (сеть)"}" }}")
            val t0 = System.currentTimeMillis()
            val a = p.synth("Hello, this is a test.", e.pkg, "", 1f, 1f, EnglishProxy.BOOKS) { false }
            Log.i("RuVoiceTest", "английский ${System.currentTimeMillis() - t0} мс, ${a?.pcm?.size} сэмплов, ${a?.sampleRate} Гц")
            assertNotNull(a)
            assertTrue(a!!.sampleRate > 0)
            assertTrue("звук короче 0,3 с", a.pcm.size > a.sampleRate * 3 / 10)
        } finally { p.release() }
    }

    /** Файл, брошенный убитым процессом, при первом обращении удален. */
    @Test fun leftoversRemoved() {
        val e = engine(); assumeTrue("нет другого движка", e != null)
        val left = File(File(ctx.cacheDir, "en").apply { mkdirs() }, "u77-1.wav").apply { writeText("обрывок") }
        EnglishProxy.cleaned = false
        val p = EnglishProxy.create(ctx)
        try { p.synth("Settings", e!!.pkg, "", 1f, 1f, EnglishProxy.BOOKS) { false } } finally { p.release() }
        assertFalse(left.exists())
    }

    /** Кусок книги и фраза чтеца разом, каждый своим прокси: у каждого свой звук, а не пустой или чужой файл. */
    @Test fun twoInstancesDoNotShareFiles() {
        val e = engine(); assumeTrue("нет другого движка", e != null)
        val a = EnglishProxy.create(ctx); val b = EnglishProxy.create(ctx)
        val long = "The old keeper locked the heavy gates late in the evening, and the fog was rising over the river."
        fun say(p: EnglishProxy, text: String) = p.synth(text, e!!.pkg, "", 1f, 1f, EnglishProxy.BOOKS) { false }?.pcm?.size
        try {
            val refLong = say(a, long); val refShort = say(b, "Settings")
            assumeTrue("движок не читает английский", refLong != null && refShort != null)
            assertTrue(refLong!! > refShort!! * 2)
            repeat(5) { n ->
                val go = java.util.concurrent.CyclicBarrier(2); var gotLong: Int? = null; var gotShort: Int? = null
                val t1 = Thread { go.await(); gotLong = say(a, long) }.apply { start() }
                val t2 = Thread { go.await(); Thread.sleep(n * 20L); gotShort = say(b, "Settings") }.apply { start() }
                t1.join(60_000); t2.join(60_000)
                Log.i("RuVoiceTest", "два прокси $n: длинный $gotLong из $refLong, короткий $gotShort из $refShort")
                // движок не обязан повторять звук до сэмпла
                assertNotNull("$n: длинный пропал", gotLong); assertNotNull("$n: короткий пропал", gotShort)
                assertTrue("$n: длинный $gotLong вместо $refLong", Math.abs(gotLong!! - refLong) < refLong / 10)
                assertTrue("$n: короткий $gotShort вместо $refShort", Math.abs(gotShort!! - refShort) < refShort / 2)
            }
            assertEquals("файлы остались", 0, File(ctx.cacheDir, "en").list()!!.size)
        } finally { a.release(); b.release() }
    }

    /** Молчащий движок - мы сами: сервис занят запросом, который держит beforePrepare, и запросы прокси стоят за ним в очереди. */
    private fun silent(run: (EnglishProxy, String) -> Unit) {
        val ready = CountDownLatch(1); val reached = CountDownLatch(1); val gate = CountDownLatch(1)
        val f = File(ctx.cacheDir, "busy.wav"); val p = EnglishProxy.create(ctx, Locale("ru", "RU"))
        val tts = TextToSpeech(ctx, { ready.countDown() }, ctx.packageName)
        SynthJob.beforePrepare = { reached.countDown(); gate.await(60, TimeUnit.SECONDS) }
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile("Проверка номер ${SystemClock.elapsedRealtime()}.", Bundle(), f, "busy"))
            assertTrue("сервис не занят", reached.await(60, TimeUnit.SECONDS))
            run(p, ctx.packageName)
        } finally { SynthJob.beforePrepare = null; gate.countDown(); p.release(); tts.shutdown(); f.delete() }
    }
    /** Поток держит клиента прокси. */
    private fun holding(p: EnglishProxy, call: () -> Unit) = Thread(call).apply { start() }.also { t ->
        val till = SystemClock.elapsedRealtime() + 5000
        while (!p.connected && t.isAlive && SystemClock.elapsedRealtime() < till) Thread.sleep(10)
        assertTrue("клиент не занят", p.connected && t.isAlive)
    }

    /** Клиент занят долгим запросом: перебитый запрос уходит сразу, запрос чтеца - в свой срок. Срок вышел у самого движка -
     * пауза только чтецу, книга его ждет дальше. */
    @Test fun waitingRequestKeepsItsOwnTime() = silent { p, own ->
        val quit = AtomicBoolean(); val sr = EnglishProxy.Timeouts(init = 700, base = 700, perChar = 0, total = true)
        fun say(limits: EnglishProxy.Timeouts, stopped: () -> Boolean): Long {
            val t = SystemClock.elapsedRealtime(); assertNull(p.synth("Второй.", own, "", 1f, 1f, limits, stopped = stopped)); return SystemClock.elapsedRealtime() - t
        }
        val first = holding(p) { p.synth("Первый запрос.", own, "", 1f, 1f, EnglishProxy.BOOKS) { quit.get() } }
        try {
            val cut = say(EnglishProxy.BOOKS) { true }; assertTrue("перебитый ждал $cut мс", cut < 500)
            val late = say(sr) { false }; assertTrue("чтец ждал $late мс", late in 700..1500)
            assertTrue("первый еще держит клиента", first.isAlive); assertFalse("до движка не дошло, паузы нет", p.down(own, true))
        } finally { quit.set(true); first.join(5000) }
        assertFalse("первый ушел", first.isAlive)
        say(sr) { false }
        assertTrue("чтецу пауза", p.down(own, true)); assertFalse("книге нет", p.down(own, false))
    }

    /** Прогрев отдает клиента пришедшему запросу, подключение остается. */
    @Test fun warmYieldsToRequest() = silent { p, own ->
        val quit = AtomicBoolean()
        val warm = holding(p) { p.warm(own, "", EnglishProxy.Timeouts(init = 5_000, base = 20_000, perChar = 0)) }
        val ask = Thread { p.synth("Первый запрос.", own, "", 1f, 1f, EnglishProxy.BOOKS) { quit.get() } }.apply { start() }
        try {
            warm.join(1500); assertFalse("прогрев не уступил", warm.isAlive)
            Thread.sleep(300); assertTrue("запрос у движка", ask.isAlive); assertTrue("подключение осталось", p.connected); assertFalse("паузы нет", p.down(own, true))
        } finally { quit.set(true); ask.join(5000) }
    }

    /** Пауза после сбоя: у чтеца своя, книгу она не трогает, а сбой книги - общий. */
    @Test fun readerFailureIsSeparate() {
        val p = EnglishProxy.create(ctx); val pkg = "engine"
        fun down() = listOf(p.down(pkg, true), p.down(pkg, false))
        p.fail(pkg, sr = true); assertEquals("сбой у чтеца", listOf(true, false), down())
        p.fail(pkg); assertEquals("сбой у книги", listOf(true, true), down())
        p.fail(pkg, sr = true); assertEquals("сбой чтеца паузу книги не снял", listOf(true, true), down())
        p.fail(null); assertEquals("забыто", listOf(false, false), down())
    }

    /** Связь рвется раз за разом (текст длиннее 4000 знаков Android движку не отдает и отвечает ошибкой сразу): книге - пауза после повторного
     * захода, чтецу - после второй фразы подряд. Один обрыв паузы не дает. */
    @Test fun brokenTwiceIsLeftAlone() {
        val own = ctx.packageName; val long = "а".repeat(5000); val sr = EnglishProxy.Timeouts(init = 5_000, base = 5_000, perChar = 0, total = true)
        for ((limits, reader) in listOf(EnglishProxy.BOOKS to false, sr to true)) {
            val p = EnglishProxy.create(ctx, Locale("ru", "RU"))
            fun say() = assertNull(p.synth(long, own, "", 1f, 1f, limits) { false })
            try {
                say()
                if (reader) { assertFalse("один обрыв", p.down(own, true)); say() }
                assertTrue("пауза, чтец $reader", p.down(own, reader))
                if (reader) assertFalse("книге паузы нет", p.down(own, false))
            } finally { p.release() }
        }
        // между обрывами был другой движок: счет у каждого свой
        val p = EnglishProxy.create(ctx, Locale("ru", "RU"))
        try {
            assertNull(p.synth(long, own, "", 1f, 1f, sr) { false }); p.warm("ru.kost.no.such", "")
            assertNull(p.synth(long, own, "", 1f, 1f, sr) { false }); assertFalse("пауза после другого движка", p.down(own, true))
        } finally { p.release() }
    }

    /** Движок молчит, а чтеца перебивают раньше срока: пауза через два срока, а если на каждую фразу говорит "начал" - через четыре. */
    @Test fun startWithoutSoundIsNoAnswer() = silent { p, own ->
        assumeTrue("до Android 7 о звуке не говорят", android.os.Build.VERSION.SDK_INT >= 24)
        val sr = EnglishProxy.Timeouts(init = 1500, base = 1500, perChar = 0, total = true)
        fun phrases(begins: Boolean): Int {
            p.fail(null); assertNotNull("клиент не поднялся", p.voices(own)); var n = 0
            while (n < 30 && !p.down(own, true)) {
                val t = SystemClock.elapsedRealtime(); n++
                assertNull(p.synth("Фраза $n.", own, "", 1f, 1f, sr) { if (begins) p.listener.onStart(p.asking); SystemClock.elapsedRealtime() - t > 300 })
            }
            assertTrue("паузы нет за $n фраз, начал: $begins", p.down(own, true)); return n
        }
        val silent = phrases(false); val begun = phrases(true)
        assertTrue("пауза уже на $silent фразе", silent > 3); assertTrue("начавшего ждут дольше: $begun и $silent", begun > silent * 3 / 2)
    }

    @Test fun serviceReadsMixedTextAndClaimsEnglish() {
        val e = engine(); assumeTrue("нет другого движка", e != null)
        prefs.enEngine = e!!.pkg
        prefs.rulesOff = Rules(prefs.rulesOff).with("en_proxy_books", true).off
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, ctx.packageName)
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            assertTrue("английский не заявлен", tts.setLanguage(Locale.US) >= TextToSpeech.LANG_AVAILABLE)
            assertTrue(tts.setLanguage(Locale("ru", "RU")) >= TextToSpeech.LANG_AVAILABLE)
            val done = CountDownLatch(1); var errors = 0
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.countDown() }
                @Deprecated("") override fun onError(id: String?) { errors++; done.countDown() }
                override fun onError(id: String?, code: Int) { errors++; done.countDown() }
            })
            val f = File(ctx.cacheDir, "mixed.wav")
            assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile("Он сказал: I don't know what you mean, и ушёл.", Bundle(), f, "mixed"))
            assertTrue("synth timeout", done.await(180, TimeUnit.SECONDS))
            assertEquals(0, errors)
            assertTrue("звук слишком короткий", f.length() > 48000)
            Log.i("RuVoiceTest", "смешанный текст: ${f.length()} байт; журнал: ${SileroTtsService.journal().lastOrNull()}")
        } finally { tts.shutdown() }
    }

    /** Общий ползунок высоты английский не трогает, свой (enPitch) трогает (жалоба 18.12.2026). */
    @Test fun englishPitchIsSeparate() {
        val e = engine(); assumeTrue("нет другого движка", e != null)
        val savedPitch = prefs.pitch; val savedEnPitch = prefs.enPitch
        prefs.enEngine = e!!.pkg
        prefs.rulesOff = Rules(prefs.rulesOff).with("en_proxy_books", true).off
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, ctx.packageName)
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            tts.setLanguage(Locale("ru", "RU"))
            fun say(pitch: Float, enPitch: Float, name: String): ByteArray {
                prefs.pitch = pitch; prefs.enPitch = enPitch
                val done = CountDownLatch(1)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { done.countDown() }
                    @Deprecated("") override fun onError(id: String?) { done.countDown() }
                })
                val f = File(ctx.cacheDir, "$name.wav")
                assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile("I don't know what you mean.", Bundle(), f, name))
                assertTrue("synth timeout", done.await(120, TimeUnit.SECONDS))
                return f.readBytes()
            }
            say(1f, 1f, "p_warm") // холодный первый запрос отдаёт звук чуть длиннее, сравнивать с ним нельзя
            val base = say(1f, 1f, "p_base")
            assertTrue("звук слишком короткий", base.size > 48000)
            assertArrayEquals("общая высота изменила английский", base, say(2f, 1f, "p_main"))
            assertFalse("enPitch не изменил английский", base.contentEquals(say(1f, 2f, "p_en")))
        } finally { tts.shutdown(); prefs.pitch = savedPitch; prefs.enPitch = savedEnPitch }
    }
}
