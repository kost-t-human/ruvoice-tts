package ru.kost.ruvoice.reader

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.R.attr.colorSurface
import com.google.android.material.color.MaterialColors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.App
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.selectable
import ru.kost.ruvoice.showUiDialog
import java.io.File

/** Вид настроек, библиотеки и меню: тема, цвет, шрифт и размер букв. */
@RunWith(AndroidJUnit4::class)
class UiLookDeviceTest : BookScreen() {
    private val night = App.nightMode(ctx)
    @After fun back() = main { App.setNightMode(ctx, night) }

    private fun shot(name: String) { Thread.sleep(400); File(ctx.cacheDir, "ui-shots").apply { mkdirs() }.resolve("ui-$name.png").outputStream().use { ins.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 90, it) } }
    private inline fun <reified A : AppCompatActivity> on(crossinline check: (A) -> Unit) = ActivityScenario.launch<A>(Intent(ctx, A::class.java)).use { sc -> ins.waitForIdleSync(); sc.onActivity { check(it) } }
    private fun surface(a: AppCompatActivity) = MaterialColors.getColor(a, colorSurface, 1)
    private fun texts(v: View): List<TextView> = if (v is TextView) listOf(v) else if (v is ViewGroup) (0 until v.childCount).flatMap { texts(v.getChildAt(it)) } else emptyList()

    @Test fun themes() {
        for (t in UiLook.THEMES) {
            UiLook.put(ctx, UiLook.Set(theme = t))
            on<SettingsActivity> { assertEquals("$t", t.bg, surface(it)); assertEquals(t.dark, it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) }
            on<PlayerSettingsActivity> { assertEquals("$t", t.bg, surface(it)); val ink = it.obtainStyledAttributes(intArrayOf(android.R.attr.textColorPrimary, android.R.attr.textColorSecondary)); assertEquals("$t: надпись", t.text, ink.getColor(0, 1)); assertTrue("$t: пояснение", contrast(ink.getColor(1, 1), t.bg) >= 4.5); ink.recycle() }
        }
        UiLook.put(ctx, UiLook.Set(theme = ReaderTheme.SEPIA)); on<BooksActivity> { assertEquals(ReaderTheme.SEPIA.bg, surface(it)) }
        val plain = IntArray(UiLook.ACCENTS.size)
        for (i in plain.indices) { UiLook.put(ctx, UiLook.Set(accent = i)); on<SettingsActivity> { plain[i] = MaterialColors.getColor(it, androidx.appcompat.R.attr.colorPrimary, 1) } }
        assertEquals("цвета разные", plain.size, plain.toSet().size)
    }

    /** Выделенное в окне читается в каждой теме и с каждым цветом; сменили цвет - новое окно уже с ним. */
    @Test fun selection() {
        val r = ReadingPrefs(ctx)
        fun lit(a: AppCompatActivity) = com.google.android.material.dialog.MaterialAlertDialogBuilder(a).setMessage("Кот").create().run { show(); findViewById<TextView>(android.R.id.message)!!.let { it.selectable(); it.highlightColor to it.currentTextColor }.also { dismiss() } }
        for (t in listOf(null) + UiLook.THEMES) {
            UiLook.put(ctx, UiLook.Set(theme = t)); r.selectDay = 0; r.selectNight = 0
            on<SettingsActivity> { a ->
                val bg = MaterialColors.getColor(a, com.google.android.material.R.attr.colorSurfaceContainerHigh, 1)
                val marks = (0..HIGHLIGHT_PLAIN).map { i ->
                    r.selectDay = i; r.selectNight = i; UiLook.refresh(a); val (mark, ink) = lit(a)
                    val c = contrast(androidx.core.graphics.ColorUtils.compositeColors(mark, bg), ink); assertTrue("$t $i: $c", c >= if (t == ReaderTheme.GRAY) 3.7 else 4.5)
                    mark
                }
                assertEquals("$t: цвета разные", if (t?.outline == true) HIGHLIGHT_PLAIN else HIGHLIGHT_PLAIN + 1, marks.toSet().size)
            }
        }
    }

    /** "Как у книги": экраны берут тему страницы и меняются, пока лежат внизу; меню книги с темной страницы не слепит. */
    @Test fun followsBook() {
        val r = ReadingPrefs(ctx); r.theme = ReaderTheme.SEPIA; UiLook.put(ctx, UiLook.Set(likeBook = true))
        ActivityScenario.launch(SettingsActivity::class.java).use { sc ->
            sc.onActivity { assertEquals(ReaderTheme.SEPIA.bg, surface(it)) }
            sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); r.theme = ReaderTheme.PAPER; sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            var now = 0; waitFor("светлая на светлую") { sc.onActivity { now = surface(it) }; now == ReaderTheme.PAPER.bg }
            sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); r.theme = ReaderTheme.BLACK; sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitFor("светлая на темную") { sc.onActivity { now = surface(it) }; now == ReaderTheme.BLACK.bg }
        }
        r.theme = ReaderTheme.OWN; r.ownBg = 0xFF14213A.toInt(); on<PlayerSettingsActivity> { assertTrue(surface(it).let { c -> c == ReaderTheme.BLACK.bg || c == ReaderTheme.GRAY.bg }) }
        UiLook.put(ctx, UiLook.Set(theme = ReaderTheme.PAPER)); r.theme = ReaderTheme.BLACK
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, UiLook.look(ctx, UiLook.By.READER).mode); assertEquals(null, UiLook.look(ctx, UiLook.By.READER).colors)
        on<PlayerSettingsActivity> { assertEquals("выбор важнее книги", ReaderTheme.PAPER.bg, surface(it)) }
        UiLook.put(ctx, UiLook.Set()); on<PlayerSettingsActivity> { assertTrue("как раньше: темнеет с книгой", darkBg(surface(it))) }
    }

    /** Шрифт у всех надписей, и в шапке, и в окнах; размер множится на системный и переживает поворот, страницу книги не трогает. */
    @Test fun fontAndSize() {
        val sys = ctx.applicationContext.resources.configuration.fontScale
        UiLook.put(ctx, UiLook.Set(font = "serif", size = 130)); val serif = SystemType.serif(ctx)
        ActivityScenario.launch(SettingsActivity::class.java).use { sc ->
            ins.waitForIdleSync(); fun check(a: AppCompatActivity) { assertEquals(UiLook.scale(sys, 130), a.resources.configuration.fontScale, 1e-3f); val bad = texts(a.window.decorView).filter { it.isShown && it.typeface != android.graphics.Typeface.create(serif, it.typeface.style) }; assertTrue(bad.joinToString { "${it.text}" }, bad.isEmpty()) }
            sc.onActivity(::check); shot("serif130")
            sc.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }; waitFor("на боку") { var w = false; sc.onActivity { w = it.resources.configuration.run { screenWidthDp > screenHeightDp } }; w }
            sc.onActivity(::check); sc.onActivity { assertEquals("ширина окна по новому боку", it.resources.displayMetrics.widthPixels > it.resources.displayMetrics.heightPixels, true) }
        }
        val at = ParaStyles.emPx(ReadingPrefs(ctx).ctx, ReadingPrefs(ctx)); UiLook.put(ctx, UiLook.Set()); assertEquals(at, ParaStyles.emPx(ReadingPrefs(ctx).ctx, ReadingPrefs(ctx)), 0f)
        UiLook.put(ctx, UiLook.Set(font = "/нет/такого.ttf")); on<SettingsActivity> { a -> assertTrue(texts(a.window.decorView).none { it.typeface == serif }) }
    }

    /** Окно: выбирают, отменяют, применяют; экран перестраивается сразу. */
    @Test fun dialog() {
        ActivityScenario.launch(PlayerSettingsActivity::class.java).use { sc ->
            sc.onActivity { it.showUiDialog() }; shot("dialog")
            fun choose(row: Int, name: Int) { tapOn(withText(row), isDialog()); tapOn(withText(name), isDialog()) }
            choose(R.string.ui_theme, R.string.reader_theme_sepia); tapOn(withText(R.string.cancel), isDialog()); assertEquals(UiLook.Set(), UiLook.get(ctx))
            sc.onActivity { it.showUiDialog() }; choose(R.string.ui_theme, R.string.reader_theme_sepia); choose(R.string.ui_accent, R.string.reader_hl_green); choose(R.string.ps_font, R.string.ps_font_serif); tapOn(withText(R.string.ui_apply), isDialog())
            assertEquals(UiLook.Set(ReaderTheme.SEPIA, accent = 2, font = "serif"), UiLook.get(ctx)); var c = 0; waitFor("сепия") { sc.onActivity { c = surface(it) }; c == ReaderTheme.SEPIA.bg }; shot("sepia")
            sc.onActivity { it.showUiDialog() }; choose(R.string.ui_theme, R.string.reader_theme_black); tapOn(withText(R.string.ui_apply), isDialog()); waitFor("чёрная") { sc.onActivity { c = surface(it) }; c == ReaderTheme.BLACK.bg }; shot("black")
            sc.onActivity { it.showUiDialog() }; tapOn(withText(R.string.ui_like_book), isDialog()); shot("dialog-black"); tapOn(withText(R.string.ui_apply), isDialog()); waitFor("бумага") { sc.onActivity { c = surface(it) }; c == ReaderTheme.PAPER.bg }
            assertTrue(UiLook.get(ctx).likeBook)
        }
    }

    @Test fun shots() {
        for ((name, s) in listOf("contrast" to UiLook.Set(ReaderTheme.CONTRAST), "yellow" to UiLook.Set(ReaderTheme.YELLOW_ON_BLACK, size = 150), "gray" to UiLook.Set(ReaderTheme.GRAY, accent = 1), "paper" to UiLook.Set(ReaderTheme.PAPER, accent = 4))) {
            UiLook.put(ctx, s); ActivityScenario.launch(SettingsActivity::class.java).use { shot(name) }
        }
        UiLook.put(ctx, UiLook.Set(ReaderTheme.SEPIA, font = "serif", size = 120)); ActivityScenario.launch(BooksActivity::class.java).use { shot("books") }
        assertFalse(UiLook.get(ctx).likeBook); assertNotEquals(100, UiLook.get(ctx).size)
    }
}
