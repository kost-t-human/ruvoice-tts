package ru.kost.ruvoice

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.concurrent.Executors

/** "Читать другим движком" на живом телефоне: -e pkg <пакет>, без него - Google. Нет движка с русским - пропуск. Настройки возвращает. */
class ForeignEngineTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val raw = ctx.getSharedPreferences("ruvoice", 0)
    private val pool = Executors.newSingleThreadExecutor()
    private val pkg = InstrumentationRegistry.getArguments().getString("pkg") ?: EnglishProxy.GOOGLE
    private lateinit var saved: Map<String, *>
    private val prefs = Prefs(ctx)

    private class Heard(override val apart: Boolean = false) : Sink {
        val t0 = SystemClock.elapsedRealtime(); var first = 0L; var size = 0L; var done = 0; var errors = 0; var hz = 0; var parts = 0
        val words = ArrayList<Pair<Long, Int>>(); val segments = ArrayList<Int>(); val pcm = ArrayList<ShortArray>()
        override fun start(sampleRate: Int) = true.also { hz = sampleRate }
        override fun audio(pcm: ShortArray): Boolean { if (first == 0L) first = SystemClock.elapsedRealtime() - t0; size += pcm.size; parts++; this.pcm += pcm; return true }
        override fun silence(samples: Int): Boolean { size += samples; return true }
        override fun range(sample: Long, start: Int, end: Int) { words += sample to start }
        override fun done() { done++ }
        override fun error(code: Int) { errors++ }
        override fun segment(start: Int) { segments += start }
        fun ms() = size * 1000 / hz
    }

    @Before fun save() {
        saved = raw.all.filterKeys { it.startsWith("fg_") }
        val p = EnglishProxy.create(ctx, Locale("ru", "RU"))
        val voices = try { if (EnglishProxy.chosen(ctx, pkg) == null) null else p.voices(pkg) } finally { p.release() }
        assumeTrue("нет $pkg с русским", voices != null)
        Log.i("FOREIGN", "$pkg: голоса " + voices!!.joinToString { it.name + if (it.offline) "" else " (сеть)" })
        prefs.fgOn = true; prefs.fgEngine = pkg; prefs.fgVoice = ""; prefs.fgQuoteVoice = ""; prefs.fgSr = false
        SileroTtsService.phrases.clear()
    }
    @After fun restore() {
        pool.shutdownNow()
        raw.edit().apply { raw.all.keys.filter { it.startsWith("fg_") }.forEach { remove(it) }
            for ((k, v) in saved) when (v) { is Boolean -> putBoolean(k, v); is String -> putString(k, v); is Float -> putFloat(k, v); is Int -> putInt(k, v) } }.commit()
        EnglishProxy.releasePlayer(ctx); EnglishProxy.releaseForeign(false)
    }

    private val text = "Он закрыл старый замок на ключ и пошёл в древний замок. В 1917 году там жили 5 человек, т. е. вся семья. — Кто здесь? — спросил сторож."
    private fun read(player: Boolean, sink: Heard, t: String = text) = SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest(t, null, null, 100, 100, Process.myUid(), null, player = player), sink)!!
    private fun pss(): Int { Runtime.getRuntime().gc(); SystemClock.sleep(1500); return Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss / 1024 }

    /** Книгу читает чужой движок: звук и места слов есть, модель голоса в память не поднимается. */
    @Test fun readsWithoutOurVoice() {
        SileroModels.player(ctx).release()
        for (player in listOf(true, false)) repeat(2) { n ->
            val s = Heard(apart = player); val st = read(player, s)
            Log.i("FOREIGN", "плеер $player, раз $n: первый звук ${s.first} мс, звук ${s.ms()} мс, счет ${st.synthMs} мс, частей ${s.parts}, слов ${s.words.size}, места " +
                s.words.joinToString { (at, i) -> "${at * 1000 / s.hz}:${text.substring(i).takeWhile { !it.isWhitespace() }}" })
            assertEquals(1, s.done); assertEquals(0, s.errors); assertFalse("читал голос RuVoice", st.enMissed); assertEquals(pkg, st.other)
            assertTrue("звук ${s.ms()} мс", s.ms() in 5_000..25_000)
            assertTrue("слов ${s.words.size}", s.words.size >= 18)
            assertEquals("места слов идут вперед", s.words.map { it.first }.sorted(), s.words.map { it.first })
            assertEquals(s.words.map { it.second }.sorted(), s.words.map { it.second })
            assertTrue(s.words.last().first < s.size)
            if (player) assertEquals("начала предложений ${s.segments}", s.segments.sorted().distinct(), s.segments)
        }
        assertFalse("модель книги загружена", SileroModels.player(ctx).loaded)
    }

    /** Движок не ответил: предложение дочитывает голос RuVoice, и об этом сказано. */
    @Test fun fallsBackToOurVoice() {
        val c = EnglishProxy.foreign(ctx, Locale("ru", "RU"), true)
        c.fail(pkg)
        try {
            val s = Heard(); val st = read(true, s, "Он закрыл старый замок на ключ.")
            assertEquals(1, s.done); assertTrue(st.enMissed); assertNull(st.other); assertTrue(s.ms() > 1000)
        } finally { c.fail(null) }
        val s = Heard(); assertFalse(read(true, s, "Он закрыл старый замок на ключ.").enMissed)
    }

    /** Запись в файл голос посреди фразы не меняет: это ошибка. */
    @Test fun recordingFails() {
        val c = EnglishProxy.foreign(ctx, Locale("ru", "RU"), true); c.fail(pkg)
        try {
            val s = Heard()
            SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest("Он закрыл дверь.", null, null, 100, 100, Process.myUid(), null, player = true, strictVoice = true), s)
            assertEquals(1, s.errors); assertEquals(0, s.done)
        } finally { c.fail(null) }
    }

    /** Память процесса: читает другой движок и читает Silero. */
    @Test fun memory() {
        SileroModels.player(ctx).release(); SileroModels.shared(ctx).release()
        val empty = pss(); read(true, Heard()); val other = pss()
        prefs.fgOn = false; read(true, Heard()); val ours = pss()
        Log.i("FOREIGN", "память: до чтения $empty МБ, другой движок $other МБ, голос RuVoice $ours МБ")
        assertTrue("другой движок $other, свой $ours", other < ours - 30)
    }
}
