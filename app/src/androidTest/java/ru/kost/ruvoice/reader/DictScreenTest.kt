package ru.kost.ruvoice.reader

import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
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
import ru.kost.ruvoice.DictListFragment
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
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

    private fun screen(tab: Int = 2, test: () -> Unit) = ActivityScenario.launch<SettingsActivity>(Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, tab)).use { sc ->
        sc.onActivity { a = it }; waitFor("вкладка") { page() != null }; test()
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
            store.put(BookEntry(file("p.fb2", fb2("Книга", listOf(listOf("Кот пил чай."), listOf("Мы пришли.", "Старый замок (из кирпича) стоял на горе. Кот пил чай.")))).toString(), "Книга", "", 20, 1, emptyList(), null, false, emptyList()))
            tapOn(withText(R.string.changes_title), isDialog()); val found = checked()
            assertTrue(found, ctx.getString(R.string.changes_where, "Глава 2", "Книга") in found && ctx.resources.getQuantityString(R.plurals.changes_places, 1, 1) in found)
            assertTrue(example(), accents("ф+орт") in example() && "репост" !in example())
            fun sounds(button: Int): String { sent.clear(); SynthJob.toModel = { sent += it.lowercase() }; tapOn(withText(button), isDialog()); waitFor("прозвучало", 90_000) { sent.isNotEmpty() && main { changes().sounding } == null }; return sent.joinToString(" ") }
            sounds(R.string.changes_listen_now).let { assertTrue(it, "ф+орт" in it && "кот" !in it.replace("+", "") && "кирпич" !in it.replace("+", "")) }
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
            assertEquals(was, Dicts.file(root, Dicts.Kind.STRESS, copy).readText()); assertTrue(copy in Prefs(ctx).off(Dicts.Kind.STRESS))
            tapOn(withText(R.string.undo), RootMatchers.DEFAULT); waitFor("вернули") { stress.readText() == was }
            assertEquals(listOf("${Dicts.MAIN}.txt"), lists(Dicts.Kind.STRESS)); assertFalse(copy in Prefs(ctx).off(Dicts.Kind.STRESS))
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
}
