package ru.kost.ruvoice.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.restorePrefs
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Сервис плеера через MediaController, как его видят шторка и экран книги. Звук и фокус выключены (testMute),
 * список книг во временном файле (storeFileForTest), prefs как были, копии книг и кэш теста удаляются. */
@RunWith(AndroidJUnit4::class)
class PlayerServiceDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val live = ctx.getSharedPreferences("ruvoice", Context.MODE_PRIVATE)
    private val player = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    private lateinit var liveSaved: Map<String, *>
    private lateinit var playerSaved: Map<String, *>
    private val books = File(ctx.cacheDir, "test-books")
    private val storeFile = File(ctx.cacheDir, "test-books.json")
    private val dirs = listOf(File(ctx.filesDir, "books"), File(ctx.cacheDir, "books"))
    private lateinit var before: Set<File>
    private val states = CopyOnWriteArrayList<LiveState>()
    private var unwatch: (() -> Unit)? = null
    private lateinit var controller: MediaController

    private fun files() = dirs.flatMap { it.listFiles().orEmpty().toList() }.toSet()

    @Before fun setUp() {
        liveSaved = HashMap(live.all); playerSaved = HashMap(player.all)
        before = files()
        player.edit().clear().commit()
        Prefs(ctx).apply { voice = "xenia"; setRule("en_proxy_books", false) }
        PlayerPrefs(ctx).apply { timerMinutes = 1; motion = false }
        PlayerService.testMute = true
        storeFile.delete(); PlayerService.storeFileForTest = storeFile
        connect()
        unwatch = PlayerService.watch { states += it }
    }

    private fun connect() { controller = MediaController.Builder(ctx, SessionToken(ctx, ComponentName(ctx, PlayerService::class.java))).buildAsync().get(30, TimeUnit.SECONDS) }

    /** Сервис до конца: следующий тест начинает с чистого. */
    private fun shutDown() {
        onMain { controller.stop(); controller.release() }
        ctx.stopService(Intent(ctx, PlayerService::class.java))
        waitFor("сервис остановлен", 10_000) { !PlayerService.runningForTest }
    }

    @After fun tearDown() {
        try { shutDown() } finally {
            unwatch?.invoke()
            PlayerService.testMute = false; PlayerService.storeFileForTest = null; PlayerService.testNow = null
            restorePrefs(live, liveSaved); restorePrefs(player, playerSaved)
            storeFile.delete(); books.deleteRecursively(); (files() - before).forEach { it.delete() }
        }
    }

    private fun <T> onMain(f: () -> T): T {
        var r: T? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { r = f() }
        @Suppress("UNCHECKED_CAST") return r as T
    }
    private fun waitFor(what: String, ms: Long = 60_000, ok: () -> Boolean) {
        val t = SystemClock.elapsedRealtime()
        while (!ok()) { if (SystemClock.elapsedRealtime() - t > ms) fail("$what; ${states.lastOrNull()}"); Thread.sleep(10) }
    }
    private val now get() = states.last()
    private fun send(cmd: String, value: Int = 0): Int = onMain {
        controller.sendCustomCommand(SessionCommand(cmd, Bundle.EMPTY), Bundle().apply { putInt(PlayerService.ARG, value) })
    }.get(10, TimeUnit.SECONDS).resultCode

    private fun p(vararg t: String) = t.joinToString("") { "<p>$it</p>" }
    private val ch1 = p("Поздним вечером старый смотритель запер ворота. Над рекой поднимался туман. Собака лаяла у сарая.",
        "Хозяйка зажгла лампу на кухне. Сосед прошел мимо с ведром. Часы на стене пробили девять.",
        "Ветер шумел в саду. Кто-то постучал в окно. Смотритель вышел на крыльцо.")
    private val ch2 = p("Утром туман ушел. Дорога была пуста. Почтальон привез письмо.", "Письмо лежало на столе до обеда. Никто его не открыл.")

    private fun file(name: String, title: String = "Туман", vararg chapters: String = arrayOf(ch1, ch2), extra: String = ""): Uri {
        books.mkdirs()
        val body = chapters.mapIndexed { i, c -> "<section><title><p>Глава ${i + 1}</p></title>$c</section>" }.joinToString("")
        val f = File(books, name)
        f.writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook><description><title-info><author><last-name>Петров</last-name></author><book-title>$title</book-title><lang>ru</lang></title-info></description><body>$body</body>$extra</FictionBook>")
        return FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", f)
    }

    private fun open(uri: Uri = file("a.fb2"), from: Int? = null, play: Boolean = false) {
        states.clear()
        PlayerService.open(ctx, uri, from, play)
        waitFor("книга открыта") { states.lastOrNull()?.uri != null }
    }
    private fun entry() = PlayerService.store(ctx).all().first()
    private val doc get() = PlayerService.doc!!
    private fun chapter(i: Int) = doc.chapters[i].start
    private fun starts(para: Int): List<Int> {
        val p = doc.chapters.flatMap { it.paras }.filter { it.text.isNotEmpty() }[para]
        return Sentences.starts(p.text, Prefs(ctx).rules(), ru.kost.ruvoice.text.Layers.RU).map { it + p.start }
    }
    /** play и ждать слова не раньше [offset]. */
    private fun playTo(offset: Int = 0) {
        val n = states.size
        onMain { controller.play() }
        waitFor("слово от $offset") { states.drop(n).any { it.playing && it.wordEnd > it.offset && it.offset >= offset } }
    }

    // --- управление ---

    @Test fun playPauseViaController() {
        open()
        assertFalse(now.playing); assertEquals("книга не играет сама", Player.STATE_READY, onMain { controller.playbackState })
        onMain { controller.play() }
        waitFor("до звука BUFFERING", 2000) { onMain { controller.playbackState } == Player.STATE_BUFFERING }
        waitFor("слово") { now.wordEnd > now.offset }
        waitFor("PLAYING со звуком", 2000) { onMain { controller.isPlaying } }
        val s2 = starts(1)[1]   // абзац 0 - заголовок главы
        waitFor("второе предложение") { now.offset >= s2 && s2 in now.sentence!! }
        onMain { controller.pause() }
        waitFor("пауза") { !now.playing }
        assertEquals("место - начало прерванного предложения", s2, now.offset)
        waitFor("место в списке книг", 5000) { entry().position == s2 && entry().pausedAt > 0 }
        val n = states.size
        Thread.sleep(700)
        assertEquals("после паузы слов нет", n, states.size)
        playTo(s2)
        assertEquals("продолжение с того же предложения", s2, states.drop(n).first { it.wordEnd > it.offset }.offset)
    }

    @Test fun nextPrevSkipSentences() {
        open()
        val a = starts(1); val b = starts(2)
        send(PlayerService.SEEK, a[1])
        waitFor("перешли") { now.offset == a[1] }
        onMain { controller.seekToNext() }; waitFor("+1") { now.offset == a[2] }
        onMain { controller.seekToNext() }; waitFor("+1 через абзац") { now.offset == b[0] }
        onMain { controller.seekToPrevious() }; waitFor("-1") { now.offset == a[2] }
        onMain { controller.seekForward() }; waitFor("+10") { now.offset > starts(3)[0] }
        onMain { controller.seekBack() }; waitFor("-10") { now.offset == a[2] }
        assertFalse("переход при остановленной книге звук не запускает", now.playing)
        assertEquals(a[2], now.sentence!!.first)
        playTo(a[2])
        val n = states.size
        onMain { controller.seekToNext() }
        waitFor("слово после перехода") { now.playing && now.offset > b[0] }
        assertFalse("старое слово не вернулось", states.drop(n).dropWhile { it.offset < b[0] }.any { it.offset < b[0] })
    }

    @Test fun chapterCommandJumps() {
        open()
        assertEquals(0, now.chapter)
        assertEquals(SessionResult.RESULT_SUCCESS, send(PlayerService.CHAPTER, 1))
        waitFor("глава 2") { now.chapter == 1 }
        assertEquals(chapter(1), now.offset)
        waitFor("глава в метаданных", 3000) { onMain { controller.mediaMetadata.albumTitle.toString() } == "Глава 2" }
        send(PlayerService.CHAPTER, 1); Thread.sleep(200)
        assertEquals("дальше глав нет", 1, now.chapter)
        send(PlayerService.CHAPTER, -1)
        waitFor("глава 1") { now.chapter == 0 && now.offset == chapter(0) }
        send(PlayerService.REFRESH); Thread.sleep(500)
        assertFalse("REFRESH без чтения звук не запускает", now.playing)
        assertEquals(Player.STATE_READY, onMain { controller.playbackState })
    }

    @Test fun tempoViaPlaybackParameters() {
        open()
        onMain { controller.setPlaybackSpeed(2f) }
        waitFor("темп") { now.tempo == 2f }
        assertEquals(2f, PlayerPrefs(ctx).tempo)
        assertEquals(2f, onMain { controller.playbackParameters.speed })
    }

    // --- книга ---

    @Test fun metadataNeverEmpty() {
        open()
        val m = onMain { controller.mediaMetadata }
        assertEquals("Туман", m.title.toString()); assertEquals("Петров", m.artist.toString()); assertEquals("Глава 1", m.albumTitle.toString())
        val txt = File(books, "Без автора.txt").apply { writeText("Одна строка текста.") }
        open(FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", txt))
        val t = onMain { controller.mediaMetadata }
        assertEquals("Без автора", t.title.toString())
        assertFalse(t.artist.isNullOrBlank()); assertFalse(t.albumTitle.isNullOrBlank())
    }

    /** Сервис поднят кнопкой после смерти: play без открытой книги продолжает последнюю с ее места. */
    @Test fun playWithoutBookOpensLast() {
        open()
        val b0 = starts(2)[0]
        send(PlayerService.SEEK, b0)
        waitFor("место записано", 5000) { entry().position == b0 }
        shutDown(); states.clear()
        assertNull("книга отпущена", PlayerService.doc)
        connect()
        onMain { controller.play() }
        assertTrue("сразу видно, что играет", onMain { controller.playWhenReady })
        waitFor("читает") { states.any { it.playing && it.wordEnd > it.offset } }
        assertEquals(b0, states.first { it.wordEnd > it.offset }.offset)
    }

    @Test fun otherBookAtSameUriStartsFromBeginning() {
        open(file("a.fb2", "Книга А"))
        val uri = now.uri
        send(PlayerService.SEEK, chapter(1))
        waitFor("место", 5000) { entry().position == chapter(1) }
        val edit = ParaEdit(chapter(1), 0, 1, "х")
        PlayerService.store(ctx).update(uri!!) { it.copy(edits = listOf(edit), slept = 1..5) }
        open(file("a.fb2", "Книга А"))
        assertEquals("тот же файл скачан еще раз: место на месте", chapter(1), now.offset)
        assertEquals(listOf(edit), entry().edits); assertEquals(1..5, entry().slept)
        open(file("a.fb2", "Книга Б"))
        assertEquals(uri, now.uri)
        assertEquals("Книга Б", doc.title)
        assertEquals(0, now.offset)
        assertEquals("правки и проспанное были от другой книги", emptyList<ParaEdit>() to null, entry().run { edits to slept })
        open(Uri.parse(now.uri), from = chapter(1))
        assertEquals("из списка с местом", chapter(1), now.offset)
        assertEquals(1, PlayerService.store(ctx).all().size)

        // uri открытой книги тот же, а файл под ним сменился (так бывает у content-uri с постоянным правом)
        PlayerService.store(ctx).update(uri) { it.copy(edits = listOf(edit), slept = 1..5) }
        file("a.fb2", "Книга В")
        File(books, "a.fb2").copyTo(File(Uri.parse(uri).path!!), overwrite = true)
        PlayerService.open(ctx, Uri.parse(uri), null, false)
        waitFor("другая книга вместо открытой", 10_000) { PlayerService.doc?.title == "Книга В" && now.uri != null }
        assertEquals(0, now.offset)
        assertEquals(emptyList<ParaEdit>() to null, entry().run { edits to slept })
    }

    @Test fun brokenBookReportsError() {
        books.mkdirs()
        val f = File(books, "z.zip").apply { writeBytes("PK\u0003\u0004мусор".toByteArray()) }
        PlayerService.open(ctx, FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", f), null, true)
        waitFor("ошибка у контроллера", 10_000) { onMain { controller.playerError != null } }
        assertFalse(onMain { controller.playWhenReady })
        assertTrue(PlayerService.store(ctx).all().isEmpty())
        open()
        assertNull(onMain { controller.playerError })
    }

    @Test fun removeDeletesCopy() {
        open()
        val copy = File(Uri.parse(now.uri).path!!)
        assertTrue(copy.exists())
        PlayerService.remove(ctx, Uri.parse(now.uri))
        waitFor("копия удалена", 5000) { !copy.exists() && PlayerService.store(ctx).all().isEmpty() }
        waitFor("книга закрыта", 5000) { PlayerService.doc == null && now.uri == null }
    }

    // --- фокус ---

    private fun focus(change: Int) = onMain { PlayerService.focusForTest(change) }

    @Test fun focusDuckPauseResume() {
        open(); playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue("приглушение не пауза", now.playing); assertEquals(0.2f, PlayerService.volumeForTest)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, PlayerService.volumeForTest)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(now.playing)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("после звонка дальше", now.playing)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        onMain { controller.pause() }
        Thread.sleep(200)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("человек сам поставил паузу", now.playing)
        playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(now.playing)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("другой плеер занял насовсем", now.playing)
    }

    @Test fun endOfBookThenPlayFromStart() {
        open(file("end.fb2", "Конец", p("Раз и два.")))
        playTo()
        waitFor("конец книги") { !now.playing }
        assertEquals(Player.STATE_ENDED, onMain { controller.playbackState })
        val n = states.size
        onMain { controller.play() }
        waitFor("снова") { states.size > n && now.wordEnd > now.offset }
        assertEquals("с начала", 0, states.drop(n).first { it.wordEnd > it.offset }.chapter)
        assertTrue(states.drop(n).first { it.wordEnd > it.offset }.offset < starts(1)[0])
    }

    companion object { private const val TAG = "PlayerServiceTest" }
}
