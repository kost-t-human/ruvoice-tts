package ru.kost.ruvoice

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.allOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.SpeechListener
import ru.kost.ruvoice.player.SpeechLoop
import ru.kost.ruvoice.reader.SoundTrial
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Чужой движок играет звук сам и нам его не отдает ([MuteTts]): "запели оба", и пауза на него не действовала. */
class MuteEngineTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val pkg = InstrumentationRegistry.getInstrumentation().context.packageName
    private val live = ctx.getSharedPreferences("ruvoice", 0)
    private val prefs = Prefs(ctx)
    private lateinit var saved: Map<String, *>
    private lateinit var p: EnglishProxy

    @Before fun setUp() { saved = HashMap(live.all); EnglishProxy.forget(); EnglishProxy.unmute(pkg); state(""); p = EnglishProxy.create(ctx, Locale("ru", "RU")) }
    @After fun tearDown() { p.release(); EnglishProxy.unmute(pkg); restorePrefs(live, saved); EnglishProxy.releaseForeign(true); EnglishProxy.releaseForeign(false) }

    private fun state(mode: String): Bundle = ctx.contentResolver.call(Uri.parse("content://ru.kost.ruvoice.test.control"), "tts", mode, Bundle())!!
    private fun quiet() { val t = SystemClock.elapsedRealtime(); while (state("").getBoolean("playing")) { if (SystemClock.elapsedRealtime() - t > 3000) fail("движок звучит"); SystemClock.sleep(50) } }
    private fun ask(text: String) = p.synth(text, pkg, "", 1f, 1f, EnglishProxy.BOOKS) { false }

    @Test fun silencedAndNotAskedAgain() {
        assertTrue("движок виден", EnglishProxy.engines(ctx).any { it.pkg == pkg })
        val was = state("").getInt("asked")
        assertNull(ask("Он закрыл дверь.")); quiet()
        assertTrue(EnglishProxy.silent(pkg)); assertTrue(p.down(pkg, false)); assertTrue(p.down(pkg, true))
        assertNull(ask("И ушёл.")); assertEquals(1, state("").getInt("asked") - was)
        EnglishProxy.unmute(pkg)   // выбрали заново: пробуем еще раз
        assertNull(ask("И ушёл.")); assertEquals(2, state("").getInt("asked") - was); quiet()
    }

    /** Ошибка вместо звука: тоже замолкает, но это обычный сбой, а не приговор. */
    @Test fun failingIsSilencedToo() {
        state("fails")
        assertNull(ask("Он закрыл дверь.")); assertFalse(EnglishProxy.silent(pkg)); assertTrue(p.down(pkg, false)); quiet()
    }

    private class Rec : SpeechListener {
        val sentences = CopyOnWriteArrayList<Int>(); val words = CopyOnWriteArrayList<IntRange>(); @Volatile var ends = 0; @Volatile var error: Throwable? = null
        override fun onWord(bookStart: Int, bookEnd: Int) { words += bookStart..bookEnd }
        override fun onSentence(bookStart: Int, bookEnd: Int) { sentences += bookStart }
        override fun onProgress(chars: Int, audioMs: Long) {}
        override fun onEnd() { ends++ }
        override fun onError(e: Throwable) { error = e }
    }
    private fun until(what: String, ms: Long = 30_000, ok: () -> Boolean) { val t = SystemClock.elapsedRealtime(); while (!ok()) { if (SystemClock.elapsedRealtime() - t > ms) fail("$what; сказано ${said()}"); SystemClock.sleep(20) } }
    private fun said() = state("speaks").getStringArray("said")!!.drop(mark).map { it.replace("\u0301", "") }
    private var mark = 0
    private fun aloud(text: String, rec: Rec, run: (SpeechLoop) -> Unit) {
        prefs.fgEngine = pkg; prefs.fgOn = true; prefs.fgAloud = true; prefs.fgStress = Prefs.FG_ACUTE; mark = state("speaks").getStringArray("said")!!.size
        val l = SpeechLoop(ctx, SoundTrial.one(text, "ru"), PlayerPrefs(ctx), { emptyList() }, rec).apply { volume = 0f }
        try { run(l) } finally { l.stop() }
    }
    private val book = "Он закрыл дверь и медленно пошёл к реке. Там его давно ждали. Никто не сказал ни слова."

    /** Книга по предложению: следующее - когда договорил прежнее, место в книге идет за ним, слова не подсвечены. */
    @Test fun readsBookAloud() {
        val rec = Rec()
        aloud(book, rec) { l ->
            l.play(0); until("конец книги") { rec.ends > 0 }
            assertEquals(listOf("Он закрыл дверь и медленно пошёл к реке.", "Там его давно ждали.", "Никто не сказал ни слова."), said())
            assertEquals(listOf(0, book.indexOf("Там"), book.indexOf("Никто")), rec.sentences.toList()); assertNull(rec.error)
            assertTrue("${rec.words}", rec.words.all { it.first == it.last }); assertTrue(l.stats.firstAudioMs > 0)
        }
    }

    /** Пауза его останавливает, дальше - то же предложение с начала; таймер дает договорить. */
    @Test fun pauseAndTimerAloud() {
        val rec = Rec()
        aloud(book, rec) { l ->
            l.play(0); until("второе") { said().size == 2 }; SystemClock.sleep(100)
            assertEquals(book.indexOf("Там"), l.pause()); until("замолчал", 1000) { !state("speaks").getBoolean("playing") }
            SystemClock.sleep(500); assertEquals("на паузе молчит", "stop", said().last()); val n = said().size
            assertTrue(l.resume()); until("снова второе") { said().size > n }; assertEquals("Там его давно ждали.", said()[n])
            l.stopAtSentenceEnd(); until("таймер") { rec.ends == 1 }; SystemClock.sleep(500)
            assertEquals("договорил и встал", n + 1, said().size); assertTrue(l.waiting)
            assertTrue(l.resume()); until("конец") { rec.ends == 2 }; assertEquals("Никто не сказал ни слова.", said().last())
        }
    }

    /** Голос сменили в самом движке, пока книга стояла: готовое прежним голосом выброшено, предложение спрошено заново. Голос, выбранный у нас, не трогаем. */
    @Test fun voiceChangedInEngine() {
        val l = SpeechLoop(ctx, SoundTrial.one(book, "ru"), PlayerPrefs(ctx), { emptyList() }, Rec()).apply { volume = 0f }
        prefs.fgEngine = pkg; prefs.fgOn = true; prefs.fgAloud = false; prefs.fgVoice = ""; mark = state("gives").getStringArray("said")!!.size
        fun asked() = state("gives").getStringArray("said")!!.drop(mark).size
        try {
            l.play(0); until("посчитано") { asked() >= 3 && l.aheadMs > 0 }; l.pause(); SystemClock.sleep(500); var n = asked()
            assertTrue(l.resume()); SystemClock.sleep(700); assertEquals("просто пауза: готовое цело", n, asked()); l.pause()
            l.renew(); until("спрошено заново") { asked() > n }; assertTrue(l.waiting); SystemClock.sleep(1000); n = asked()
            prefs.fgVoice = "свой"; l.renew(); SystemClock.sleep(700); assertEquals(n, asked())
        } finally { l.stop() }
    }

    /** Книга стояла на картинке, вернулись из другого приложения: читает дальше нее, а не встает снова. */
    @Test fun renewGoesPastImage() {
        val t = "Он ушел."; val at = t.length + 1; val player = PlayerPrefs(ctx); val stop = player.imageStop; player.imageStop = -1
        val paras = listOf(Para(ParaKind.TEXT, t, emptyList(), emptyList(), 0), Para(ParaKind.IMAGE, "", emptyList(), emptyList(), at), Para(ParaKind.TEXT, "Она ждала.", emptyList(), emptyList(), at + 1))
        val rec = Rec(); val l = SpeechLoop(ctx, BookDoc("t", "a", "ru", listOf(Chapter("", paras)), emptyMap(), null, mapOf(at to ImageRef("#u", ""))), player, { emptyList() }, rec).apply { volume = 0f }
        prefs.fgEngine = pkg; prefs.fgOn = true; prefs.fgAloud = false; prefs.fgVoice = ""; state("gives")
        try { l.play(0); until("у картинки") { l.waiting }; l.renew(); assertTrue(l.resume()); until("дочитано") { rec.ends == 1 } } finally { l.stop(); player.imageStop = stop }
    }

    /** Переход на ходу: прежнее обрывается, новое начинается один раз. */
    @Test fun seekAloud() {
        val rec = Rec()
        aloud(book, rec) { l ->
            l.play(0); until("первое") { said().size == 1 }
            l.seekTo(book.indexOf("Никто")); until("конец") { rec.ends > 0 }
            assertEquals(listOf("stop", "Никто не сказал ни слова."), said().drop(1))
        }
    }

    /** Ответил ошибкой: книга не встает, дальше читает голос RuVoice. */
    @Test fun failingAloudFallsBack() {
        val rec = Rec()
        aloud("Там его ждали. Все молчали.", rec) { l ->
            state("fails"); l.play(0)
            val t = SystemClock.elapsedRealtime(); while (rec.ends == 0) { if (SystemClock.elapsedRealtime() - t > 60_000) fail("не дочитано ${rec.error}"); SystemClock.sleep(50) }
            assertNull(rec.error); assertTrue(l.stats.audioMs > 0); assertTrue("слова голоса RuVoice видны", rec.words.any { it.last > it.first })
        }
    }

    /** Знак ударения ему ставят так же, а "только в омографах" - только в них. */
    @Test fun marksOnlyHomographs() {
        for (only in listOf(false, true)) {
            prefs.fgHomo = only; val rec = Rec()
            aloud("На двери висел старый замок.", rec) { l ->
                l.play(0); until("конец") { rec.ends > 0 }
                val raw = state("speaks").getStringArray("said")!!.last()
                assertTrue(raw, "замо\u0301к" in raw); assertEquals(raw, !only, "висе\u0301л" in raw)
            }
        }
    }

    /** Остальным - другим приложениям, экранному чтецу, записи - он не читает, голос RuVoice. */
    @Test fun onlyBookPlayer() {
        prefs.fgEngine = pkg; prefs.fgOn = true; prefs.fgAloud = true
        assertNull(EnglishProxy.reader(ctx, prefs)); assertEquals(pkg, EnglishProxy.reader(ctx, prefs, aloud = true)?.pkg)
    }

    /** Выбрали такой движок: сказано, что он за птица, переключатель выключен, пока не согласились читать им так. */
    @Test fun choosingIt() {
        live.edit().apply { live.all.keys.filter { it.startsWith("fg_") }.forEach(::remove) }.commit()
        ActivityScenario.launch(SettingsActivity::class.java).use {
            onView(allOf(isClickable(), hasDescendant(withText(R.string.fe_title)))).perform(scrollTo(), click())
            onView(withText("Mute test engine")).inRoot(isDialog()).perform(scrollTo(), click())
            onView(withText(R.string.fe_enable)).inRoot(isDialog()).perform(click())
            val t = SystemClock.elapsedRealtime()
            while (runCatching { onView(withText(R.string.fe_silent)).inRoot(isDialog()).check(matches(isDisplayed())) }.isFailure) { if (SystemClock.elapsedRealtime() - t > 15_000) fail("нет объяснения"); SystemClock.sleep(100) }
            assertFalse(prefs.fgOn); quiet()
            onView(withText(R.string.fe_enable)).inRoot(isDialog()).perform(click())
            assertTrue(prefs.fgOn); assertTrue(prefs.fgAloud); assertFalse(EnglishProxy.silent(pkg))
            onView(allOf(isClickable(), hasDescendant(withText(R.string.fe_aloud)))).perform(scrollTo()).check(matches(isDisplayed()))
            // голосов он не называет, а "Русский, голос ru" от системы ничего бы не поменял
            prefs.fgVoice = "ru"
            onView(allOf(isClickable(), hasDescendant(withText(R.string.fe_voice)))).perform(scrollTo(), click())
            val v = SystemClock.elapsedRealtime()
            while (runCatching { onView(withText(R.string.fe_own_settings)).inRoot(isDialog()).check(matches(isDisplayed())) }.isFailure) { if (SystemClock.elapsedRealtime() - v > 15_000) fail("не послали в настройки движка"); SystemClock.sleep(100) }
            assertEquals("", prefs.fgVoice)
        }
    }
}
