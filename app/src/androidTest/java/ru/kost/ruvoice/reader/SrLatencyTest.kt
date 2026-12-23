package ru.kost.ruvoice.reader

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
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.player.PlayerService
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Замер, только с `-e bench 1`: быстрые свайпы экранного чтеца. Серия - пять коротких подписей, каждая следующая снимает прежнюю
 * (QUEUE_FLUSH) через 80-150 мс. Меряем от последнего speak до первой порции с речью (тишина впереди не в счет) и сколько речи снятых
 * подписей отдано уже после того, как их сняли. Порогов нет, числа - в журнале RuVoiceTest и в [out].
 *
 * Запрос идет настоящим TextToSpeech к нашему движку, чтецом его делает ScreenReaders.selfAs, как в GoldenSynthTest: в релизе ее никто не ставит.
 * Чего здесь нет: движок в том же процессе, поэтому без переброски между процессами, и порция отдана еще не значит, что звучит.
 * Готовые фразы выключены: каждая подпись считается моделью.
 *
 * [cold] меряет одну серию на процесс, поэтому запускать его отдельно и много раз, итог считается по всем строкам файла.
 */
@RunWith(AndroidJUnit4::class)
class SrLatencyTest : BookScreen() {
    private val args = InstrumentationRegistry.getArguments()
    private val series = args.getString("series")?.toInt() ?: 24
    private val out = File(ctx.getExternalFilesDir(null), "sr_latency.txt")
    private val labels = listOf("Настройки звука", "Кнопка, назад", "Яркость экрана", "Сообщения, два новых", "Отправить", "Камера", "Поиск в контактах",
        "Вибрация включена", "Громкость звонка", "Журнал вызовов", "Беспроводные сети", "Обои и темы", "Батарея", "Ещё, кнопка", "Календарь", "Режим полёта выключен", "Галерея")
    private var tts: TextToSpeech? = null
    private var turn = 0

    /** Порция звука: чья, когда отдана, сколько в ней мс и есть ли речь. */
    private class Portion(val id: String, val at: Long, val ms: Long, val speech: Boolean)
    private val portions = ArrayList<Portion>()
    @Volatile private var rate = 48000
    @Volatile private var waited: Pair<String, CountDownLatch>? = null

    @Before fun setUp() {
        assumeTrue("замер только с -e bench 1", args.getString("bench") != null)
        assertFalse("выключите экранный чтец на время замера", ScreenReaders.anyActive(ctx))
        Prefs(ctx).apply { setRule("sr_phrase_disk", false); setRule("en_proxy_sr", false) }
        ScreenReaders.selfAs = ScreenReaders.Caller("ru.kost.latency.sr", "latency sr", true)
    }
    @After fun tearDown() { ScreenReaders.selfAs = null; tts?.shutdown(); SileroTtsService.phrases.clear() }

    private fun connect() {
        val ready = CountDownLatch(1); var status = -1
        val t = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.kost.ruvoice").also { tts = it }
        assertTrue("движок не подключился", ready.await(60, TimeUnit.SECONDS)); assertEquals(TextToSpeech.SUCCESS, status)
        t.setLanguage(Locale("ru", "RU"))
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onBeginSynthesis(id: String, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) { rate = sampleRateInHz }
            override fun onAudioAvailable(id: String, audio: ByteArray) {
                val at = SystemClock.elapsedRealtime()
                val pcm = ShortArray(audio.size / 2).also { ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
                synchronized(portions) { portions += Portion(id, at, pcm.size * 1000L / rate, Pcm.silentEdges(pcm).first < pcm.size) }
            }
            private fun end(id: String) { waited?.let { if (it.first == id) it.second.countDown() } }
            override fun onDone(id: String) = end(id)
            override fun onStop(id: String, interrupted: Boolean) = end(id)
            @Deprecated("") override fun onError(id: String) = end(id)
        })
    }

    /** Итог серии: мс до речи последней подписи; мс речи снятых, отданной после снятия; сколько снятых успело зазвучать. */
    private class Run(val first: Long, val late: Long, val heard: Int)

    private fun run(): Run {
        SileroTtsService.phrases.clear()
        synchronized(portions) { portions.clear() }
        val quiet = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }
        val ids = ArrayList<String>(); val said = ArrayList<Long>()
        for (k in 0 until SERIES) {
            val id = "s${turn}k$k"
            if (k == SERIES - 1) waited = id to CountDownLatch(1)
            ids += id; said += SystemClock.elapsedRealtime()
            assertEquals(TextToSpeech.SUCCESS, tts!!.speak(labels[(turn * SERIES + k) % labels.size], TextToSpeech.QUEUE_FLUSH, quiet, id))
            if (k < SERIES - 1) Thread.sleep(80L + (turn * 31 + k * 47) % 71)   // 80-150, от запуска к запуску одни и те же
        }
        turn++
        assertTrue("последняя подпись не дочитана", waited!!.second.await(120, TimeUnit.SECONDS))
        val got = synchronized(portions) { portions.filter { it.speech } }
        val first = got.firstOrNull { it.id == ids.last() } ?: error("речи последней подписи нет")
        val cut = ids.dropLast(1)
        return Run(first.at - said.last(), got.filter { p -> cut.indexOf(p.id).let { it >= 0 && p.at >= said[it + 1] } }.sumOf { it.ms }, cut.count { id -> got.any { it.id == id } })
    }

    private fun percentile(sorted: List<Long>, p: Int) = sorted[((sorted.size * p + 99) / 100 - 1).coerceAtLeast(0)]
    private fun tell(name: String, all: List<Long>, late: List<Long>, heard: Int, cut: Int) {
        val s = all.sorted()
        val line = "отклик чтеца, $name: серий ${s.size}, до речи медиана ${percentile(s, 50)} мс, 95% ${percentile(s, 95)} мс, от ${s.first()} до ${s.last()}; " +
            "речи снятых отдано после снятия ${late.sum()} мс (больше всего ${late.max()}), зазвучало снятых $heard из $cut"
        Log.i("RuVoiceTest", line); out.appendText("$line\n")
    }
    private fun many(name: String, check: () -> Unit = {}) {
        val runs = List(series) { check(); run().also { check(); Thread.sleep(300) } }
        out.appendText("$name, мс: ${runs.map { it.first }}\n")
        tell(name, runs.map { it.first }, runs.map { it.late }, runs.sumOf { it.heard }, runs.size * (SERIES - 1))
    }

    /** Процесс только что запущен, моделей в памяти нет. Одна серия, строка в файл, итог по всем таким строкам. */
    @Test fun cold() {
        assertTrue("движок в этом процессе уже работал: запускать только этот метод", SileroTtsService.journal().none { "сервис запущен" in it })
        connect()
        val r = run()
        out.appendText("cold ${r.first} ${r.late} ${r.heard}\n")
        val all = out.readLines().filter { it.startsWith("cold ") }.map { l -> l.split(' ').drop(1).map { it.toLong() } }
        tell("холодный процесс", all.map { it[0] }, all.map { it[1] }, all.sumOf { it[2] }.toInt(), all.size * (SERIES - 1))
    }

    @Test fun warm() {
        connect(); repeat(3) { run() }
        many("прогретый")
    }

    /** Книгу читает плеер, своими моделями на тех же ядрах. */
    @Test fun warmWithBook() {
        connect(); repeat(3) { run() }
        PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(300)))), null, true)
        waitFor("книга звучит", 120_000) { states.lastOrNull()?.let { it.playing && it.wordEnd > it.offset } == true }
        many("прогретый, плеер читает книгу") { assertTrue("книга встала", now.playing) }
    }

    private companion object { const val SERIES = 5 }
}
