package ru.kost.ruvoice

import android.content.Context
import android.os.Process
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.slider.Slider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executors

/** Предел темпа экранного чтеца: звук настоящего SynthJob и строки на экране правил. Prefs возвращаются как были. */
@RunWith(AndroidJUnit4::class)
class SrSpeedDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val saved = listOf("ruvoice", "ruvoice_profiles").associateWith { HashMap(ctx.getSharedPreferences(it, Context.MODE_PRIVATE).all) }
    private val prefs = Prefs(ctx)
    private val pool = Executors.newSingleThreadExecutor()
    private val reader = ScreenReaders.Caller("ru.kost.speed.sr", "speed sr", true)
    private val other = ScreenReaders.Caller("ru.kost.speed.reader", "speed reader", false)

    @Before fun setUp() {
        assertFalse("выключите экранный чтец на время теста", ScreenReaders.anyActive(ctx))
        prefs.apply { voice = "xenia"; setupShown = true; rate = 1f; srRate = 1.5f; srMaxRate = SrSpeed.NO_LIMIT
            for (k in listOf("en_proxy_books", "en_proxy_sr", "sr_phrase_disk")) setRule(k, false) }
        SileroTtsService.phrases.clear()
    }
    @After fun tearDown() {
        ScreenReaders.selfAs = null; pool.shutdownNow(); SileroTtsService.phrases.clear()
        for ((n, m) in saved) restorePrefs(ctx.getSharedPreferences(n, Context.MODE_PRIVATE), m)
    }

    private fun say(who: ScreenReaders.Caller?, book: Boolean = false): Int {
        var n = 0; var done = false
        ScreenReaders.selfAs = who
        SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest("Настройки звука и вибрации", null, null, 200, 100, Process.myUid(), null, player = book,
            rateOverride = if (book) 1f else null), object : Sink {
            override fun start(sampleRate: Int) = true
            override fun audio(pcm: ShortArray): Boolean { n += pcm.size; return true }
            override fun silence(samples: Int) = true
            override fun range(sample: Long, start: Int, end: Int) {}
            override fun done() { done = true }
            override fun error(code: Int) {}
        })
        assertTrue(done); return n
    }

    /** Чтец просит ×2, наш темп ×1,5, предел ×2,5: у чтеца звук длиннее в 3 / 2,5 раза, у книги и другой читалки прежний. */
    @Test fun limitOnlySlowsReader() {
        val fast = say(reader); val book = say(null, book = true); val app = say(other)
        prefs.srMaxRate = 2.5f
        assertEquals(1.2, say(reader).toDouble() / fast, 0.03)
        assertEquals(2f, SrSpeed.asked, 0f)
        assertEquals(book, say(null, book = true)); assertEquals(app, say(other))
        prefs.srMaxRate = SrSpeed.NO_LIMIT
        assertEquals(fast, say(reader))
    }

    /** Без предела ключа нет: отпечаток настроек, а с ним готовые фразы, прежние. В файл настроек предел входит. */
    @Test fun limitInFile() {
        val was = prefs.stamp()
        prefs.srMaxRate = 2.5f; assertNotEquals(was, prefs.stamp())
        val file = prefs.exportJson()
        prefs.srMaxRate = SrSpeed.NO_LIMIT; assertEquals(was, prefs.stamp())
        val none = prefs.exportJson()
        prefs.importJson(file); assertEquals(2.5f, prefs.srMaxRate, 0f)
        prefs.importJson("""{"app":"ruvoice","prefs":{"sr_rate":1.5}}"""); assertEquals("файл без предела его не трогает", 2.5f, prefs.srMaxRate, 0f)
        prefs.importJson(none); assertEquals(SrSpeed.NO_LIMIT, prefs.srMaxRate, 0f)
    }

    /** Строка под ползунками: по последнему запросу чтеца, по ползункам и сразу, как чтец сменил темп. */
    @Test fun screenTellsRate() {
        say(reader)
        ActivityScenario.launch(RulesActivity::class.java).use { sc ->
            fun <T> at(f: (RulesActivity) -> T): T { var r: T? = null; sc.onActivity { r = f(it) }; return r!! }
            fun now() = at { it.findViewById<TextView>(R.id.srNow).text.toString() }
            fun num(a: RulesActivity, v: String) = v.replace('.', java.text.DecimalFormatSymbols(a.uiLocale).decimalSeparator)
            assertEquals(at { it.getString(R.string.sr_max_rate_none) }, at { it.findViewById<TextView>(R.id.srMaxRateValue).text.toString() })
            assertEquals(at { it.getString(R.string.sr_now, "2", "3") }, now())
            at { it.findViewById<Slider>(R.id.srMaxRate).value = 2.5f }
            assertEquals(at { it.getString(R.string.sr_now, "2", "3") + " " + it.getString(R.string.sr_now_limited, num(it, "2.5")) }, now())
            SrSpeed.of(prefs, 1f); ins.waitForIdleSync()
            assertEquals(at { it.getString(R.string.sr_now, "1", num(it, "1.5")) }, now())
        }
        assertEquals("сохранилось при уходе с экрана", 2.5f, prefs.srMaxRate, 0.001f)
    }
}
