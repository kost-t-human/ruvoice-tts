package ru.kost.ruvoice

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.Stress
import java.util.concurrent.Executors

/** Сколько стоит текст до модели: на холодную и на каждой фразе. -e bench 1, одним запуском на процесс. */
@RunWith(AndroidJUnit4::class)
class TextCostDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private fun ms(t: Long) = (System.nanoTime() - t) / 1_000_000.0

    @Test fun cost() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench") == "1")
        fun out(s: String) { Log.i("RuVoiceTest", s); println(s) }
        val rules = Rules()
        var t = System.nanoTime(); val d = SileroModels.data(ctx); out("BENCH данные модели %.0f мс".format(ms(t)))
        t = System.nanoTime(); Layers.RU.prepare("Он пришел в 10:45.", d.alphabet.toString(), rules); out("BENCH первая нормализация %.0f мс".format(ms(t)))
        val m = SileroModels.shared(ctx)
        // холодный старт после выгрузки по простою: файлы уже в памяти системы
        m.ensureLoaded(null)
        for (w in listOf(true, false, true, false)) { SileroModels.oneByOne = w //TMP
        out("BENCH загрузка моделей " + (if (w) "подряд" else "разом") + ": " + List(6) { m.release(); val t0 = System.nanoTime(); m.ensureLoaded(null); ms(t0).toInt() }.sorted()) }
        fun each(n: Int, f: (Int) -> Unit): Double { repeat(5) { f(it) }; return List(n) { k -> System.nanoTime().let { f(k); ms(it) } }.sorted()[n / 2] }
        out("BENCH Stress %.1f мс".format(each(50) { Stress(d, m, emptyMap(), rules) }))
        out("BENCH поле ввода %.1f мс".format(each(100) { Rules.isEditField("Кнопка", Rules.EDIT_FIELD_MARKERS) }))
        val words = listOf("Настройки", "Звонок", "Сообщения", "Камера", "Галерея", "Часы", "Погода", "Музыка", "Заметки", "Карты")
        val pool = Executors.newSingleThreadExecutor()
        ScreenReaders.selfAs = ScreenReaders.Caller("ru.kost.cost.sr", "cost", true)
        try {
            fun first(text: String): Double { var at = -1.0; val t0 = System.nanoTime()
                SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest(text, null, null, 200, 100, Process.myUid(), null), object : Sink {
                    override fun start(sampleRate: Int) = true
                    override fun audio(pcm: ShortArray): Boolean { if (at < 0) at = ms(t0); return true }
                    override fun silence(samples: Int) = true
                    override fun range(sample: Long, start: Int, end: Int) {}
                    override fun done() {}
                    override fun error(code: Int) {}
                }); return at }
            SileroTtsService.phrases.clear()
            out("BENCH первая фраза чтеца с загрузкой %.0f мс".format(first("Рабочий стол")))
            val fresh = List(40) { k -> first("${words[k % 10]}, ${words[(k * 3 + 1 + k / 10) % 10].lowercase()} номер ${"аб вг де жз"[k / 10 * 3]}") }.sorted()
            out("BENCH новая фраза чтеца: медиана %.0f, p90 %.0f мс".format(fresh[20], fresh[36]))
            first("Рабочий стол"); val hit = List(40) { first("Рабочий стол") }.sorted()
            out("BENCH готовая фраза чтеца: медиана %.1f, p90 %.1f мс".format(hit[20], hit[36]))
        } finally { ScreenReaders.selfAs = null; pool.shutdownNow(); SileroTtsService.phrases.clear() }
    }
}
