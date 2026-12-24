package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.tabs.TabLayout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BooksFile
import ru.kost.ruvoice.player.Fixes
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlacesFolder
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Общая папка мест: папка - из TestDocs, второй телефон - файл, который кладет в нее тест. */
@RunWith(AndroidJUnit4::class)
class PlacesFolderTest : BookScreen() {
    private val docs = Docs(ctx)
    private val setup = File(ctx.cacheDir, "test-places.json")
    /** Свои списки словарей человека в папку теста не идут и от него не меняются. */
    private val dicts = File(ctx.cacheDir, "test-places-dicts")
    @Before fun docs() { docs.start(); PlacesFolder.resetForTest(setup, every = 50); dicts.deleteRecursively(); Dicts.testRoot = dicts; Prefs(ctx).run { for (k in Dicts.Kind.values()) setFixDict(k, Dicts.MAIN) } }
    @After fun noDocs() { PlacesFolder.resetForTest(null); Dicts.testRoot = null; docs.finish(); setup.delete(); dicts.deleteRecursively() }

    private val other = "ruvoice-0a1b2c3d.json"
    private fun entry(content: String, at: Long, position: Int) = BookEntry("content://x/$content", "Книга $content", "", position, at, emptyList(), null, false, emptyList(), content = content, length = 5000)
    private fun theirs(vararg e: BookEntry, lines: Map<Dicts.Kind, Fixes<String, String>> = emptyMap()) = BooksFile.build(e.toList(), emptyMap<String, Any>(), emptyMap<String, Any>(), lines).also { docs.write("Sync/$other", it) }
    private fun ours() = docs.files("Sync").single { it != other && !it.startsWith("ruvoice-bbbb") }
    /** Файл этого телефона; пока его меняют на новый, его мгновение нет. */
    private fun mine(): String { var s: String? = null; waitFor("свой файл", 3000) { s = runCatching { docs.read("Sync/${ours()}") }.getOrNull(); s != null }; return s!! }
    private fun written() = runCatching { BooksFile.parse(docs.read("Sync/${ours()}")).books.associate { it.content to it.position } }.getOrNull()
    private fun <T> wait(start: ((T) -> Unit) -> Unit): T { val l = CountDownLatch(1); var r: T? = null; start { r = it; l.countDown() }; assertTrue(l.await(10, TimeUnit.SECONDS)); return r!! }
    private fun pull() = wait<Boolean> { PlacesFolder.pull(ctx, it) }
    private fun share() { val tree = docs.pickToWrite("mem:Sync", tree = true); wait<Result<Unit>> { PlacesFolder.choose(ctx, tree, it) }.getOrThrow() }

    @Test fun twoPhonesOneFolder() {
        val b = theirs(entry("b", 2000, 700)); val half = b.take(b.length / 2); docs.write("Sync/ruvoice-bbbbbbbb.json", half)
        store.put(entry("a", 1000, 100)); share()
        assertNull(PlacesFolder.trouble); assertEquals(setOf("a", "b"), store.all().map { it.content }.toSet()); assertEquals(mapOf("a" to 100, "b" to 700), written())
        assertEquals("чужие файлы те же", listOf(b, half), listOf(docs.read("Sync/$other"), docs.read("Sync/ruvoice-bbbbbbbb.json")))

        val name = ours()
        store.update("content://x/a") { it.copy(position = 300) }; PlacesFolder.push(ctx); waitFor("записано", 5000) { written()?.get("a") == 300 }
        docs.plain(true)   // без переименования
        store.update("content://x/a") { it.copy(position = 400) }; PlacesFolder.push(ctx); waitFor("и целиком", 5000) { written()?.get("a") == 400 && docs.files("Sync").size == 3 }
        assertEquals("файл один и тот же", name, ours())

        docs.slow(1000)   // место сменилось, пока пишется прежнее
        store.update("content://x/a") { it.copy(position = 410) }; PlacesFolder.push(ctx); waitFor("пишется", 5000) { docs.files("Sync").any { it.endsWith(".tmp") } }
        store.update("content://x/a") { it.copy(position = 420) }; PlacesFolder.push(ctx); waitFor("последнее не потерялось", 8000) { written()?.get("a") == 420 }
        docs.slow(0); waitFor("дописано", 5000) { docs.files("Sync").size == 3 }

        // прежний файл обрезан (без переименования) или удален, а новый не встал, и так дважды: целая копия во временном
        for ((plain, from) in listOf(true to 430, false to 450)) {
            docs.plain(plain); docs.stuck(true)
            for (at in listOf(from, from + 10)) {
                store.update("content://x/a") { it.copy(position = at) }; PlacesFolder.push(ctx); Thread.sleep(500)
                assertEquals("временный цел", from, BooksFile.parse(docs.read("Sync/$name.tmp")).books.single { it.content == "a" }.position)
            }
            docs.stuck(false); PlacesFolder.push(ctx); waitFor("записано после сбоя", 5000) { docs.files("Sync").size == 3 && written()?.get("a") == from + 10 }; assertEquals(name, ours())
        }

        theirs(entry("b", 3000, 900)); assertTrue(pull()); assertEquals(900, store.all().single { it.content == "b" }.position); assertFalse("второй раз нового нет", pull())
        docs.card(there = false); pull(); assertEquals(R.string.places_folder_lost, PlacesFolder.trouble)
        docs.card(there = true); pull(); assertNull(PlacesFolder.trouble)

        PlacesFolder.resetForTest(setup, every = 50); assertEquals("Sync", PlacesFolder.name(ctx))   // процесс умер и поднялся
        store.update("content://x/a") { it.copy(position = 500) }; PlacesFolder.push(ctx); waitFor("после перезапуска", 5000) { written()?.get("a") == 500 }; assertEquals(name, ours())
        wait<Result<Unit>> { PlacesFolder.off(ctx, it) }.getOrThrow(); assertEquals(emptyList<String>(), docs.rights); assertNull(PlacesFolder.name(ctx))
        assertEquals("файл остался", 500, written()!!["a"])
    }

    /** Кончилось место: так и сказано, а не что папки нет. */
    @Test fun fullStorageIsSaid() {
        theirs(); store.put(entry("a", 1000, 100)); share(); assertNull(PlacesFolder.trouble)
        try {
            PlayerService.fullForTest = true; docs.stuck(true)
            store.update("content://x/a") { it.copy(position = 300) }; PlacesFolder.push(ctx); waitFor("сказано", 5000) { PlacesFolder.trouble == R.string.places_folder_full }
        } finally { PlayerService.fullForTest = false; docs.stuck(false) }
        PlacesFolder.push(ctx); waitFor("место нашлось", 5000) { PlacesFolder.trouble == null && written()?.get("a") == 300 }
    }

    /** Файл телефона, которым полгода не пользуются: при выборе папки берется, а дальше убранную книгу не возвращает. */
    @Test fun oldPhoneOnlyOnChoose() {
        theirs(entry("b", 1000, 700)); docs.age("Sync/$other", System.currentTimeMillis() - PlayerRules.GONE_MS - 86_400_000)
        share(); assertEquals(listOf("b"), store.all().map { it.content })
        store.edit { emptyList() }; PlacesFolder.resetForTest(setup, every = 50); pull()   // без метки "убрана": ее срок такой же
        assertEquals(emptyList<String>(), store.all().map { it.content })
        theirs(entry("c", 1000, 5)); pull(); assertEquals("живой телефон", listOf("c"), store.all().map { it.content })
    }

    /** Место с другого телефона берется до открытия книги, а открытую не двигает: ей достается только закладка. */
    @Test fun openingTakesPlace() {
        val uri = file("a.fb2", fb2("Старый мост", listOf(paras(30)))); fun open(u: Uri = uri) { states.clear(); PlayerService.open(ctx, u, null, false); waitFor("открыта") { states.lastOrNull()?.uri != null } }
        open(); val e = store.all().single(); share()
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        theirs(e.copy(position = 300, pausedAt = System.currentTimeMillis())); open(Uri.parse(e.uri))   // из шторки и списка - по записи, не по файлу
        assertEquals("слушали там", 300, now.offset)
        theirs(e.copy(position = 600, pausedAt = System.currentTimeMillis(), bookmarks = listOf(Place(20, 5, "Их"))))
        assertTrue(pull()); assertEquals(300, now.offset); store.all().single().run { assertEquals(300, position); assertEquals(listOf(20), bookmarks.map { it.offset }) }
    }

    /** Правки и "не читать" ходят в обе стороны, книга при этом читается и берет их сразу; снятое не возвращается, а выключенные правки
     * из файла уходят. */
    @Test fun fixesTravel() {
        val uri = file("a.fb2", fb2("Старый мост", listOf(paras(30)))); PlayerService.open(ctx, uri, null, true); waitFor("читает", 20_000) { states.lastOrNull()?.playing == true }; waitFor("книга в списке") { store.all().size == 1 }
        val e = store.all().single(); val at = System.currentTimeMillis()
        val word = ParaEdit(ParaEdit.BOOK, 0, 0, "зам+ок", "замок"); val own = ParaEdit(ParaEdit.BOOK, 0, 0, "м+ост", "мост"); val rule = SkipRule.Brackets(true)
        store.update(e.uri) { it.copy(edits = listOf(own)) }; theirs(); share(); assertNull(PlacesFolder.trouble?.let(ctx::getString)); waitFor("своя правка в папке", 5000) { "м+ост" in mine() }

        val before = main { PlayerService.revision }
        theirs(e.copy(edits = listOf(word), editsAt = mapOf(word.key to at), skips = listOf(rule), skipsAt = mapOf(rule to at)), lines = mapOf(Dicts.Kind.STRESS to Fixes(mapOf("берег" to "берег б+ерег"), mapOf("берег" to at))))
        assertTrue(pull()); waitFor("плеер взял правки", 5000) { main { PlayerService.revision } > before && PlayerService.mute == listOf(rule) }; assertTrue("читает дальше", now.playing)
        assertEquals(setOf(own, word), store.get(e.uri)!!.edits.toSet()); assertEquals("берег б+ерег\n", Dicts.file(ctx.filesDir, Dicts.Kind.STRESS, Dicts.MAIN).readText())
        val taken = main { PlayerService.revision }; assertFalse("нового нет", pull()); Thread.sleep(500); assertEquals("и чтение не дергается", taken, main { PlayerService.revision })

        store.update(e.uri) { it.copy(edits = listOf(own), skips = emptyList()) }; PlacesFolder.push(ctx); waitFor("снятое в папке", 5000) { "зам+ок" !in mine() && "editsAt" in mine() }
        docs.write("Sync/$other", docs.read("Sync/$other") + " "); pull(); assertEquals("файл с ними еще лежит", listOf(own) to emptyList<SkipRule>(), store.get(e.uri)!!.run { edits to skips })

        wait<Result<Unit>> { PlacesFolder.setEdits(ctx, false, it) }.getOrThrow(); mine().let { f -> for (w in listOf("м+ост", "берег", "editsAt", "lines")) assertFalse(w, w in f) }
        PlacesFolder.resetForTest(setup, every = 50); assertFalse("выбор помнится", PlacesFolder.edits(ctx)); assertEquals(listOf(own), store.get(e.uri)!!.edits)
        wait<Result<Unit>> { PlacesFolder.setEdits(ctx, true, it) }.getOrThrow(); assertTrue("м+ост" in mine())
    }

    /** То же из настроек книг: шаги справки, папка, выключение. */
    @Test fun shareFromSettings() {
        theirs(entry("b", 2000, 700)); val tree = docs.pickToWrite("mem:Sync", tree = true)
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(i: Intent) = if (i.action == Intent.ACTION_OPEN_DOCUMENT_TREE) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(tree)) else null
        }
        ins.addMonitor(picker)
        try {
            ActivityScenario.launch(PlayerSettingsActivity::class.java).use { sc ->
                sc.onActivity { a -> a.findViewById<TabLayout>(R.id.tabs).run { selectTab((0 until tabCount).map { getTabAt(it)!! }.single { it.text == a.getString(R.string.ps_tab_books) }) } }; ins.waitForIdleSync()
                fun row(): View { var v: View? = null; sc.onActivity { v = it.findViewById<View>(R.id.rows).findViewWithTag(R.string.places_folder) }; return v!! }
                fun value() = main { row().findViewById<TextView>(R.id.hint).text.toString() }
                assertEquals(ctx.getString(R.string.ps_places_off), value())
                main { row().performClick() }; tapOn(withText(R.string.help_title), isDialog())
                seen(withText(R.string.help_two), isDialog()); tapOn(withText(R.string.close), isDialog())
                main { row().performClick() }; tapOn(withText(R.string.places_folder_pick), isDialog())
                waitFor("папка выбрана") { value() == "Sync" }; assertEquals(mapOf("b" to 700), written())
                main { row().performClick() }; seen(withText(R.string.places_folder_fixes_hint), isDialog()); assertTrue(PlacesFolder.edits(ctx)); tapOn(withText(R.string.places_folder_fixes), isDialog())
                waitFor("правки выключены") { !PlacesFolder.edits(ctx) }; tapOn(withText(R.string.close), isDialog())
                main { row().performClick() }; tapOn(withText(R.string.places_folder_off), isDialog())
                waitFor("выключена") { value() == ctx.getString(R.string.ps_places_off) }
            }
        } finally { ins.removeMonitor(picker) }
    }

    /** Меню, предупреждение, книги с другого телефона в списке; папка пропала - строка над списком, вернулась - строки нет. */
    @Test fun shareFromList() {
        theirs(entry("b", 2000, 700)); val tree = docs.pickToWrite("mem:Sync", tree = true)
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(i: Intent) = if (i.action == Intent.ACTION_OPEN_DOCUMENT_TREE) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(tree)) else null
        }
        ins.addMonitor(picker)
        try {
            ActivityScenario.launch(BooksActivity::class.java).use { sc ->
                fun <T> on(f: (BooksActivity) -> T): T { var r: T? = null; sc.onActivity { r = f(it) }; @Suppress("UNCHECKED_CAST") return r as T }
                fun problem() = on { a -> a.findViewById<View>(R.id.trouble).run { if (isShown) findViewById<TextView>(R.id.troubleText).text.toString() else null } }
                fun again() { sc.moveToState(Lifecycle.State.CREATED); sc.moveToState(Lifecycle.State.RESUMED) }
                on { it.findViewById<MaterialToolbar>(R.id.toolbar).showOverflowMenu() }; tapOn(withText(R.string.places_folder), isPlatformPopup())
                tapOn(withText(R.string.places_folder_pick), isDialog())
                waitFor("книга оттуда") { on { it.findViewById<RecyclerView>(R.id.books).adapter!!.itemCount } == 1 }; assertNull(problem()); assertEquals(mapOf("b" to 700), written())
                docs.card(there = false); again(); waitFor("папки нет") { problem() == ctx.getString(R.string.places_folder_lost) }
                Thread.sleep(2500)   // сорвалась и запись, она через две секунды
                docs.card(there = true); again(); waitFor("вернулась") { problem() == null }
            }
        } finally { ins.removeMonitor(picker) }
    }
}
