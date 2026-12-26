package ru.kost.ruvoice.reader

import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CompoundButton
import android.widget.TextView
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.viewpager2.widget.ViewPager2
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.RootMatchers
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.slider.Slider
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.`is`
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.PlayerPrefs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import ru.kost.ruvoice.Audit
import ru.kost.ruvoice.DictListFragment
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Later
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.ProfileData
import ru.kost.ruvoice.Profiles
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SettingsJson
import ru.kost.ruvoice.dictLabel
import java.io.File

/** Вкладки "Ударения" и "Замены". Списки у теста свои ([Dicts.testRoot]). */
@RunWith(AndroidJUnit4::class)
class DictScreenTest : BookScreen() {
    private lateinit var a: SettingsActivity
    private val root = File(ctx.cacheDir, "test-dicts")
    private val stress get() = Dicts.file(root, Dicts.Kind.STRESS, Dicts.MAIN)

    @Before fun ownLists() {
        root.deleteRecursively(); Prefs(ctx)
        for (k in Dicts.Kind.values()) { Dicts.dir(root, k).mkdirs(); Dicts.file(root, k, Dicts.MAIN).writeText("") }
        Dicts.testRoot = root
        for (k in Dicts.Kind.values()) Prefs(ctx).run { setOff(k, emptySet()); setCurrent(k, Dicts.MAIN); setSearchScope(k, Dicts.Scope.ALL) }
    }
    @After fun dropLists() { Dicts.testRoot = null; root.deleteRecursively() }

    private fun screen(tab: Int = 2, test: (ActivityScenario<SettingsActivity>) -> Unit) = ActivityScenario.launch<SettingsActivity>(Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, tab)).use { sc ->
        sc.onActivity { a = it }; waitFor("вкладка") { tab == 0 || page() != null }; test(sc)
    }
    private fun <T : View> v(id: Int): T = page()!!.requireView().findViewById(id)
    private fun row(i: Int) = v<RecyclerView>(R.id.list).findViewHolderForAdapterPosition(i)?.itemView
    private fun words() = main { v<RecyclerView>(R.id.list).run { if (visibility == View.VISIBLE) (0 until adapter!!.itemCount).map { row(it)?.findViewById<TextView>(R.id.word)?.text.toString() } else emptyList() } }
    /** Поток занят, пока не отпустят (или 20 с): все, что вкладка делает на нем, стоит в очереди. */
    private fun busy(io: ExecutorService) = CountDownLatch(1).also { g -> io.execute { g.await(20, TimeUnit.SECONDS) } }
    private fun CountDownLatch.later(ms: Long) = Thread { Thread.sleep(ms); countDown() }.start()

    /** Список читается долго: видно, что читается, "+" не нажать; прочли - обычная вкладка. */
    @Test fun longReadIsSaid() {
        stress.writeText("берег б+ерег\nзамок з+амок\n"); val g = busy(Later.IO)
        try { screen {
            waitFor("сказано") { main { v<TextView>(R.id.empty).run { isShown && text.toString() == ctx.getString(R.string.dict_loading) } } }
            assertFalse(main { v<View>(R.id.add).isEnabled }); g.countDown()
            waitFor("строки") { words() == listOf(accents("б+ерег"), accents("з+амок")) }; assertTrue(main { v<View>(R.id.add).isEnabled && !v<View>(R.id.empty).isShown })
        } } finally { g.countDown() }
    }

    /** Окно правки открыто, список изменили в другом окне и он еще перечитывается: сохраненное встает на свою строку, чужое цело. */
    @Test fun editWhileReading() {
        stress.writeText("берег б+ерег\nзамок з+амок\n")
        screen { sc ->
            main { row(1)!!.performClick() }; tapOn(withTagValue(`is`(3 as Any)), isDialog())
            sc.moveToState(Lifecycle.State.STARTED); stress.writeText("арка +арка\nберег б+ерег\nзамок з+амок\n"); val g = busy(Later.IO)
            try {
                sc.moveToState(Lifecycle.State.RESUMED); assertEquals("прежние строки на месте", 2, words().size)
                g.later(1500); tapOn(withText(R.string.save), isDialog())
                waitFor("записано") { stress.readText().trimEnd() == "арка +арка\nберег б+ерег\nзамок зам+ок" }; waitFor("показано") { words().size == 3 }
            } finally { g.countDown() }
        }
    }

    /** Сохранили и сразу ушли на другую вкладку, запись еще в очереди: когда вкладка ушла, правка на диске. */
    @Test fun leaveRightAfterSave() {
        stress.writeText("берег б+ерег\nзамок з+амок\n")
        screen {
            main { row(1)!!.performClick() }; tapOn(withTagValue(`is`(3 as Any)), isDialog()); val g = busy(Later.IO)
            try {
                tapOn(withText(R.string.save), isDialog()); waitFor("видно сразу") { words().lastOrNull() == accents("зам+ок") }; assertFalse("еще не записано", "зам+ок" in stress.readText())
                val was = page()!!; g.later(500); main { a.findViewById<ViewPager2>(R.id.pager).setCurrentItem(0, false) }
                waitFor("вкладка ушла") { main { !was.isResumed } }; assertEquals("берег б+ерег\nзамок зам+ок", stress.readText().trimEnd())
            } finally { g.countDown() }
        }
        assertEquals(listOf("замок"), Dicts.recent(root, Dicts.Kind.STRESS).map { it.key })
    }

    /** Поиск в фоне: пока ищет, на экране прежнее, а покажется ответ на последние буквы. */
    @Test fun searchShowsLastLetters() {
        stress.writeText("берег б+ерег\nзамок з+амок\nзамок зам+ок\n")
        screen {
            waitFor("строки") { words().size == 3 }; val g = busy(Later.FIND)
            try {
                val sizes = CopyOnWriteArrayList<Int>(); main { v<RecyclerView>(R.id.list).adapter!!.run { registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() { override fun onChanged() { sizes += itemCount } }) } }
                main { v<TextView>(R.id.filter).text = "б" }; main { v<TextView>(R.id.filter).text = "замок" }; assertEquals(3, words().size); g.countDown()
                waitFor("найдено") { words().size == 2 }; assertEquals("ответа на прежние буквы не было", listOf(2), sizes)
                main { v<TextView>(R.id.filter).text = "" }; waitFor("все") { words().size == 3 }
            } finally { g.countDown() }
        }
    }

    /** Список перечитали, выше прибавились строки: чтец на том же слове, а не на том же номере. */
    @Test fun readerKeepsPlace() {
        fun w(i: Int) = "слово" + "абвгдежзик"[i / 10] + "абвгдежзик"[i % 10]
        fun lines(r: IntRange) = r.joinToString("\n") { "${w(it)} сл+ово${w(it).drop(5)}" }
        stress.writeText(lines(20..80))
        asReader { screen {
            fun spoken() = main { v<ViewGroup>(R.id.list).children.firstOrNull { r -> r.isAccessibilityFocused }?.findViewById<TextView>(R.id.word)?.text?.toString() }
            waitFor("строки") { main { row(3) } != null }; val word = main { row(3)!!.findViewById<TextView>(R.id.word).text.toString() }
            waitFor("чтец на строке") { main { row(3)!!.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }; spoken() == word }
            stress.writeText(lines(10..80)); main { page()!!.onResume() }
            waitFor("перечитан") { main { v<RecyclerView>(R.id.list).adapter!!.itemCount } == 71 }; waitFor("на том же слове; сейчас ${spoken()}") { spoken() == word }
        } }
    }

    /** Строку удалили действием чтеца: он на той, что встала на ее место, а не в начале экрана. */
    @Test fun readerStaysAfterDelete() {
        stress.writeText("арбуз арб+уз\nберег б+ерег\nворон в+орон\nгород г+ород\n")
        asReader { screen {
            fun spoken() = main { v<ViewGroup>(R.id.list).children.firstOrNull { r -> r.isAccessibilityFocused }?.findViewById<TextView>(R.id.word)?.text?.toString() }
            waitFor("строки") { words().size == 4 }
            waitFor("чтец на строке") { main { row(1)!!.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }; spoken() == accents("б+ерег") }
            main { row(1)!!.run { val delete = createAccessibilityNodeInfo().actionList.first { it.label == ctx.getString(R.string.delete) || it.label == a.getString(R.string.delete) }; performAccessibilityAction(delete.id, null) } }
            waitFor("удалена") { words().size == 3 }; waitFor("на соседней; сейчас ${spoken()}") { spoken() == accents("в+орон") }
        } }
    }

    /** Одно слово дважды: действует последняя строка, ее и должна заменить правка первой. */
    @Test fun twinsBecomeOne() {
        stress.writeText("замок з+амок\nберег б+ерег\nзамок зам+ок\n")
        screen {
            waitFor("строки") { words().size == 3 }; val at = words().indexOf(accents("з+амок")); main { row(at)!!.performClick() }
            tapOn(withText(R.string.save), isDialog()); waitFor("осталась одна") { words().size == 2 }
            waitFor("записано") { stress.readText().trim() == "замок з+амок\nберег б+ерег" }
        }
    }

    /** Лежа шапка не оставляла списку ни строки. */
    @Test fun rowsVisibleLying() {
        stress.writeText("берег б+ерег\nзамок з+амок\n")
        screen { sc ->
            for (tab in listOf(2, 4)) {
                main { a.findViewById<ViewPager2>(R.id.pager).setCurrentItem(tab, false) }
                main { a.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                waitFor("лежа") { main { a.window.decorView.run { width > height } } }
                val list = { main { a.supportFragmentManager.fragments.first { it.isResumed }.requireView().findViewById<View>(R.id.list).parent as View } }
                waitFor("вкладка $tab: списку ${main { list().height }}") { main { list().run { height * 2 >= (rootView.findViewById<View>(R.id.pager).height) - 2 } } }
            }
            main { a.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        }
    }

    /** Ничего не нашлось - так и сказано, а не "список пуст". */
    @Test fun nothingFoundIsSaid() {
        stress.writeText("берег б+ерег\n")
        screen {
            waitFor("строка") { words().size == 1 }; main { v<TextView>(R.id.filter).text = "щщщ" }
            waitFor("сказано") { main { v<TextView>(R.id.empty).run { isShown && text.toString() == a.getString(R.string.library_not_found) } } }
        }
    }

    /** Файл настроек с большим списком: записан, прочитан, отменен; окно после импорта новое. */
    @Test fun settingsFileWithBigList() {
        val big = (0 until 60_000).joinToString("\n") { i -> "слово" + String(CharArray(4) { k -> 'а' + i / intArrayOf(1, 20, 400, 8000)[k] % 20 }).let { "$it слов+о$it" } }
        val json = File(root, "settings.json"); val small = "кот к+от\n"; stress.writeText(big)
        try { screen(0) {
            main { a.exportTo(Uri.fromFile(json)) }; waitFor("записан", 60_000) { runCatching { SettingsJson.parse(json.readText()).stress!![Dicts.MAIN] }.getOrNull() == big }
            stress.writeText(small); main { a.importFrom(Uri.fromFile(json)) }; tapOn(withText(R.string.import_confirm_yes), isDialog())
            waitFor("окно новое", 60_000) { top().let { it != null && it !== a } }; assertEquals(big, stress.readText())
            tapOn(withText(R.string.undo), RootMatchers.DEFAULT); waitFor("вернули", 60_000) { stress.readText() == small }; waitFor("и окно") { top() != null }
        } } finally { main { for (s in listOf(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)) ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(s).toList().forEach { it.finish() } } }
    }
    /** Импорт еще пишет, а окно создали заново (сменилась тема): новое ждет его и само уступает место, прежние поля поверх не записаны. */
    @Test fun windowRecreatedDuringImport() {
        val json = File(root, "settings.json"); val p = Prefs(ctx); val rate = p.rate
        try { p.rate = 1.25f; json.writeText(p.exportJson()); p.rate = 0.75f; screen(0) { sc ->
            main { a.importFrom(Uri.fromFile(json)) }; seen(withText(R.string.import_confirm_yes), isDialog())
            val g = busy(Later.IO); tapOn(withText(R.string.import_confirm_yes), isDialog())
            sc.recreate(); val second = top()!!; assertNotSame(a, second)
            seen(withText(R.string.settings_file_wait), isDialog()); g.countDown()
            waitFor("третье окно") { top().let { it != null && it !== second } }; assertEquals(1.25f, p.rate, 0.01f)
            main { top()!!.saveAllVisiblePages() }; assertEquals("поля уже новые", 1.25f, p.rate, 0.01f)
        } } finally {
            p.rate = rate
            main { for (s in listOf(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)) ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(s).toList().forEach { it.finish() } }
        }
    }
    /** Пока спрашивали об удалении, открытым стал другой список: удален тот, о котором спросили. */
    @Test fun deletesListItAskedAbout() {
        val asked = Dicts.file(root, Dicts.Kind.STRESS, "Первый").apply { writeText("кот к+от\n") }; val other = Dicts.file(root, Dicts.Kind.STRESS, "Второй").apply { writeText("дом д+ом\n") }
        Prefs(ctx).setCurrent(Dicts.Kind.STRESS, "Первый")
        screen {
            main { v<View>(R.id.dictMenu).performClick() }; tapOn(withText(R.string.dict_delete), isPlatformPopup()); seen(withText(R.string.dict_delete_title), isDialog())
            Prefs(ctx).setCurrent(Dicts.Kind.STRESS, "Второй"); tapOn(withText(R.string.delete), isDialog())
            waitFor("удален") { !asked.exists() }; assertEquals("дом д+ом\n", other.readText())
        }
    }
    private fun top() = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<SettingsActivity>().firstOrNull() }
    private fun shown() = open()!!
    /** null - вкладки меняются: прежняя уже ушла, новая еще не встала. */
    private fun open() = a.supportFragmentManager.fragments.firstOrNull { it.isResumed }?.view
    /** Удалить строку действием чтеца. */
    private fun delete(i: Int) = main { row(i)!!.run { val x = createAccessibilityNodeInfo().actionList.first { it.label == ctx.getString(R.string.delete) || it.label == a.getString(R.string.delete) }; performAccessibilityAction(x.id, null) } }
    /** Уйти на "Голос", а прежнюю вкладку пейджер убирает совсем, как после долгого пути по вкладкам. */
    private fun dropTab() {
        val was = main { a.supportFragmentManager.fragments.first { it.isResumed } }; main { a.findViewById<ViewPager2>(R.id.pager).setCurrentItem(0, false) }
        waitFor("вкладка ушла") { main { !was.isResumed } }; main { a.supportFragmentManager.beginTransaction().remove(was).commitNow() }; assertNull(main { was.view })
    }

    /** Другое окно сменило темп и паузу: это не пишет поверх свое нетронутое, а вернулись в него - показывает новое. Смененное здесь пишется. */
    @Test fun otherWindowsValuesStay() {
        val p = Prefs(ctx)
        screen(0) { sc ->
            main { p.rate = 1.5f; a.saveAllVisiblePages() }; assertEquals("нетронутое не записано", 1.5f, p.rate, 0.001f)
            main { shown().findViewById<Slider>(R.id.pitch).value = 1.2f; a.saveAllVisiblePages() }; assertEquals(1.2f, p.pitch, 0.001f); assertEquals(1.5f, p.rate, 0.001f)
            sc.moveToState(Lifecycle.State.STARTED); p.rate = 0.75f; sc.moveToState(Lifecycle.State.RESUMED)
            val old = a
            waitFor("окно с новым темпом") { top()?.takeIf { it !== old }?.let { w -> a = w; main { w.findViewById<Slider>(R.id.rate)?.value } } == 0.75f }
            main { a.findViewById<ViewPager2>(R.id.pager).setCurrentItem(1, false) }; waitFor("паузы") { main { open()?.findViewById<View>(R.id.pauseSentence) } != null }
            p.commaPauseMs = 555
            // шторку опустили: паузы у окна нет, а плитка профиля сейчас унесет настройки
            main { shown().findViewById<TextView>(R.id.pauseSentence).text = "777"; a.onWindowFocusChanged(false) }; assertEquals(777, p.sentencePauseMs)
            main { a.saveAllVisiblePages() }; assertEquals(555, p.commaPauseMs)
        }
        assertEquals(0.75f, p.rate, 0.001f); assertEquals(555, p.commaPauseMs)
    }

    /** Окно построили заново, а настройки за это время сменил профиль: прежние значения полей система поверх новых не кладет. */
    @Test fun oldFieldsAreNotRestored() = screen(0) {
        fun back(change: (View) -> Unit) = shown().let { v -> val st = SparseArray<Parcelable>(); v.saveHierarchyState(st); change(v); v.restoreHierarchyState(st); v }
        main { assertEquals(1.7f, back { it.findViewById<Slider>(R.id.rate).value = 1.7f }.findViewById<Slider>(R.id.rate).value, 0.001f) }
        main { a.findViewById<ViewPager2>(R.id.pager).setCurrentItem(1, false) }; waitFor("паузы") { main { open()?.findViewById<View>(R.id.pauseSentence) } != null }
        main { assertEquals("777", back { it.findViewById<TextView>(R.id.pauseSentence).text = "777" }.findViewById<TextView>(R.id.pauseSentence).text.toString()) }
    }

    /** То же с тумблером списка: состояние прежнего списка не включает и не выключает новый. */
    @Test fun switchOfOldListIsNotRestored() {
        Dicts.file(root, Dicts.Kind.STRESS, "Второй").writeText("дом д+ом\n"); val p = Prefs(ctx); p.setOff(Dicts.Kind.STRESS, setOf("Второй"))
        screen {
            val st = SparseArray<Parcelable>(); main { assertTrue(v<CompoundButton>(R.id.dictOn).isChecked); shown().saveHierarchyState(st) }
            p.setCurrent(Dicts.Kind.STRESS, "Второй"); main { page()!!.onResume() }; waitFor("второй") { words() == listOf(accents("д+ом")) }
            main { shown().restoreHierarchyState(st) }; assertEquals(setOf("Второй"), p.off(Dicts.Kind.STRESS)); assertFalse(main { v<CompoundButton>(R.id.dictOn).isChecked })
        }
    }

    /** На второй половине экрана текущим выбрали другой список: правка и тумблер - про тот, что на экране здесь. */
    @Test fun actsOnListOnScreen() {
        stress.writeText("берег б+ерег\nзамок з+амок\n"); val other = Dicts.file(root, Dicts.Kind.STRESS, "Второй").apply { writeText("дом д+ом\n") }; val p = Prefs(ctx)
        screen {
            waitFor("строки") { words().size == 2 }; p.setCurrent(Dicts.Kind.STRESS, "Второй")
            delete(0); waitFor("удалена") { stress.readText().trim() == "замок з+амок" }; assertEquals("дом д+ом\n", other.readText())
            main { v<View>(R.id.dictOn).performClick() }; assertEquals(setOf(Dicts.MAIN), p.off(Dicts.Kind.STRESS))
            waitFor("на экране он же") { words() == listOf(accents("з+амок")) }
        }
    }

    /** "Отменить", когда вкладки уже нет: строка на прежнем месте в файле. */
    @Test fun undoAfterTabIsGone() {
        stress.writeText("берег б+ерег\nзамок з+амок\nмука м+ука")
        screen {
            waitFor("строки") { words().size == 3 }; delete(1); waitFor("удалена") { "замок" !in stress.readText() }; seen(withText(R.string.undo), RootMatchers.DEFAULT)
            dropTab(); tapOn(withText(R.string.undo), RootMatchers.DEFAULT); waitFor("вернулась") { stress.readText() == "берег б+ерег\nзамок з+амок\nмука м+ука" }
        }
    }

    /** Список, из которого удалили строку, тем временем убрали: в чужой она не попадает, и об этом сказано. */
    @Test fun undoWithoutList() {
        val mine = Dicts.file(root, Dicts.Kind.STRESS, "Мой").apply { writeText("кот к+от\nдом д+ом\n") }; stress.writeText("берег б+ерег\n"); Prefs(ctx).setCurrent(Dicts.Kind.STRESS, "Мой")
        screen {
            waitFor("строки") { words().size == 2 }; delete(0); waitFor("удалена") { "дом" !in mine.readText() }; mine.delete()
            tapOn(withText(R.string.undo), RootMatchers.DEFAULT); seen(withText(R.string.dict_gone), RootMatchers.DEFAULT)
            assertFalse(mine.exists()); assertEquals("берег б+ерег\n", stress.readText())
        }
    }

    /** То же на "Проверке": очищенные имена возвращаются и без вкладки. */
    @Test fun undoClearAfterTabIsGone() {
        val audit = Prefs(ctx).audit; val k = Audit.Kind.NAMES; val before = audit.text(k)
        try { screen(0) {
            audit.load(k, ""); audit.add(k, "Мавромихали", "Мавромих+али", "Вошел Мавромихали.", 1)
            main { a.findViewById<ViewPager2>(R.id.pager).setCurrentItem(4, false) }; waitFor("проверка") { main { open()?.findViewById<View>(R.id.clear)?.isShown } == true }
            main { shown().findViewById<View>(R.id.clear).performClick() }; tapOn(withText(R.string.audit_clear), isDialog()); waitFor("очищено") { audit.entries(k).isEmpty() }
            seen(withText(R.string.undo), RootMatchers.DEFAULT); dropTab(); tapOn(withText(R.string.undo), RootMatchers.DEFAULT); waitFor("вернулось") { audit.entries(k).any { it.word == "Мавромихали" } }
        } } finally { audit.load(k, before) }
    }

    private fun page() = main { a.supportFragmentManager.fragments.firstOrNull { it is DictListFragment && it.isResumed } as DictListFragment? }
    private fun open(k: Dicts.Kind) = main { page()!!.requireView().findViewById<TextView>(R.id.dictName).text.toString() }.also { assertEquals(k, if (page() is ru.kost.ruvoice.StressFragment) Dicts.Kind.STRESS else Dicts.Kind.REPLACE) }
    private fun lists(k: Dicts.Kind) = Dicts.dir(root, k).listFiles()!!.map { it.name }.filter { it.endsWith(".txt") }.sorted()

    /** Недавняя правка открывает нынешнюю строку, порядок файла цел; строку удалили или их две - поиск по ключу. */
    @Test fun recentOpensLine() {
        stress.writeText("берег б+ерег\nзамок з+амок\nмука м+ука\n")
        fun recent(key: String) { main { page()!!.requireView().findViewById<View>(R.id.dictMenu).performClick() }; tapOn(withText(R.string.dict_recent), isPlatformPopup()); tapOn(withText("$key, ${ctx.dictLabel(Dicts.MAIN)}"), isDialog()) }
        fun word(w: String) = seen(allOf(withId(R.id.word), withText(w)), isDialog())
        fun filter() = main { page()!!.requireView().findViewById<TextView>(R.id.filter).text.toString() }
        screen {
            main { page()!!.requireView().findViewById<RecyclerView>(R.id.list).findViewHolderForAdapterPosition(1)!!.itemView.performClick() }
            word("замок"); tapOn(withTagValue(`is`(3 as Any)), isDialog()); tapOn(withText(R.string.save), isDialog())
            waitFor("записано") { "замок зам+ок" in stress.readText() }; assertEquals("берег б+ерег\nзамок зам+ок\nмука м+ука", stress.readText().trimEnd())
        }
        screen {   // другой экран: недавние - с диска
            recent("замок"); word("замок"); tapOn(withText(R.string.delete), isDialog()); waitFor("удалено") { "замок" !in stress.readText() }
            recent("замок"); waitFor("поиск") { filter() == "замок" }
        }
        stress.writeText("замок зам+ок\nзамок з+амок\n")
        screen { recent("замок"); waitFor("поиск") { filter() == "замок" }; waitFor("обе") { main { page()!!.requireView().findViewById<RecyclerView>(R.id.list).adapter!!.itemCount } == 2 } }
    }

    private fun changes() = main { page()!!.changes!! }
    /** Итог проверки главы. */
    private fun checked(): String { waitFor("посчитано", 90_000) { main { page()?.changes?.dialog?.findViewById<TextView>(R.id.found)?.text }.let { it != null && "%" !in it } }; return main { changes().dialog.findViewById<TextView>(R.id.found)!!.text.toString() } }
    private fun example() = main { changes().dialog.findViewById<RecyclerView>(R.id.hits)!!.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.homoText).text.toString() }

    /** Правка видна до записи вместе с тем, что она делает с другой строкой; послушать можно и то и другое; пишет только "Сохранить". */
    @Test fun changesBeforeSave() {
        val replace = Dicts.file(root, Dicts.Kind.REPLACE, Dicts.MAIN); val was = "~крепость = форт\n"; replace.writeText(was)
        val sent = CopyOnWriteArrayList<String>(); PlayerPrefs(ctx).skipBrackets = 1   // чего книга не читает, того не слышно и здесь
        try { screen(3) {
            main { page()!!.requireView().findViewById<View>(R.id.add).performClick() }
            fun type(id: Int, t: String) = onView(withId(id)).inRoot(isDialog()).perform(replaceText(t))
            type(R.id.key, "старый замок"); type(R.id.value, "крепость")
            tapOn(withText(R.string.changes_title), isDialog()); assertEquals("книги еще нет", ctx.getString(R.string.changes_no_book), checked())
            tapOn(withText(R.string.close), isDialog())
            store.put(BookEntry(file("p.fb2", fb2("Книга", listOf(listOf("Кот пил чай."), listOf("Мы пришли.", "Старый замок (из кирпича) стоял на горе. Кот пил чай.")))).toString(), "Книга", "", 30, 1, emptyList(), null, false, emptyList()))
            tapOn(withText(R.string.changes_title), isDialog()); val found = checked()
            assertTrue(found, ctx.getString(R.string.changes_where, "Глава 2", "Книга") in found && ctx.resources.getQuantityString(R.plurals.changes_places, 1, 1) in found)
            assertTrue(example(), accents("ф+орт") in example() && "репост" !in example())
            fun sounds(button: Int): String { sent.clear(); SynthJob.toModel = { sent += it.lowercase() }; tapOn(withText(button), isDialog()); waitFor("прозвучало", 90_000) { sent.isNotEmpty() && main { changes().sounding } == null }; return sent.joinToString(" ") }
            sounds(R.string.changes_listen_now).let { assertTrue(it, "ф+орт" in it && "кирпич" !in it.replace("+", "")) }
            sounds(R.string.changes_listen_was).let { assertTrue(it, "замок" in it.replace("+", "") && "форт" !in it.replace("+", "")) }
            assertEquals("до записи список прежний", was, replace.readText())
            onView(withText(R.string.save)).inRoot(isDialog()).perform(click()); waitFor("записано") { "старый замок = крепость" in replace.readText() }
            assertFalse(main { changes().dialog.isShowing })
            // удалить: то же окно в другую сторону
            main { page()!!.requireView().findViewById<RecyclerView>(R.id.list).findViewHolderForAdapterPosition(1)!!.itemView.performClick() }
            tapOn(withText(R.string.changes_without), isDialog()); checked(); assertTrue(example(), example().indexOf(accents("ф+орт")) in 0 until example().indexOf(ctx.getString(R.string.changes_now)))
            tapOn(withText(R.string.delete), isDialog()); waitFor("удалено") { "старый замок" !in replace.readText() }
        } } finally { SynthJob.toModel = null }
    }

    /** Окно закрыли посреди счета - счет брошен; выключенный список говорит о себе. */
    @Test fun changesStopAndOff() {
        store.put(BookEntry(file("p.fb2", fb2("Книга", listOf(paras(1500)))).toString(), "Книга", "", 0, 1, emptyList(), null, false, emptyList()))
        stress.writeText("ворота вор+ота\n")
        fun row() = main { page()!!.requireView().findViewById<RecyclerView>(R.id.list).findViewHolderForAdapterPosition(0)!!.itemView.performClick() }
        screen {
            row(); tapOn(withText(R.string.changes_without), isDialog()); waitFor("окно") { main { page()?.changes?.dialog?.isShowing == true } }
            main { changes().dialog.dismiss() }; waitFor("счет брошен", 15_000) { Thread.getAllStackTraces().keys.none { it.name == "dict-changes" } }
        }
        Prefs(ctx).setOff(Dicts.Kind.STRESS, setOf(Dicts.MAIN))
        screen { row(); tapOn(withText(R.string.changes_without), isDialog()); assertEquals(ctx.getString(R.string.changes_off, ctx.dictLabel(Dicts.MAIN)), checked()) }
    }

    /** Убираются одни точные повторы, рядом - прежний список, выключенный; "Отменить" возвращает файл, каким он был. */
    @Test fun repeatsRemoveAndUndo() {
        val was = "# свои\nзамок зам+ок\nберег б+ерег\nзамок з+амок\nберег б+ерег\nкот к+от\n"; stress.writeText(was)
        Profiles(ctx).run { val a = active().id; add("Другой"); switchTo(a) }
        fun off() = Profiles(ctx).snapshot().map { ProfileData.names(it.data["stress_off"]) }
        fun find() { main { page()!!.requireView().findViewById<View>(R.id.dictMenu).performClick() }; tapOn(withText(R.string.repeats_title), isPlatformPopup()) }
        fun box() = main { page()!!.repeats!!.dialog }
        fun text(id: Int) = main { box().findViewById<TextView>(id)!!.text.toString() }
        fun rows() = main { box().findViewById<RecyclerView>(R.id.hits)!!.run { (0 until adapter!!.itemCount).mapNotNull { (findViewHolderForAdapterPosition(it)?.itemView as TextView?)?.text?.toString() } } }
        screen {
            find(); waitFor("проверено", 120_000) { text(R.id.found) == ctx.getString(R.string.repeats_done) }
            waitFor("группы") { rows().containsAll(listOf(ctx.getString(R.string.repeats_exact, 1), ctx.getString(R.string.repeats_rivals, 1))) }
            assertTrue(rows().toString(), ctx.getString(R.string.repeats_rival_row, accents("з+амок"), accents("зам+ок")) in rows())
            assertEquals("само окно ничего не пишет", was, stress.readText())
            tapOn(withText(ctx.getString(R.string.repeats_rival_row, accents("з+амок"), accents("зам+ок"))), isDialog())
            waitFor("поиск") { main { page()!!.requireView().findViewById<TextView>(R.id.filter).text.toString() } == "замок" }
            find(); tapOn(withText(ctx.getString(R.string.repeats_remove, 1)), isDialog())
            waitFor("убрано") { stress.readText() == "# свои\nзамок зам+ок\nзамок з+амок\nберег б+ерег\nкот к+от\n" }
            val copy = ctx.getString(R.string.repeats_copy, ctx.dictLabel(Dicts.MAIN))
            assertEquals(was, Dicts.file(root, Dicts.Kind.STRESS, copy).readText()); assertTrue("выключена в каждом профиле", off().all { copy in it })
            tapOn(withText(R.string.undo), RootMatchers.DEFAULT); waitFor("вернули") { stress.readText() == was }
            assertEquals(listOf("${Dicts.MAIN}.txt"), lists(Dicts.Kind.STRESS)); assertTrue(off().none { copy in it })
        }
    }

    /** Окно закрыли посреди проверки большого списка - она брошена. */
    @Test fun repeatsStop() {
        stress.writeText((0 until 50_000).joinToString("\n") { i -> "слово" + String(CharArray(4) { k -> 'а' + i / intArrayOf(1, 20, 400, 8000)[k] % 20 }).let { "$it слов+о$it" } })
        screen {
            main { page()!!.requireView().findViewById<View>(R.id.dictMenu).performClick() }; tapOn(withText(R.string.repeats_title), isPlatformPopup())
            waitFor("проверяет", 60_000) { main { page()!!.repeats!!.dialog.findViewById<TextView>(R.id.found)!!.text }.contains("%") }
            main { page()!!.repeats!!.dialog.dismiss() }; waitFor("брошено", 30_000) { Thread.getAllStackTraces().keys.none { it.name == "dict-repeats" } }
        }
    }

    /** До согласия ничего не записано; другой вкладке подходит больше - предложена она, и список ложится туда. */
    @Test fun importAsksAndSuggestsTab() = screen {
        fun take(text: String) { val f = File(root, "Чужой.dic").apply { writeText(text) }; main { page()!!.importFrom(Uri.fromFile(f)) } }
        take("замок з+амок\nсл|ово\n"); tapOn(withText(R.string.cancel), isDialog())
        assertEquals(listOf("${Dicts.MAIN}.txt"), lists(Dicts.Kind.STRESS))
        take("замок з+амок\nсл|ово\n"); seen(withText(containsString("2: сл|ово")), isDialog()); tapOn(withText(R.string.dict_import_add), isDialog())
        waitFor("записан") { lists(Dicts.Kind.STRESS).size == 2 }
        assertEquals("замок з+амок\nсл|ово\n", Dicts.file(root, Dicts.Kind.STRESS, open(Dicts.Kind.STRESS)).readText())
        take("старый замок = старый з+амок\n"); tapOn(withText(ctx.getString(R.string.dict_import_other, ctx.getString(R.string.tab_replace))), isDialog())
        assertEquals("сам не меняет", 1, lists(Dicts.Kind.REPLACE).size)
        tapOn(withText(R.string.dict_import_add), isDialog())
        waitFor("вкладка замен") { page() is ru.kost.ruvoice.ReplaceFragment }
        assertEquals("старый замок = старый з+амок\n", Dicts.file(root, Dicts.Kind.REPLACE, open(Dicts.Kind.REPLACE)).readText()); assertEquals(2, lists(Dicts.Kind.STRESS).size)
    }

    /** Чужое в свой список: свое чтение остается, по просьбе берется из файла, "Отменить" возвращает все. */
    @Test fun importIntoOwnList() {
        val own = Dicts.file(root, Dicts.Kind.STRESS, Dicts.MAIN); val was = "замок з+амок\nкот к+от\n"; own.writeText(was)
        screen {
            fun take(way: Int?) {
                val f = File(root, "Чужой.dic").apply { writeText("замок зам+ок\nкот к+от\nдом д+ом\n") }; main { page()!!.importFrom(Uri.fromFile(f)) }
                tapOn(withText(ctx.getString(R.string.dict_import_into, ctx.getString(R.string.dict_main))), isDialog()); tapOn(withText(R.string.dict_import_add), isDialog())
                seen(withText(containsString(ctx.getString(R.string.dict_merge_counts, 1, 1, 1))), isDialog())
                way?.let { tapOn(withText(it), isDialog()) }; tapOn(withText(R.string.dict_import_add), isDialog())
            }
            take(null); waitFor("свое осталось") { own.readText() == was + "дом д+ом\n" }
            tapOn(withText(R.string.undo), RootMatchers.DEFAULT); waitFor("как было") { own.readText() == was }
            take(R.string.dict_merge_each); tapOn(withText(containsString("зам")), isDialog()); tapOn(withText(R.string.dict_import_add), isDialog())
            waitFor("взято из файла") { own.readText() == "замок зам+ок\nкот к+от\nдом д+ом\n" }
            assertEquals("новых списков нет", listOf("${Dicts.MAIN}.txt"), lists(Dicts.Kind.STRESS))
        }
    }
}
