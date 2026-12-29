package ru.kost.ruvoice

import android.view.ContextThemeWrapper
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.hamcrest.Matchers.startsWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.reader.ReaderRules
import ru.kost.ruvoice.text.Rules

/** Поиск по всем настройкам движка: строки берутся с самих экранов. */
@RunWith(AndroidJUnit4::class)
class EngineSearchTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private fun <T> main(f: () -> T): T { var r: Result<T>? = null; ins.runOnMainSync { r = runCatching(f) }; return r!!.getOrThrow() }
    private fun str(id: Int) = ctx.getString(id)

    /** Без окна: что вообще находится. */
    @Test fun everythingIsListed() {
        val all = main { EngineSearch(ContextThemeWrapper(ctx, R.style.Theme_RuVoice)).items {} }; val names = all.map { it.title }
        for (id in listOf(R.string.fe_title, R.string.pause_dash, R.string.idle_on, R.string.sr_rate, R.string.quote_on, R.string.focus_level, R.string.en_engine, R.string.en_min_words, R.string.en_min_words_sr, R.string.fe_wait, R.string.ui_title, R.string.callers_title))
            assertEquals(str(id), 1, names.count { it == str(id) })
        val shown = Rules.KEYS.map { str(ctx.resources.getIdentifier("rule_$it", "string", ctx.packageName)) }
        assertTrue("${shown.filter { it !in names }}", shown.count { it in names } > shown.size * 0.9)   // нет тех, которых нет у языка голоса
        assertEquals("без названия", emptyList<String>(), all.filter { it.title.isBlank() || it.place.isBlank() }.map { it.words })
        assertEquals("дважды на одном месте", emptyList<String>(), all.groupBy { it.title to it.place }.filter { it.value.size > 1 }.map { "${it.key}" })
        fun find(q: String) = ReaderRules.find(q, all.map { it.title to "${it.words} ${it.place}" }).map { all[it].title }
        assertTrue(str(R.string.quote_rate) in find(str(R.string.es_words_rate).substringBefore(',')))
        println("строк ${all.size}"); for (r in all) android.util.Log.i("EngineSearchTest", "${r.title} | ${r.place}")
    }

    private fun resumed() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
    private fun waitFor(what: String, f: () -> Boolean) { val t = System.currentTimeMillis(); while (!main(f)) { if (System.currentTimeMillis() - t > 8000) throw AssertionError("не дождались: $what; ${main { (resumed() as? SettingsActivity)?.let { "окно поиска ${it.finding?.isShowing}, вкладка ${it.findViewById<androidx.viewpager2.widget.ViewPager2>(R.id.pager).currentItem}" } ?: "${resumed()}" }}"); Thread.sleep(50) } }
    private fun find(id: Int) {
        onView(withId(R.id.settings_search)).perform(click())
        onView(withId(R.id.query)).inRoot(isDialog()).perform(replaceText(str(id))); Thread.sleep(600)
        // клавиатура сдвигает окно, и нажатие на ходу уходит мимо
        val row = onView(withText(startsWith(str(id) + "\n"))).inRoot(isDialog()); var was = -1
        fun top(): Int { var y = 0; row.check { v, e -> if (e != null) throw e; y = IntArray(2).also(v::getLocationOnScreen)[1] }; return y }
        while (true) { val now = top(); if (now == was) break; was = now; Thread.sleep(300) }
        row.perform(click())
    }

    /** Найденное открывается на своей вкладке, на экране правил и из меню. */
    @Test fun foundIsShown() {
        Prefs(ctx).setupShown = true
        ActivityScenario.launch(SettingsActivity::class.java).use {
            fun seen(id: Int) = resumed()?.findViewById<View>(id)?.let { it.isShown && it.getGlobalVisibleRect(android.graphics.Rect()) } == true
            find(R.string.pause_dash); waitFor("вкладка пауз") { seen(R.id.pauseDash) }
            find(R.string.quote_on); waitFor("правила") { resumed() is RulesActivity && seen(R.id.quoteOn) }
            main { resumed()!!.finish() }; waitFor("вернулись") { resumed() is SettingsActivity }
            find(R.string.about_title); waitFor("из меню") { resumed() is AboutActivity }
            main { resumed()!!.finish() }
        }
    }
}
