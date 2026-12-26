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
import java.util.Locale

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

    /** Выбрали такой движок: сказано почему нельзя, и переключатель выключен. */
    @Test fun choosingIt() {
        live.edit().apply { live.all.keys.filter { it.startsWith("fg_") }.forEach(::remove) }.commit()
        ActivityScenario.launch(SettingsActivity::class.java).use {
            onView(allOf(isClickable(), hasDescendant(withText(R.string.fe_title)))).perform(scrollTo(), click())
            onView(withText("Mute test engine")).inRoot(isDialog()).perform(scrollTo(), click())
            onView(withText(R.string.fe_enable)).inRoot(isDialog()).perform(click())
            val t = SystemClock.elapsedRealtime()
            while (runCatching { onView(withText(R.string.fe_silent)).inRoot(isDialog()).check(matches(isDisplayed())) }.isFailure) { if (SystemClock.elapsedRealtime() - t > 15_000) fail("нет объяснения"); SystemClock.sleep(100) }
            assertFalse(prefs.fgOn); onView(withText(R.string.close)).inRoot(isDialog()).perform(click()); quiet()
        }
    }
}
