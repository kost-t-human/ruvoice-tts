package ru.kost.ruvoice

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Экран "Читать другим движком": включение с согласием, движок и голос, знак ударения узнается сам. Нужен Google TTS. */
@RunWith(AndroidJUnit4::class)
class ForeignUiTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = ins.targetContext
    private val live = ctx.getSharedPreferences("ruvoice", Context.MODE_PRIVATE)
    private lateinit var saved: Map<String, *>
    private val prefs = Prefs(ctx)

    @Before fun setUp() {
        saved = HashMap(live.all); EnglishProxy.forget()
        assumeTrue(EnglishProxy.engines(ctx).any { it.pkg == EnglishProxy.GOOGLE })
        live.edit().apply { live.all.keys.filter { it.startsWith("fg_") }.forEach(::remove) }.commit()
    }
    @After fun tearDown() { restorePrefs(live, saved) }

    private fun waitFor(what: String, ms: Long, ok: () -> Boolean) { val t = System.currentTimeMillis(); while (!ok()) { if (System.currentTimeMillis() - t > ms) fail(what); Thread.sleep(50) } }
    private fun shot(name: String) { ins.waitForIdleSync(); Thread.sleep(400); ins.uiAutomation.takeScreenshot()?.let { b -> File(ctx.filesDir, "probe").apply { mkdirs() }.let { File(it, "$name.png").outputStream().use { o -> b.compress(Bitmap.CompressFormat.PNG, 90, o) } } } }
    private fun row(title: Int) = onView(allOf(isClickable(), hasDescendant(withText(title))))

    @Test fun turnOn() {
        ActivityScenario.launch(SettingsActivity::class.java).use {
            row(R.string.fe_title).check(matches(isNotChecked2())); onView(allOf(withText(R.string.fe_engine), isDisplayed())).check(doesNotExist())
            row(R.string.fe_title).perform(scrollTo(), click())
            onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
            assertFalse("без согласия не включается", prefs.fgOn); row(R.string.fe_title).check(matches(isNotChecked2()))
            row(R.string.fe_title).perform(scrollTo(), click())
            onView(withText(EnglishProxy.engines(ctx).first { it.pkg == EnglishProxy.GOOGLE }.label)).inRoot(isDialog()).perform(click())
            shot("fe-confirm")
            onView(withText(R.string.fe_enable)).inRoot(isDialog()).perform(click())
            assertTrue(prefs.fgOn); assertEquals(EnglishProxy.GOOGLE, prefs.fgEngine)
            onView(withText(R.string.fe_spare)).check(matches(isDisplayed()))
            shot("fe-voice")
            row(R.string.fe_voice).perform(scrollTo(), click())
            waitFor("голоса", 15_000) { runCatching { onView(withText(R.string.en_voice_choose)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
            shot("fe-voices")
            onView(allOf(withText(containsString("rud")), org.hamcrest.Matchers.not(withText(containsString(ctx.getString(R.string.en_voice_network)))))).inRoot(isDialog()).perform(click()); onView(withText(R.string.en_voice_choose)).inRoot(isDialog()).perform(click())
            assertTrue(prefs.fgVoice, "rud" in prefs.fgVoice)
            row(R.string.fe_title).perform(scrollTo(), click()); assertFalse("выключается без вопросов", prefs.fgOn)
        }
    }

    @Test fun rest() {
        prefs.fgEngine = EnglishProxy.GOOGLE; prefs.fgOn = true; prefs.fgStress = Prefs.FG_PLUS
        ActivityScenario.launch<RulesActivity>(android.content.Intent(ctx, RulesActivity::class.java).putExtra(RulesActivity.EXTRA_FOREIGN, true)).use {
            shot("fe-rest1")
            onView(withText(R.string.fe_check)).perform(scrollTo(), click())
            waitFor("проверено", 30_000) { prefs.fgStress == Prefs.FG_ACUTE }
            onView(withText(containsString(ctx.getString(R.string.fe_check_aloud)))).inRoot(isDialog()).check(matches(isDisplayed())); shot("fe-check")
            onView(withText(R.string.close)).inRoot(isDialog()).perform(click())
            row(R.string.fe_latin).perform(scrollTo(), click()); assertTrue(prefs.fgLatin)
            row(R.string.fe_stress).perform(scrollTo(), click()); onView(withText(R.string.fe_sign_own)).inRoot(isDialog()).perform(click())
            onView(withId(R.id.sign)).inRoot(isDialog()).perform(replaceText("^")); shot("fe-own"); onView(withText(R.string.save)).inRoot(isDialog()).perform(click())
            assertEquals("^" to Prefs.FG_OWN, prefs.fgOwnSign to prefs.fgStress); onView(withText(containsString("замо^к"))).check(matches(isDisplayed()))
            row(R.string.fe_own_settings).perform(scrollTo()); shot("fe-rest2")
        }
    }

    /** Строка-переключатель выключена: сам тумблер внутри нее не нажимается. */
    private fun isNotChecked2() = hasDescendant(allOf(withId(R.id.toggle), isNotChecked()))
}
