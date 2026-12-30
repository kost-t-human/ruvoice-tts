package ru.kost.ruvoice

import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.allOf
import org.junit.AfterClass
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Шрифт 200 % (предел Android 14) и тёмная тема: проверки доступности (контраст, зоны нажатия) и
 * своя — текст не обрезан по высоте (надпись не влезла в кнопку или строку фиксированной высоты).
 * Строки с заданным maxLines обрезаны намеренно (контекст в «Проверке»), их не трогаем.
 * Настройки меняются через shell и возвращаются после прогона. Прогон — как AccessibilityChecksTest.
 */
@RunWith(AndroidJUnit4::class)
class LargeTextTest {
    companion object {
        private val ui get() = InstrumentationRegistry.getInstrumentation().uiAutomation
        private fun sh(cmd: String): String =
            ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(cmd)).bufferedReader().use { it.readText().trim() }

        private var oldScale = "null"
        private var oldNight = ""

        @BeforeClass @JvmStatic fun bigTextDark() {
            // второй enable() в том же процессе (после AccessibilityChecksTest) бросает исключение
            accessibilityChecks()
            oldScale = sh("settings get system font_scale")
            oldNight = sh("cmd uimode night").substringAfter(": ").trim()
            sh("settings put system font_scale 2.0")
            sh("cmd uimode night yes")
            arrived(2f, "yes")
        }

        @AfterClass @JvmStatic fun restore() {
            if (oldScale == "null" || oldScale.isEmpty()) sh("settings delete system font_scale") else sh("settings put system font_scale $oldScale")
            if (oldNight.isNotEmpty()) sh("cmd uimode night $oldNight")
            arrived(oldScale.toFloatOrNull() ?: 1f, oldNight)
        }

        /** Шрифт и тема доходят до приложения позже команды: экран следующего класса, открытый до этого, пересоздался бы посреди теста. */
        private fun arrived(scale: Float, night: String) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            val t = SystemClock.elapsedRealtime()
            fun now() = app.resources.configuration.run { fontScale == scale && (night != "yes" && night != "no" || (night == "yes") == (uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)) }
            while (!now() && SystemClock.elapsedRealtime() - t < 10_000) SystemClock.sleep(50)
        }
    }

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun skipFirstRunHelp() {
        Prefs(ctx).setupShown = true
        ScreenReaderSettle.await()
    }

    /** Обрезанные по высоте надписи в окне — одной ошибкой со списком. */
    private fun assertNoClippedText() = onView(isRoot()).check { root, _ ->
        val bad = ArrayList<String>()
        fun walk(v: View) {
            if (!v.isShown) return
            if (v is TextView && v !is EditText && v.maxLines == Int.MAX_VALUE) {
                val layout = v.layout
                if (layout != null && v.text.isNotEmpty()) {
                    val avail = v.height - v.compoundPaddingTop - v.compoundPaddingBottom
                    val need = layout.getLineTop(v.lineCount)
                    if (need > avail + 1) {
                        val id = runCatching { v.resources.getResourceEntryName(v.id) }.getOrDefault("?")
                        bad += "$id «${v.text.take(40)}»: нужно $need px, есть $avail"
                    }
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        if (bad.isNotEmpty()) fail("Текст обрезан при шрифте 200 %:\n" + bad.joinToString("\n"))
    }

    @Test fun settingsTabs() {
        ActivityScenario.launch(SettingsActivity::class.java).use {
            assertNoClippedText()
            for (tab in listOf(R.string.tab_pauses, R.string.tab_stress, R.string.tab_replace, R.string.tab_audit, R.string.tab_voice)) {
                onView(allOf(withText(ctx.getString(tab)), isDescendantOfA(withId(R.id.tabs)))).perform(scrollTo(), click()) // при 200 % «Голос» за краем полосы вкладок
                assertNoClippedText()
            }
        }
    }

    @Test fun rulesScreen() {
        ActivityScenario.launch(RulesActivity::class.java).use { assertNoClippedText() }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext; val was = UiLook.get(ctx)
        try { UiLook.put(ctx, was.copy(theme = ru.kost.ruvoice.reader.ReaderTheme.OWN, likeBook = false)); ActivityScenario.launch(UiColorsActivity::class.java).use { assertNoClippedText() } } finally { UiLook.put(ctx, was) }
        ActivityScenario.launch<RulesActivity>(english()).use { assertNoClippedText() }
    }

    /** Вкладки языков на «Правилах» — только с паком второго языка (cis_be, cis_uk), иначе пропуск: подписи вкладок
     * и пояснение под ними не обрезаны, каждая вкладка — тоже. С паками be и uk вкладок три, полоса прокручивается (scrollable). */
    @Test fun rulesLanguageTabs() {
        val packs = Packs.installed(ctx.filesDir)
        val langs = Speaker.langs(SileroModels.speakers(ctx), packs)
        org.junit.Assume.assumeTrue("голоса одного языка", langs.size >= 2)
        ActivityScenario.launch(RulesActivity::class.java).use {
            assertTabLabelsWhole(langs.size)
            for (code in langs) {
                val label = ctx.getString(ctx.resources.getIdentifier("rules_lang_$code", "string", ctx.packageName))
                // При трёх языках и 200 % полоса прокручивается, но scrollTo() не годится: TabLayout на следующем проходе
                // разметки возвращает прокрутку к выбранной вкладке, «Белорусские голоса» видны наполовину (A32, 16.11.2026).
                // Вкладку выбираем самим TabLayout, как сделал бы свайп и тап.
                onView(withId(R.id.rulesTabs)).check { v, _ ->
                    val tabs = v as com.google.android.material.tabs.TabLayout
                    // check выполняется в главном потоке, выбор вкладки — прямо здесь
                    ((0 until tabs.tabCount).map { tabs.getTabAt(it)!! }.firstOrNull { it.text == label } ?: throw AssertionError("нет вкладки «$label»")).select()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertNoClippedText()
            }
        }
    }

    /** Подписи вкладок языков целиком: у вкладки TabLayout свой maxLines (2), [assertNoClippedText] её пропускает, а при
     * 200 % и трёх вкладках «Белорусские голоса» могли бы уйти в многоточие или потерять строку. Вкладок — [count]. */
    private fun assertTabLabelsWhole(count: Int) = onView(withId(R.id.rulesTabs)).check { tabs, _ ->
        val bad = ArrayList<String>()
        val labels = ArrayList<TextView>()
        fun walk(v: View) {
            if (v is TextView && v.text.isNotEmpty()) labels += v
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(tabs)
        if (labels.size != count) fail("вкладок ${labels.size}, языков $count")
        for (v in labels) {
            val layout = v.layout ?: continue
            val cut = (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 } || layout.getLineEnd(layout.lineCount - 1) < v.text.length
            // по высоте: TabLayout держит свою высоту (48 dp), вторая строка при 200 % уходит под нижний край вкладки
            val bottom = v.top + v.compoundPaddingTop + layout.getLineTop(layout.lineCount)
            val high = bottom > minOf(v.height + v.top, (v.parent as View).height) + 1
            if (cut || high || !v.isShown) bad += "«${v.text}»: ${layout.lineCount} строк, ширина ${v.width} px, низ текста $bottom px, вкладка ${(v.parent as View).height} px"
        }
        if (bad.isNotEmpty()) fail("Подпись вкладки обрезана при шрифте 200 %:\n" + bad.joinToString("\n"))
    }

    /** "Читать другим движком": строки на вкладке голоса и свой экран. */
    @Test fun foreignScreens() {
        val p = ctx.getSharedPreferences("ruvoice", 0); val saved = HashMap(p.all); val e = EnglishProxy.engines(ctx).firstOrNull()
        org.junit.Assume.assumeTrue("нет другого движка", e != null)
        try {
            Prefs(ctx).run { fgEngine = e!!.pkg; fgOn = true }
            ActivityScenario.launch(SettingsActivity::class.java).use { assertNoClippedText() }
            ActivityScenario.launch<RulesActivity>(android.content.Intent(ctx, RulesActivity::class.java).putExtra(RulesActivity.EXTRA_FOREIGN, true)).use {
                assertNoClippedText()
                InstrumentationRegistry.getInstrumentation().run { waitForIdleSync(); uiAutomation.takeScreenshot()?.let { b -> java.io.File(ctx.filesDir, "probe").apply { mkdirs() }.resolve("fe-large.png").outputStream().use { o -> b.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, o) } } }
                onView(withText(R.string.fe_own_settings)).perform(scrollTo()); assertNoClippedText()
            }
        } finally { restorePrefs(p, saved) }
    }

    @Test fun helperScreens() {
        ActivityScenario.launch(TroubleshootActivity::class.java).use { assertNoClippedText() }
        ActivityScenario.launch(AboutActivity::class.java).use { assertNoClippedText() }
    }

    private fun english() = android.content.Intent(InstrumentationRegistry.getInstrumentation().targetContext, RulesActivity::class.java)
        .putExtra(RulesActivity.EXTRA_ENGLISH, true)
}
