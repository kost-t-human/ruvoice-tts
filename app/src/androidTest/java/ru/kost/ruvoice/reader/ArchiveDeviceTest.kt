package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBackUnconditionally
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.startsWith
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.library.Unpack
import ru.kost.ruvoice.player.PlayerService
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Архив с папками: ходьба по ним и распаковка в папку телефона. Папки дает TestDocs. */
@RunWith(AndroidJUnit4::class)
class ArchiveDeviceTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val page get() = main { a.pv.page }
    private val docs = Docs(ctx)
    @Before fun folders() { docs.start(); docs.write("Books/чужое.txt", "x") }
    @After fun clear() { Unpack.stop(); waitFor("распаковка кончилась", 20_000) { !Unpack.busy }; docs.finish() }

    private fun zip(vararg f: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> for ((n, b) in f) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } } }.toByteArray()
    private fun book(t: String) = fb2(t, listOf(paras(2))).toByteArray()
    private fun archive() = zip("Лем/Эдем.fb2" to book("Эдем"), "Лем/Рассказы/Маска.fb2" to book("Маска"), "Стругацкие/Полдень.fb2" to book("Полдень"), "Туман.fb2.zip" to zip("Туман.fb2" to book("Туман")))

    private fun seen(desc: String) = runCatching { onView(withContentDescription(startsWith(desc))).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess
    private fun row(desc: String) { waitFor(desc) { seen(desc) }; tapOn(withContentDescription(startsWith(desc)), isDialog()) }
    private fun folder(n: String, k: Int) = "$n, ${ctx.getString(R.string.archive_folder, k)}"
    private fun shot(name: String) { Thread.sleep(400); InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().let { b -> java.io.File(java.io.File(ctx.cacheDir, "ui-shots").apply { mkdirs() }, "$name.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) } } }

    @Test fun walksAndOpens() {
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("Полка.zip", archive()))).use { sc ->
            sc.onActivity { a = it }
            waitFor("папки") { seen(folder("Лем", 2)) && seen(folder("Стругацкие", 1)) && seen("Туман.fb2, FB2") }; shot("archive-root")
            assertFalse(seen("Эдем")); row(folder("Лем", 2)); row(folder("Рассказы", 1)); waitFor("книга") { seen("Маска.fb2") }
            sc.recreate(); sc.onActivity { a = it }
            waitFor("та же папка после поворота") { seen("Маска.fb2") }
            pressBackUnconditionally(); waitFor("уровнем выше") { seen("Эдем.fb2") }
            row(ctx.getString(R.string.archive_up)); waitFor("вверху") { seen("Туман.fb2") }
            row(folder("Лем", 2)); row("Эдем.fb2"); waitFor("страница") { page != null }
            assertEquals("Эдем", PlayerService.doc!!.title)
        }
    }

    @Test fun bigOneHasSearch() {
        val all = (1..30).map { "Том ${it % 3}/Книга $it.fb2" to book("Книга $it") } + ("Ёлки/Последняя.fb2" to book("Последняя"))
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("Много.zip", zip(*all.toTypedArray())))).use { sc ->
            sc.onActivity { a = it }
            waitFor("папки") { seen(folder("Том 0", 10)) }
            onView(withId(R.id.query)).inRoot(isDialog()).perform(replaceText("елки"))
            waitFor("нашлось") { seen("Последняя.fb2") }; assertFalse(seen("Том 0")); shot("archive-search")
            onView(withId(R.id.query)).inRoot(isDialog()).perform(replaceText("нет такой"))
            waitFor("пусто") { runCatching { onView(withText(R.string.rules_found_none)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
        }
    }

    /** Окно папки отвечает папкой теста. */
    private fun unpack(prepare: () -> Unit = {}, answer: () -> Unit = {}) {
        val ins = InstrumentationRegistry.getInstrumentation(); val tree: Uri = docs.pickToWrite("mem:Books", tree = true)
        val m = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(i: Intent) = if (i.action == Intent.ACTION_OPEN_DOCUMENT_TREE) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(tree)) else null
        }
        ins.addMonitor(m)
        try {
            ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("Полка.zip", archive()))).use { sc ->
                sc.onActivity { a = it }
                waitFor("папки") { seen("Туман.fb2") }; prepare()
                tapOn(withText(R.string.archive_unpack), isDialog())
                waitFor("вопрос") { runCatching { onView(withId(R.id.fresh)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }; shot("archive-unpack")
                answer(); tapOn(withText(R.string.archive_unpack_go), isDialog())
                waitFor("экран закрыт") { main { a.isFinishing } }
            }
            waitFor("распаковано", 30_000) { !Unpack.busy }
        } finally { ins.removeMonitor(m) }
    }

    @Test fun unpacksAllOnceAndAddsFolder() {
        unpack()
        assertEquals(Unpack.State(4, 0, 0, 4, Unpack.End.DONE), Unpack.state)
        assertEquals(listOf("Лем", "Стругацкие", "Туман.fb2"), docs.files("Books/Полка")); assertEquals(listOf("Рассказы", "Эдем.fb2"), docs.files("Books/Полка/Лем"))
        assertEquals(String(book("Маска")), docs.read("Books/Полка/Лем/Рассказы/Маска.fb2")); assertEquals("x", docs.read("Books/чужое.txt"))
        waitFor("в библиотеке", 20_000) { Library.index.books.count { it.name.endsWith(".fb2") } == 4 }
        assertTrue("право писать отдано", ctx.contentResolver.persistedUriPermissions.none { "${it.uri}".contains(Docs.AUTHORITY) && it.isWritePermission })
        // второй раз писать нечего; чужая книга с тем же именем цела, новая встает рядом
        docs.write("Books/Полка/Лем/Эдем.fb2", "другая"); docs.plain(true)
        unpack()
        assertEquals(Unpack.State(1, 3, 0, 4, Unpack.End.DONE), Unpack.state)
        assertEquals(listOf("Рассказы", "Эдем (2).fb2", "Эдем.fb2"), docs.files("Books/Полка/Лем")); assertEquals("другая", docs.read("Books/Полка/Лем/Эдем.fb2"))
    }

    /** Одна вложенная папка и прямо в выбранную. */
    @Test fun unpacksFolderInPlace() {
        unpack({ row(folder("Лем", 2)); waitFor("внутри") { seen("Эдем.fb2") } }) { tapOn(withId(R.id.fresh), isDialog()) }
        assertEquals(listOf("Рассказы", "Эдем.fb2", "чужое.txt"), docs.files("Books"))
    }

    /** "Отмена" в уведомлении: половины книги не остается, что готово - в библиотеке. */
    @Test fun stopLeavesNoHalf() {
        docs.slow(1500)
        val m = Thread { while ((Unpack.state?.all ?: 0) == 0 || !Unpack.busy) Thread.sleep(20); Thread.sleep(2000); Unpack.stop() }.apply { start() }
        unpack(); m.join(5000)
        assertEquals(Unpack.End.STOPPED, Unpack.state!!.end)
        fun all(d: String): List<String> = docs.files(d).flatMap { if ('.' in it) listOf(it) else all("$d/$it") }
        assertTrue("${all("Books")}", all("Books").none { it.endsWith(".ruvoice") })
        assertEquals(Unpack.state!!.done, all("Books").size - 1)
    }
}
