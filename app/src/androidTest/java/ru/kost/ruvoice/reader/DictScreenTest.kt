package ru.kost.ruvoice.reader

import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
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

    private fun screen(test: () -> Unit) = ActivityScenario.launch<SettingsActivity>(Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, 2)).use { sc ->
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
