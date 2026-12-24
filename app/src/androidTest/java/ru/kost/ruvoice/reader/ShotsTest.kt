package ru.kost.ruvoice.reader

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerPrefs
import java.io.File

/** Снимки всех экранов, меню и окон для просмотра глазами: обход по кнопкам и строкам в глубину. Обычный прогон это пропускает:
 * am instrument -e shots <папка> [-e depth 4] [-e only reader]. Размер шрифта и экрана задают телефону снаружи. Ничего не удаляет и не
 * подтверждает: главную кнопку окна и галочки не нажимает. Только для эмулятора. */
@RunWith(AndroidJUnit4::class)
class ShotsTest : BookScreen() {
    private val args = InstrumentationRegistry.getArguments()
    private val out by lazy { File(ctx.filesDir, "shots/" + args.getString("shots")).also { it.mkdirs() } }
    private val deep get() = args.getString("depth")?.toInt() ?: 4
    private val ui get() = ins.uiAutomation
    private val seen = HashSet<String>(); private var n = 0; private val log = StringBuilder()

    private fun gate(name: String) = assumeTrue(args.getString("shots") != null && args.getString("only").let { it == null || it == name })
    private fun root(): AccessibilityNodeInfo? { for (i in 0..40) { ui.rootInActiveWindow?.let { return it }; Thread.sleep(50) }; return null }
    private fun all(n: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence { yield(n); for (i in 0 until n.childCount) n.getChild(i)?.let { yieldAll(all(it)) } }
    private fun settle() { runCatching { ui.waitForIdle(300, 3000) }; Thread.sleep(150) }
    private fun words(x: AccessibilityNodeInfo): String = (x.text ?: x.contentDescription)?.toString().orEmpty().ifEmpty { all(x).drop(1).mapNotNull { it.text ?: it.contentDescription }.firstOrNull()?.toString().orEmpty() }
    /** Окно по словам, без чисел: два сорта одной и той же строки списка - одно окно. */
    private fun sign(r: AccessibilityNodeInfo) = all(r).filter { it.isVisibleToUser }.mapNotNull { x -> x.text?.toString()?.replace(Regex("\\d+"), "#")?.let { "${x.viewIdResourceName?.substringAfter('/')}:$it" } }.take(40).joinToString("|")
    private fun shot(path: String) {
        val name = "%03d".format(++n); val b = ui.takeScreenshot() ?: return
        File(out, "${args.getString("only").orEmpty()}$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }; b.recycle()
        log.append("${args.getString("only").orEmpty()}$name\t$path\n"); File(out, "${args.getString("only").orEmpty()}list.txt").writeText(log.toString())
        val screen = Rect(0, 0, ctx.resources.displayMetrics.widthPixels, 100_000)
        root()?.let { r -> for (x in all(r).filter { it.isVisibleToUser }) Rect().also(x::getBoundsInScreen).let { if (it.left < 0 || it.right > screen.right + 1) log.append("ЗА КРАЕМ $name\t${words(x)}\t$it\n") } }
    }

    private data class Key(val words: String, val id: String, val i: Int)
    private fun clickable(r: AccessibilityNodeInfo): List<Pair<Key, AccessibilityNodeInfo>> {
        val times = HashMap<String, Int>()
        return all(r).filter { it.isClickable && it.isVisibleToUser && it.isEnabled && !it.isCheckable && !it.isEditable && it.className != "android.widget.SeekBar" }
            .filter { x -> x.viewIdResourceName != null || x.className != "android.view.View" }   // абзацы страницы
            .filter { x -> all(x).none { it.isCheckable } && x.viewIdResourceName !in listOf("android:id/button1", "android:id/button2") }
            // из одинаковых строк длинного списка хватит двух
            .filter { x -> generateSequence(x.parent) { it.parent }.none { it.className?.endsWith("RecyclerView") == true } || times.merge("${x.viewIdResourceName}/${x.className}", 1, Int::plus)!! <= 2 }
            .mapIndexed { i, x -> Key(words(x), x.viewIdResourceName.orEmpty(), i) to x }.toList()
    }
    private fun scroller(r: AccessibilityNodeInfo) = all(r).filter { it.isScrollable && it.isVisibleToUser && it.className?.contains("Pager") != true && it.className?.contains("Horizontal") != true && AccessibilityAction.ACTION_SCROLL_FORWARD in it.actionList && it.viewIdResourceName != null }   // страница книги листается без id
        .maxByOrNull { Rect().also(it::getBoundsInScreen).height() }
    private fun find(k: Key): AccessibilityNodeInfo? {
        for (i in 0..12) {
            val r = root() ?: return null; val here = clickable(r)
            here.firstOrNull { it.first == k }?.let { return it.second }
            if (k.words.isNotEmpty()) here.firstOrNull { it.first.words == k.words && it.first.id == k.id }?.let { return it.second }
            if (k.id.isNotEmpty()) here.singleOrNull { it.first.id == k.id }?.let { return it.second }   // подпись сменилась: темп, номер страницы
            if (scroller(r)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) != true) return null
            settle()
        }
        return null
    }

    private val roots = setOf(SettingsActivity::class.java, BooksActivity::class.java, ReaderActivity::class.java, PlayerSettingsActivity::class.java)
    private fun top(): Class<*>? = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()?.javaClass }
    private fun crawl(name: String, home: Class<*>, start: () -> Unit, ends: Long) {
        fun open(path: List<Key>): Boolean {
            start(); settle(); Thread.sleep(700)
            for (k in path) { if (find(k)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) return false; settle() }
            return true
        }
        class Spot(val path: List<Key>, val title: String, val keys: Collection<Key>)
        val todo = ArrayDeque<Spot>()
        /** Снять то, что на экране, со всеми прокрутками; нажимать - потом, когда дойдет очередь: так путь к каждому окну самый короткий. */
        fun look(path: List<Key>, title: String) {
            val r = root() ?: return; if (r.packageName != ctx.packageName || path.isNotEmpty() && top() in roots - home) return   // у чужого экрана свой обход
            if (!seen.add(sign(r))) return
            shot(title)
            val keys = LinkedHashSet<Key>(); clickable(r).mapTo(keys) { it.first }; var page = 1
            while (page < 15 && root()?.let(::scroller)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) {
                settle(); page++; if (root()?.let { seen.add(sign(it)) } != true) continue
                shot("$title [$page]"); root()?.let { w -> clickable(w).map { it.first }.filter { k -> keys.none { it.words == k.words && it.id == k.id } }.let(keys::addAll) }
            }
            if (path.size < deep) todo += Spot(path, title, keys.filter { (it.words.isNotEmpty() || it.id.isNotEmpty()) && it.id.substringAfter('/') !in listOf("touch_outside", "less", "greater") })
        }
        if (open(emptyList())) look(emptyList(), name)
        while (todo.isNotEmpty()) {
            val spot = todo.removeFirst(); var fresh = false
            for (k in spot.keys) {
                if (SystemClock.elapsedRealtime() > ends) { log.append("НЕ УСПЕЛ: ещё ${todo.size} окон\n"); return }
                if (!fresh && !open(spot.path)) { log.append("НЕ ОТКРЫЛОСЬ: ${spot.title}\n"); break }
                val was = root()?.let(::sign)
                if (find(k)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) { fresh = false; continue }
                settle(); Thread.sleep(300)
                look(spot.path + k, "${spot.title} > ${k.words.take(40).ifEmpty { k.id.substringAfter('/') }}")
                // обычно хватает "Назад"; не вышло - путь пройти заново
                if (root()?.let(::sign) != was) { ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); settle(); Thread.sleep(150) }
                fresh = root()?.let(::sign) == was
            }
        }
        File(out, "${args.getString("only").orEmpty()}list.txt").writeText(log.toString())
    }
    private fun crawl(name: String, intent: Intent) {
        crawl(name, Class.forName(intent.component!!.className), { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) }, SystemClock.elapsedRealtime() + (args.getString("min")?.toLong() ?: 15) * 60_000)
        main { for (st in Stage.values()) ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(st).toList().forEach { it.finish() } }   // открытая книга держит службу
    }

    private fun book() = file("b.fb2", fb2("Старый мост над рекой, или Записки смотрителя", listOf(paras(14) + "Сноска тут<a l:href=\"#n1\" type=\"note\">[1]</a> и дальше.", listOf("<image l:href=\"#p.png\"/>") + paras(20, seed = 2), paras(30, seed = 4)),
        "<body name=\"notes\"><section id=\"n1\"><p>Пояснение к слову, довольно длинное.</p></section></body>", "<binary id=\"p.png\" content-type=\"image/png\">$PNG</binary>"))
    private fun entry(uri: String, title: String, at: Int) = BookEntry(uri, title, "Петров", at, 1000L + at, emptyList(), null, false, emptyList(), content = "", length = 9000)
    private fun rich() {
        ReadingPrefs(ctx).run { theme = ReaderTheme.OWN; brightness = 0.6f; head = HeadPart.entries }
        PlayerPrefs(ctx).run { motion = true; stirThreshold = PlayerPrefs.STIR; timerWarning = 1; timerNight = true }
    }

    @Test fun app() { gate("app"); Prefs(ctx).setupShown = true; crawl("RuVoice", Intent(ctx, SettingsActivity::class.java)) }
    @Test fun player() { gate("player"); rich(); crawl("Настройки плеера", Intent(ctx, PlayerSettingsActivity::class.java)) }
    @Test fun reader() { gate("reader"); val uri = book(); rich()
        store.put(entry("$uri", "Старый мост", 0).copy(bookmarks = listOf(Place(30, 1, "Над рекой поднимался", "Проверить имя смотрителя"), Place(900, 2, "Собака лаяла")), places = listOf(Place(400, 3, "Утром туман ушел"))))
        crawl("Книга", Intent(ctx, ReaderActivity::class.java).setData(uri)) }
    @Test fun books() { gate("books"); val uri = book()
        store.put(entry("$uri", "Старый мост над рекой, или Записки смотрителя", 500))
        for (i in 0..5) store.put(entry("content://none/$i", "Книга номер $i", i * 1000))
        crawl("Книги", Intent(ctx, BooksActivity::class.java)) }

    private companion object { const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==" }
}
