package ru.kost.ruvoice.reader

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.widget.ActionMenuView
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.material.button.MaterialButton
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.tabs.TabLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.LibFilter
import ru.kost.ruvoice.library.LibOrder
import ru.kost.ruvoice.library.LibShow
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BackPoint
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.RecordRequest
import ru.kost.ruvoice.player.RecordSplit
import ru.kost.ruvoice.player.RecordState
import java.util.Locale

/** Выпадающие меню при крупном шрифте: окно целиком на экране, подписи не обрезаны, до последнего пункта можно дойти. Шрифт,
 * масштаб и язык меняются только у экранов приложения, настройки телефона не трогаем. */
@RunWith(AndroidJUnit4::class)
class MenuFitTest : BookScreen() {
    /** [sw] - ширина экрана в dp, null - как есть: 320 - самый крупный масштаб, какой дает Android. */
    private data class Look(val font: Float, val land: Boolean, val lang: String, val sw: Int? = null)
    private val looks = listOf(false, true).flatMap { land -> listOf("ru", "en").flatMap { l -> listOf(Look(2f, land, l), Look(2f, land, l, 320)) } }
    private lateinit var look: Look
    private lateinit var a: Activity
    private val bad = ArrayList<String>()

    private val dress = ActivityLifecycleCallback { act, stage -> if (stage == Stage.PRE_ON_CREATE) redress(act) {
        val k = look.sw?.let { smallestScreenWidthDp / it.toFloat() } ?: 1f
        fontScale = look.font; setLocale(Locale(look.lang))
        densityDpi = (densityDpi * k).toInt(); smallestScreenWidthDp = (smallestScreenWidthDp / k).toInt()
        screenWidthDp = (screenWidthDp / k).toInt(); screenHeightDp = (screenHeightDp / k).toInt()
    } }
    @Before fun wear() = main { ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(dress) }
    @After fun takeOff() { main { ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(dress) }; ReaderActivity.recorder = Recorder() }

    /** Экран [intent] во всех видах; [test] открывает на нем меню. Плохое собирается со всех видов сразу. */
    private fun everyLook(intent: Intent, ready: () -> Boolean, test: () -> Unit) {
        for (l in looks) {
            look = l
            undress(); Thread.sleep(1000)   // вид прошлого экрана общий на процесс: с ним новый на боку оставался без размера, 0 на 0
            ReadingPrefs(ctx).orientation = if (l.land) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT
            ActivityScenario.launch<Activity>(intent).use { sc ->
                val side = if (l.land) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                sc.onActivity { it.requestedOrientation = side }
                val o = if (l.land) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                fun shown() { waitFor("$l") { sc.onActivity { a = it }; main { a.resources.configuration.orientation == o && a.hasWindowFocus() } && ready() }; Thread.sleep(500) }
                fun dressed() = main { a.resources.configuration.let { it.fontScale == l.font && it.locales[0].language == l.lang } }
                shown()
                // экран, который поворот переживает сам, получил от системы ее шрифт: построить заново, поворотов больше не будет
                if (!dressed()) { main { a.recreate() }; Thread.sleep(500); shown() }
                assertTrue("вид надет: $l", dressed())
                test()
            }
        }
        assertEquals("", bad.joinToString("\n"))
    }

    private fun inside(): Rect = main {
        val d = a.window.decorView; val at = IntArray(2).also(d::getLocationOnScreen)
        val i = ViewCompat.getRootWindowInsets(d)!!.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        Rect(at[0] + i.left, at[1] + i.top, at[0] + d.width - i.right, at[1] + d.height - i.bottom)
    }
    /** Подпись [v] видна не вся. */
    private fun cut(v: TextView): Boolean {
        val l = v.layout ?: return true
        val room = v.width - v.totalPaddingLeft - v.totalPaddingRight
        val last = l.lineCount - 1; val ink = Rect().also { v.paint.getTextBounds(v.text.toString(), l.getLineStart(last), v.text.length, it) }
        return (0 until l.lineCount).any { l.getEllipsisCount(it) > 0 || l.getLineMax(it) > room + 1 } || l.getLineEnd(last) < v.text.length ||
            l.getLineBaseline(last) + ink.bottom > v.height - v.compoundPaddingTop - v.compoundPaddingBottom + 1
    }

    /** Меню открывает [open]: проверить его окно и все пункты. [long] - подпись, которой многоточие можно, [count] - сколько пунктов ждем. */
    private fun check(name: String, count: Int, long: String? = null, open: () -> Unit) {
        main(open)
        lateinit var list: ListView
        waitFor("меню $name") { runCatching { onView(isAssignableFrom(ListView::class.java)).inRoot(isPlatformPopup()).check { v, _ -> list = v as ListView } }.isSuccess }
        Thread.sleep(500)
        val at = "$name, $look"; val screen = inside()
        val win = main { IntArray(2).also(list.rootView::getLocationOnScreen).let { (x, y) -> Rect(x, y, x + list.rootView.width, y + list.rootView.height) } }
        if (!screen.contains(win)) bad += "$at: окно $win, экран $screen"
        val dp = main { a.resources.displayMetrics.density }
        if (list.adapter.count != count) bad += "$at: пунктов ${list.adapter.count}, а не $count"
        for (i in 0 until list.adapter.count) {
            main { list.setSelection(i) }; ins.waitForIdleSync(); Thread.sleep(50)
            main {
                val row = list.getChildAt(i - list.firstVisiblePosition) ?: return@main Unit.also { bad += "$at: пункт $i не виден" }
                val t = row.descendantsAndSelf().filterIsInstance<TextView>().first { it.isShown && it.text.isNotEmpty() && it.id != View.NO_ID }
                if (row.top < 0 || row.bottom > list.height) bad += "$at: '${t.text}' не помещается в окно"
                if (row.height < 48 * dp - 1) bad += "$at: '${t.text}' ниже 48 dp"
                if (cut(t) && t.text.toString() != long) bad += "$at: '${t.text}' обрезан"
                if (t.textSize < android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 16f, t.resources.displayMetrics) - 1) bad += "$at: '${t.text}' мельче, чем просили: ${t.textSize / dp} dp"
            }
        }
        // меню закрывает касание мимо него
        ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitFor("меню закрыто") { main { a.hasWindowFocus() } }
    }
    /** Кнопка [v], что открывает меню, под палец: 48 dp в обе стороны. */
    private fun finger(name: String, v: View) = main {
        val min = 48 * a.resources.displayMetrics.density - 1
        if (v.width < min || v.height < min) bad += "$name, $look: кнопка ${v.width}x${v.height} px, нужно ${min.toInt() + 1}"
    }
    private fun View.descendantsAndSelf() = sequenceOf(this) + ((this as? ViewGroup)?.descendants ?: emptySequence())

    @Test fun bookMenus() {
        val state = MutableLiveData<RecordState>(RecordState.Idle)
        ReaderActivity.recorder = Recorder(state, { _, _, _ -> }, {})
        val uri = file("m.fb2", fb2("Смотритель", listOf(paras(12), paras(12, seed = 3), paras(12, seed = 6))).replace("Глава 2", "Глава 2. О том, как старый смотритель запер ворота и вышел на крыльцо"))
        everyLook(Intent(ctx, ReaderActivity::class.java).setData(uri), { main { (a as ReaderActivity).pv.page } != null }) {
            val r = a as ReaderActivity; val doc = PlayerService.doc!!
            main {
                state.value = RecordState.Idle
                // чтец стоял на абзаце, а перед тем ушли из другой главы
                r.pv.focusAt(r.pv.page!!.startOffset)
                r.onState(now.copy(back = BackPoint(doc.chapters[1].start, false)))
            }
            val back = main { ReaderActivity::class.java.getDeclaredMethod("backLabel", Int::class.java, Boolean::class.java).apply { isAccessible = true }.invoke(r, doc.chapters[1].start, false) as String }
            finger("⋮ книги", a.findViewById(R.id.menu))
            check("меню книги", 9, back) { a.findViewById<View>(R.id.menu).performClick() }
            check("дополнительно", 11) { r.extras(a.findViewById(R.id.menu)) }
            main { state.value = RecordState.Running(RecordRequest("x", 0..0, RecordSplit.ONE, 1f, uri), 34, "", false) }
            check("меню книги, запись", 10, back) { a.findViewById<View>(R.id.menu).performClick() }
            check("дополнительно, запись", 10) { r.extras(a.findViewById(R.id.menu)) }
            val p = doc.chapters[0].paras.first { "смотритель" in it.text }; val word = p.text.indexOf("смотритель")
            // такой абзац в книге не один раз, поэтому есть и "Не читать такое"
            for ((x, y) in listOf(0.05f to 0.05f, 0.95f to 0.95f)) check("меню слова $x", 7) { r.wordMenu(p.start + word + 1, r.pv.width * x, r.pv.height * y) }
        }
    }

    /** Шапка с процентом и окно "Перейти": и с клавиатурой видны поле, в которое набирают, и обе кнопки. */
    @Test fun headerAndGoWindow() {
        val uri = file("g.epub", printed(120))   // полей три: книга со страницами издания
        everyLook(Intent(ctx, ReaderActivity::class.java).setData(uri), { main { (a as ReaderActivity).pv.page } != null }) {
            val r = a as ReaderActivity; val number = r.findViewById<TextView>(R.id.pageNumber)
            waitFor("номер") { main { number.text.isNotEmpty() } }; Thread.sleep(300)
            fun number(name: String) = main {
                if (cut(number)) bad += "$look, $name: '${number.text}' обрезан"
                number.layout.let { l -> for (i in 0 until l.lineCount - 1) if (number.text[l.getLineEnd(i) - 1] != '\n') bad += "$look, $name: '${number.text}' разорван" }
            }
            main { r.onState(now.copy(playing = true, timerLeftMs = 20 * 60_000L, tempo = 1.25f)) }; Thread.sleep(400); number("с таймером")
            main { r.onState(now) }; Thread.sleep(400); number("шапка")
            main {
                val menu = r.findViewById<View>(R.id.menu)
                if (menu.right > (menu.parent as View).width || menu.width < 48 * r.resources.displayMetrics.density - 1) bad += "$look: кнопки шапки сдвинуты"
                number.performClick()
            }
            lateinit var field: View
            waitFor("окно") { runCatching { onView(withId(R.id.goPage)).inRoot(isDialog()).check { v, _ -> field = v } }.isSuccess }
            val win = main { field.rootView }; val buttons = listOf(android.R.id.button1, android.R.id.button2).map { win.findViewById<TextView>(it) }
            fun check(name: String, bottom: Int, more: List<View> = emptyList()) = main {
                for (v in buttons + more) {
                    val seen = Rect(); val at = IntArray(2).also(v::getLocationOnScreen)
                    if (!v.getGlobalVisibleRect(seen) || seen.height() < v.height - 1 || at[1] + v.height > bottom) bad += "$look, $name: '${(v as TextView).text}' не виден целиком"
                }
                for (b in buttons) if (cut(b)) bad += "$look: '${b.text}' обрезан"
            }
            Thread.sleep(500); check("окно", inside().bottom)
            for (id in listOf(R.id.goPercent, R.id.goPage, R.id.goPrinted)) {
                val v = main { win.findViewById<View>(id) }
                main { v.requestFocus(); ViewCompat.getWindowInsetsController(v)!!.show(WindowInsetsCompat.Type.ime()) }
                fun ime() = main { ViewCompat.getRootWindowInsets(a.window.decorView)!!.getInsets(WindowInsetsCompat.Type.ime()).bottom.let { if (it > 0) it else ViewCompat.getRootWindowInsets(win)!!.getInsets(WindowInsetsCompat.Type.ime()).bottom } }
                runCatching { waitFor("клавиатура", 5000) { main { ViewCompat.getRootWindowInsets(win)!!.isVisible(WindowInsetsCompat.Type.ime()) } } }.onFailure { bad += "$look: клавиатура не открылась" }
                Thread.sleep(700)
                // лежа клавиатура бывает во весь экран со своим полем: закрывать ей нечего
                if (!look.land) check("клавиатура", main { a.window.decorView.height } - ime(), listOf(v))
            }
            ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); Thread.sleep(400)
            if (!main { a.hasWindowFocus() }) ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        }
    }

    /** В шапке выбрано все: видно не больше, чем влезло, целиком и не ниже кнопок рядом; чтецу - все пять частей. */
    @Test fun headerWithAllParts() {
        ReadingPrefs(ctx).head = HeadPart.entries
        val uri = file("h.fb2", fb2("Смотритель", listOf(paras(60), paras(60, seed = 3))))
        everyLook(Intent(ctx, ReaderActivity::class.java).setData(uri), { main { (a as ReaderActivity).pv.page } != null }) {
            val r = a as ReaderActivity; val number = r.findViewById<TextView>(R.id.pageNumber)
            waitFor("номер") { main { number.contentDescription?.split(", ")?.size == 5 } }
            for ((name, s) in listOf("с таймером" to now.copy(playing = true, timerLeftMs = 20 * 60_000L, tempo = 1.25f), "шапка" to now)) {
                main { r.onState(s) }; Thread.sleep(400)
                main {
                    if (cut(number)) bad += "$look, $name: '${number.text}' обрезан"
                    number.layout.let { l -> for (i in 0 until l.lineCount - 1) if (number.text[l.getLineEnd(i) - 1] != '\n') bad += "$look, $name: '${number.text}' разорван" }
                    val parts = number.text.split(" · ", "\n").size; if (parts !in 2..5 || parts > 2 && number.lineCount > 2) bad += "$look, $name: частей $parts"
                    if (number.contentDescription.split(", ").size != 5) bad += "$look, $name: чтецу '${number.contentDescription}'"
                    val head = r.findViewById<ViewGroup>(R.id.header); val min = 48 * r.resources.displayMetrics.density - 1
                    // рядом с таймером крупным шрифтом она уступает номеру страницы: закладка есть и в меню
                    if (look.sw == null && (look.font < 2f || s === now) && !r.findViewById<View>(R.id.mark).isShown) bad += "$look, $name: кнопки закладки нет"
                    for (b in head.descendants.filterIsInstance<MaterialButton>().filter { it.isShown })
                        if (b.right > head.width || b.width < min && b.id != R.id.tempo || b.height < min) bad += "$look, $name: кнопка '${b.contentDescription}' ${b.left}..${b.right} из ${head.width}"
                }
            }
        }
    }

    /** Все кнопки, и на странице картинка: меню не уезжает за край ни с подписями, ни без них. */
    @Test fun headerWithPicture() {
        val p = ReadingPrefs(ctx); p.headButtons = BookAct.entries.toList()
        val uri = file("i.fb2", fb2("Смотритель", listOf(paras(30))))
        for (parts in listOf(HeadPart.entries.toList(), emptyList())) {
            p.head = parts
            everyLook(Intent(ctx, ReaderActivity::class.java).setData(uri), { main { (a as ReaderActivity).pv.page } != null }) {
                val r = a as ReaderActivity; Thread.sleep(400)
                main { r.onState(now.copy(playing = true, timerLeftMs = 20 * 60_000L, tempo = 1.25f, image = ru.kost.ruvoice.book.ImageRef("p.png", "Карта"))) }; Thread.sleep(400)
                main {
                    val head = r.findViewById<ViewGroup>(R.id.header); val menu = head.findViewById<View>(R.id.menu)
                    if (!r.findViewById<View>(R.id.picture).isShown) bad += "$look: картинки нет"
                    if (menu.right > head.width || menu.width < 48 * r.resources.displayMetrics.density - 1) bad += "$look, подписей ${parts.size}: меню ${menu.left}..${menu.right} из ${head.width}"
                }
            }
        }
    }

    /** Лист темпа: подписи кнопок целиком, до последней можно дойти. */
    @Test fun tempoSheet() {
        val uri = file("t.fb2", fb2("Смотритель", listOf(paras(12))))
        everyLook(Intent(ctx, ReaderActivity::class.java).setData(uri), { main { (a as ReaderActivity).pv.page } != null }) {
            main { a.findViewById<View>(R.id.tempo).performClick() }
            lateinit var rows: ViewGroup
            waitFor("лист") { runCatching { onView(withId(R.id.tempos)).inRoot(isDialog()).check { v, _ -> rows = v as ViewGroup } }.isSuccess }
            Thread.sleep(700)
            main {
                val all = rows.descendants.filterIsInstance<TextView>().toList()
                if (all.size != 6) bad += "$look: кнопок ${all.size}"
                for (b in all) if (cut(b)) bad += "$look: '${b.text}' обрезана"
                if (a.resources.displayMetrics.density * 48 - 1 > all.minOf { minOf(it.width, it.height) }) bad += "$look: кнопка меньше 48 dp"
                all.last().run { requestRectangleOnScreen(Rect(0, 0, width, height), true) }
            }
            Thread.sleep(200); val floor = inside().bottom
            main { val last = rows.descendants.filterIsInstance<TextView>().last(); val r = Rect(); val at = IntArray(2).also(last::getLocationOnScreen)
                if (!last.getGlobalVisibleRect(r) || r.height() < last.height - 1 || at[1] + last.height > floor) bad += "$look: до '${last.text}' не дойти" }
            ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitFor("лист закрыт") { main { a.hasWindowFocus() } }
        }
    }

    /** В шапке целиком и название, и кнопки, их [count]. */
    private fun header(count: Int) = main {
        val bar = a.findViewById<Toolbar>(R.id.toolbar)
        val menu = bar.children.first { it is ActionMenuView } as ActionMenuView
        val title = bar.children.first { it is TextView } as TextView
        for (v in listOf<View>(title) + menu.children) {
            val r = Rect().also { v.getDrawingRect(it); bar.offsetDescendantRectToMyCoords(v, it) }
            val t = (v as? TextView)?.takeIf { it.text.isNotEmpty() }
            if (r.left < 0 || r.right > bar.width || r.top < 0 || r.bottom > bar.height || t != null && cut(t)) bad += "шапка $look: '${t?.text ?: "⋮"}' не помещается: $r из ${bar.width}x${bar.height}"
        }
        if (menu.childCount != count) bad += "шапка $look: кнопок ${menu.childCount}"
    }

    /** Настройки плеера: шапка с кнопкой в настройки движка и подписи вкладок целиком, до последней вкладки можно дойти. */
    @Test fun playerSettingsHeader() = everyLook(Intent(ctx, PlayerSettingsActivity::class.java), { true }) {
        header(2); finger("RuVoice", a.findViewById(R.id.engine_settings)); finger("поиск", a.findViewById(R.id.settings_search))
        val tabs = a.findViewById<TabLayout>(R.id.tabs)
        for (i in 0 until tabs.tabCount) {
            main { tabs.selectTab(tabs.getTabAt(i)) }; Thread.sleep(500)
            main {
                val v = tabs.getTabAt(i)!!.view; val t = v.descendants.filterIsInstance<TextView>().first { it.isShown }; val r = Rect()
                if (cut(t)) bad += "$look: вкладка '${t.text}' обрезана"
                if (!t.getGlobalVisibleRect(r) || r.width() < t.width - 1) bad += "$look: вкладка '${t.text}' видна не вся"
            }
        }
    }

    @Test fun settingsMenus() = everyLook(Intent(ctx, SettingsActivity::class.java), { true }) {
        val bar = a.findViewById<Toolbar>(R.id.toolbar)
        header(3)
        finger("⋮ настроек", overflow())
        check("меню настроек", 9) { bar.showOverflowMenu() }
        main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab((0 until tabCount).map { getTabAt(it)!! }.first { it.text == a.getString(R.string.tab_stress) }) } }
        waitFor("словарь") { main { shown(R.id.dictMenu) } != null }; Thread.sleep(500)
        // шапка списка в прокрутке: при крупном шрифте до кнопки еще листать
        check("меню словаря", 8) { (shown(R.id.add)!!.parent as View).findViewById<View>(R.id.dictMenu).run { requestRectangleOnScreen(Rect(0, 0, width, height), true); performClick() } }
        // лежа при самом крупном масштабе поиск ниже края экрана
        if (main { scopes() } != null) check("где искать", ctx.resources.getStringArray(R.array.search_scopes).size) { scopes()!!.performClick() }
    }
    /** Кнопки под полем проверки не рвут слов, поле поиска по словарю видно целиком и без прокрутки. */
    @Test fun previewButtonsAndDictSearch() = everyLook(Intent(ctx, SettingsActivity::class.java), { main { a.findViewById<View>(R.id.preview) } != null }) {
        main { for (b in listOf(R.id.analyze, R.id.preview).map { a.findViewById<TextView>(it) }) if (torn(b)) bad += "$look: слово разорвано или обрезано на кнопке '${b.text}'" }
        main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab((0 until tabCount).map { getTabAt(it)!! }.first { it.text == a.getString(R.string.tab_stress) }) } }
        waitFor("словарь") { main { shown(R.id.add) } != null }; Thread.sleep(700)
        main {
            val field = shown(R.id.filterLayout); val r = Rect(); val plus = Rect()
            if (field == null || !field.getGlobalVisibleRect(r) || r.height() < field.height - 1) bad += "$look: поле поиска видно на ${r.height()} из ${field?.height}"
            else if (shown(R.id.add)!!.getGlobalVisibleRect(plus) && Rect.intersects(r, plus)) bad += "$look: поле поиска $r под кнопкой $plus"
        }
    }
    /** Строка подписи кончается посреди слова, или подпись видна не вся. */
    private fun torn(b: TextView) = cut(b) || (0 until b.layout.lineCount - 1).any { b.text[b.layout.getLineEnd(it) - 1] != ' ' }

    private fun overflow() = main { (a.findViewById<Toolbar>(R.id.toolbar).children.first { it is ActionMenuView } as ActionMenuView).children.last() }
    /** Страниц в ViewPager несколько: та, что на экране. */
    private fun shown(id: Int, ok: (View) -> Boolean = { true }) = (a.window.decorView as ViewGroup).descendants.firstOrNull { it.id == id && it.isShown && it.getGlobalVisibleRect(Rect()) && ok(it) }
    private fun scopes() = shown(com.google.android.material.R.id.text_input_end_icon) { it.hasFilterParent() }
    private fun View.hasFilterParent() = generateSequence(parent) { it.parent }.any { (it as? View)?.id == R.id.filterLayout }

    @Test fun bookListMenu() {
        PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(3)))), null, false)
        waitFor("открыта") { store.all().isNotEmpty() }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        // файл пропал, книга отмечена: в меню все пункты
        val b = store.all().single(); store.remove(b.uri); store.put(b.copy(uri = "content://gone/1", position = 1, finishedAt = 1))
        everyLook(Intent(ctx, BooksActivity::class.java), { main { shown(R.id.more) } != null }) {
            Thread.sleep(500)   // пропажу узнают, прочитав файл
            main {
                for (b in listOf(R.id.open, R.id.paste).map { a.findViewById<TextView>(it) }) {
                    val l = b.layout
                    if (l.lineCount > 2) bad += "$look: кнопка '${b.text}' в ${l.lineCount} строки"
                    if (torn(b)) bad += "$look: слово разорвано или обрезано на кнопке '${b.text}'"
                }
                val list = a.findViewById<View>(R.id.books).height / a.resources.displayMetrics.density
                if (list < 48) bad += "$look: списку осталось ${list.toInt()} dp"
            }
            finger("⋮ списка", overflow()); finger("⋮ строки", main { shown(R.id.more)!! })
            check("меню книги в списке", 4) { shown(R.id.more)!!.performClick() }
        }
    }

    /** Выбор нескольких книг: обе кнопки целы, списку есть место, меню книги с пунктом о выборе помещается. */
    @Test fun pickBar() {
        for (i in 1..3) store.put(BookEntry("content://gone/$i.fb2", "Книга $i", "Петров", 1, i * 1000L, emptyList(), null, false, emptyList(), finishedAt = 1))
        everyLook(Intent(ctx, BooksActivity::class.java), { main { shown(R.id.more) } != null }) {
            Thread.sleep(500)
            check("меню книги в списке", 5) { shown(R.id.more)!!.performClick() }
            main { a.findViewById<Toolbar>(R.id.toolbar).menu.run { (0 until size()).map(::getItem).single { it.title == a.getString(R.string.books_pick_many) }.let { (it as androidx.appcompat.view.menu.MenuItemImpl).invoke() } } }
            Thread.sleep(500); main { a.findViewById<View>(R.id.pickAll).performClick() }; Thread.sleep(500)
            for (b in listOf(R.id.pickAll, R.id.pickRemove).map { a.findViewById<TextView>(it) }) {
                finger("${b.text}", b); main { if (b.layout.lineCount > 2 || torn(b)) bad += "$look: кнопка '${b.text}' не помещается"; val r = Rect(); if (!b.getGlobalVisibleRect(r) || r.width() < b.width || r.height() < b.height) bad += "$look: кнопка '${b.text}' уехала" }
            }
            main { val list = a.findViewById<View>(R.id.books).height / a.resources.displayMetrics.density; if (list < 48) bad += "$look: списку осталось ${list.toInt()} dp" }
        }
    }

    /** Кнопки над библиотекой: стоя видны все, лежа при самом крупном шрифте до них прокручивают шапку. */
    @Test fun libraryMenus() {
        val docs = Docs(ctx); docs.start(); var seen = 0
        try {
            docs.write("Books/a.fb2", Docs.fb2("Солярис", "Лем"))
            main { Library.add(ctx, docs.pick("mem:Books")) {} }; waitFor("книга") { main { Library.index.books.isNotEmpty() } }
            everyLook(Intent(ctx, BooksActivity::class.java), { main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab(getTabAt(1)) }; a.findViewById<View>(R.id.library).findViewById<View>(R.id.shelfFilter).isShown } }) {
                seen += tools(!look.land, R.id.shelfFilter to 6, R.id.libraryBy to 4, R.id.shelfSort to 9, R.id.shelfBack to 0)
            }
            assertTrue("$seen", seen >= 16)
        } finally { docs.finish() }
    }
    /** Кнопки над списком и сколько пунктов в меню каждой, 0 - меню нет. [must] - видны все без прокрутки. Возвращает, сколько видно. */
    private fun tools(must: Boolean, vararg all: Pair<Int, Int>) = all.count { (id, count) ->
        // экран построен заново без касаний: фокус сам встает в поле поиска, и закрытое меню возвращает его вместе с клавиатурой
        if (main { ViewCompat.getRootWindowInsets(a.window.decorView)!!.isVisible(WindowInsetsCompat.Type.ime()) }) { Espresso.closeSoftKeyboard(); Thread.sleep(500) }
        val b = main { shown(id) } as? TextView
        if (b == null) { if (must) bad += "$look: кнопки ${ctx.resources.getResourceEntryName(id)} не видно"; return@count false }
        finger("${b.text}", b); main { if (b.text.isNotEmpty() && cut(b)) bad += "$look: кнопка '${b.text}' обрезана" }
        if (count > 0) check("меню '${b.text}'", count) { b.performClick() }
        true
    }

    /** То же над последними книгами, с самым длинным фильтром: шапка уезжает, и списку остается место. */
    @Test fun recentMenus() {
        for (i in 1..6) store.put(BookEntry("content://gone/$i.${if (i > 3) "txt" else "fb2"}", "Книга $i", "Петров", 100, i * 1000L, emptyList(), null, false, listOf(ParaEdit(0, 0, 1, "а")), length = 1000))
        PlayerPrefs(ctx).apply { keepFilter = true; recentFilter = LibFilter(LibShow.EDITS, "FB2"); recentSort = LibOrder(LibSort.ADDED) }
        var seen = 0
        everyLook(Intent(ctx, BooksActivity::class.java), { main { a.findViewById<View>(R.id.shelfAll).isShown } }) {
            // при 320 dp внизу остаются еще и две кнопки в столбик: до порядка бывает нужно прокрутить
            seen += tools(!look.land && look.sw == null, R.id.shelfFilter to 9, R.id.shelfAll to 0, R.id.shelfSort to 8, R.id.shelfBack to 0)
            main { a.findViewById<AppBarLayout>(R.id.recentHead).setExpanded(false, false) }; Thread.sleep(300)
            main { val r = Rect(); val on = a.findViewById<View>(R.id.books).getGlobalVisibleRect(r); if (!on || r.height() < 48 * a.resources.displayMetrics.density) bad += "$look: списку осталось ${r.height()} px" }
        }
        assertTrue("$seen", seen >= 8)
    }
}
