package ru.kost.ruvoice.reader

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.AudioClock
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.DictListFragment
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Later
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.Sink
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.SynthRequest
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.book.BookOpen
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.PlayerService
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Очень большие книги и словари. Числа - в журнал строками "ТЯЖЕЛО", пределов времени нет: телефоны разные. Файлы и списки свои,
 * кэш ударений пользователя возвращается на место. */
@RunWith(AndroidJUnit4::class)
class HeavyDeviceTest : BookScreen() {
    private val root = File(ctx.cacheDir, "test-heavy")
    private val disks = listOf(DictCache.diskName("ru"), DictCache.replaceName("ru")).map { File(ctx.cacheDir, it) }
    private val kept = disks.associateWith { if (it.exists()) it.readBytes() else null }
    private val pool = Executors.newSingleThreadExecutor()

    @Before fun clean() { root.deleteRecursively(); root.mkdirs() }
    @After fun putBack() {
        ScreenReaders.selfAs = null; Dicts.testRoot = null; DictCache.forget(); pool.shutdown(); root.deleteRecursively()
        for ((f, was) in kept) if (was == null) f.delete() else f.writeBytes(was)
    }

    private fun say(s: String) { Log.i("RuVoiceTest", "ТЯЖЕЛО $s") }
    private fun <T> timed(f: () -> T): Pair<T, Long> { val t = SystemClock.elapsedRealtime(); return f() to SystemClock.elapsedRealtime() - t }

    /** Время [f], пик кучи и сколько памяти оставалось у телефона: с lowMemory система убивает соседей. */
    private fun <T> measured(what: String, f: () -> T): T {
        val rt = Runtime.getRuntime(); val am = ctx.getSystemService(ActivityManager::class.java)
        fun used() = rt.totalMemory() - rt.freeMemory()
        fun phone() = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        System.gc(); Thread.sleep(200)
        val before = used(); val had = phone().availMem; var top = before; var left = had; var low = false; val on = AtomicBoolean(true)
        val watch = Thread { while (on.get()) { top = maxOf(top, used()); phone().let { left = minOf(left, it.availMem); low = low || it.lowMemory }; Thread.sleep(10) } }.apply { start() }
        try {
            val (r, ms) = timed(f); on.set(false); watch.join()
            say("$what: $ms мс, куча ${before shr 20} пик ${top shr 20} из ${rt.maxMemory() shr 20} МБ, у телефона свободно было ${had shr 20} минимум ${left shr 20} МБ${if (low) ", НИЖЕ ПРЕДЕЛА" else ""}")
            return r
        } finally { on.set(false) }
    }

    /** Дольше всего главный поток не отвечал, пока шло [f], мс. */
    private fun stall(f: () -> Unit): Long {
        val h = Handler(Looper.getMainLooper()); var worst = 0L; val on = AtomicBoolean(true)
        val t = Thread { while (on.get()) { val l = CountDownLatch(1); worst = maxOf(worst, timed { h.post { l.countDown() }; l.await() }.second); Thread.sleep(5) } }.apply { start() }
        try { f() } finally { on.set(false); t.join() }
        return worst
    }

    /** fb2: [text] МБ текста и [pics] МБ картинок base64. */
    private fun book(name: String, text: Int, pics: Int): Uri {
        val f = File(ctx.cacheDir, "test-books/$name").apply { parentFile!!.mkdirs() }; val n = pics * 2
        f.outputStream().buffered(1 shl 16).use { o ->
            var size = 0L
            fun p(s: String) { val b = s.toByteArray(); size += b.size; o.write(b) }
            p("<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook xmlns:l=\"http://www.w3.org/1999/xlink\"><description><title-info><book-title>$name</book-title><lang>ru</lang></title-info></description><body>")
            val chapter = paras(60, 9).joinToString("") { "<p>$it</p>\n" }; var c = 0
            while (size < text.toLong() shl 20 || c < n) { c++; p("<section><title><p>Глава $c</p></title>"); if (c <= n) p("<image l:href=\"#i$c.png\"/>"); p(if (size < text.toLong() shl 20) chapter else "<p>Конец.</p>"); p("</section>") }
            p("</body>")
            val r = Random(1); val b = Bitmap.createBitmap(IntArray(350 * 350) { r.nextInt() or (0xFF shl 24) }, 350, 350, Bitmap.Config.ARGB_8888)
            val png = java.io.ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray(); val pic = Base64.encode(png, Base64.DEFAULT)
            for (i in 1..n) { p("<binary id=\"i$i.png\" content-type=\"image/png\">"); o.write(pic); p("</binary>") }
            p("</FictionBook>")
        }
        return uriOf(name)
    }

    /** Первое открытие и повторное из кэша; картинка находится. */
    @Test fun booksOpen() {
        for ((name, text, pics) in listOf(Triple("p15.fb2", 1, 14), Triple("p22.fb2", 1, 21), Triple("p40.fb2", 2, 38), Triple("t20.fb2", 20, 0))) {
            val uri = book(name, text, pics); val f = File(ctx.cacheDir, "test-books/$name"); say("$name ${f.length() shr 20} МБ")
            val own = measured("$name первое открытие") { BookFiles.load(ctx, uri, null) }.use { it.doc.length to it.uri }
            measured("$name из кэша") { BookFiles.load(ctx, own.second, name) }.use { b ->
                assertEquals(own.first, b.doc.length); assertEquals(pics * 2, b.doc.images.size)
                b.images?.let { s -> val (pic, ms) = timed { s.decode(b.doc.images.values.first(), 1000, 1000) }; assertNotNull(pic); say("$name первая картинка $ms мс") }
            }
            BookFiles.delete(ctx, own.second); f.delete()
        }
    }

    /** 20 МБ текста на экране: страница, листание, голос, снова из кэша. */
    @Test fun bookOnScreen() {
        val uri = book("t20.fb2", 20, 0); lateinit var a: ReaderActivity
        fun screen(what: String, test: () -> Unit) {
            var sc: ActivityScenario<ReaderActivity>? = null
            try {
                val worst = stall { say("$what: страница через ${timed {
                    sc = ActivityScenario.launch(Intent(ctx, ReaderActivity::class.java).setData(uri)); sc!!.onActivity { a = it }
                    waitFor("страница", 120_000) { main { a.pv.page } != null }
                }.second} мс") }
                say("$what: главный поток стоял до $worst мс"); test()
            } finally { sc?.close() }
        }
        screen("экран, первое открытие") {
            val turns = ArrayList<Long>()
            val worst = stall { repeat(20) {
                val was = main { a.pv.page }
                turns += timed { main {
                    val t = SystemClock.uptimeMillis()
                    for ((act, dt) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 40L)) MotionEvent.obtain(t, t + dt, act, a.pv.width * 0.95f, a.pv.height * 0.5f, 0).let { a.pv.dispatchTouchEvent(it); it.recycle() }
                }; waitFor("листнули") { main { a.pv.page } != was } }.second
            } }
            say("листание: медиана ${turns.sorted()[10]} максимум ${turns.max()} мс, главный поток стоял до $worst мс")
            val (_, ms) = timed { main { a.findViewById<View>(R.id.play).performClick() }; waitFor("слово", 90_000) { now.playing && now.wordEnd > now.offset } }
            say("первое слово через $ms мс")
        }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис остановлен", 10_000) { !PlayerService.runningForTest }
        screen("экран, из кэша") {}
    }

    /** Куча занята, и книге ее не хватает: причина словами, а процесс жив. */
    @Test fun noMemoryIsSaid() {
        book("t20.fb2", 20, 0); val f = File(ctx.cacheDir, "test-books/t20.fb2"); val rt = Runtime.getRuntime(); val words = BookOpen.words(ctx)
        System.gc(); Thread.sleep(200)
        val ballast = ArrayList<ByteArray>(); while (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory()) > 44 shl 20) ballast += ByteArray(4 shl 20)
        try { BookOpen.open(f, f.name, words); fail("открылась, занято ${ballast.size * 4} МБ") }
        catch (e: BookError) { assertEquals(BookError.Reason.TOO_BIG, e.reason) } finally { ballast.clear(); System.gc() }
        say("нехватка памяти: сказано")
    }

    // --- словари ---

    private val random = Random(2)
    private fun word() = String(CharArray(4 + random.nextInt(8)) { "аеиоу"[random.nextInt(5)].takeIf { _ -> it % 2 == 1 } ?: "бвгдзклмнпрст"[random.nextInt(13)] })
    private fun stressLines(n: Int) = List(n) { word().let { "$it ${it[0]}+${it.drop(1)}" } }
    private fun list(k: Dicts.Kind, lines: List<String>) = Dicts.file(root, k, Dicts.MAIN).writeText(lines.joinToString("\n"))
    private fun lists() {
        Prefs(ctx); Dicts.testRoot = root
        Dicts.installSystem(root) { ctx.assets.open(it).bufferedReader().readText() }
        for (k in Dicts.Kind.values()) { list(k, emptyList()); Prefs(ctx).run { setOff(k, emptySet()); setCurrent(k, Dicts.MAIN); setSearchScope(k, Dicts.Scope.ALL) } }
    }

    private var said = 100
    /** Через сколько первый звук запроса; фраза каждый раз другая, иначе ответил бы кэш фраз. */
    private fun first(book: Boolean, long: Boolean = false): Long {
        said++; val text = if (long) paras(1, 12, said)[0] else "Старый дом номер $said стоял у реки."
        val t = SystemClock.elapsedRealtime(); var at = -1L; var done = false
        val sink = object : Sink {
            override fun start(sampleRate: Int) = true
            override fun audio(pcm: ShortArray): Boolean { if (at < 0) at = SystemClock.elapsedRealtime() - t; return true }
            override fun silence(samples: Int) = true
            override fun range(sample: Long, start: Int, end: Int) {}
            override fun done() { done = true }
            override fun error(code: Int) {}
        }
        SynthJob(ctx, null, pool, AudioClock()).run(SynthRequest(text, null, null, 100, 100, Process.myUid(), null, player = book), sink)
        assertTrue("$text прочитано", done && at >= 0)
        return at
    }

    /** Первый звук и второй запрос у чтеца и у книги: без своих списков, с двумя по 100 тысяч строк, с 2 тысячами регулярных.
     * Процесс здесь уже жив: от нового его отличает и то, что модели загружены, а списки разбираются не заранее. */
    @Test fun dictsSound() {
        lists(); ScreenReaders.selfAs = ScreenReaders.Caller("ru.kost.heavy.sr", "heavy sr", true)
        first(false); first(true)   // модели
        fun all(what: String) { for (book in listOf(false, true)) {
            disks.forEach { it.delete() }; DictCache.forget(); val changed = first(book)
            waitFor("разобранное записано", 60_000) { disks.all { it.exists() } }   // пишет другой поток, фраза его не ждет
            DictCache.forget(); val again = first(book); val next = List(3) { first(book) }.sorted()[1]
            say("$what, ${if (book) "книга" else "чтец"}: после правки ${changed} мс, после запуска $again мс, второй запрос $next мс, длинный абзац ${List(3) { first(book, long = true) }.sorted()[1]} мс")
        } }
        all("без своих списков")
        list(Dicts.Kind.STRESS, stressLines(100_000)); list(Dicts.Kind.REPLACE, List(100_000) { "${word()} ${word()} = ${word()}" })
        measured("разбор 100 + 100 тысяч") { disks.forEach { it.delete() }; DictCache.forget(); Prefs(ctx).run { userDict(); replacements() } }
        waitFor("разобранное записано", 60_000) { disks.all { it.exists() } }
        all("100 + 100 тысяч строк")
        list(Dicts.Kind.STRESS, emptyList()); list(Dicts.Kind.REPLACE, List(2000) { "~\\b${word()}(\\w*)\\s+${word()}\\b = $1" })
        all("2 тысячи регулярных")
    }

    private lateinit var a: SettingsActivity
    private fun page() = main { a.supportFragmentManager.fragments.firstOrNull { it is DictListFragment && it.isResumed } as DictListFragment? }
    private fun row(i: Int) = main { page()?.requireView()?.findViewById<RecyclerView>(R.id.list)?.findViewHolderForAdapterPosition(i)?.itemView }

    /** Вкладка с огромным списком: открыть, сохранить строку, уйти. */
    @Test fun dictsScreen() {
        lists(); list(Dicts.Kind.STRESS, stressLines(100_000)); list(Dicts.Kind.REPLACE, List(100_000) { "${word()} ${word()} = ${word()}" })
        for ((tab, k) in listOf(2 to Dicts.Kind.STRESS, 3 to Dicts.Kind.REPLACE)) {
            val f = Dicts.file(root, k, Dicts.MAIN); var was = 0L; var sc: ActivityScenario<SettingsActivity>? = null
            try {
                var ms = 0L
                val open = stall { ms = timed { sc = ActivityScenario.launch(Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, tab)); sc!!.onActivity { a = it }; waitFor("строки", 120_000) { row(0) != null } }.second }
                say("$k: экран открыт за $ms мс, главный поток стоял до $open мс")
                was = f.lastModified(); val save = stall {
                    main { page()!!.requireView().findViewById<RecyclerView>(R.id.list).findViewHolderForAdapterPosition(0)!!.itemView.performClick() }
                    tapOn(withText(R.string.save), isDialog()); waitFor("записано", 60_000) { f.lastModified() != was }; main {}
                }
                say("$k: сохранение строки, главный поток стоял до $save мс"); was = f.lastModified()
                var ask = 0L; val find = stall { ask = timed {   // первый поиск читает и системный список
                    for (q in listOf("б", "ба", "бар")) main { page()!!.requireView().findViewById<TextView>(R.id.filter).text = q }
                    Later.FIND.submit {}.get(); main {}
                }.second }
                say("$k: поиск из трех букв $ask мс, главный поток стоял до $find мс")
            } finally { sc?.close() }
            assertEquals("ушли без правок - файл не тронут, списки не разбираются заново", was, f.lastModified())
            assertTrue("строки целы (повтор правленого слова убирается)", f.readLines().size in 99_990..100_000)
        }
    }
}
