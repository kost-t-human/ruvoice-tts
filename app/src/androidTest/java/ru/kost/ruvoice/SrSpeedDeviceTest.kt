package ru.kost.ruvoice

import android.content.Context
import android.os.Process
import android.widget.Button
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

/** Предел темпа экранного чтеца и проба: звук настоящего SynthJob и строки на экране правил. Prefs возвращаются как были. */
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
        SrSpeed.stop(); ScreenReaders.selfAs = null; pool.shutdownNow(); SileroTtsService.phrases.clear()
        for ((n, m) in saved) restorePrefs(ctx.getSharedPreferences(n, Context.MODE_PRIVATE), m)
    }

    private fun say(who: ScreenReaders.Caller?, book: Boolean = false): Int {
        var n = 0; var done = false
        ScreenReaders.selfAs = who
        SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest("Настройки звука и вибрации", null, null, 200, 100, Process.myUid(), null, player = book,
            rateOverride = if (book) 1f else null), object : Sink {
            override fun start(sampleRate: Int) = true
            override fun audio(pcm: ShortArray): Boolean { n += pcm.size; return true }
            // тишина внутри фразы в готовом звуке лежит вместе со словами, тишина перед фразой - нет
            override fun silence(samples: Int): Boolean { n += samples; return true }
            override fun leadInDone() { n = 0 }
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

    private fun sound(rate: Float, max: Float = SrSpeed.NO_LIMIT) = ins.runOnMainSync { SrSpeed.start(ctx, rate, max, "") }

    /** Пробу слышно сразу, конец пробы тоже, хотя обе фразы уже готовы в памяти. Настройки и их отпечаток на месте. */
    @Test fun trialNotMixedWithReadyPhrases() {
        val was = say(reader); val book = say(null, book = true); val app = say(other); val stamp = prefs.stamp()
        val ready = SileroTtsService.phrases.size
        sound(0.75f)
        val slow = say(reader)
        assertEquals(2.0, slow.toDouble() / was, 0.05)
        assertEquals("звук пробы готов отдельно", ready + 1, SileroTtsService.phrases.size)
        assertEquals("книга", book, say(null, book = true)); assertEquals("читалка", app, say(other))
        assertEquals(1.5f, prefs.srRate, 0f); assertEquals(stamp, prefs.stamp())
        ins.runOnMainSync { SrSpeed.stop() }
        assertEquals(was, say(reader))
        sound(1.5f, 1.5f); assertEquals("предел тоже пробуют", slow, say(reader))
    }

    /** Срок вышел, пока главный поток занят (или телефон спал): фраза чтеца уже прежним темпом. */
    @Test fun trialEndsWithoutMainThread() {
        val was = say(reader)
        sound(0.75f)
        ins.runOnMainSync { Thread.sleep(SrSpeed.TRY_MS + 100); assertNull(SrSpeed.trial()); assertEquals(3f, SrSpeed.of(prefs, 2f), 0f) }
        assertEquals(was, say(reader))
    }

    /** Кнопка: поворот и уход с экрана пробу не прерывают и пробное не записывают, само возвращается, «Оставить» записывает. */
    @Test fun tryAndKeepOnScreen() {
        ActivityScenario.launch(RulesActivity::class.java).use { sc ->
            fun <T> at(f: (RulesActivity) -> T): T { var r: T? = null; sc.onActivity { r = f(it) }; return r!! }
            fun rate() = at { it.findViewById<Slider>(R.id.srRate).value }
            fun move(v: Float) = at { it.findViewById<Slider>(R.id.srRate).value = v }
            fun press() = at { it.findViewById<Button>(R.id.srTry).performClick() }
            fun label() = at { it.findViewById<Button>(R.id.srTry).text.toString() }
            val tryIt = at { it.getString(R.string.sr_try) }; val keep = at { it.getString(R.string.sr_try_keep) }
            press(); assertNull("нечего пробовать", SrSpeed.trial())
            move(1f); assertNull(SrSpeed.trial())
            press(); assertEquals(1f, SrSpeed.trial()!!.rate, 0.001f); assertEquals(keep, label())
            sc.recreate()
            assertEquals("поворот", 1f, rate(), 0.001f); assertEquals(keep, label()); assertNotNull(SrSpeed.trial())
            sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); assertNotNull("ушли с экрана", SrSpeed.trial())
            assertEquals("пробное записано", 1.5f, prefs.srRate, 0.001f)
            sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            val t = System.currentTimeMillis(); while (label() == keep && System.currentTimeMillis() - t < SrSpeed.TRY_MS + 3000) Thread.sleep(100)
            assertEquals(tryIt, label()); assertEquals("вернулось", 1.5f, rate(), 0.001f)
            sc.recreate(); assertEquals(1.5f, rate(), 0.001f); assertEquals(1.5f, prefs.srRate, 0.001f)

            move(1f); press(); move(1.2f); assertEquals("сдвинули посреди пробы", 1.2f, SrSpeed.trial()!!.rate, 0.001f)
            press(); assertNull(SrSpeed.trial()); assertEquals(1.2f, prefs.srRate, 0.001f); assertEquals(tryIt, label())
        }
        assertEquals(1.2f, prefs.srRate, 0.001f)
    }

    /** Число вводят нажатием на строку над ползунком; введенное между делениями переживает поворот и уход с экрана, а рукой
     * ползунок снова ходит по делениям. */
    @Test fun rateByNumber() {
        ActivityScenario.launch(RulesActivity::class.java).use { sc ->
            fun <T> at(f: (RulesActivity) -> T): T { var r: T? = null; sc.onActivity { r = f(it) }; return r!! }
            fun slider() = at { it.findViewById<Slider>(R.id.srRate) }
            at { (it.findViewById<android.view.View>(R.id.srRateValue).parent as android.view.View).performClick() }
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.EditText::class.java)).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog())
                .perform(androidx.test.espresso.action.ViewActions.replaceText("1,23"))
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withText(R.string.save)).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(androidx.test.espresso.action.ViewActions.click())
            assertEquals(1.23f, slider().value, 0.001f); assertEquals("×1.23", at { it.findViewById<android.widget.TextView>(R.id.srRateValue).text.toString() })
            sc.recreate(); assertEquals("поворот", 1.23f, slider().value, 0.001f); assertEquals(1.23f, prefs.srRate, 0.001f)
            // проба вернулась сама: введенное не округлилось
            at { a -> a.findViewById<Slider>(R.id.srRate).value = 1.5f; a.findViewById<Button>(R.id.srTry).performClick() }; assertNotNull(SrSpeed.trial())
            ins.runOnMainSync { SrSpeed.stop(); SrSpeed.onChange!!() }; ins.waitForIdleSync(); assertEquals("после пробы", 1.23f, slider().value, 0.001f)
            // сотня шагов с клавиатуры: значение не сползает с сетки, иначе Slider падал на следующей отрисовке
            at { a -> a.findViewById<Slider>(R.id.srRate).let { s -> repeat(70) { s.value += s.stepSize }; assertEquals(1.93f, s.value, 0f); s.value = 1.23f } }
            assertEquals("чтецу - кнопка", android.widget.Button::class.java.name, at { (it.findViewById<android.view.View>(R.id.srRateValue).parent as android.view.View).createAccessibilityNodeInfo().className })
            // нажать и отпустить правее середины
            fun touch(what: Int) = at { a -> a.findViewById<Slider>(R.id.srRate).let { it.dispatchTouchEvent(android.view.MotionEvent.obtain(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), what, it.width * 0.6f, it.height / 2f, 0)) } }
            touch(android.view.MotionEvent.ACTION_DOWN); touch(android.view.MotionEvent.ACTION_UP)
            val v = slider().value; assertTrue("$v", v > 1.24f && Math.abs(v * 20 - Math.round(v * 20)) < 0.01f); assertEquals(0.05f, slider().stepSize, 0.0001f)
        }
    }

    /** Включили другой профиль - пробы поверх его темпа нет. */
    @Test fun profileEndsTrial() {
        val p = Profiles(ctx); val was = p.active().id
        p.add("проба темпа"); sound(0.75f)
        p.switchTo(was)
        assertNull(SrSpeed.trial())
    }
}
