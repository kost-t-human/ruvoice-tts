package ru.kost.ruvoice.reader

import android.content.Intent
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import org.hamcrest.Matchers.anything
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import java.io.File

/** Настройки плеера: каждая строка пишет свое значение, чтение берет его на ходу. Prefs пользователя возвращает BookScreen. */
@RunWith(AndroidJUnit4::class)
class PlayerSettingsTest : BookScreen() {
    private lateinit var a: PlayerSettingsActivity
    private val p by lazy { PlayerPrefs(ctx) }
    private val r by lazy { ReadingPrefs(ctx) }
    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)

    private fun settings(tab: Int = 0, more: Boolean = false, test: (ActivityScenario<PlayerSettingsActivity>) -> Unit) =
        ActivityScenario.launch(PlayerSettingsActivity::class.java).use { sc ->
            sc.onActivity { a = it }
            tab(tab); if (more) main { a.findViewById<View>(R.id.more_settings).performClick() }
            test(sc)
        }
    private fun tab(i: Int) { main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab(getTabAt(i)) } }; ins.waitForIdleSync() }

    private fun <V : View> all(root: View, type: Class<V>): List<V> =
        (if (type.isInstance(root)) listOf(type.cast(root)!!) else emptyList()) + ((root as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it), type) } } ?: emptyList())
    /** Строка с названием [title]. */
    private fun row(title: Int): View = a.findViewById<View>(R.id.rows).findViewWithTag(title)
    private fun shown(title: Int) = main { row(title).isShown }
    private fun flip(title: Int) = main { row(title).performClick() }
    private fun slide(title: Int, v: Float) = main { row(title).findViewById<Slider>(R.id.slider).value = v }
    private fun step(title: Int, button: Int) = main { row(title).findViewById<View>(button).performClick() }
    private fun value(title: Int) = main { row(title).findViewById<TextView>(R.id.hint).text.toString() }
    private fun pick(title: Int, i: Int) {
        main { row(title).performClick() }
        var last: Throwable? = null
        for (n in 0..20) { last = runCatching { onData(anything()).inRoot(isDialog()).atPosition(i).perform(click()) }.exceptionOrNull() ?: return; Thread.sleep(150) }
        throw AssertionError(str(title), last)
    }

    @Test fun voiceSettingsPersist() = settings(more = true) {
        pick(R.string.ps_voice, 1); assertTrue(p.voice.isNotEmpty()); pick(R.string.ps_voice, 0); assertEquals("", p.voice)
        slide(R.string.reader_tempo, 1.45f); waitFor("темп") { p.tempo == 1.45f }
        pick(R.string.ps_highlight, 0); assertFalse(r.highlight)
        pick(R.string.ps_highlight, 2); assertTrue(r.highlight); assertTrue(p.highlightWord)
        pick(R.string.ps_highlight, 1); assertTrue(r.highlight); assertFalse(p.highlightWord)
        flip(R.string.reader_read_notes); assertFalse(p.footnotes)
        pick(R.string.ps_timer, 1); assertEquals(15, p.timerMinutes); assertEquals(str(R.string.reader_timer_min, 15), value(R.string.ps_timer))
        pick(R.string.ps_timer, 8); assertEquals(-1, p.timerMinutes)
        flip(R.string.ps_timer_every); assertTrue(p.timerEveryStart)
        slide(R.string.ps_skip_short, 5f); assertEquals(5, p.skipShort); slide(R.string.ps_skip_long, 50f); assertEquals(50, p.skipLong)
        // кнопками до любого значения: жест чтеца на таком ползунке прыгает через два
        step(R.string.ps_skip_long, R.id.greater); assertEquals("за краем", 50, p.skipLong)
        step(R.string.ps_skip_long, R.id.less); assertEquals(49, p.skipLong); step(R.string.ps_skip_long, R.id.greater); assertEquals(50, p.skipLong)
        step(R.string.reader_tempo, R.id.less); waitFor("темп на шаг") { p.tempo == 1.4f }
        pick(R.string.ps_warn, 1); assertEquals(1, p.timerWarning)
        pick(R.string.ps_fire, 1); assertTrue(p.timerPause)
        assertFalse("датчик выключен, а строки силы видны", shown(R.string.ps_power))
        flip(R.string.ps_shake); assertTrue(p.motion); assertTrue(shown(R.string.ps_power))
        pick(R.string.ps_mode, 1); assertEquals(1, p.motionMode)
        flip(R.string.ps_vibrate); assertFalse(p.motionVibrate)
        slide(R.string.ps_asleep_back, 7f); assertEquals(7, p.asleepBack)
        flip(R.string.ps_asleep); assertFalse(p.resumeFromAsleep); assertFalse(shown(R.string.ps_asleep_back))
        flip(R.string.ps_art); assertFalse(p.illustrationArtwork)
    }

    /** Голос прямой речи: общий переключатель, голоса только из пака книги, чужой выбор не стирается. */
    @Test fun quoteVoiceFollowsBookPack() {
        val q = Prefs(ctx).apply { quoteOn = false; quoteVoice = "" }
        val names = Speaker.names(SileroModels.speakers(ctx), Packs.installed(ctx.filesDir))
        assumeTrue("нужен пак голосов", !Speaker.sameEngine(names.first(), names.last()))
        settings {
            fun enabled() = main { row(R.string.quote_voice).isEnabled }
            val on = main { all(a.findViewById(R.id.rows), Button::class.java).single { it.text == str(R.string.en_proxy_enable) } }
            assertFalse("правило выключено", enabled()); assertEquals(str(R.string.ps_quote_off), value(R.string.quote_voice)); assertTrue(main { on.isShown })
            waitFor("экран в фокусе") { main { a.hasWindowFocus() } }
            flip(R.string.quote_voice); Thread.sleep(500); assertTrue("неактивная строка открыла список", main { a.hasWindowFocus() })
            main { on.performClick() }
            assertTrue(q.quoteOn); assertTrue(enabled()); assertFalse(main { on.isShown })
            assertEquals(str(R.string.ps_quote_main, "xenia"), value(R.string.quote_voice))
            pick(R.string.quote_voice, 1); assertEquals(names.first(), p.quoteVoice); assertEquals(names.first(), value(R.string.quote_voice))
            pick(R.string.ps_voice, names.size); assertEquals(names.last(), p.voice)
            assertEquals(str(R.string.ps_quote_other), value(R.string.quote_voice)); assertEquals("выбор стерт", names.first(), p.quoteVoice)
            pick(R.string.quote_voice, 1); assertTrue("не из пака книги: ${p.quoteVoice}", Speaker.sameEngine(p.quoteVoice, names.last()))
            pick(R.string.quote_voice, 0); assertEquals("", p.quoteVoice)
            assertEquals(str(R.string.ps_quote_main, Speaker.label(names.last())), value(R.string.quote_voice))
            q.quoteVoice = "xenia"; main { a.recreate() }; ins.waitForIdleSync(); waitFor("экран заново") { (resumed() as? PlayerSettingsActivity)?.takeIf { it !== a }?.also { a = it } != null }
            assertEquals("общий голос не подходит", str(R.string.ps_quote_other), value(R.string.quote_voice))
            flip(R.string.quote_voice)   // первый пункт называет общий голос, а не голос книги
            tapOn(withText(str(R.string.ps_quote_main, "xenia")), isDialog())
        }
    }

    @Test fun lookSettingsPersist() = settings(1, more = true) {
        slide(R.string.ps_size, 31f); assertEquals(31f, r.fontSizeSp)
        pick(R.string.ps_font, 2); assertEquals("mono", r.typeface)
        flip(R.string.ps_bold); assertTrue(r.bold)
        slide(R.string.ps_lines, 1.5f); assertEquals(1.5f, r.lineSpacing, 1e-4f)
        slide(R.string.ps_sides, 30f); assertEquals(30, r.marginDp)
        slide(R.string.ps_top, 2f); assertEquals(2, r.marginTopDp); slide(R.string.ps_bottom, 4f); assertEquals(4, r.marginBottomDp)
        assertFalse(shown(R.string.ps_bright)); flip(R.string.ps_bright_system); assertTrue(shown(R.string.ps_bright))
        slide(R.string.ps_bright, 40f); assertEquals(0.4f, r.brightness, 1e-4f); assertEquals(0.4f, main { a.window.attributes.screenBrightness }, 1e-4f)
        slide(R.string.ps_bright, -30f); assertEquals(-0.3f, r.brightness, 1e-4f)
        flip(R.string.ps_bright_system); assertEquals(-1f, r.brightness)
        slide(R.string.ps_para, 0.7f); assertEquals(0.7f, r.paraSpacingEm, 1e-4f); slide(R.string.ps_red, 0f); assertEquals(0f, r.redLineEm)
        flip(R.string.ps_justify); assertFalse(r.justify)
        pick(R.string.ps_hyphens, 2); assertEquals(Hyphenation.FULL, r.hyphenation)
        pick(R.string.ps_color, 3); assertEquals(3, r.highlightColor)
        flip(R.string.ps_widows); assertFalse(r.widows)
        pick(R.string.ps_turn, 2); assertEquals(ScreenOrientation.LANDSCAPE, r.orientation)
        pick(R.string.ps_screen, 1); assertEquals(KeepScreenOn.ALWAYS, r.keepScreenOn)
        flip(R.string.ps_volume); assertFalse(r.volumeKeysTurnPages)
        flip(R.string.ps_mirror); assertTrue(r.tapZonesMirrored)
        flip(R.string.ps_dim_images); assertFalse(r.dimImagesAtNight)
        // у "Крупно" свои нижние границы: ползунки с них и начинаются, "Жирнее" ничего бы не меняло
        r.fontSizeSp = 14f; r.lineSpacing = 1f
        pick(R.string.ps_theme, ReaderTheme.LARGE.ordinal); assertEquals(ReaderTheme.LARGE, r.theme)
        assertEquals(28f, main { row(R.string.ps_size).findViewById<Slider>(R.id.slider).run { assertEquals(28f, valueFrom); value } })
        assertFalse(shown(R.string.ps_bold)); assertEquals("тема поменяла размер", 14f, r.fontSizeSp)
        pick(R.string.ps_theme, ReaderTheme.SEPIA.ordinal); assertTrue(shown(R.string.ps_bold))
    }

    /** Образец верстается заново при каждой правке. */
    @Test fun sampleFollowsSettings() = settings(1) {
        val pv = main { all(a.findViewById(R.id.sample), PageView::class.java).single() }
        fun size() = main { pv.chapterLayout?.layouts?.get(0)?.paint?.textSize ?: 0f }
        waitFor("образец") { main { pv.page != null } }
        val was = size()
        slide(R.string.ps_size, 40f)
        waitFor("крупнее") { size() > was * 1.8f }
        assertFalse("образец мешает чтецу", main { pv.isImportantForAccessibility })
    }

    /** Датчик подменен: тестовые значения идут в тот же слушатель. */
    private fun shake(force: Float) = main { a.probe!!.run { stop(); feed(floatArrayOf(0f, 0f, 9.8f)); feed(floatArrayOf(force, 0f, 9.8f)); feed(floatArrayOf(force + 0.5f, 0f, 9.8f)) } }

    @Test fun calibrationSavesMax() {
        p.motion = true
        settings(more = true) {
            main { row(R.string.ps_tune).performClick() }
            waitFor("датчик") { a.probe != null }
            shake(1.3f)
            tapOn(withText(R.string.save), isDialog())
            assertEquals(1.3f, p.motionThreshold)
            waitFor("датчик отпущен") { main { a.probe } == null }
            assertEquals(str(R.string.ps_power_own, ReaderRules.tempo(1.3f, a.resources.configuration.locales[0])), value(R.string.ps_power))
        }
    }

    @Test fun strengthByWordsWithTrial() {
        p.motion = true
        settings {
            pick(R.string.ps_power, 2)
            assertEquals(2.5f, p.motionThreshold)
            shake(1.3f)
            onView(withText(R.string.ps_power_try)).inRoot(isDialog()).check(matches(isDisplayed()))
            shake(3f)
            onView(withText(R.string.ps_power_hit)).inRoot(isDialog()).check(matches(isDisplayed()))
            tapOn(withText(R.string.ps_done), isDialog())
            assertEquals(str(R.string.ps_power_strong), value(R.string.ps_power))
        }
    }

    @Test fun readingTakesSettingsOnTheGo() {
        p.timerEveryStart = true
        PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(12)))), null, true)
        waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        assertTrue("таймер", now.timerLeftMs > 0); assertFalse("датчик выключен", main { PlayerService.motionForTest() })
        settings(more = true) {
            slide(R.string.reader_tempo, 1.5f)
            waitFor("темп у плеера") { now.tempo == 1.5f }
            flip(R.string.ps_shake); waitFor("датчик включился на ходу") { main { PlayerService.motionForTest() } }
            flip(R.string.ps_shake); waitFor("датчик выключился на ходу") { !main { PlayerService.motionForTest() } }
            pick(R.string.ps_voice, 1)
            val n = states.size
            waitFor("читает новым голосом", 90_000) { now.playing && states.drop(n).map { it.offset }.distinct().size > 5 }
        }
    }

    @Test fun ownFontAddedRefusedDeleted() {
        val dir = File(ctx.filesDir, "fonts"); val before = Fonts.list(dir).toSet()
        val font = file("Проба.ttf", File("/system/fonts").listFiles()!!.first { it.name.startsWith("Roboto") && it.extension == "ttf" && it.length() < Fonts.MAX }.readBytes())
        try {
            settings(1) {
                main { a.addFont(font) }
                waitFor("шрифт") { r.typeface.endsWith(".ttf") }
                val f = File(r.typeface)
                assertTrue(f.exists() && f.parentFile == dir)
                waitFor("строка") { value(R.string.ps_font) == Fonts.name(f.path) }
                main { a.addFont(file("bad.ttf", "это не шрифт")) }
                waitFor("отказ") { main { all(a.window.decorView, TextView::class.java).any { it.text == str(R.string.ps_font_bad) } } }
                assertEquals(f.path, r.typeface)
                main { all(a.findViewById(R.id.rows), Button::class.java).single { it.text == str(R.string.ps_font_delete) }.performClick() }
                tapOn(withText(R.string.delete), isDialog())
                assertEquals("serif", r.typeface); assertFalse(f.exists())
            }
        } finally { (Fonts.list(dir) - before).forEach { it.delete() } }
    }

    /** Книга начинает фразу заново только из-за того, что слышно в ней. */
    @Test fun bookStampFollowsOnlySound() {
        val q = Prefs(ctx); val was = q.bookStamp()
        q.previewText = "проба"; q.dictPreviewText = "проба"; q.setCurrent(Dicts.Kind.STRESS, Dicts.NAMES); q.setSearchScope(Dicts.Kind.STRESS, Dicts.Scope.CURRENT)
        q.auditSortAlpha = !q.auditSortAlpha; q.accentBookTxt = !q.accentBookTxt; q.srRate = 1.7f
        for (k in listOf("sr_symbols", "sr_pauses_off", "en_proxy_sr")) q.setRule(k, !q.rules().on(k))
        q.commaPauseMs = q.commaPauseMs; q.pitch = q.pitch; q.quoteRate = q.quoteRate   // умолчания впервые записаны в файл
        assertEquals(was, q.bookStamp())
        for (change in listOf<() -> Unit>({ q.voice = "baya" }, { q.sampleRate = 72000 - q.sampleRate }, { q.commaPauseMs += 10 }, { q.quoteOn = !q.quoteOn }, { q.setOff(Dicts.Kind.STRESS, q.off(Dicts.Kind.STRESS) + Dicts.MAIN + "нет такого") })) {
            val old = q.bookStamp(); change(); assertNotEquals(old, q.bookStamp())
        }
        val dir = File(ctx.filesDir, "packs/zz_test"); val without = q.bookStamp()
        try {
            dir.mkdirs(); for (f in Packs.MODEL_FILES) File(dir, f).createNewFile()
            val json = JSONObject(ins.context.assets.open("golden_pack.json").bufferedReader().readText()).getJSONObject("pack").put("id", dir.name)
            File(dir, "pack.json").writeText(json.toString())
            assertNotEquals("пак поставлен", without, q.bookStamp())
        } finally { dir.deleteRecursively() }
        assertEquals("пак удален", without, q.bookStamp())
    }

    /** Экран книги, вернувшись из настроек, показывает страницу по новым, а без нужды не перестраивается. */
    @Test fun readerTakesNewLook() {
        lateinit var book: ReaderActivity
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("a.fb2", fb2("Старый мост", listOf(paras(12)))))).use {
            // соседний тест мог оставить экран на боку: книга просит портрет, и система строит ее окно второй раз
            waitFor("страница стоя") {
                val now = resumed() as? ReaderActivity
                now != null && main { now.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT && now.pv.page != null }.also { if (it) book = now }
            }
            val was = main { book.pv.page }
            main { PlayerSettingsActivity.open(book) }
            waitFor("настройки") { (resumed() as? PlayerSettingsActivity)?.also { a = it } != null }
            flip(R.string.ps_timer_every)
            main { a.finish() }
            waitFor("снова книга") { resumed() is ReaderActivity }; Thread.sleep(500)
            assertSame("экран книги перестроен зря", book, resumed())
            main { PlayerSettingsActivity.open(book) }
            waitFor("настройки") { (resumed() as? PlayerSettingsActivity)?.also { a = it } != null }
            tab(1); slide(R.string.ps_size, 36f)
            main { a.finish() }
            waitFor("экран заново") { (resumed() as? ReaderActivity)?.takeIf { it !== book }?.also { book = it } != null }
            waitFor("страница крупнее") { main { book.pv.page }.let { it != null && it != was } }
        }
    }
    private fun resumed() = main { androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).firstOrNull() }

    private fun sh(c: String) = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(c)).use { it.readBytes().decodeToString().trim() }

    /** Как слышит чтец, размер целей и целые подписи; при обычном шрифте и 200 %, стоя и лежа. Проверки ATF идут на касаниях. */
    @Test fun spokenAndWhole() {
        p.motion = true; r.brightness = 0.5f
        val scale = sh("settings get system font_scale")
        try {
            for (s in listOf("1.0", "2.0")) {
                sh("settings put system font_scale $s"); waitFor("шрифт") { ctx.resources.configuration.fontScale == s.toFloat() }
                for (land in listOf(false, true)) for (t in 0..1) settings(t) { sc ->
                    if (land) {
                        sc.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                        waitFor("лежа") { (resumed() as? PlayerSettingsActivity)?.takeIf { it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }?.also { a = it } != null }
                        assertEquals("вкладка после поворота", t, main { a.findViewById<TabLayout>(R.id.tabs).selectedTabPosition })
                    }
                    main { a.findViewById<View>(R.id.more_settings).let { (it.parent as ViewGroup).childCount.let { n -> assertTrue("строк на первом экране $n", n <= 12) } } }
                    // касание прокручивает к кнопке и запускает проверки доступности всего окна
                    onView(withId(R.id.more_settings)).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
                    ins.waitForIdleSync()
                    main { check("шрифт $s, лежа $land, вкладка $t") }
                    if (t == 0) { main { row(R.string.ps_power).performClick() }; tapOn(withText(R.string.ps_done), isDialog()) }   // обрезанную кнопку Espresso не нажмет
                }
            }
        } finally { if (scale == "null" || scale.isEmpty()) sh("settings delete system font_scale") else sh("settings put system font_scale $scale") }
    }

    private fun check(where: String) {
        val min = 48 * a.resources.displayMetrics.density - 1
        val rows = a.findViewById<View>(R.id.rows)
        val bad = ArrayList<String>()
        for (v in all(rows, View::class.java)) if (v.isShown && (v.isClickable || v is Slider)) {
            if (v.height < min || v.width < min) bad += "мала цель: $v"
            if (!v.isFocusable) bad += "без фокуса: $v"
            if (v.right > (v.parent as View).width) bad += "за краем: $v"
        }
        for (v in all(rows, TextView::class.java)) if (v.isShown && v !is EditText && v.layout != null)
            if (v.layout.getLineTop(v.lineCount) > v.height - v.compoundPaddingTop - v.compoundPaddingBottom + 1) bad += "обрезано: ${v.text}"
            else if ((1 until v.lineCount).map { v.layout.getLineStart(it) }.any { v.text[it - 1].isLetter() && v.text[it].isLetter() }) bad += "слово разорвано: ${v.text}"
        for (s in all(rows, Slider::class.java)) if (s.isShown) {
            if (s.contentDescription.isNullOrEmpty()) bad += "ползунок без названия"
            val head = (s.parent.parent as ViewGroup).getChildAt(0)
            if (all(head, TextView::class.java).any { it.isImportantForAccessibility }) bad += "у ползунка второй узел: ${s.contentDescription}"
        }
        for (s in all(rows, MaterialSwitch::class.java)) if (s.isShown && (s.isImportantForAccessibility || (s.parent as View).createAccessibilityNodeInfo().className != Switch::class.java.name)) bad += "тумблер отдельно от строки"
        assertEquals(where, emptyList<String>(), bad)
    }
}
