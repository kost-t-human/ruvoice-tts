package ru.kost.ruvoice.reader

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.PopupMenu
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.R.attr.colorSurface
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.App
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.UiColors
import ru.kost.ruvoice.UiColorsActivity
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.UiPart
import java.io.File
import kotlin.math.abs

/** Свои цвета и картинка: доходят ли до каждого экрана, окна и меню. */
@RunWith(AndroidJUnit4::class)
class UiColorsDeviceTest : BookScreen() {
    private val night = App.nightMode(ctx)
    private val papers = File(ctx.cacheDir, "test-ui-papers")
    // каждой поверхности свой цвет, чужой сразу виден
    private val day = UiColors(false, mapOf(UiPart.BG to 0xFFFFE0E0.toInt(), UiPart.WINDOW to 0xFF004000.toInt(), UiPart.WINDOW_TEXT to 0xFFFFFFFF.toInt(), UiPart.MENU to 0xFF000060.toInt(), UiPart.MENU_TEXT to 0xFFFFFF00.toInt(), UiPart.SHEET to 0xFF502000.toInt(), UiPart.SNACK to 0xFF800080.toInt(), UiPart.ACCENT to 0xFFB00000.toInt()))
    private val dark = UiColors(true, mapOf(UiPart.BG to 0xFF002030.toInt(), UiPart.WINDOW to 0xFFE0FFE0.toInt(), UiPart.MENU to 0xFFE0E0FF.toInt(), UiPart.SHEET to 0xFFFFF0D0.toInt()))
    private val own = UiLook.Set(theme = ReaderTheme.OWN).with(day).with(dark)

    @Before fun ready() { papers.deleteRecursively(); papers.mkdirs(); Paper.testDir = papers; main { App.setNightMode(ctx, AppCompatDelegate.MODE_NIGHT_NO) } }
    @After fun back() { Paper.testDir = null; papers.deleteRecursively(); main { App.setNightMode(ctx, night) } }

    private fun screen(): Bitmap { ins.waitForIdleSync(); Thread.sleep(700); return ins.uiAutomation.takeScreenshot().copy(Bitmap.Config.ARGB_8888, false) }
    private fun save(b: Bitmap, name: String) = b.also { File(ctx.cacheDir, "ui-shots").apply { mkdirs() }.resolve("own-$name.png").outputStream().use { o -> it.compress(Bitmap.CompressFormat.PNG, 90, o) } }
    private fun near(a: Int, b: Int, by: Int = 12) = listOf(16, 8, 0).all { abs((a shr it and 255) - (b shr it and 255)) <= by }
    /** Доля точек экрана такого цвета, %. */
    private fun share(b: Bitmap, c: Int): Float { val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }; var n = 0; for (i in px.indices step 7) if (near(px[i], c)) n++; return n * 700f / px.size }
    private fun has(name: String, c: Int, least: Float) { val b = save(screen(), name); share(b, c).let { assertTrue("$name: %06X занимает $it %%".format(c and 0xFFFFFF), it >= least) } }
    private fun surface(a: AppCompatActivity) = MaterialColors.getColor(a, colorSurface, 1)
    private fun texts(v: View): List<TextView> = if (v is TextView) listOf(v) else if (v is ViewGroup) (0 until v.childCount).flatMap { texts(v.getChildAt(it)) } else emptyList()
    private fun <A : AppCompatActivity> ActivityScenario<A>.get(): A { var r: A? = null; onActivity { r = it }; return r!! }

    @Test fun everySurface() {
        assumeTrue(UiLook.canOwn); UiLook.put(ctx, own); ReadingPrefs(ctx).brightness = -1f
        ActivityScenario.launch(SettingsActivity::class.java).use { sc ->
            assertEquals(day[UiPart.BG], surface(sc.get())); has("settings", day[UiPart.BG], 40f)
            val d = main { MaterialAlertDialogBuilder(sc.get()).setTitle("Окно").setSingleChoiceItems(Array(8) { "Строка $it" }, 1, null).setPositiveButton("Да", null).show() }
            has("window", day[UiPart.WINDOW], 15f); main { assertEquals(day[UiPart.WINDOW_TEXT], texts(d.listView).first().currentTextColor); d.dismiss() }
            val m = main { PopupMenu(UiLook.menu(sc.get()), sc.get().findViewById(R.id.toolbar)).apply { repeat(8) { menu.add("Пункт меню $it") }; show() } }
            has("popup", day[UiPart.MENU], 8f); save(screen(), "popup").let { assertTrue("текст меню", share(it, day[UiPart.MENU_TEXT]) > 0.05f) }; main { m.dismiss() }
            main { sc.get().findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).showOverflowMenu() }
            has("overflow", day[UiPart.MENU], 8f); save(screen(), "overflow").let { assertTrue("текст меню шапки", share(it, day[UiPart.MENU_TEXT]) > 0.05f) }
            main { sc.get().findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).hideOverflowMenu() }
            main { ru.kost.ruvoice.snack(sc.get().findViewById(R.id.root), "Плашка", com.google.android.material.snackbar.Snackbar.LENGTH_INDEFINITE) }; has("snack", day[UiPart.SNACK], 2f)
        }
    }

    /** Раскрытый список у поля: фон и текст меню, а не экрана. */
    @Test fun dropDown() {
        assumeTrue(UiLook.canOwn); UiLook.put(ctx, own)
        ActivityScenario.launch(SettingsActivity::class.java).use { sc ->
            main { sc.get().findViewById<com.google.android.material.textfield.MaterialAutoCompleteTextView>(R.id.voice).run { setSimpleItems(Array(6) { "Голос $it" }); showDropDown() } }
            has("dropdown", day[UiPart.MENU], 4f); assertTrue("текст", share(save(screen(), "dropdown"), day[UiPart.MENU_TEXT]) > 0.05f)
        }
    }

    private fun reader(test: (ActivityScenario<ReaderActivity>) -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("c.fb2", fb2("Книга", listOf(paras(10)))))).use { sc ->
        waitFor("страница") { main { sc.get().pv.page } != null }; test(sc) }

    /** В книге: под страницу берется набор той же яркости, "всегда моя" - выбранный, а страница от меню не зависит. */
    @Test fun inBook() {
        assumeTrue(UiLook.canOwn); val r = ReadingPrefs(ctx); r.theme = ReaderTheme.BLACK; r.brightness = -1f
        for ((always, want) in listOf(false to dark, true to day)) {
            UiLook.put(ctx, own.copy(always = always))
            reader { sc ->
                val a = sc.get(); assertEquals("$always", want[UiPart.BG], main { surface(a) }); has("page-$always", ReaderTheme.BLACK.bg, 50f)
                main { a.extras(a.findViewById(R.id.menu)) }; has("book-menu-$always", want[UiPart.MENU], 10f); androidx.test.espresso.Espresso.pressBack()
                main { a.act(BookAct.QUICK) }; has("book-quick-$always", want[UiPart.SHEET], 10f)
            }
        }
        // страница "как в системе" не темнеет от темных меню
        r.theme = ReaderTheme.SYSTEM; UiLook.put(ctx, UiLook.Set(theme = ReaderTheme.BLACK, always = true))
        reader { sc -> assertEquals(ReaderTheme.BLACK.bg, main { surface(sc.get()) }); has("page-system", ReaderTheme.PAPER.bg, 50f) }
    }

    /** Экран цветов: включают, меняют цвет кодом, возвращают подбор, берут готовую тему, сбрасывают. */
    @Test fun colorsScreen() {
        assumeTrue(UiLook.canOwn)
        ActivityScenario.launch(UiColorsActivity::class.java).use { sc ->
            fun press(id: Int) { ins.waitForIdleSync(); Thread.sleep(500); main { sc.get().findViewById<View>(id).performClick() }; ins.waitForIdleSync(); Thread.sleep(700) }
            fun now() = UiLook.get(ctx).own(false)
            // не касанием: проверка доступности остановила бы тест на нарочно бледном образце
            fun ok(which: Int = android.content.DialogInterface.BUTTON_POSITIVE) = main { (sc.get().dialog as androidx.appcompat.app.AlertDialog).getButton(which).performClick() }
            fun type(code: String) = main { (sc.get().dialog as androidx.appcompat.app.AlertDialog).findViewById<android.widget.EditText>(R.id.hex)!!.setText(code) }
            press(R.string.uc_own); assertEquals(ReaderTheme.OWN, UiLook.get(ctx).theme); save(screen(), "screen")
            press(UiPart.BG.label); save(screen(), "color"); type("#DDEEFF"); ok()
            waitFor("фон") { now().chosen == mapOf(UiPart.BG to 0xFFDDEEFF.toInt()) }; waitFor("на экране") { main { surface(sc.get()) } == 0xFFDDEEFF.toInt() }; save(screen(), "screen-blue")
            press(UiPart.TEXT.label); type("#CCDDEE"); ok(); waitFor("текст") { UiPart.TEXT in now().chosen }
            waitFor("предупреждение") { main { texts(sc.get().window.decorView).any { it.text.startsWith(ctx.getString(R.string.uc_faint, "")) } } }
            press(UiPart.TEXT.label); ok(android.content.DialogInterface.BUTTON_NEUTRAL); waitFor("подобран") { UiPart.TEXT !in now().chosen }
            press(R.string.uc_from); tapOn(withText(R.string.reader_theme_sepia), isDialog()); waitFor("сепия") { now()[UiPart.BG] == ReaderTheme.SEPIA.bg }
            press(R.string.uc_reset); tapOn(withText(R.string.ps_reset_do), isDialog()); waitFor("сброс") { now().chosen.isEmpty() }
            press(R.string.uc_edit); tapOn(withText(R.string.uc_edit_night), isDialog()); press(UiPart.MENU.label); type("123456"); ok()
            waitFor("темный набор") { UiLook.get(ctx).own(true).chosen == mapOf(UiPart.MENU to 0xFF123456.toInt()) }; assertTrue(now().chosen.isEmpty())
            press(R.string.uc_own); waitFor("выключено") { UiLook.get(ctx).theme == null }; assertTrue("выбранное не пропало", UiLook.get(ctx).own(true).chosen.isNotEmpty())
        }
    }

    /** Картинка видна под настройками, библиотекой и экраном плеера, а у контрастной темы ее нет. */
    @Test fun picture() {
        val f = File(ctx.cacheDir, "ui-pic.png").apply { outputStream().use { Bitmap.createBitmap(300, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF00FF00.toInt()) }.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        UiLook.put(ctx, UiLook.Set(theme = ReaderTheme.PAPER, picVeil = 50))
        ActivityScenario.launch(UiColorsActivity::class.java).use { sc -> main { sc.get().addPicture(Uri.fromFile(f), night = false) }; waitFor("скопирована") { UiLook.get(ctx).picDay.isNotEmpty() }; Thread.sleep(800); save(screen(), "pic-screen") }
        val mixed = 0xFF7CFB78.toInt()   // бумага поверх зеленого пополам
        ActivityScenario.launch(SettingsActivity::class.java).use { has("pic-settings", mixed, 30f) }
        ActivityScenario.launch(BooksActivity::class.java).use { has("pic-books", mixed, 30f) }
        ActivityScenario.launch(PlayerSettingsActivity::class.java).use { has("pic-player", mixed, 30f) }
        UiLook.put(ctx, UiLook.get(ctx).copy(theme = ReaderTheme.CONTRAST)); ActivityScenario.launch(SettingsActivity::class.java).use { assertTrue(share(screen(), mixed) < 1) }
        f.delete()
    }
}
