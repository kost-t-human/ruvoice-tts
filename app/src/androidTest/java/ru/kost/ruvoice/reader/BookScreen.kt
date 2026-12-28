package ru.kost.ruvoice.reader

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityManager
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.accessibility.AccessibilityChecks
import androidx.test.espresso.action.ViewActions.click
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.ScreenReaderSettle
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.restorePrefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Общее у тестов экранов плеера: список книг во временном файле, без звука, prefs и файлы возвращаются как были. */
abstract class BookScreen {
    protected val ins = InstrumentationRegistry.getInstrumentation()
    protected val ctx: Context = ins.targetContext
    private val saved = listOf("ruvoice", "ruvoice_profiles", "player", "reading").associateWith { HashMap(ctx.getSharedPreferences(it, Context.MODE_PRIVATE).all) }
    private val books = File(ctx.cacheDir, "test-books")
    private val storeFile = File(ctx.cacheDir, "test-books.json")
    private val dirs = listOf(File(ctx.filesDir, "books"), File(ctx.cacheDir, "books"))
    private val before = files()
    protected val states = CopyOnWriteArrayList<LiveState>()
    private var unwatch: (() -> Unit)? = null
    protected val now get() = states.last()
    protected val store get() = PlayerService.store(ctx)

    private fun files() = dirs.flatMap { it.listFiles().orEmpty().toList() }.toSet()

    @Before fun setUpScreen() {
        runCatching { AccessibilityChecks.enable().setRunChecksFromRootView(true) }
        for (n in listOf("player", "reading")) ctx.getSharedPreferences(n, Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(ctx).apply { voice = "xenia"; rate = 1f; setRule("en_proxy_books", false); setupShown = true }
        PlayerPrefs(ctx).apply { motion = false; stirThreshold = 0f }
        ReadingPrefs(ctx).run { helpTold = true; orientation = ScreenOrientation.PORTRAIT }   // телефон может лежать на боку
        PlayerService.testMute = true
        storeFile.delete(); PlayerService.storeFileForTest = storeFile
        unwatch = main { PlayerService.watch { states += it } }   // на главном: первое состояние есть сразу
        upright()
        ScreenReaderSettle.await()
    }

    /** Прошлый тест мог оставить экран на боку: первое же окно, которому нужен портрет, система построила бы дважды, и у теста
     * в руках остался бы уже закрытый экран. Поэтому повернуть заранее. */
    private fun upright() {
        val display = ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        if (display.rotation == Surface.ROTATION_0) return
        ActivityScenario.launch(PlayerSettingsActivity::class.java).use { sc ->
            sc.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            waitFor("экран стоя") { display.rotation == Surface.ROTATION_0 }
        }
    }

    /** Экран [act] в другом виде: шрифт, язык, масштаб. Ресурсы у экранов процесса общие, и без возврата в [tearDownScreen] вид
     * доставался следующему тесту. */
    protected fun redress(act: Activity, change: Configuration.() -> Unit) = act.resources.run {
        worn += this
        @Suppress("DEPRECATION") updateConfiguration(Configuration(configuration).apply(change), null)
    }
    private val worn = HashSet<Resources>()

    protected fun undress() = @Suppress("DEPRECATION") main { for (r in worn) r.updateConfiguration(Resources.getSystem().configuration, null) }

    @After fun tearDownScreen() {
        undress()
        ctx.stopService(Intent(ctx, PlayerService::class.java))
        try { waitFor("сервис остановлен", 10_000) { !PlayerService.runningForTest } } finally {
            unwatch?.invoke()
            PlayerService.testMute = false; PlayerService.storeFileForTest = null; PlayerService.testNow = null
            for ((n, m) in saved) restorePrefs(ctx.getSharedPreferences(n, Context.MODE_PRIVATE), m)
            storeFile.delete(); books.deleteRecursively(); (files() - before).forEach { it.delete() }
        }
    }

    protected fun <T> main(f: () -> T): T { if (Looper.myLooper() == Looper.getMainLooper()) return f(); var r: Result<T>? = null; ins.runOnMainSync { r = runCatching(f) }; return r!!.getOrThrow() }
    protected fun waitFor(what: String, ms: Long = 30_000, ok: () -> Boolean) {
        val t = SystemClock.elapsedRealtime()
        while (!ok()) { if (SystemClock.elapsedRealtime() - t > ms) fail("$what; ${states.lastOrNull()}"); Thread.sleep(20) }
    }

    /** Как при включенном чтеце: без этого режима система фокус чтеца не дает. */
    protected fun asReader(test: () -> Unit) {
        val ui = ins.uiAutomation; val flags = ui.serviceInfo.flags
        fun touch(f: Int) { ui.serviceInfo = ui.serviceInfo.apply { this.flags = f } }
        try {
            touch(flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
            waitFor("режим чтеца") { ctx.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled }
            test()
        } finally { touch(flags) }
    }

    /** Касание того, что только что появилось: на телефоне включены анимации, до их конца Espresso видит вид не целиком или
     * попадает мимо едущего листа, поэтому сначала дождаться, пока вид встанет. */
    /** Второе окошко меню книги; само меню уже открыто. */
    protected fun extras() = tapOn(androidx.test.espresso.matcher.ViewMatchers.withText(ru.kost.ruvoice.R.string.ps_more), androidx.test.espresso.matcher.RootMatchers.isPlatformPopup())

    protected fun tapOn(what: org.hamcrest.Matcher<android.view.View>, root: org.hamcrest.Matcher<androidx.test.espresso.Root>) {
        var last: Throwable? = null
        for (i in 0..20) { val e = runCatching {
            fun at() = IntArray(2).also { p -> onView(what).inRoot(root).check { v, e -> if (e != null) throw e; v.getLocationOnScreen(p) } }.toList()
            var was = at()
            while (true) { Thread.sleep(150); val now = at(); if (now == was) break; was = now }
            onView(what).inRoot(root).perform(click())
        }.exceptionOrNull() ?: return
            // вид успевает исчезнуть, пока пробуют нажать: причина в первом отказе
            if (last == null || e !is androidx.test.espresso.NoMatchingViewException) last = e; Thread.sleep(150) }
        throw last!!
    }

    /** Пункт панели над выделенным: нажать, есть ли он. */
    protected fun chosen(a: ReaderActivity, title: Int) { waitFor("панель") { main { a.selectBar.mode != null } }; assertTrue(main { a.selectBar.mode!!.menu.performIdentifierAction(title, 0) }) }
    protected fun offers(a: ReaderActivity, title: Int): Boolean { waitFor("панель") { main { a.selectBar.mode != null } }; return main { a.selectBar.mode!!.menu.findItem(title) != null } }

    /** Видно то, что только что появилось: дождаться конца анимации. */
    protected fun seen(what: org.hamcrest.Matcher<android.view.View>, root: org.hamcrest.Matcher<androidx.test.espresso.Root>) {
        var last: Throwable? = null
        for (i in 0..20) { last = runCatching { onView(what).inRoot(root).check(androidx.test.espresso.assertion.ViewAssertions.matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed())) }.exceptionOrNull() ?: return; Thread.sleep(150) }
        throw last!!
    }

    protected fun uriOf(name: String): Uri = FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", File(books, name))
    protected fun file(name: String, text: String) = file(name, text.toByteArray())
    protected fun file(name: String, bytes: ByteArray): Uri { books.mkdirs(); File(books, name).writeBytes(bytes); return uriOf(name) }

    /** fb2: [chapters] - абзацы глав; [notes] - тело сносок, [extra] - бинарники. */
    protected fun fb2(title: String, chapters: List<List<String>>, notes: String = "", extra: String = ""): String {
        val body = chapters.mapIndexed { i, ps -> "<section><title><p>Глава ${i + 1}</p></title>${ps.joinToString("") { if (it.startsWith("<image")) it else "<p>$it</p>" }}</section>" }.joinToString("")
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook xmlns:l=\"http://www.w3.org/1999/xlink\"><description><title-info><author><last-name>Петров</last-name></author>" +
            "<book-title>$title</book-title><lang>ru</lang></title-info></description><body>$body</body>$notes$extra</FictionBook>"
    }

    /** Epub с метками страниц издания: iv, 1, 2, ... - по одной перед каждым из [n] абзацев. */
    protected fun printed(n: Int) = epub(paras(n, 9).mapIndexed { i, t -> "<p><span epub:type=\"pagebreak\" title=\"${if (i == 0) "iv" else "$i"}\"/>$t</p>" }.joinToString(""))
    protected fun epub(body: String): ByteArray = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z ->
        for ((name, t) in listOf("content.opf" to "<package><metadata><dc:title>Мост</dc:title></metadata><manifest><item id=\"c\" href=\"c.xhtml\" media-type=\"application/xhtml+xml\"/></manifest><spine><itemref idref=\"c\"/></spine></package>",
            "c.xhtml" to "<html xmlns:epub=\"http://www.idpf.org/2007/ops\"><body>$body</body></html>")) { z.putNextEntry(ZipEntry(name)); z.write(t.toByteArray()); z.closeEntry() }
    } }.toByteArray()

    companion object {
        private val phrases = listOf("Поздним вечером старый смотритель запер ворота.", "Над рекой поднимался туман.", "Собака лаяла у сарая.",
            "Хозяйка зажгла лампу на кухне.", "Сосед прошёл мимо с ведром.", "Часы на стене пробили девять.", "Ветер шумел в саду.",
            "Кто-то постучал в окно.", "Смотритель вышел на крыльцо.", "Дорога была пуста.", "Почтальон привёз письмо и долго стучал в калитку.")
        /** [n] разных абзацев по [k] предложений. */
        fun paras(n: Int, k: Int = 5, seed: Int = 0) = List(n) { p -> List(k) { phrases[(p * 7 + it * 3 + seed) % phrases.size] }.joinToString(" ") }
    }
}
