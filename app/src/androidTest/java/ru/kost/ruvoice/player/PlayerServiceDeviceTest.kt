package ru.kost.ruvoice.player

import android.app.Notification
import android.app.NotificationManager
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import android.widget.AutoCompleteTextView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.audio.ChapterSound
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.restorePrefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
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
        Prefs(ctx).apply { voice = "xenia"; rate = 1f; setRule("en_proxy_books", false) }
        PlayerPrefs(ctx).apply { timerMinutes = 1; motion = false; stirThreshold = 0f }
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
            SileroTtsService.otherSpokeAt = 0; PlayerService.testMute = false; PlayerService.testFocus = null; PlayerService.testMode = null; PlayerService.testSignal = null; PlayerService.testForeground = null; PlayerService.testHoldMs = null; PlayerService.storeFileForTest = null; PlayerService.testNow = null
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
    /** [value] null - команда без места, как из шторки. */
    private fun send(cmd: String, value: Int? = 0): Int = ask(cmd, value).get(10, TimeUnit.SECONDS).resultCode
    private fun ask(cmd: String, value: Int? = 0) = onMain {
        controller.sendCustomCommand(SessionCommand(cmd, Bundle.EMPTY), Bundle().apply { value?.let { putInt(PlayerService.ARG, it) } })
    }

    private val svc get() = PlayerService.selfForTest!!
    /** Сервис на переднем плане по мнению системы. Не foregroundServiceType: тот остается и после снятия. */
    @Suppress("DEPRECATION")   // свои сервисы отдает и сейчас
    private val foreground: Boolean get() = ctx.getSystemService(ActivityManager::class.java).getRunningServices(100)
        .any { it.service.className == PlayerService::class.java.name && it.foreground }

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

    /** Эквалайзеру говорят номер звука книги: открыт с чтением, закрыт на паузе; на переходе номер тот же и нового не объявляют. */
    @Test fun effectSessionFollowsReading() {
        val said = CopyOnWriteArrayList<Pair<Boolean, Int>>()
        val hears = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {
            if (i.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) == ctx.packageName) said += (i.action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) to i.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0)
        } }
        ContextCompat.registerReceiver(ctx, hears, IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply { addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION) }, ContextCompat.RECEIVER_EXPORTED)
        try {
            open(); assertTrue("книга молчит", said.isEmpty())
            playTo(); val id = EffectSession.id(ctx); assertTrue(id > 0)
            waitFor("открыт") { said == listOf(true to id) }
            assertEquals(id, svc.loop!!.testTrack()!!.audioSessionId)
            send(PlayerService.CHAPTER, 1); waitFor("новая глава читает") { now.chapter == 1 && now.wordEnd > now.offset }
            assertEquals("после перехода номер тот же", id, svc.loop!!.testTrack()!!.audioSessionId)
            onMain { controller.pause() }; waitFor("закрыт") { said == listOf(true to id, false to id) }
            onMain { controller.play() }; waitFor("снова открыт") { said.size == 3 && said.last() == true to id }
            onMain { controller.stop() }; waitFor("закрыт на остановке") { said.size == 4 && said.last() == false to id }
        } finally { ctx.unregisterReceiver(hears) }
    }

    /** Сколько книга звучала: без пауз, и вторая попытка прибавляется к первой. */
    @Test fun heardTimeAddsUp() {
        fun heard() = BookStore(storeFile).all().single().heardMs
        open(); assertEquals(0, heard())
        fun stop(): Long { onMain { controller.pause() }; waitFor("стоит") { !now.playing }; Thread.sleep(500); return heard() }
        fun part(was: Long): Long { val t = SystemClock.elapsedRealtime(); playTo(); Thread.sleep(2000); val got = stop() - was; assertTrue("$got", got in 1900..SystemClock.elapsedRealtime() - t); return was + got }
        val one = part(0); Thread.sleep(1500); assertEquals("пауза не в счет", one, heard()); part(one); assertTrue(BookStore(storeFile).all().single().startedAt > 0)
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
        playTo()
        onMain { controller.setPlaybackSpeed(1.5f) }
        waitFor("темп на ходу") { now.tempo == 1.5f }
        assertEquals("дошел до чтения", 1.5f, svc.loop!!.tempo)
    }

    /** У каждой книги свой темп: А 1,5, Б 1, снова А - 1,5 сразу, до первого куска; новая берет последний. */
    @Test fun tempoPerBook() {
        val a = file("a.fb2"); val b = file("b.fb2", "Мост"); val c = file("c.fb2", "Сад")
        fun tempo(v: Float) { onMain { controller.setPlaybackSpeed(v) }; waitFor("темп $v") { now.tempo == v } }
        fun saved(title: String) = PlayerService.store(ctx).all().first { it.title == title }.tempo
        fun opened(title: String, uri: Uri) { PlayerService.open(ctx, uri, null, false); waitFor(title) { now.uri != null && PlayerService.doc?.title == title } }
        open(a); val guess = now.charsPerMin
        assertEquals("еще не слушали", 0f, saved("Туман"))
        tempo(1.5f); waitFor("записан") { saved("Туман") == 1.5f }
        opened("Мост", b); assertEquals("новая берет последний", 1.5f, now.tempo)
        tempo(1f); waitFor("записан") { saved("Мост") == 1f }
        assertEquals("чужую запись не трогает", 1.5f, saved("Туман"))
        opened("Туман", a)
        assertEquals(1.5f, now.tempo); assertEquals(1.5f, svc.loop!!.tempo)
        assertEquals((guess * 1.5f).toInt(), now.charsPerMin)
        opened("Сад", c); assertEquals(1.5f, now.tempo)
        playTo(); waitFor("темп новой записан с первым play") { saved("Сад") == 1.5f }
        // темп выбрали, пока книга открывается: кнопкой плеера и с экрана настроек
        for ((v, set) in listOf<Pair<Float, () -> Unit>>(2f to { controller.setPlaybackSpeed(2f) }, 0.8f to { PlayerService.tempo(ctx, 0.8f) })) {
            val slow = CountDownLatch(1)
            try {
                PlayerService.ioForTest { slow.await(20, TimeUnit.SECONDS) }
                PlayerService.open(ctx, a, null, false)
                waitFor("открывается") { onMain { PlayerService.doc == null && svc.bookUri == a } }
                onMain(set); waitFor("темп $v") { onMain { svc.prefs.tempo } == v }
            } finally { slow.countDown() }
            waitFor("открыта") { now.uri != null && PlayerService.doc?.title == "Туман" }
            assertEquals(v, now.tempo); assertEquals(v, svc.loop!!.tempo)
            waitFor("записан") { saved("Туман") == v }
            opened("Мост", b); assertEquals("к другой книге не перешел", 1f, now.tempo)
        }
    }

    /** Темп общий: другая книга открывается на нем, а ее свой цел и вернется, когда общий выключат. */
    @Test fun sharedTempo() {
        val a = file("a.fb2"); val b = file("b.fb2", "Мост")
        fun tempo(v: Float) { onMain { controller.setPlaybackSpeed(v) }; waitFor("темп $v") { now.tempo == v } }
        fun saved(title: String) = PlayerService.store(ctx).all().first { it.title == title }.tempo
        fun opened(title: String, uri: Uri) { PlayerService.open(ctx, uri, null, false); waitFor(title) { now.uri != null && PlayerService.doc?.title == title } }
        open(a); tempo(1.5f); waitFor("записан") { saved("Туман") == 1.5f }
        opened("Мост", b); tempo(1f); waitFor("записан") { saved("Мост") == 1f }
        PlayerPrefs(ctx).tempoShared = true
        tempo(1.25f); opened("Туман", a); assertEquals(1.25f, now.tempo); assertEquals(1.25f, svc.loop!!.tempo)
        playTo(); waitFor("записана") { entry().playing }
        assertEquals("свой темп затерт", 1.5f, saved("Туман")); assertEquals(1f, saved("Мост"))
        onMain { controller.pause() }
        PlayerPrefs(ctx).tempoShared = false
        opened("Мост", b); assertEquals(1f, now.tempo); opened("Туман", a); assertEquals(1.5f, now.tempo)
        // выключили при открытой книге: свой темп возвращается сразу, и запись, которая еще ждет очереди, его не затирает
        PlayerPrefs(ctx).tempoShared = true; PlayerService.prefsChanged(); tempo(1.25f)
        val slow = CountDownLatch(1)
        try {
            PlayerService.ioForTest { slow.await(20, TimeUnit.SECONDS) }
            playTo(); onMain { controller.pause() }
            PlayerPrefs(ctx).tempoShared = false; playTo()
            assertEquals(1.5f, now.tempo); assertEquals(1.5f, svc.loop!!.tempo)
        } finally { slow.countDown() }
        onMain { controller.pause() }; waitFor("записано") { !entry().playing }
        assertEquals(1.5f, saved("Туман"))
        PlayerPrefs(ctx).tempoShared = true; PlayerService.prefsChanged(); tempo(1.25f)
        PlayerPrefs(ctx).tempoShared = false; PlayerService.prefsChanged(); waitFor("из настроек") { now.tempo == 1.5f }
    }

    /** Файл мест при открытой книге: ничего нового - читает дальше; место с другого телефона позже - закрыта, и открывается с него. */
    @Test fun mergeWithOpenBook() {
        val a = file("a.fb2"); open(a); playTo()
        waitFor("записана") { entry().playing }
        fun merge(e: BookEntry): Int {
            var n = -1
            PlayerService.merge(ctx, BooksFile.parse(BooksFile.build(listOf(e), mapOf("tempo" to 2f), emptyMap<String, Any>())), true) { n = it.getOrThrow() }
            waitFor("слито") { n >= 0 }
            return n
        }
        assertEquals(0, merge(entry().copy(openedAt = 1, position = 0)))
        assertTrue("читает дальше", now.playing); assertEquals("темп открытой книги", 1f, PlayerPrefs(ctx).tempo)
        // список книг не записывается: чтение и настройки прежние
        var failed = false; val other = entry().copy(content = "нет такой")
        PlayerService.storeFileForTest = File(File(ctx.cacheDir, "test-not-dir").apply { writeText("") }, "books.json")
        try {
            PlayerService.merge(ctx, BooksFile.parse(BooksFile.build(listOf(other),mapOf("skipLong" to 7), emptyMap<String, Any>())), true) { failed = it.isFailure }
            waitFor("ошибка") { failed }
        } finally { PlayerService.storeFileForTest = storeFile; File(ctx.cacheDir, "test-not-dir").delete() }
        assertNotEquals(7, PlayerPrefs(ctx).skipLong)
        // читали здесь последними - место здешнее; встал, а там читали позже - место оттуда, здешнее в недавних
        assertEquals(0, merge(entry().copy(position = 0)))
        onMain { controller.pause() }; waitFor("пауза записана") { !entry().playing }
        val to = starts(3)[0]; val left = entry().position
        assertEquals(1, merge(entry().copy(readAt = entry().readAt + 1, position = to, tempo = 1.5f)))
        assertTrue(left == 0 || left == to || entry().places.any { it.offset == left })
        assertNull("закрыта", now.uri); assertFalse(now.playing)
        assertEquals("место не затерто", to, entry().position); assertFalse(entry().playing)
        assertEquals("книги нет: темп для новых из файла", 2f, PlayerPrefs(ctx).tempo)
        open(a)
        assertEquals(to, now.offset); assertEquals(1.5f, now.tempo)
    }

    // --- книга ---

    @Test fun metadataNeverEmpty() {
        open()
        val m = onMain { controller.mediaMetadata }
        assertEquals("Туман", m.title.toString()); assertEquals("0 % · Петров · Глава 1", plain(m.artist)); assertEquals("Глава 1", m.albumTitle.toString())
        val txt = File(books, "Без автора.txt").apply { writeText("Одна строка текста.") }
        open(FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", txt))
        val t = onMain { controller.mediaMetadata }
        assertEquals("Без автора", t.title.toString())
        assertFalse(t.artist.isNullOrBlank()); assertFalse(t.albumTitle.isNullOrBlank())
    }

    private fun plain(s: CharSequence?) = s.toString().replace("%", " %").replace(Regex("\\s+"), " ")
    /** Вторая строка шторки. */
    private val line get() = plain(onMain { controller.mediaMetadata.artist })
    /** Сессия глазами системы: по ней рисуют шторка и экран блокировки. */
    private fun platform() = onMain { android.media.session.MediaController(ctx, svc.onGetSession(MediaSession.ControllerInfo.createTestOnlyControllerInfo(ctx.packageName, 1, 1, 1, 0, true, Bundle.EMPTY, false)).platformToken) }

    /** Полоса шторки: доля равна проценту, на паузе стоит, при чтении идет сама; двинуть ее нельзя. */
    @Test fun shadeBarShowsPlace() {
        open()
        val p = platform()
        fun duration() = p.metadata!!.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION)
        fun share() = p.playbackState!!.position.toDouble() / duration()
        waitFor("длительность", 3000) { p.metadata != null && duration() > 0 }
        send(PlayerService.CHAPTER, 1)
        waitFor("доля места", 3000) { kotlin.math.abs(share() - chapter(1).toDouble() / doc.length) < 0.005 }
        assertEquals(onMain { controller.duration }, duration())
        val long = duration(); onMain { controller.setPlaybackSpeed(2f) }
        waitFor("на темпе 2 вдвое короче", 3000) { kotlin.math.abs(duration() - long / 2) < long / 100 && kotlin.math.abs(share() - chapter(1).toDouble() / doc.length) < 0.005 }
        val seek = android.media.session.PlaybackState.ACTION_SEEK_TO
        assertEquals("ползунок двигается", 0L, p.playbackState!!.actions and seek)
        assertFalse(onMain { controller.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) })
        send(PlayerService.CHAPTER, -1)
        playTo()
        waitFor("идет", 3000) { p.playbackState!!.state == android.media.session.PlaybackState.STATE_PLAYING && p.playbackState!!.playbackSpeed == 1f }
        val was = onMain { controller.currentPosition }; Thread.sleep(2000)
        assertTrue("контроллер не дорисовывает", onMain { controller.currentPosition } - was in 1500..2600)
        onMain { controller.pause() }
        waitFor("пауза") { !now.playing }
        waitFor("точно на месте", 3000) { kotlin.math.abs(share() - now.offset.toDouble() / doc.length) < 0.005 && p.playbackState!!.playbackSpeed == 0f }
        val at = onMain { controller.currentPosition }; Thread.sleep(1200); assertEquals("на паузе пошла", at, onMain { controller.currentPosition })
    }

    /** Полоса - глава: с ее начала и до следующей, у последней до конца книги. Вернули всю книгу - как было. */
    @Test fun shadeBarShowsChapter() {
        open(); val p = platform()
        fun duration() = p.metadata!!.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION)
        fun at() = p.playbackState!!.position.toDouble() / duration()
        waitFor("длительность", 3000) { p.metadata != null && duration() > 0 }
        val book = duration()
        fun part(c: Int) = ((if (c == 0) chapter(1) else doc.length) - chapter(c)).toDouble() / doc.length
        PlayerPrefs(ctx).barChapter = true; PlayerService.prefsChanged()
        waitFor("первая глава", 3000) { kotlin.math.abs(duration() / book.toDouble() - part(0)) < 0.01 && at() < 0.005 }
        val s = starts(4)[0]; send(PlayerService.SEEK, s)
        waitFor("место во второй", 3000) { kotlin.math.abs(duration() / book.toDouble() - part(1)) < 0.01 && kotlin.math.abs(at() - (s - chapter(1)).toDouble() / (doc.length - chapter(1))) < 0.01 }
        assertFalse("не перетаскивается", onMain { controller.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) })
        PlayerPrefs(ctx).barChapter = false; PlayerService.prefsChanged()
        waitFor("снова книга", 3000) { duration() == book && kotlin.math.abs(at() - s.toDouble() / doc.length) < 0.005 }
    }

    /** Звук между главами выбрали, сменили и убрали на ходу: цикл чтения узнает сам, книга не начинается заново; новая книга его тоже берет. */
    @Test fun chapterSoundOnTheGo() {
        val dir = java.io.File(ctx.cacheDir, "test-sounds"); ChapterSound.testDir = dir
        fun put(sec: Int) { PlayerPrefs(ctx).chapterSound = ChapterSound.publish(dir, "гонг.wav", ChapterSound.fit(FloatArray(8000 * sec) { kotlin.math.sin(it * 0.3f) }, 8000)); PlayerService.prefsChanged() }
        fun size() = svc.loop!!.chimes.sumOf { it.size }
        try {
            open(); onMain { controller.play() }; waitFor("читает") { now.playing }; val l = svc.loop; val g = l!!.generation; assertEquals(0, size())
            put(1); waitFor("взят") { size() > 0 }; val one = size(); put(2); waitFor("сменен") { size() > one * 3 / 2 }; val two = size()
            PlayerPrefs(ctx).chapterSound = ChapterSound.ALL; PlayerService.prefsChanged(); waitFor("все") { size() == one + two }
            assertTrue("тот же цикл", svc.loop === l && l.generation == g && now.playing)
            PlayerPrefs(ctx).chapterSound = ""; PlayerService.prefsChanged(); waitFor("убран") { size() == 0 }
            put(1); waitFor("снова") { size() > 0 }; open(file("another.fb2", "Другая")); waitFor("у новой книги") { svc.loop !== l && size() > 0 }
        } finally { ChapterSound.testDir = null; dir.deleteRecursively() }
    }

    /** Вторая строка: сколько до сна, процент, автор, глава. "+10" видно сразу, на паузе срок стоит. */
    @Test fun shadeLineTellsTimerAndPercent() {
        fun sleep(m: Int) = ctx.getString(R.string.player_sleep, m)
        timed(24)
        waitFor("срок", 2000) { line.startsWith(sleep(24) + " · ") }
        assertTrue(line, line.matches(Regex(Regex.escape(sleep(24)) + " · \\d+ % · Петров · Глава 1")))
        send(PlayerService.TIMER_MORE, 10); assertTrue(line, line.startsWith(sleep(34) + " ·"))
        shift += 61_000; tick()
        assertTrue("минута прошла: $line", line.startsWith(sleep(33) + " ·"))
        onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        val paused = line; val left = now.timerLeftMs
        shift += 600_000; Thread.sleep(200); assertEquals(paused, line); assertEquals(left, now.timerLeftMs)
        send(PlayerService.TIMER_MORE, 10)
        waitFor("+10 на паузе: $line", 2000) { line.startsWith(ctx.getString(R.string.player_sleep, ru.kost.ruvoice.reader.ReaderRules.minutes(now.timerLeftMs))) && now.timerLeftMs >= left + 600_000 }
        send(PlayerService.TIMER, -1); assertTrue(line, line.startsWith(ctx.getString(R.string.player_sleep_chapter) + " · "))
        send(PlayerService.TIMER, 0); assertTrue(line, line.matches(Regex("\\d+ % · Петров · Глава 1")))
        send(PlayerService.CHAPTER, 1)
        waitFor("глава и процент сразу", 2000) { line == "${100 * chapter(1) / doc.length} % · Петров · Глава 2" }
        assertEquals("название не тронуто", "Туман", onMain { controller.mediaMetadata.title.toString() })
    }

    /** Без команд человека метаданные в систему уходят не чаще раза в минуту, место - только когда разошлось. */
    @Test fun shadeIsNotUpdatedEveryWord() {
        open(file("long.fb2", "Туман", (1..12).joinToString("") { ch1 }))
        send(PlayerService.TIMER, 30)
        playTo()
        val p = platform(); var data = 0; var state = 0
        val cb = object : android.media.session.MediaController.Callback() {
            override fun onMetadataChanged(m: android.media.MediaMetadata?) { data++ }
            override fun onPlaybackStateChanged(s: android.media.session.PlaybackState?) { state++ }
        }
        Thread.sleep(1500)
        onMain { p.registerCallback(cb) }
        val n = states.size; Thread.sleep(35_000)
        onMain { p.unregisterCallback(cb) }
        android.util.Log.i("RuVoiceTest", "шторка за 35 с: слов ${states.size - n}, метаданных $data, состояний $state")
        assertTrue("читало", states.size - n > 20)
        assertTrue("метаданных $data", data <= 2); assertTrue("состояний $state", state <= 4)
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
        open(file("b.fb2", "Другая"))   // проспанное открытой книги пишет сам сервис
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
        assertEquals("А ждет своего файла", listOf("Книга Б", "Другая", "Книга А"), PlayerService.store(ctx).all().map { it.title })

        // uri открытой книги тот же, а файл под ним сменился (так бывает у content-uri с постоянным правом)
        PlayerService.store(ctx).update(uri) { it.copy(edits = listOf(edit)) }
        file("a.fb2", "Книга В")
        File(books, "a.fb2").copyTo(File(Uri.parse(uri).path!!), overwrite = true)
        PlayerService.open(ctx, Uri.parse(uri), null, false)
        waitFor("другая книга вместо открытой", 10_000) { PlayerService.doc?.title == "Книга В" && now.uri != null }
        assertEquals(0, now.offset)
        assertEquals(emptyList<ParaEdit>() to null, entry().run { edits to slept })
        assertFalse(onMain { PlayerService.tellUpdated() })

        open(file("a.fb2", "Книга А"))
        assertEquals("прежний файл вернули, и все вернулось", chapter(1), now.offset); assertEquals(listOf(edit), entry().edits)
    }

    /** Файл открытой книги заменили новой версией, с главой в начале: место, закладка и темп остались, сказано один раз. */
    @Test fun updatedFileKeepsPlace() {
        open(file("a.fb2")); val uri = now.uri!!; val s = starts(3)[1]
        onMain { controller.setPlaybackSpeed(1.5f) }
        send(PlayerService.SEEK, s); send(PlayerService.MARK, null); playTo(s)   // начало чтения - опора места
        onMain { controller.pause() }
        waitFor("записано", 5000) { entry().run { !playing && sessionStart != null && bookmarks.size == 1 } }
        val was = entry()
        file("a.fb2", chapters = arrayOf(p("Предисловие к новому изданию.", "Автор благодарит читателей за письма."), ch1, ch2))
        File(books, "a.fb2").copyTo(File(Uri.parse(uri).path!!), overwrite = true)
        PlayerService.open(ctx, Uri.parse(uri), null, false)
        waitFor("новая версия", 10_000) { now.uri != null && PlayerService.doc?.toc?.size == 3 }
        val moved = doc.length - was.length
        assertEquals(was.position + moved, now.offset); assertEquals(1.5f, now.tempo)
        assertEquals(was.bookmarks.map { it.offset + moved }, entry().bookmarks.map { it.offset }); assertEquals(1, PlayerService.store(ctx).all().size)
        assertEquals("один раз", listOf(true, false), List(2) { onMain { PlayerService.tellUpdated() } })
    }

    /** Файл заменили посреди чтения: новая версия читается дальше сама. */
    @Test fun updatedFileReadsOn() {
        open(file("a.fb2")); val uri = now.uri!!
        playTo()
        file("a.fb2", chapters = arrayOf(p("Предисловие к новому изданию.", "Автор благодарит читателей за письма."), ch1, ch2))
        File(books, "a.fb2").copyTo(File(Uri.parse(uri).path!!), overwrite = true)
        PlayerService.open(ctx, Uri.parse(uri), null, false)
        waitFor("новая версия", 10_000) { now.uri != null && PlayerService.doc?.toc?.size == 3 }
        waitFor("читает дальше", 10_000) { now.playing }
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

    /** Книгу открыли с чтением, а фокус не дали: ничего не ждет, следующий play работает. */
    @Test fun focusDeniedOnOpen() {
        PlayerService.testFocus = { false }
        open(play = true)
        waitFor("открыта", 5000) { onMain { controller.playbackState } == Player.STATE_READY }
        assertFalse(now.playing); assertFalse("играть не собирается", onMain { controller.playWhenReady })
        assertEquals("видно, почему тихо", Trouble.FOCUS, now.trouble)
        PlayerService.testFocus = null
        playTo()
        assertNull("зазвучало", now.trouble)
    }

    // --- возврат, повтор, закладки ---

    /** Серия прыжков помнит место, откуда начали; BACK туда возвращает и паузу не трогает; скачок позже 10 с - новая серия. */
    @Test fun backReturnsToJumpStart() {
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        open()
        assertNull(now.back)
        playTo(starts(1)[1])
        val from = now.sentence!!.first
        send(PlayerService.CHAPTER, 1)
        assertEquals(BackPoint(from, true), now.back)
        send(PlayerService.SEEK, starts(3)[0])
        assertEquals("серия помнит начало", from, now.back!!.offset)
        waitFor("место до прыжка", 5000) { entry().places.map { it.offset } == listOf(from) }
        assertTrue("первые слова", entry().places[0].words.isNotBlank())
        onMain { controller.pause() }
        send(PlayerService.BACK)
        assertEquals(from, now.offset); assertFalse("пауза осталась", now.playing); assertNull("точка использована", now.back)
        val far = starts(3)[0]; assertEquals("вперед есть куда", far, now.ahead!!.offset); send(PlayerService.AHEAD); assertEquals(far, now.offset); assertNull(now.ahead); assertEquals("и снова назад", from, now.back!!.offset); send(PlayerService.BACK)
        send(PlayerService.SEEK, chapter(1)); assertNull("новый прыжок", now.ahead); shift += 11_000
        send(PlayerService.SEEK, starts(2)[0])
        assertEquals("новая серия", chapter(1), now.back!!.offset)
        assertEquals("в недавних не чаще раза в минуту", 1, entry().places.size)
        onMain { controller.seekToNext() }
        assertEquals("предложения - не прыжок", chapter(1), now.back!!.offset)
        playTo(); send(PlayerService.BACK)
        assertTrue("чтение осталось", now.playing); assertEquals(chapter(1), now.offset)
    }

    /** Серия больших шагов оставляет в недавних местах одно - откуда началась, и сразу после прыжка тоже; кнопки возврата от нее нет. */
    @Test fun longStepsKeepWhereTheyBegan() {
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        PlayerPrefs(ctx).skipLong = 2
        open()
        fun places() = entry().places.map { it.offset }
        val a = starts(1); val b = starts(2)
        send(PlayerService.SEEK, a[1]); send(PlayerService.SEEK, a[2]); val before = now.back
        repeat(2) { onMain { controller.seekForward() }; shift += 5_000 }
        waitFor("одно место", 5000) { places().lastOrNull() == a[2] }
        waitFor("второй шаг", 5000) { now.offset == starts(3)[0] }; assertEquals("точка возврата прежняя", before, now.back)
        shift += 11_000
        onMain { controller.seekBack() }
        waitFor("новая серия, хоть и в ту же минуту", 5000) { places().takeLast(2) == listOf(a[2], starts(3)[0]) }
        waitFor("назад", 5000) { now.offset == b[1] }
        shift += 11_000; onMain { controller.seekToNext() }
        waitFor("шаг записан", 5000) { entry().position == b[2] }
        assertEquals("короткий шаг не в счет", starts(3)[0], places().last())
    }

    /** Прыжок и возврат на ходу, без единой паузы: чтение не прерывается и идет с прежнего предложения. */
    @Test fun backWhilePlaying() {
        open(); playTo(starts(1)[1])
        val from = now.sentence!!.first
        send(PlayerService.SEEK, chapter(1))
        waitFor("вторая глава") { now.offset >= chapter(1) && now.wordEnd > now.offset }
        val n = states.size
        send(PlayerService.BACK)
        waitFor("звучит") { states.drop(n).any { it.wordEnd > it.offset } }
        assertEquals(from, states.drop(n).first { it.wordEnd > it.offset }.offset)
        assertTrue("без паузы", states.drop(n).all { it.playing }); assertNull(now.back)
    }

    @Test fun repeatStartsSentenceAgain() {
        open()
        val s = starts(2)[1]
        send(PlayerService.REPEAT, s)
        waitFor("на паузе запускает чтение") { now.playing && now.wordEnd > now.offset }
        waitFor("второе слово") { now.offset > s }
        val n = states.size
        send(PlayerService.REPEAT, s)
        waitFor("с начала") { states.drop(n).any { it.wordEnd > it.offset } }
        assertEquals(s, states.drop(n).first { it.wordEnd > it.offset }.offset)
        assertNull("повтор не прыжок", now.back)
        onMain { controller.pause() }
        assertEquals(SessionResult.RESULT_SUCCESS, onMain { controller.sendCustomCommand(SessionCommand(PlayerService.REPEAT, Bundle.EMPTY), Bundle.EMPTY) }.get(10, TimeUnit.SECONDS).resultCode)
        waitFor("без места - звучащее") { now.playing && now.wordEnd > now.offset }
        assertEquals(s, now.sentence!!.first)
    }

    private fun buttons() = onMain { controller.mediaButtonPreferences.map { it.sessionCommand!!.customAction } }

    @Test fun markAddsBookmarkOnce() {
        open()
        assertEquals("закладка на месте и без таймера", listOf(PlayerService.MARK, PlayerService.TIMER_ON), buttons())
        send(PlayerService.TIMER, 10)
        waitFor("+10 второй", 2000) { buttons() == listOf(PlayerService.MARK, PlayerService.TIMER_MORE) }
        val s = starts(2)[1]
        send(PlayerService.SEEK, s)
        repeat(2) { send(PlayerService.MARK, null) }
        send(PlayerService.SEEK, chapter(1)); send(PlayerService.MARK, null)
        waitFor("закладки", 5000) { entry().bookmarks.map { it.offset } == listOf(s, chapter(1)) }
        assertEquals("Сосед прошел мимо с ведром. Часы на стене пробили девять.", entry().bookmarks[0].words)
        assertTrue(entry().bookmarks[0].at > 0)
        send(PlayerService.TIMER, 0); send(PlayerService.TIMER_MORE, 10)
        assertEquals("поздняя +10 таймер не заводит", 0L, now.timerLeftMs)
        open()
        assertEquals("закладки пережили открытие", 2, entry().bookmarks.size)
    }

    /** Уведомление с текстом: без настройки и до чтения его нет, идет за предложением, "Повторить" возвращает к его началу, на паузе
     * стоит, без экрана не меняется, выключили или закрыли плеер - ушло. */
    @Test fun saidNoteFollowsReading() {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java); org.junit.Assume.assumeTrue(nm.areNotificationsEnabled())
        fun note() = nm.activeNotifications.firstOrNull { it.id == PlayerService.SAID_ID }?.notification
        fun text() = note()?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
        fun said() = now.sentence!!.let { s -> doc.chapters.flatMap { it.paras }.last { it.start <= s.first }.run { text.substring(s.first - start, minOf(s.last + 1 - start, text.length)).trim() } }
        val p = PlayerPrefs(ctx)
        open(); playTo(); assertNull("выключено", note())
        onMain { controller.pause() }; p.sayNote = true; onMain { PlayerService.prefsChanged() }; assertNull("на паузе не заводится", note())
        onMain { controller.play() }; waitFor("появилось", 5000) { text() == said() }
        onMain { controller.pause() }; waitFor("на паузе смахивается", 3000) { note()!!.flags and android.app.Notification.FLAG_ONGOING_EVENT == 0 }
        val first = text(); onMain { controller.seekToNext() }; waitFor("следующее", 3000) { text() != first && text() == said() }
        val at = now.sentence!!.first
        note()!!.actions.single().actionIntent.send(); waitFor("повтор читает", 5000) { now.playing && now.sentence!!.first == at }
        onMain { p.sayNote = false; PlayerService.prefsChanged() }; waitFor("выключили", 3000) { note() == null }
        onMain { p.sayNote = true; PlayerService.prefsChanged() }; waitFor("включили на ходу", 3000) { note() != null }
        onMain { controller.stop() }; waitFor("остановили", 3000) { note() == null }
    }

    /** Кнопки шторки по выбору: меняются сразу и делают свое, одинаковые - одна, "ничего" - ни одной; вторая строка тоже по выбору. */
    @Test fun shadeAsChosen() {
        open(); val p = PlayerPrefs(ctx)
        fun set(a: HeadsetAct, b: HeadsetAct) { p.shadeFirst = a; p.shadeSecond = b; onMain { PlayerService.prefsChanged() } }
        fun doing(a: HeadsetAct) = PlayerService.DO + a.name
        set(HeadsetAct.NEXT_CHAPTER, HeadsetAct.TEMPO)
        waitFor("кнопки сменились", 2000) { buttons() == listOf(doing(HeadsetAct.NEXT_CHAPTER), doing(HeadsetAct.TEMPO)) }
        send(doing(HeadsetAct.NEXT_CHAPTER), null); assertEquals(chapter(1), now.offset)
        fun name() = onMain { controller.mediaButtonPreferences.last().displayName.toString() }
        send(doing(HeadsetAct.TEMPO), null); assertEquals(1.25f, now.tempo); waitFor("на кнопке следующий", 2000) { name().contains("5") && !name().contains("25") }
        repeat(3) { send(doing(HeadsetAct.TEMPO), null) }; assertEquals(2f, now.tempo); send(doing(HeadsetAct.TEMPO), null); assertEquals("по кругу", 0.75f, now.tempo)
        set(HeadsetAct.LONG_BACK, HeadsetAct.LONG_BACK); waitFor("одна", 2000) { buttons() == listOf(doing(HeadsetAct.LONG_BACK)) }
        send(doing(HeadsetAct.LONG_BACK), null); assertTrue(now.offset < chapter(1))
        set(HeadsetAct.NOTHING, HeadsetAct.NOTHING); waitFor("ни одной", 2000) { buttons().isEmpty() }
        assertNotEquals("чего в списке нет", SessionResult.RESULT_SUCCESS, onMain { controller.sendCustomCommand(SessionCommand(PlayerService.DO + "PAUSE", Bundle.EMPTY), Bundle.EMPTY) }.get(10, TimeUnit.SECONDS).resultCode)
        send(PlayerService.TIMER, 0); send(PlayerService.SEEK, 0)
        p.shadeLine = setOf(ShadePart.CHAPTER, ShadePart.PERCENT); onMain { PlayerService.prefsChanged() }; waitFor("процент и глава: $line", 2000) { line == "0 % · Глава 1" }
        p.shadeLine = setOf(ShadePart.LEFT); onMain { PlayerService.prefsChanged() }; waitFor("остаток: $line", 2000) { plain(ctx.getString(R.string.reader_left_book, "")).trim() in line }
        p.shadeLine = setOf(ShadePart.SAY); onMain { PlayerService.prefsChanged() }; waitFor("предложение: $line", 2000) { line.isNotEmpty() }
        val first = line; assertTrue(first, now.sentence!!.let { it.last + 1 - it.first } in first.length..first.length + 1)
        onMain { controller.seekToNext() }; waitFor("следующее: $line", 2000) { line != first && line.isNotEmpty() }
        p.shadeLine = emptySet(); onMain { PlayerService.prefsChanged() }; waitFor("пусто: $line", 2000) { line.isEmpty() }
        assertEquals("название на месте", "Туман", onMain { controller.mediaMetadata.title.toString() })
    }

    /** Кнопки наушников делают выбранное; закладка с сигналом, место не двигается. Шторку, свое уведомление и чужие программы выбор не касается.
     * Единственная кнопка: одно нажатие - пауза, два - "вперед", три - "назад". */
    @Test fun headsetButtonsAsChosen() {
        val said = CopyOnWriteArrayList<Boolean>(); PlayerService.testSignal = { said += it }
        open(); val s = starts(2)[1]; send(PlayerService.SEEK, s)
        fun press(pkg: String = "com.android.bluetooth", version: Int = MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, code: Int = KeyEvent.KEYCODE_MEDIA_PREVIOUS, uid: Int = 1002, repeat: Int = 0) = onMain {
            PlayerService.buttonForTest(MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, 1, uid, version, 0, true, Bundle.EMPTY, false),
                Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(1, 1, KeyEvent.ACTION_DOWN, code, repeat)))
        }
        fun taps(n: Int) = repeat(n) { assertTrue(press(code = KeyEvent.KEYCODE_HEADSETHOOK)) }
        assertTrue(press()); assertEquals("по умолчанию шаг назад", starts(2)[0], now.offset)
        assertTrue(press(code = KeyEvent.KEYCODE_MEDIA_NEXT)); assertEquals("и вперед", s, now.offset)
        val p = PlayerPrefs(ctx); p.headset += HeadsetKey.PREVIOUS to HeadsetAct.MARK
        assertFalse("своя кнопка в уведомлении", press(ctx.packageName)); assertFalse("шторка", press("com.android.systemui", 1005001300)); assertFalse("часы", press("com.example.watch", uid = 10_123))
        assertTrue(press()); assertTrue("удержание", press(repeat = 2))
        waitFor("сигнал", 5000) { said.isNotEmpty() }
        assertEquals(listOf(true), said.toList()); assertEquals(listOf(s), entry().bookmarks.map { it.offset }); assertEquals("место прежнее", s, now.offset)
        val old = entry().bookmarks.single().at
        p.headsetMarkSound = false; taps(3); waitFor("три нажатия", 5000) { entry().bookmarks.single().at > old }
        Thread.sleep(700); assertFalse("третье не пауза", now.playing); assertEquals("без звука", 1, said.size)
        p.headset += HeadsetKey.NEXT to HeadsetAct.NEXT_CHAPTER; taps(2)
        waitFor("два нажатия", 2000) { now.offset == chapter(1) }; assertFalse(now.playing)
        taps(1); waitFor("одно: читает", 5000) { now.playing }; taps(1); waitFor("одно: пауза", 5000) { !now.playing }
        // провод отдает нажатие, когда кнопку отпустили: второе, если ее придержать, приходит через 340-480 мс
        playTo(); p.headset += HeadsetKey.NEXT to HeadsetAct.MARK; val before = entry().bookmarks.size
        taps(1); Thread.sleep(420); taps(1); waitFor("два с задержкой", 3000) { entry().bookmarks.size == before + 1 }
        Thread.sleep(700); assertTrue("не пауза", now.playing); onMain { controller.pause() }
        p.headset += HeadsetKey.STOP to HeadsetAct.TIMER; assertTrue(press(code = KeyEvent.KEYCODE_MEDIA_STOP)); assertTrue(now.timerLeftMs > 0)
        p.headset += HeadsetKey.STOP to HeadsetAct.NOTHING; val at = now; assertTrue(press(code = KeyEvent.KEYCODE_MEDIA_STOP)); assertEquals(at.offset, now.offset)
    }

    /** Закладка из шторки - раньше звучащего, а своя, с экрана, - где указали; раньше начала книги некуда. */
    @Test fun markGoesBack() {
        PlayerPrefs(ctx).markBack = 2
        open(); send(PlayerService.SEEK, starts(2)[2]); send(PlayerService.MARK, null)
        send(PlayerService.MARK, starts(3)[1])
        send(PlayerService.SEEK, 0); send(PlayerService.MARK, null)
        waitFor("закладки", 5000) { entry().bookmarks.map { it.offset }.sorted() == listOf(0, starts(2)[0], starts(3)[1]) }
        assertEquals("место прежнее", 0, now.offset)
    }

    /** Нажали паузу единственной кнопкой и тут же выдернули наушники: отложенное нажатие книгу из динамика не пустит. "Стоп" и чужой
     * звук - так же. Двойное нажатие считается целиком и тогда, когда второе пришло в срок защиты после подключения. */
    @Test fun waitingTapDroppedOnPause() {
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        fun press(code: Int) = onMain { PlayerService.buttonForTest(
            MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.android.bluetooth", 1, 1002, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false),
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, code))) }
        open()
        for (stop in listOf<() -> Unit>({ onMain { PlayerService.noisyForTest(ctx) } }, { press(KeyEvent.KEYCODE_MEDIA_STOP) },
            { focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); focus(AudioManager.AUDIOFOCUS_GAIN) })) {
            playTo(); press(KeyEvent.KEYCODE_HEADSETHOOK); stop()
            Thread.sleep(700); assertFalse("заиграла сама", now.playing)
        }
        val uri = now.uri!!; shutDown()
        PlayerService.store(ctx).update(uri) { it.copy(position = 0, pausedAt = System.currentTimeMillis() - 31 * 60_000L) }
        open(); PlayerPrefs(ctx).run { secondPress = true; headset += HeadsetKey.NEXT to HeadsetAct.NEXT_CHAPTER }
        onMain { PlayerService.devicesForTest(true) }
        assertTrue("машина", press(KeyEvent.KEYCODE_HEADSETHOOK)); Thread.sleep(700); assertFalse(now.playing)
        shift += 2000; press(KeyEvent.KEYCODE_HEADSETHOOK); press(KeyEvent.KEYCODE_HEADSETHOOK)
        waitFor("два нажатия", 2000) { now.offset == chapter(1) }; assertFalse("а не одно", now.playing)
    }

    /** Диск занят: ответа нет, пока закладка не записана, а стоит она там, где были в миг нажатия. */
    @Test fun markWaitsForDisk() {
        open(); val s = starts(2)[1]; send(PlayerService.SEEK, s)
        val busy = CountDownLatch(1); PlayerService.ioForTest { busy.await(30, TimeUnit.SECONDS) }
        val mark = try {
            ask(PlayerService.MARK, null).also { send(PlayerService.SEEK, chapter(1)); Thread.sleep(300); assertFalse("ответ раньше записи", it.isDone) }
        } finally { busy.countDown() }
        assertEquals(0 to s, mark.get(10, TimeUnit.SECONDS).run { resultCode to extras.getInt(PlayerService.ARG) })
        assertEquals(listOf(s), entry().bookmarks.map { it.offset })
    }

    /** Список не записывается с самого открытия: закладке отказ с ее местом, о месте в книге сказано один раз. Диск ожил: повтор ставит
     * туда же и заводит запись, а новый сбой - снова новость. */
    @Test fun markRefusedThenRepeated() {
        books.mkdirs(); val wall = File(File(books, "wall").apply { writeText("") }, "books.json")
        PlayerService.storeFileForTest = wall
        open(); val s = starts(2)[1]; send(PlayerService.SEEK, s)
        val no = ask(PlayerService.MARK, null).get(10, TimeUnit.SECONDS)
        assertEquals(SessionResult.RESULT_ERROR_IO to s, no.resultCode to no.extras.getInt(PlayerService.ARG))
        assertEquals(listOf(R.string.player_unsaved, null), List(2) { onMain { PlayerService.tellUnsaved() } })
        PlayerService.storeFileForTest = storeFile
        send(PlayerService.SEEK, chapter(1))
        assertEquals(0, send(PlayerService.MARK, s))
        assertEquals(listOf(s), entry().bookmarks.map { it.offset }); waitFor("место", 5000) { entry().position == chapter(1) }
        PlayerService.storeFileForTest = wall; send(PlayerService.SEEK, s)
        waitFor("снова не пишется", 5000) { onMain { PlayerService.tellUnsaved() } == R.string.player_unsaved }
        PlayerService.storeFileForTest = storeFile
    }

    /** Открыть книгу не значит читать: время места меняют переход и чтение. */
    @Test fun openingKeepsReadAt() {
        open(); val uri = now.uri!!; send(PlayerService.SEEK, starts(2)[1])
        waitFor("переход", 5000) { entry().readAt > 0 }
        val at = entry().readAt
        open(file("b.fb2", "Другая")); open(Uri.parse(uri)); open(file("b.fb2", "Другая"))
        fun a() = PlayerService.store(ctx).get(uri)!!
        assertEquals(at, a().readAt); assertTrue(a().openedAt > at)
        open(Uri.parse(uri)); playTo()
        waitFor("чтение", 5000) { a().readAt > at }
    }

    /** Место последнего запуска: до отмотки, и не переписывается возвратом фокуса и паузой короче минуты. */
    @Test fun sessionStartBeforeRewind() {
        open()
        val s = starts(2)[1]
        val uri = now.uri!!
        shutDown()
        PlayerService.store(ctx).update(uri) { it.copy(position = s, pausedAt = System.currentTimeMillis() - 11 * 60_000L) }
        connect(); open(Uri.parse(uri))
        val n = states.size
        playTo()
        assertEquals("отмотка на два", starts(1)[2], states.drop(n).first { it.wordEnd > it.offset }.offset)
        waitFor("записано", 5000) { entry().sessionStart?.offset == s }
        val first = entry().sessionStart
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); focus(AudioManager.AUDIOFOCUS_GAIN)
        onMain { controller.pause() }; playTo()
        onMain { controller.play() }
        onMain { controller.pause() }
        waitFor("пауза записана", 5000) { !entry().playing }
        assertEquals(first, entry().sessionStart)
    }

    /** Место, где завели таймер: пишется при запуске, продление его не двигает, выключение снимает; уснули и завели заново - прежнее в недавних. */
    @Test fun timerStartRemembered() {
        open(); playTo()
        send(PlayerService.TIMER, 30); val at = now.timerAt
        assertNotNull(at); waitFor("записано", 5000) { entry().timerAt?.offset == at }; assertTrue(entry().timerAt!!.words.isNotEmpty())
        val next = chapter(1); send(PlayerService.SEEK, next); playTo()
        send(PlayerService.TIMER_MORE, 10); assertEquals("продлили", at, now.timerAt)
        send(PlayerService.TIMER, 0); assertNull(now.timerAt); waitFor("снято", 5000) { entry().timerAt == null }
        send(PlayerService.TIMER, 30); val set = now.timerAt!!; assertTrue("$set $next", set >= next)
        onMain { controller.pause() }; waitFor("пауза", 5000) { entry().timerAt?.offset == set && !entry().playing }
    }

    /** Уснули по таймеру, утром перешли дальше и завели его заново: прежнее место запуска в недавних. */
    @Test fun timerStartOfLastNight() {
        timed(); val at = now.timerAt!!; expireAndStop()
        waitFor("записано", 5000) { entry().stoppedByTimer }; assertEquals("проспанное еще не прочли", at, now.timerAt)
        send(PlayerService.SEEK, chapter(1)); waitFor("отметка снята", 5000) { !entry().stoppedByTimer }; assertNotNull(entry().slept)
        send(PlayerService.TIMER, 15)
        waitFor("прежнее в недавних", 5000) { entry().run { timerAt!!.offset >= chapter(1) && places.any { it.offset == at } } }
    }

    /** Процесс умер во время чтения: видно один раз при следующем открытии. */
    @Test fun killedReportedOnce() {
        open(); playTo()
        waitFor("играло", 5000) { entry().playing }
        onMain { controller.pause() }
        waitFor("пауза", 5000) { !entry().playing }
        val uri = Uri.parse(now.uri)
        shutDown()
        PlayerService.store(ctx).update(uri.toString()) { it.copy(playing = true, pausedAt = 1234L) }
        connect(); open(uri)
        assertEquals("один раз", listOf(1234L), states.mapNotNull { it.killed?.at })
        assertFalse(entry().playing)
        open(file("b.fb2", "Другая")); open(uri)
        assertTrue(states.none { it.killed != null })
    }

    /** Процесс может умереть на первом же абзаце, до тика и до смены места: "играло" на диске сразу. */
    @Test fun playingSavedAtOnce() {
        open()
        assertFalse(entry().playing)
        onMain { controller.play() }
        waitFor("записано до первого слова", 1500) { entry().playing }
        assertEquals("место то же", 0, now.offset)
    }

    /** Оценка времени: по сыгранному после минуты, до нее из темпа. */
    @Test fun timeLeftFromSpeed() {
        open()
        val guess = now.charsPerMin
        assertTrue(guess > 0)
        assertEquals(60_000.0, onMain { PlayerService.timeLeft(100, 100 + guess) }.toDouble(), 100.0)
        assertEquals(0L, onMain { PlayerService.timeLeft(100, 50) })
        onMain { controller.setPlaybackSpeed(2f) }
        waitFor("темп") { now.tempo == 2f }
        assertEquals(guess * 2, now.charsPerMin)
    }

    /** Открытую книгу открывают еще раз с чтением, а пока файл сверяется, человек жмет паузу или стоп. */
    @Test fun commandCancelsReopen() {
        open()
        val s = PlayerService.selfForTest!!
        for (cancel in listOf<(() -> Unit)?>({ s.userPause() }, { s.userStop() }, null)) {
            val slow = CountDownLatch(1)
            PlayerService.ioForTest { slow.await(10, TimeUnit.SECONDS) }
            PlayerService.open(ctx, Uri.parse(now.uri), null, true)
            Thread.sleep(500)   // запрос дошел до сервиса и ждет файл
            cancel?.let { onMain(it) }
            slow.countDown()
            if (cancel == null) waitFor("без команды читает", 5000) { now.playing }
            else { Thread.sleep(500); assertFalse("команда позже открытия", now.playing) }
        }
    }

    /** События чтения уже в очереди главного потока, а перед ними выполнилась команда. */
    @Test fun queuedEventsAfterCommandIgnored() {
        open(); playTo()
        val s = PlayerService.selfForTest!!
        fun queued(event: () -> Unit, command: () -> Unit) = onMain { Thread(event).apply { start(); join() }; command() }
        val far = chapter(1); val n = states.size
        queued({ PlayerService.listenerForTest.onWord(far, far + 3) }, { s.loop!!.refresh() })
        onMain {}
        assertTrue("слово до refresh", states.drop(n).none { it.offset == far })
        queued({ PlayerService.listenerForTest.onError(IllegalStateException("до стопа")) }, { s.userStop() })
        onMain {}
        assertNull("ошибка до стопа", onMain { controller.playerError })
        assertNull(onMain { s.error })
    }

    /** Конец и ошибка чтения прежней книги дошли, когда открыта уже другая. */
    @Test fun lateEventsOfPreviousBookIgnored() {
        open(); playTo()
        val old = PlayerService.listenerForTest
        open(file("b.fb2", "Книга Б"))
        old.onError(IllegalStateException("от прежней книги"))
        onMain {}
        assertNull("ошибка А не у Б", onMain { controller.playerError })
        assertEquals(Player.STATE_READY, onMain { controller.playbackState })
        playTo()
        send(PlayerService.TIMER, 1); PlayerService.testNow = { SystemClock.elapsedRealtime() + 70_000 }
        onMain { PlayerService.tickForTest() }
        old.onEnd(); onMain {}
        assertTrue("конец А не останавливает Б", now.playing)
    }

    /** У числа, стоящего своим предложением, слов для подсветки нет, а звук есть. */
    @Test fun soundWithoutWordsLeavesBuffering() {
        open(file("a.fb2", "Туман", p("1234567.", "Дальше слова.")))
        send(PlayerService.SEEK, starts(1)[0])
        val n = states.size
        onMain { controller.play() }
        waitFor("звук пошел") { onMain { controller.isPlaying } }
        assertTrue("слов еще не было", states.drop(n).none { it.wordEnd > it.offset })
        assertEquals("место на числе", starts(1)[0], now.offset)
    }

    // --- фокус ---

    private fun focus(change: Int) = onMain { PlayerService.focusForTest(change) }

    @Test fun focusDuckPauseResume() {
        open(); playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue("приглушение не пауза", now.playing); assertEquals(0.2f, PlayerService.volumeForTest, 0.001f)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1f, PlayerService.volumeForTest, 0.001f)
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

    /** Насколько тише на подсказках, меняется и во время подсказки; после звонка книга ждет, если так выбрано. */
    @Test fun duckLevelAndCallWait() {
        val p = PlayerPrefs(ctx); p.duckPercent = 50
        open(); playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); assertEquals(0.5f, PlayerService.volumeForTest, 0.001f)
        p.duckPercent = 10; onMain { PlayerService.prefsChanged() }; assertEquals(0.1f, PlayerService.volumeForTest, 0.001f)
        focus(AudioManager.AUDIOFOCUS_GAIN); assertEquals(1f, PlayerService.volumeForTest, 0.001f); assertTrue(now.playing)
        p.callResume = false
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); assertFalse(now.playing)
        focus(AudioManager.AUDIOFOCUS_GAIN); assertFalse("ждет человека", now.playing)
        playTo(); assertTrue(now.playing)
    }

    /** Отступ после паузы: всегда столько, сколько выбрано, хоть пауза и короткая. */
    @Test fun pauseBackAlways() {
        PlayerPrefs(ctx).pauseBack = 2
        open(); playTo(starts(1)[2]); onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        val at = now.offset; val all = starts(0) + starts(1); val n = states.size
        playTo(); assertEquals(all[all.indexOf(at) - 2], states.drop(n).first { it.playing }.offset)
    }

    /** "Пауза" на подсказках навигатора: книга встает и идет дальше сама с того же предложения, таймер идет как шел. */
    @Test fun navigatorPausesBook() {
        PlayerPrefs(ctx).navigatorPause = true
        timed(10)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertFalse("пауза", now.playing); assertEquals("не тише", 1f, PlayerService.volumeForTest, 0.001f)
        val at = now.offset; assertTrue("с начала предложения: $at", at in starts(1)); assertTrue("таймер на месте", now.timerLeftMs > 9 * 60_000L)
        val n = states.size
        focus(AudioManager.AUDIOFOCUS_GAIN); assertTrue(now.playing)
        waitFor("то же предложение") { states.drop(n).any { it.playing && it.wordEnd > it.offset } }
        assertEquals(at, states.drop(n).first { it.playing && it.wordEnd > it.offset }.offset)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("подсказка, за ней звонок", now.playing)
        PlayerPrefs(ctx).navigatorPause = false; onMain { PlayerService.prefsChanged() }; assertTrue("сменили на ходу", now.playing)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); assertTrue(now.playing); assertEquals(0.2f, PlayerService.volumeForTest, 0.001f)
    }

    /** Вместе с музыкой: фокуса не просят, а звонок виден по режиму звука. Настройку меняют на ходу, и чтение не прерывается. */
    @Test fun withMusicPausesOnlyForCall() {
        val prefs = PlayerPrefs(ctx); var asked = 0
        PlayerService.testFocus = { asked++; true }; PlayerService.testMode = AudioManager.MODE_NORMAL
        fun mode(m: Int) = onMain { PlayerService.modeForTest(m) }
        prefs.withMusic = true
        open(); playTo(); assertEquals("фокус не нужен", 0, asked)
        mode(AudioManager.MODE_RINGTONE); assertFalse("звонит", now.playing)
        mode(AudioManager.MODE_IN_CALL); assertFalse(now.playing)
        mode(AudioManager.MODE_NORMAL); assertTrue("после звонка дальше", now.playing); assertEquals(0, asked)
        mode(AudioManager.MODE_IN_COMMUNICATION); onMain { controller.pause() }; Thread.sleep(200); mode(AudioManager.MODE_NORMAL)
        assertFalse("человек сам поставил паузу", now.playing)
        PlayerService.testMode = AudioManager.MODE_IN_CALL; onMain { controller.play() }
        waitFor("посреди разговора не начать", 5000) { now.trouble == Trouble.FOCUS }; assertFalse(now.playing)
        PlayerService.testMode = AudioManager.MODE_NORMAL; playTo()
        prefs.withMusic = false; onMain { PlayerService.prefsChanged() }
        assertEquals("взяли на ходу", 1, asked); assertTrue(now.playing)
        mode(AudioManager.MODE_IN_CALL); assertTrue("теперь о звонке скажет фокус", now.playing)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); prefs.withMusic = true; onMain { PlayerService.prefsChanged() }; assertFalse(now.playing)
        PlayerService.testMode = AudioManager.MODE_NORMAL; focus(AudioManager.AUDIOFOCUS_GAIN); assertTrue("пауза от звонка кончилась как началась", now.playing)
        mode(AudioManager.MODE_IN_CALL); assertFalse("дальше по-новому", now.playing)
    }

    @Test fun endOfBookThenPlayFromStart() {
        open(file("end.fb2", "Конец", p("Раз и два.")))
        playTo()
        waitFor("конец книги") { !now.playing }
        assertEquals(Player.STATE_ENDED, onMain { controller.playbackState })
        assertTrue("отмечена дочитанной", PlayerService.store(ctx).all().single().finishedAt > 0)
        val n = states.size
        onMain { controller.play() }
        waitFor("снова") { states.size > n && now.wordEnd > now.offset }
        assertEquals("читают заново", 0L, PlayerService.store(ctx).all().single().finishedAt)
        assertEquals("с начала", 0, states.drop(n).first { it.wordEnd > it.offset }.chapter)
        assertTrue(states.drop(n).first { it.wordEnd > it.offset }.offset < starts(1)[0])
    }

    /** Кончилась книга серии: следующую назвали и молчат, play начинает ее. После таймера сна play остается при прежней книге. */
    @Test fun endOfBookOffersNextInSeries() {
        val docs = Docs(ctx); docs.start()
        try {
            for (i in 1..3) docs.write("Books/$i.fb2", Docs.fb2("Книга $i", text = "Раз и два.", series = "<sequence name=\"Мосты\" number=\"$i\"/>"))
            val tree = docs.pick("mem:Books"); onMain { Library.add(ctx, tree) {} }
            waitFor("серия") { Library.index.books.run { size == 3 && all { it.read } } }
            fun book(n: Int) = Library.uri(Library.index.books.single { it.number == n.toDouble() })
            open(book(1)); playTo()
            waitFor("конец книги") { onMain { controller.playbackState } == Player.STATE_ENDED }
            val say = ctx.getString(R.string.player_next_series, "Книга 2", "2")
            assertEquals(say, now.next); onMain { controller.mediaMetadata.artist }.toString().let { assertTrue(it, it.startsWith(say)) }
            Thread.sleep(1000); assertEquals("сама не начинается", "${book(1)}", now.uri); assertFalse(now.playing)
            onMain { controller.play() }
            waitFor("вторая") { now.uri == "${book(2)}" && now.wordEnd > now.offset }
            assertNull(now.next)

            open(book(1)); send(PlayerService.TIMER, -1); playTo()
            waitFor("конец по таймеру") { onMain { controller.playbackState } == Player.STATE_ENDED }
            assertNull("уснувшему не предлагают", now.next); assertEquals("сработал и снят: следующей книге не достается", 0L, now.timerLeftMs)
            playTo(); assertEquals("${book(1)}", now.uri)

            // так настроено: начинается сама, но не после таймера
            PlayerPrefs(ctx).nextSeries = PlayerRules.SERIES_SELF
            open(book(1)); send(PlayerService.TIMER, -1); playTo()
            waitFor("таймер важнее") { onMain { controller.playbackState } == Player.STATE_ENDED }
            Thread.sleep(1500); assertEquals("${book(1)}", now.uri); assertFalse(now.playing); assertNull(now.next)
            open(book(2)); playTo()
            waitFor("третья сама") { now.uri == "${book(3)}" && now.playing && now.wordEnd > now.offset }
            waitFor("серия кончилась") { onMain { controller.playbackState } == Player.STATE_ENDED }; assertNull(now.next)

            PlayerPrefs(ctx).nextSeries = PlayerRules.SERIES_NEVER
            PlayerService.store(ctx).all().forEach { e -> PlayerService.store(ctx).update(e.uri) { it.copy(finishedAt = 0, position = 0, view = 0) } }   // короткая книга дочитана и по месту
            open(book(1)); playTo()
            waitFor("конец") { onMain { controller.playbackState } == Player.STATE_ENDED }; Thread.sleep(500); assertNull("не предлагать", now.next); assertEquals("${book(1)}", now.uri)
        } finally { onMain { Library.stop() }; docs.finish() }
    }

    /** После конца "назад" считает от конца: сначала последнее предложение; выбранное место читается, а не начало книги. */
    @Test fun endOfBookThenBack() {
        open(file("end.fb2", "Конец", p("Раз и два. Три и четыре. Пять и шесть.")))
        val s = starts(1)
        send(PlayerService.SEEK, s[2]); playTo(s[2])
        waitFor("конец книги") { onMain { controller.playbackState } == Player.STATE_ENDED }
        onMain { controller.seekToPrevious() }
        waitFor("уже не конец", 3000) { onMain { controller.playbackState } == Player.STATE_READY && now.offset == s[2] }
        onMain { controller.seekToPrevious() }
        waitFor("предпоследнее", 3000) { now.offset == s[1] }
        val n = states.size
        playTo(s[1])
        assertEquals(s[1], states.drop(n).first { it.wordEnd > it.offset }.offset)
    }

    /** "Вперед", пока звучит сноска: к тексту после ее метки, а не к следующему предложению. */
    @Test fun nextInsideNoteEndsNote() {
        val a = "<a xmlns:l=\"http://www.w3.org/1999/xlink\" l:href=\"#n1\" type=\"note\">[1]</a>"
        val note = p("Очень длинная сноска про старого смотрителя. В ней много предложений. И все они никому не нужны.")
        open(file("note.fb2", "Сноска", p("Собака$a лаяла у сарая. Потом ушла."),
            extra = "<body name=\"notes\"><section id=\"n1\"><title><p>1</p></title>$note</section></body>"))
        val para = doc.chapters[0].paras.last(); val at = para.start + para.notes.single().at
        onMain { controller.play() }
        waitFor("сноска звучит") { onMain { svc.loop!!.inNote } == at }
        val n = states.size
        onMain { controller.seekToNext() }
        waitFor("слово после сноски") { states.drop(n).any { it.wordEnd > it.offset } }
        assertEquals("дальше по тому же предложению", para.start + para.text.indexOf("лаяла"), states.drop(n).first { it.wordEnd > it.offset }.offset)
        waitFor("второе предложение") { now.offset >= para.start + para.text.indexOf("Потом") }
        // inNote цикл чтения ставит раньше, чем состояние доходит до главного потока: оно попадает после n, но до команды
        val after = states.drop(n).dropWhile { it.offset == at }
        assertTrue("сноска не вернулась: ${after.map { it.offset }}", after.none { it.playing && it.offset == at })
    }

    /** Приглушение снимается не только возвратом фокуса: play, переход, другое устройство. Звонок громкость и темп не меняет. */
    @Test fun volumeRestoredWithoutFocusGain() {
        open(); playTo()
        onMain { controller.setPlaybackSpeed(1.5f) }
        for ((what, act) in listOf<Pair<String, () -> Unit>>("play" to { svc.userPlay() }, "переход" to { svc.userSkip(1) },
            "подключили" to { PlayerService.devicesForTest(true) }, "отключили" to { PlayerService.devicesForTest(false) })) {
            focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertEquals(0.2f, PlayerService.volumeForTest, 0.001f)
            onMain(act)
            assertEquals(what, 1f, PlayerService.volumeForTest, 0.001f)
        }
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(now.playing)
        assertEquals("после звонка", 1f, PlayerService.volumeForTest, 0.001f); assertEquals(1.5f, svc.loop!!.tempo)
    }

    /** Три недобора за две минуты: телефон не успевает; снимает смена темпа и новый запуск. */
    @Test fun underrunsInRowSayTooSlow() {
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        open(); playTo()
        fun under(n: Int) = repeat(n) { onMain { Thread { PlayerService.listenerForTest.onUnderrun() }.apply { start(); join() } }; onMain {} }
        under(2); assertNull(now.trouble)
        shift += 121_000
        under(2); assertNull("те два давно", now.trouble)
        under(1); assertEquals(Trouble.SLOW, now.trouble); assertTrue(now.playing)
        onMain { controller.setPlaybackSpeed(0.9f) }
        waitFor("темп сменили", 2000) { now.trouble == null }
        under(3); assertEquals(Trouble.SLOW, now.trouble)
        onMain { controller.pause() }; playTo()
        waitFor("новый запуск", 5000) { now.trouble == null }
    }

    // --- передний план и процессор ---

    /** Кнопка гарнитуры через час после таймера: сервис поднимается, играет дольше 10 секунд и остается на переднем плане. */
    @Test fun headsetPlayHourAfterTimer() {
        timed(); expireAndStop()
        waitFor("записано", 5000) { entry().stoppedByTimer }
        val uri = now.uri!!
        shutDown(); PlayerService.testNow = null
        PlayerService.store(ctx).update(uri) { it.copy(pausedAt = System.currentTimeMillis() - 60 * 60_000L) }
        states.clear()
        onMain { PlayerButtonReceiver().onReceive(ctx, Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK))) }
        waitFor("читает") { states.any { it.playing && it.wordEnd > it.offset } }
        val at = now.offset
        Thread.sleep(12_000)
        assertTrue(now.playing); assertTrue(now.offset > at); assertTrue(foreground)
        connect()
    }

    /** Таймер "на каждый запуск" заводится одинаково: экран, шторка (контроллер), гарнитура. */
    @Test fun timerArmedFromEverySource() {
        PlayerPrefs(ctx).apply { timerEveryStart = true; timerMinutes = 5 }
        open()
        val press = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
        for ((what, start) in listOf<Pair<String, () -> Unit>>("открытие с чтением" to { PlayerService.open(ctx, Uri.parse(now.uri), null, true) },
            "контроллер" to { controller.play() }, "гарнитура" to { PlayerButtonReceiver().onReceive(ctx, press) })) {
            send(PlayerService.TIMER, 0); PlayerPrefs(ctx).timerMinutes = 5
            onMain(start)
            waitFor("$what: читает") { now.playing }
            waitFor("$what: таймер", 2000) { now.timerLeftMs in 4 * 60_000L..5 * 60_000L }
            onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        }
    }

    /** Таймер "только ночью": в свои часы заводится, в чужие нет. */
    @Test fun timerArmedAtNightOnly() {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val p = PlayerPrefs(ctx).apply { timerNight = true; timerMinutes = 5 }
        open()
        // три часа с запасом: тест может попасть на смену часа
        p.timerNightFrom = (hour + 3) % 24; p.timerNightTo = (hour + 6) % 24
        playTo(); assertEquals("день", 0L, now.timerLeftMs)
        onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        p.timerNightFrom = (hour + 23) % 24; p.timerNightTo = (hour + 2) % 24
        playTo(); waitFor("ночь", 2000) { now.timerLeftMs in 4 * 60_000L..5 * 60_000L }
    }

    /** Экрана книги нет, телефон погашен: через границу глав читает дальше, сервис на переднем плане. */
    @Test fun chapterBoundaryScreenOff() {
        open(file("a.fb2", "Туман", p("Раз и два."), ch2))
        unwatch?.invoke(); unwatch = null   // Activity остановлена: состояния никто не ждет
        try {
            onMain { PlayerService.screenForTest(ctx, false); controller.play() }
            waitFor("вторая глава") { onMain { svc.loop?.heardOffset ?: -1 } > starts(3)[1] }
            assertTrue(foreground); assertTrue(onMain { controller.isPlaying })
            assertEquals(0, svc.loop!!.stats.underruns)
        } finally { onMain { PlayerService.screenForTest(ctx, true) } }
    }

    /** Android 15 дает фокус только сервису на переднем плане. */
    @Test fun foregroundBeforeFocus() {
        open()
        assertFalse(foreground)
        val seen = CopyOnWriteArrayList<Boolean>()
        PlayerService.testFocus = { seen += foreground; false }
        onMain { controller.play() }
        waitFor("фокус спросили", 5000) { seen.isNotEmpty() }
        assertEquals("сначала передний план", listOf(true), seen)
        waitFor("отказали - передний план снят", 3000) { !foreground }
        PlayerService.testFocus = null
        playTo(); assertTrue(foreground)
    }

    /** На передний план не пустили (кнопка гарнитуры из фона): звук не занимаем, причина видна на экране и в шторке. */
    @Test fun foregroundRefusalTold() {
        open()
        var asked = 0
        PlayerService.testFocus = { asked++; true }
        PlayerService.testForeground = { throw IllegalStateException("из фона нельзя") }
        onMain { controller.play() }
        waitFor("причина", 5000) { now.trouble == Trouble.SERVICE }
        assertEquals("фокус не просили", 0, asked)
        assertFalse(now.playing); assertFalse("играть не собирается", onMain { svc.wantsPlay })
        waitFor("не на переднем плане", 3000) { !foreground }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        fun told() = nm.activeNotifications.any { it.notification.extras.getString(Notification.EXTRA_TEXT) == ctx.getString(R.string.reader_trouble_service) }
        if (nm.areNotificationsEnabled()) waitFor("в шторке", 5000) { told() }
        PlayerService.testForeground = null; PlayerService.testFocus = null
        playTo()
        assertNull("зазвучало", now.trouble)
        waitFor("из шторки ушло", 5000) { !told() }
    }

    /** Пауза держит передний план свой срок, звонок - сколько длится. */
    @Test fun longCallKeepsService() {
        PlayerService.testHoldMs = 700
        open(); playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        Thread.sleep(2000)
        assertTrue("звонок длиннее срока паузы", foreground)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("после звонка дальше", now.playing)
        onMain { controller.pause() }
        Thread.sleep(300); assertTrue("пауза: гарнитура еще работает", foreground)
        waitFor("срок паузы вышел", 5000) { !foreground }
    }

    /** Срок паузы сменили, пока она идет: действует новый. */
    @Test fun holdTermChangesOnPause() {
        PlayerService.testHoldMs = 60_000
        open(); playTo(); onMain { controller.pause() }; Thread.sleep(700); assertTrue(foreground)
        PlayerService.testHoldMs = 300; onMain { PlayerService.prefsChanged() }
        waitFor("новый срок вышел", 5000) { !foreground }
    }

    /** Экран ушел: сервис держится только на своем started. */
    private fun leaveScreen() { onMain { controller.release() }; unwatch?.invoke(); unwatch = null; onMain {} }
    private fun comeBack() { unwatch = PlayerService.watch { states += it }; connect() }

    /** Срок паузы вышел: сервиса и его сессии нет, место записано. С открытым экраном сервис жив, и play работает как всегда. */
    @Test fun holdOverEndsService() {
        PlayerService.testHoldMs = 700
        open(); playTo()
        onMain { controller.pause() }
        waitFor("срок паузы вышел", 5000) { !foreground }
        assertTrue("экран держит", PlayerService.runningForTest)
        playTo(starts(1)[1])
        leaveScreen(); Thread.sleep(1500)
        assertTrue("читает и без экрана", PlayerService.runningForTest && onMain { svc.wantsPlay })
        val at = onMain { svc.userPause(); svc.loop!!.run { sentenceStart(heardOffset) } }
        waitFor("сервиса нет", 5000) { !PlayerService.runningForTest }
        assertEquals("место записано", at, entry().position); assertFalse(entry().playing)
        comeBack()
    }

    /** media3 поднимает сервис сама на себя, без action. Прежний в этот миг уже остановлен - новый пуст, играть ему нечего, но
     * уведомление он показать обязан: иначе система роняет процесс, когда сервис сам себя останавливает. */
    @Test fun emptyServiceShowsNotification() {
        leaveScreen(); ctx.stopService(Intent(ctx, PlayerService::class.java))
        waitFor("сервиса нет", 5000) { !PlayerService.runningForTest }
        androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, PlayerService::class.java))
        waitFor("сервис поднят", 5000) { PlayerService.runningForTest }
        waitFor("ушел сам", 10_000) { !PlayerService.runningForTest }
        Thread.sleep(1000)   // падение приходит следующим сообщением главному потоку
        comeBack()
    }

    /** То же, но новый сервис успел открыть книгу раньше запоздалого запуска: сам он не уйдет, и за уведомление, не показанное в
     * срок (на Android 13 полминуты), система тоже роняет процесс. */
    @Test fun lateStartWithBookShowsNotification() {
        open(); assertFalse(foreground)
        androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, PlayerService::class.java))
        waitFor("уведомление показано", 1500) { foreground }
        waitFor("временное снято", 5000) { !foreground }
        playTo()
    }

    /** Дочитанная книга сервис тоже не держит, а на открытом экране и после срока начинается сначала. */
    @Test fun endOfBookEndsService() {
        PlayerService.testHoldMs = 700
        open(file("end.fb2", "Конец", p("Раз и два. Три и четыре. Пять и шесть."))); val s = starts(1)
        send(PlayerService.SEEK, s[2]); playTo(s[2])
        waitFor("срок после конца вышел") { onMain { controller.playbackState } == Player.STATE_IDLE }
        val n = states.size
        playTo()
        assertEquals("с начала", 0, states.drop(n).first { it.wordEnd > it.offset }.offset)
        send(PlayerService.SEEK, s[2]); leaveScreen()
        waitFor("сервиса нет", 30_000) { !PlayerService.runningForTest }
        comeBack()
    }

    /** Чужая программа заговорила через движок: книга на паузе уходит, а таймер сна возвращается с ней. Играющая, ждущая
     * конца звонка и открытая на экране - остается. */
    @Test fun otherReaderEndsPausedService() {
        fun other() { onMain { SileroTtsService.onOtherReads!!() }; Thread.sleep(500) }
        PlayerPrefs(ctx).motion = true
        open(); val uri = now.uri!!; playTo()
        unwatch!!()
        other(); assertTrue("играет", onMain { svc.wantsPlay })
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        other(); assertTrue("звонок", onMain { svc.focusPaused })
        focus(AudioManager.AUDIOFOCUS_GAIN)
        send(PlayerService.TIMER, 5); send(PlayerService.TIMER_MORE, 10)
        onMain { controller.pause() }
        unwatch = PlayerService.watch { states += it }
        other(); assertEquals("экран открыт", Player.STATE_READY, onMain { controller.playbackState })
        leaveScreen(); assertTrue(PlayerService.runningForTest)
        other(); assertFalse("сервиса нет", PlayerService.runningForTest); assertNull(SileroTtsService.onOtherReads)
        comeBack(); open(Uri.parse(uri))
        assertTrue("остаток с добавкой: ${now.timerLeftMs}", now.timerLeftMs in 14 * 60_000L..15 * 60_000L)
        playTo(); assertTrue("таймер идет: ${now.timerLeftMs}", now.timerLeftMs in 14 * 60_000L..15 * 60_000L)
        // остановил человек: таймер вместе с книгой, как и было
        onMain { controller.stop() }; leaveScreen()
        waitFor("сервиса нет", 5000) { !PlayerService.runningForTest }
        comeBack(); open(Uri.parse(uri)); assertEquals(0L, now.timerLeftMs)
    }

    /** Заиграл другой плеер: книга на паузе ждет, а если так настроено, уходит из шторки. */
    @Test fun otherPlayerCloses() {
        val p = PlayerPrefs(ctx)
        open(); playTo();
        focus(AudioManager.AUDIOFOCUS_LOSS); Thread.sleep(500); assertTrue("по умолчанию ждет", PlayerService.runningForTest)
        p.otherCloses = true
        playTo(); focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); Thread.sleep(300); assertTrue("звонок", onMain { svc.focusPaused })
        focus(AudioManager.AUDIOFOCUS_GAIN); playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS); assertEquals(Player.STATE_IDLE, onMain { controller.playbackState })
        leaveScreen(); waitFor("сервиса нет", 5000) { !PlayerService.runningForTest }
        comeBack()
    }

    /** На паузе фокуса нет: о чужой музыке говорит список играющих. */
    @Test fun otherPlayerClosesPaused() {
        assumeTrue(Build.VERSION.SDK_INT >= 26)
        PlayerPrefs(ctx).otherCloses = true
        open(); playTo(); unwatch!!()
        onMain { controller.pause() }; Thread.sleep(3500); assertEquals("своя дорожка не в счет", Player.STATE_READY, onMain { controller.playbackState })
        assertEquals("громкость образца - громкость музыки", AudioManager.STREAM_MUSIC, ru.kost.ruvoice.reader.SoundTrial.SAMPLE.volumeControlStream)
        val ready = java.util.concurrent.CountDownLatch(1); val done = java.util.concurrent.CountDownLatch(1); val from = SystemClock.elapsedRealtime()
        val sample = android.speech.tts.TextToSpeech(ctx, { ready.countDown() }, ctx.packageName).apply { setAudioAttributes(ru.kost.ruvoice.reader.SoundTrial.SAMPLE) }
        try {
            assertTrue(ready.await(30, java.util.concurrent.TimeUnit.SECONDS)); @Suppress("DEPRECATION") sample.setOnUtteranceCompletedListener { done.countDown() }
            sample.speak("Образец голоса из настроек звучит дольше двух секунд, а книга на паузе ждет, как и ждала.", android.speech.tts.TextToSpeech.QUEUE_FLUSH, Bundle().apply { putFloat("volume", 0f) }, "x")
            assertTrue(done.await(60, java.util.concurrent.TimeUnit.SECONDS)); assertTrue("звучал", SystemClock.elapsedRealtime() - from > 3000)
        } finally { sample.shutdown() }
        assertEquals("свой образец не в счет", Player.STATE_READY, onMain { controller.playbackState })
        val rate = 8000
        val t = android.media.AudioTrack.Builder().setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate).setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(rate * 12).setTransferMode(android.media.AudioTrack.MODE_STATIC).build()
        try {
            t.write(ShortArray(rate * 6), 0, rate * 6); t.play()
            waitFor("закрыт", 5000) { onMain { controller.playbackState } == Player.STATE_IDLE }
        } finally { t.release() }
    }

    /** Кнопка гарнитуры достается нам, пока чужая читалка говорит нашим голосом: книга на паузе молчит, играющая встает. */
    @Test fun buttonIgnoredWhileOtherReaderSpeaks() {
        fun press() = onMain { PlayerService.buttonForTest(
            MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.android.bluetooth", 1, 1, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false),
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))) }
        open(); playTo()
        SileroTtsService.otherSpokeAt = Long.MAX_VALUE
        assertFalse("играет: как всегда", press())
        onMain { controller.pause() }
        assertTrue("говорит", press())
        SileroTtsService.otherSpokeAt = SystemClock.elapsedRealtime() - 1000
        assertTrue("между кусками", press())
        SileroTtsService.otherSpokeAt = SystemClock.elapsedRealtime() - 3000
        assertFalse("замолчала", press())
        SileroTtsService.otherSpokeAt = Long.MAX_VALUE
        playTo()   // кнопка экрана и уведомления
    }

    /** Звонок кончился, а фокус не вернули: это обычная пауза, передний план не дольше ее срока. */
    @Test fun focusDeniedAfterCallBecomesPause() {
        PlayerService.testHoldMs = 700
        open(); playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        Thread.sleep(1000); assertTrue(foreground)
        PlayerService.testFocus = { false }
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(now.playing); assertFalse("фокуса больше не ждем", onMain { svc.focusPaused })
        assertEquals(Trouble.FOCUS, now.trouble)
        waitFor("срок паузы вышел", 5000) { !foreground }
        PlayerService.testFocus = null
        focus(AudioManager.AUDIOFOCUS_GAIN); assertFalse("сам не заиграет", now.playing)
        playTo()
    }

    /** Play во время звонка: фокус не дают, но после звонка книга продолжается сама. */
    @Test fun playDuringCallStillResumesAfterIt() {
        open(); playTo()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        PlayerService.testFocus = { false }
        onMain { controller.play() }
        waitFor("отказ виден", 3000) { now.trouble == Trouble.FOCUS }
        assertFalse(now.playing); assertTrue("фокуса ждем", onMain { svc.focusPaused }); assertTrue(foreground)
        PlayerService.testFocus = null
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("после звонка дальше", now.playing)
        waitFor("звучит") { now.trouble == null }
    }

    /** Модель голоса не влезла в память при открытии книги: процесс жив, причина видна, play пробует снова. */
    @Test fun outOfMemoryOnOpenTellsWhy() {
        SpeechLoop.testBeforeLoad = { throw OutOfMemoryError("test") }
        try { open(); waitFor("причина", 5000) { now.trouble == Trouble.FAILED } } finally { SpeechLoop.testBeforeLoad = null }
        assertFalse(now.playing); assertNotNull(onMain { controller.playerError })
        playTo()
        assertNull(now.trouble); assertNull(onMain { controller.playerError })
    }

    /** Пак с голосом книги удалили: читает общий голос, об этом сказано, настройки книги и чтеца прежние. */
    @Test fun missingVoiceReplacedAndTold() {
        PlayerPrefs(ctx).voice = "net_paka/golos"
        open(); playTo()
        waitFor("сказано", 3000) { now.trouble == Trouble.OTHER_VOICE }
        assertEquals("xenia", now.voice); assertTrue(now.playing)
        val reader = HashMap(live.all)
        val n = states.size
        onMain { controller.setPlaybackSpeed(2f) }
        waitFor("темп") { states.drop(n).any { it.tempo == 2f && it.wordEnd > it.offset } }
        assertTrue(now.playing); assertEquals("и дальше видно", Trouble.OTHER_VOICE, now.trouble)
        assertEquals("настройки чтеца", reader, HashMap(live.all)); assertEquals("net_paka/golos", PlayerPrefs(ctx).voice)
        PlayerPrefs(ctx).voice = "aidar"; send(PlayerService.REFRESH)
        waitFor("голос выбран заново") { now.trouble == null && now.voice == null && now.wordEnd > now.offset }
    }

    /** Голос на вкладке "Голос" сменили, окно не закрывая: книга сразу читает им, а уход с окна ее второй раз не дергает. */
    @Test fun voiceFromSettingsAtOnce() {
        open(); playTo()
        val was = onMain { PlayerService.revision }
        ActivityScenario.launch(SettingsActivity::class.java).use { sc ->
            var label = ""
            sc.onActivity { a ->
                val v = a.findViewById<AutoCompleteTextView>(R.id.voice)
                label = (0 until v.adapter.count).map { v.adapter.getItem(it).toString() }.first { it != v.text.toString() && "eugene" in it.lowercase() || it == Speaker.label("eugene") }
                v.setText(label, false); v.onItemClickListener.onItemClick(null, v, 0, 0)
            }
            waitFor("голос записан", 2000) { Speaker.label(Prefs(ctx).voice) == label }
            waitFor("книга перешла на него", 2000) { onMain { PlayerService.revision } == was + 1 }
            waitFor("и читает") { now.playing && now.wordEnd > now.offset }
        }
        Thread.sleep(700)
        assertEquals("без второго перехода", was + 1, onMain { PlayerService.revision }); assertTrue(now.playing)
        Prefs(ctx).previewText = "Проба"; Thread.sleep(500)
        assertEquals("не про звук книги", was + 1, onMain { PlayerService.revision })
    }

    /** Книгу читает другой движок: до конца, слова видны, звук не рвется; сменили его голос, выключили посреди книги - читает дальше. */
    @Test fun readByOtherEngine() {
        assumeTrue(EnglishProxy.engines(ctx).any { it.pkg == EnglishProxy.GOOGLE })
        Prefs(ctx).apply { fgEngine = EnglishProxy.GOOGLE; fgVoice = ""; fgOn = true }
        open(); playTo()
        val st = svc.loop!!.stats
        assertNull(now.trouble); assertEquals(0, st.enMissed)
        var was = onMain { PlayerService.revision }
        Prefs(ctx).fgVoice = "ru-ru-x-rud-local"; waitFor("перешла на его голос", 3000) { onMain { PlayerService.revision } == was + 1 }
        waitFor("читает") { now.playing && now.wordEnd > now.offset }
        was = onMain { PlayerService.revision }
        Prefs(ctx).fgOn = false; waitFor("перешла на RuVoice", 3000) { onMain { PlayerService.revision } == was + 1 }
        val at = now.offset; waitFor("читает дальше") { now.playing && now.offset > at }
        Prefs(ctx).fgOn = true
        waitFor("дочитана") { onMain { controller.playbackState } == Player.STATE_ENDED }
        assertEquals("обрывы", 0, svc.loop!!.stats.underruns); assertEquals("чужой ответил на все", 0, svc.loop!!.stats.enMissed)
        Prefs(ctx).fgEngine = "no.such.engine"
        open(from = 0); playTo()   // движок удалили
        assertNull(now.trouble)
    }

    /** Сервис ушел с открытой книгой: другого движка больше не держим, не дожидаясь выгрузки по простою (ее бывает и нет). */
    @Test fun closedServiceFreesOtherEngine() {
        assumeTrue(EnglishProxy.engines(ctx).any { it.pkg == EnglishProxy.GOOGLE })
        Prefs(ctx).apply { fgEngine = EnglishProxy.GOOGLE; fgVoice = ""; fgOn = true }
        val their = EnglishProxy.foreign(ctx, java.util.Locale("ru", "RU"), true); val tts = EnglishProxy::class.java.getDeclaredField("tts").apply { isAccessible = true }
        open(); playTo(); assertNotNull("движок подключен", tts.get(their))
        onMain { controller.pause() }; leaveScreen(); ctx.stopService(Intent(ctx, PlayerService::class.java))
        waitFor("сервиса нет", 5000) { !PlayerService.runningForTest }
        waitFor("движок отпущен", 5000) { tts.get(their) == null }
        comeBack()
    }

    private fun own(v: String) { onMain { PlayerService.setOwnVoice(v); PlayerService.refresh() }; waitFor("записан", 5000) { PlayerService.store(ctx).get(now.uri!!)!!.voice == v } }

    /** Два тома подряд двумя голосами: каждый звучит своим и после возврата, книга без своего - голосом книг. */
    @Test fun ownVoicePerBook() {
        val text = p("Поздним вечером старый смотритель запер ворота, а над рекой поднимался туман.")
        val (a, b, c) = listOf("Туман", "Мост", "Сад").map { it to file("$it.fb2", it, text) }
        fun open(b: Pair<String, Uri>, play: Boolean = false) { open(b.second, 0, play); waitFor(b.first) { onMain { PlayerService.doc?.title } == b.first } }
        /** Сколько мс звука во всей книге: голоса говорят с разной скоростью. */
        fun read(b: Pair<String, Uri>): Long {
            open(b, true)
            waitFor("пошла") { onMain { controller.playbackState } != Player.STATE_ENDED }   // ту же книгу читают второй раз: прошлый конец - не наш
            var ms: Long? = null
            waitFor("дочитана") { onMain { if (controller.playbackState == Player.STATE_ENDED) ms = PlayerService.selfForTest?.loop?.stats?.audioMs }; ms != null }
            return ms!!
        }
        PlayerPrefs(ctx).voice = "aidar"
        open(a); assertEquals("aidar", PlayerService.bookVoice(ctx)); own("eugene"); assertEquals("eugene", PlayerService.bookVoice(ctx))
        open(b); assertEquals("чужой голос к книге не пристал", "aidar", PlayerService.bookVoice(ctx)); own("baya")
        val (ma, mb, mc) = listOf(a, b, c).map(::read)
        assertTrue("$ma $mb $mc", listOf(ma to mb, mb to mc, ma to mc).all { (x, y) -> kotlin.math.abs(x - y) > 20 })
        assertEquals("голос сам не записался", mapOf("Туман" to "eugene", "Мост" to "baya", "Сад" to ""), PlayerService.store(ctx).all().associate { it.title to it.voice })
        PlayerPrefs(ctx).voice = "eugene"
        // мс считаются по кускам, а режут звук каждый раз по-своему: расходятся на округление
        fun same(what: String, want: Long, was: Long) = assertEquals(what, want.toDouble(), was.toDouble(), 5.0)
        same("книга без своего - голосом книг", ma, read(c)); same("свой важнее", mb, read(b))
        own(""); same("свой снят", ma, read(b))
    }

    /** Пак своего голоса удалили: читает голос книг, сказано, настройка цела. */
    @Test fun missingOwnVoiceFallsToBooksVoice() {
        PlayerPrefs(ctx).voice = "aidar"
        open(); own("net_paka/golos"); playTo()
        waitFor("сказано", 3000) { now.trouble == Trouble.OTHER_VOICE }
        assertEquals("aidar", now.voice); assertEquals("aidar", PlayerService.bookVoice(ctx)); assertTrue(now.playing)
        PlayerPrefs(ctx).voice = "net_paka/drugoj"; send(PlayerService.REFRESH)
        waitFor("за ним общий") { now.voice == "xenia" }
        assertNull(PlayerService.bookVoice(ctx)); assertEquals("net_paka/golos", entry().voice)
        own("baya"); waitFor("голос выбран заново") { now.trouble == null && now.voice == null && now.wordEnd > now.offset }
    }

    @Test fun ownVoiceForWholeQueue() {
        val (a, b) = two()
        own("baya"); assertEquals(listOf("baya", "baya"), listOf(a, b).map { PlayerService.store(ctx).get(it.uri)!!.voice })
        playTo(); waitFor("второй файл") { reading && now.uri == b.uri }
        assertEquals("baya", PlayerService.bookVoice(ctx))
    }

    /** Сервис остановлен: чужой английский движок отпущен сразу, простоя не ждет (он бывает выключен). */
    @Test fun serviceStopReleasesEnglish() {
        val en = EnglishProxy.suggest(ctx, ""); assumeTrue("нет английского движка", en != null)
        Prefs(ctx).apply { setRule("en_proxy_books", true); enEngine = en!!.pkg; idleOn = false }
        open(file("a.fb2", "Туман", p("Он сказал: hello my dear friend, how are you. Потом ушел."), ch2)); playTo()
        waitFor("английский подключен") { EnglishProxy.player(ctx).connected }
        shutDown()
        waitFor("отпущен", 5000) { !EnglishProxy.player(ctx).connected }
        connect()
    }

    /** Частоту сменили за время звонка: новый цикл чтения помнит, что вставать в конце главы. */
    @Test fun rateChangeDuringCallKeepsChapterEnd() {
        val p = Prefs(ctx); p.sampleRate = 48000
        open(file("a.fb2", "Туман", p("Раз и два. Три и четыре."), ch2))
        PlayerPrefs(ctx).timerPause = true
        playTo(); send(PlayerService.TIMER, -1)
        val old = svc.loop
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        p.sampleRate = 24000
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(now.playing); assertNotSame(old, svc.loop)
        assertEquals("граница главы", chapter(1), svc.loop!!.stopAt)
        waitFor("остановка") { !now.playing }
        assertEquals(chapter(1), now.offset)
    }

    /** Синтез не идет: видно почему, есть уведомление; заиграло - и то и другое снято. */
    @Test fun unreadableBookTellsWhy() {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        fun shown() = nm.activeNotifications.any { it.id == 3 }
        open()
        SynthJob.beforePrepare = { throw IllegalStateException("test") }
        try {
            onMain { controller.play() }
            waitFor("чтение оборвалось") { now.trouble == Trouble.FAILED }
        } finally { SynthJob.beforePrepare = null }
        assertFalse(now.playing); assertNotNull(onMain { controller.playerError })
        assertEquals("пропущено три", 3, now.skipped!!.count); assertEquals(0, now.skipped!!.first)
        if (nm.areNotificationsEnabled()) waitFor("уведомление", 2000) { shown() }
        playTo()
        assertNull(now.trouble); assertNull(onMain { controller.playerError })
        waitFor("уведомление снято", 2000) { !shown() }
    }

    /** Одно предложение не вышло: пропущено и посчитано, чтение идет. */
    @Test fun skippedSentenceCounted() {
        open()
        val n = java.util.concurrent.atomic.AtomicInteger()
        SynthJob.beforePrepare = { if (n.incrementAndGet() in 3..4) throw IllegalStateException("test") }   // 1 - заголовок
        try {
            onMain { controller.play() }
            waitFor("пропуск посчитан") { now.skipped != null }
            assertEquals(Skipped(1, starts(1)[1]), now.skipped)
            waitFor("читает дальше") { now.offset > starts(1)[2] }
            assertTrue(now.playing); assertNull(now.trouble)
        } finally { SynthJob.beforePrepare = null }
    }

    @Test fun cpuAwakeWhileLoadingToPlay() {
        fun loading(play: Boolean, uri: Uri, f: () -> Unit) {
            val slow = CountDownLatch(1)
            PlayerService.ioForTest { slow.await(10, TimeUnit.SECONDS) }
            PlayerService.open(ctx, uri, null, play)
            waitFor("открывается", 5000) { onMain { controller.playbackState } == Player.STATE_BUFFERING }
            try { f() } finally { slow.countDown() }
            waitFor("открыта") { now.uri != null }
        }
        loading(false, file("a.fb2")) { assertFalse("играть не просили", svc.loadLock.isHeld) }
        loading(true, file("b.fb2", "Б")) { assertTrue("просили играть", svc.loadLock.isHeld) }
        waitFor("читает") { now.wordEnd > now.offset }
        assertFalse("дальше держит само чтение", svc.loadLock.isHeld)
        loading(true, file("c.fb2", "В")) { onMain { controller.pause() }; waitFor("пауза отпустила", 3000) { !svc.loadLock.isHeld } }
    }

    /** Кнопка гарнитуры при мертвом сервисе: без книг не поднимает, с книгой продолжает ее. */
    @Test fun buttonReceiverStartsLastBook() {
        val press = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
        shutDown()
        onMain { PlayerButtonReceiver().onReceive(ctx, press) }
        Thread.sleep(500); assertFalse("книг нет", PlayerService.runningForTest)
        connect(); open()
        val at = starts(2)[0]
        send(PlayerService.SEEK, at); waitFor("место", 5000) { entry().position == at }
        shutDown()
        states.clear()
        onMain { PlayerButtonReceiver().onReceive(ctx, press) }
        waitFor("читает") { states.any { it.playing && it.wordEnd > it.offset } }
        assertEquals("с того же места", at, states.first { it.playing && it.wordEnd > it.offset }.offset)
        assertTrue(foreground)
        connect()
    }

    /** Система не дала поднять сервис: книга не откроется сама при следующем запуске. */
    @Test fun failedStartForgetsRequest() {
        val bad = object : ContextWrapper(ctx) { override fun startService(i: Intent) = throw IllegalStateException("из фона нельзя") }
        PlayerService.open(bad, file("a.fb2"), null, true)
        ctx.startService(Intent(ctx, PlayerService::class.java))
        Thread.sleep(700)
        assertNull(now.uri); assertFalse(now.playing); assertTrue(PlayerService.store(ctx).all().isEmpty())
    }

    /** Частоту сменили посреди книги (настройки, профиль): чтение идет дальше, REFRESH переводит его на новую. */
    @Test fun sampleRateChangeKeepsReading() {
        PlayerPrefs(ctx).tempo = 3f
        val p = Prefs(ctx); p.sampleRate = 48000
        open(); playTo()
        val old = svc.loop
        p.sampleRate = 24000
        waitFor("дочитала до второй главы", 90_000) { now.offset > chapter(1) || !now.playing }
        assertTrue("не оборвалось: ${onMain { controller.playerError }}", now.playing)
        val at = now.sentence!!.first
        val n = states.size
        send(PlayerService.REFRESH)
        waitFor("цикл на новой частоте", 5000) { svc.loop !== old }
        waitFor("читает") { states.drop(n).any { it.playing && it.wordEnd > it.offset } && now.wordEnd > now.offset }
        assertTrue("с того же места", now.offset >= at)
        assertNull(onMain { controller.playerError })
    }

    /** Фокус отказали при встряхивании: стоп, как после истекшей минуты. */
    @Test fun shakeWithFocusDeniedStops() {
        PlayerPrefs(ctx).motion = true
        timed(); expireAndStop()
        PlayerService.testFocus = { false }
        assertTrue(onMain { PlayerService.motionForTest() })
        assertFalse(now.playing)
        assertEquals(Player.STATE_IDLE, state)
    }

    /** Закрытие книги не ждет, пока фоновый поток разбирает ее картинки. */
    @Test fun closingBookDoesNotWaitForImages() {
        openPictures()
        val images = PlayerService.images!!
        val started = CountDownLatch(1); val done = CountDownLatch(1)
        PlayerService.ioForTest { synchronized(images) { started.countDown(); done.await(5, TimeUnit.SECONDS) } }
        started.await(5, TimeUnit.SECONDS)
        val t = SystemClock.elapsedRealtime()
        onMain { PlayerService.remove(ctx, Uri.parse(now.uri)) }
        val ms = SystemClock.elapsedRealtime() - t
        done.countDown()
        assertTrue("главный поток стоял $ms мс", ms < 1000)
    }

    // --- таймер ---

    @Volatile private var shift = 0L
    /** Открыть книгу с часами таймера, которые двигает тест, завести его на [minutes] и дойти до второго предложения. */
    private fun timed(minutes: Int = 1, uri: Uri = file("a.fb2")) {
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        open(uri)
        playTo()
        send(PlayerService.TIMER, minutes)
        waitFor("второе предложение") { now.offset >= starts(1)[1] }
    }
    private fun tick() = onMain { PlayerService.tickForTest() }
    /** Время таймера вышло: дочитывает предложение и встает. */
    private fun expire() { shift += 70_000; tick() }
    private fun expireAndStop() { expire(); waitFor("остановка по таймеру") { !now.playing } }
    private val state get() = onMain { controller.playbackState }

    @Test fun timerStopsAndMarksSlept() {
        timed()
        val asked = now.offset
        expire()
        assertTrue("дочитывает предложение", now.playing)
        waitFor("остановка") { !now.playing }
        val e = entry().let { waitFor("записано", 5000) { entry().stoppedByTimer }; entry() }
        assertNotNull(e.slept); assertEquals(e.slept, now.slept)
        assertTrue("место - начало следующего предложения", e.position > asked && starts(1).plus(starts(2)).contains(e.position))
        assertEquals(e.position, e.slept!!.last)
        assertEquals("таймер выключен", 0L, now.timerLeftMs)
        assertEquals("движение выключено: стоп сразу", Player.STATE_IDLE, state)
        // не раньше последней метки, минус два предложения; касание экрана уже после остановки метку не сдвигает
        PlayerService.awake()
        shift += 90_000   // в первую минуту "играть" продолжило бы с остановки
        val n = states.size
        onMain { controller.play() }
        waitFor("читает") { states.drop(n).any { it.playing && it.wordEnd > it.offset } }
        val from = states.drop(n).first { it.playing && it.wordEnd > it.offset }.offset
        val mark = e.slept!!.first
        val l = doc.chapters.flatMap { it.paras }.flatMap { p -> Sentences.starts(p.text, Prefs(ctx).rules(), ru.kost.ruvoice.text.Layers.RU).map { it + p.start } }.distinct()
        assertEquals("метка минус 2 предложения", l[maxOf(0, l.indexOfLast { it <= mark } - 2)], from)
        waitFor("отметка снята", 5000) { !entry().stoppedByTimer }

        // перемотка на ходу метку не отменяет: она была до сна
        PlayerPrefs(ctx).timerPause = true
        send(PlayerService.TIMER, 1)
        onMain { controller.seekToNext() }
        val k0 = states.size
        waitFor("читает после перемотки") { states.drop(k0).any { it.playing && it.wordEnd > it.offset } }
        expireAndStop()
        val asleep = now.slept!!.first
        shift += 90_000
        val k1 = states.size
        playTo()
        assertEquals("снова от метки", l[maxOf(0, l.indexOfLast { it <= asleep } - 2)], states.drop(k1).first { it.playing && it.wordEnd > it.offset }.offset)

        // место выбрал человек: метка больше не при чем, и после короткой паузы тоже
        send(PlayerService.TIMER, 1); expireAndStop()
        val to = starts(4)[0]
        send(PlayerService.SEEK, to)
        repeat(2) {
            val k = states.size
            playTo(to); assertTrue(states.drop(k).all { it.offset >= to })
            onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        }
    }

    /** Отступ в минутах: от отметки назад на минуты слушателя, с начала предложения; то же место обещает "С места, где уснул". */
    @Test fun asleepMinutesBack() {
        PlayerPrefs(ctx).apply { asleepBackMin = 3; timerPause = true }
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        open(file("a.fb2", "Туман", *Array(16) { ch1 }))
        val far = chapter(15)
        send(PlayerService.SEEK, far); playTo(far)
        send(PlayerService.TIMER, 1); expireAndStop()
        val mark = now.slept!!.first
        val from = onMain { PlayerService.readFrom(mark, asleep = true) }
        assertTrue("меньше 3 минут: $mark - $from", mark - from >= 3 * ReadSpeed.GUESS)
        assertTrue("дальше предложения: $mark - $from", mark - from < 3 * ReadSpeed.GUESS + 60)
        assertEquals("не раньше начала", 0, onMain { PlayerService.readFrom(chapter(1), asleep = true) })
        shift += 90_000   // в первую минуту "играть" продолжило бы с остановки
        val n = states.size
        playTo()
        assertEquals(from, states.drop(n).first { it.playing && it.wordEnd > it.offset }.offset)
    }

    @Test fun resumeFromAsleepOff() {
        PlayerPrefs(ctx).apply { resumeFromAsleep = false; timerPause = true }
        timed(); expireAndStop()
        assertEquals("пауза вместо стопа", Player.STATE_READY, state)
        val at = now.offset
        playTo(at)
        assertEquals(at, states.last { !it.playing }.offset)
        assertTrue(states.takeLastWhile { it.playing }.filter { it.wordEnd > it.offset }.all { it.offset >= at })
    }

    /** Главное про ночь: таймер сработал, фокус вернулся - книга молчит. Во всех трех порядках. */
    @Test fun focusNeverResumesAfterTimer() {
        PlayerPrefs(ctx).motion = true
        timed(); expire()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(now.playing)
        focus(AudioManager.AUDIOFOCUS_GAIN); Thread.sleep(300)
        assertFalse("звонок, пока дочитывалось предложение", now.playing)
        waitFor("это остановка таймера", 5000) { entry().stoppedByTimer }

        playTo(); send(PlayerService.TIMER, 1)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); shift += 30_000; focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("после короткого звонка читает", now.playing)
        assertTrue("и таймер не начался заново: ${now.timerLeftMs}", now.timerLeftMs in 1..30_000)

        for (slept in listOf(false, true)) {
            playTo(); send(PlayerService.TIMER, 1)
            focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            shift += 70_000
            if (!slept) tick()   // иначе процессор спал и тика не было
            focus(AudioManager.AUDIOFOCUS_GAIN); Thread.sleep(300)
            assertFalse("время вышло во время звонка, тика не было: $slept", now.playing)
            assertFalse("встряхивание тоже не продолжает", onMain { PlayerService.motionForTest() })
        }
    }

    @Test fun commandsAndMotionPostponeTimer() {
        PlayerPrefs(ctx).motion = true
        timed()
        expire()
        assertTrue("датчик включен", onMain { PlayerService.motionForTest() })
        val at = now.offset
        waitFor("читает дальше") { now.offset > starts(2)[0] && now.offset > at }
        assertTrue(now.playing); assertTrue("таймер заново: ${now.timerLeftMs}", now.timerLeftMs in 30_000..60_000)
        shift += 30_000
        send(PlayerService.TIMER_MORE, 10)
        assertTrue("еще 10 минут: ${now.timerLeftMs}", now.timerLeftMs in 600_000..631_000)
        onMain { controller.sendCustomCommand(SessionCommand(PlayerService.TIMER_MORE, Bundle.EMPTY), Bundle.EMPTY) }.get(10, TimeUnit.SECONDS)
        assertTrue("без аргумента (часы) тоже 10: ${now.timerLeftMs}", now.timerLeftMs in 1_190_000..1_231_000)
        PlayerPrefs(ctx).timerMoreMin = 5; onMain { PlayerService.prefsChanged() }
        waitFor("подпись кнопки", 2000) { onMain { controller.mediaButtonPreferences.last().displayName.toString() } == ctx.getString(R.string.player_timer_more, 5) }
        onMain { controller.sendCustomCommand(SessionCommand(PlayerService.TIMER_MORE, Bundle.EMPTY), Bundle.EMPTY) }.get(10, TimeUnit.SECONDS)
        assertTrue("сколько выбрали: ${now.timerLeftMs}", now.timerLeftMs in 1_480_000..1_531_000)
        assertEquals("кнопка в уведомлении, рядом с закладкой", 2, onMain { controller.mediaButtonPreferences.size })
        send(PlayerService.TIMER, 0)
        assertEquals(0L, now.timerLeftMs)
        waitFor("кнопка заводит снова", 2000) { buttons().last() == PlayerService.TIMER_ON }
        assertFalse("без таймера датчик не нужен", onMain { PlayerService.motionForTest() })
    }

    /** Слабое движение только запоминает место: и до последней минуты, и с погашенным экраном, и пока дочитывается предложение. После
     * остановки оно не значит ничего, а читать дальше книга начинает с него. */
    @Test fun stirOnlyMarksPlace() {
        PlayerPrefs(ctx).apply { motion = true; motionMode = 1; stirThreshold = 0.4f; asleepBack = 0 }
        timed(30)
        val touch = now.offset; waitFor("дальше касания") { now.offset > touch }
        onMain { PlayerService.screenForTest(ctx, false) }
        shift += 60_000
        val left = now.timerLeftMs - 60_000
        assertFalse("встряхивания ждут только в последнюю минуту", onMain { PlayerService.motionForTest() })
        assertTrue("слабый датчик выключен", onMain { PlayerService.stirForTest() })
        val mark = onMain { PlayerService.marksForTest }.last()
        assertTrue("$mark", mark.stir)
        tick()
        assertTrue("таймер продлен: ${now.timerLeftMs}, было $left", now.timerLeftMs in 1..left)
        shift += now.timerLeftMs + 1000; tick()
        assertTrue(onMain { PlayerService.stirForTest() })   // поворот во сне: через полчаса покоя
        waitFor("остановку не отменяет") { !now.playing }
        waitFor("записано", 5000) { entry().stoppedByTimer }
        assertEquals(mark.offset, now.slept!!.first)
        assertTrue("касание было раньше: ${now.touch}, $mark", now.touch!! < mark.offset)
        assertEquals(listOf(true, true), entry().marks.takeLast(2).map { it.stir })
        assertFalse("после остановки", onMain { PlayerService.stirForTest() }); assertFalse(now.playing)
        onMain { PlayerService.screenForTest(ctx, true) }   // без экрана слова не рассылаются
        shift += 90_000
        val n = states.size
        playTo()
        val from = states.drop(n).first { it.playing && it.wordEnd > it.offset }.offset
        assertTrue("не с места ворочания: $from, $mark", from in mark.offset - 200..mark.offset)
    }

    /** Осталось 20 с из 30 мин. "+10" всегда к остатку как есть: сам по себе и после движения, сбросившего таймер. */
    @Test fun plusTenAddsToRemainder() {
        PlayerPrefs(ctx).motion = true
        timed(30)
        fun almostOver() { tick(); shift += now.timerLeftMs - 20_000 }
        almostOver()
        assertTrue("датчик включен", onMain { PlayerService.motionForTest() })
        send(PlayerService.TIMER_MORE, 10)
        assertTrue("после движения: ${now.timerLeftMs}", now.timerLeftMs in 39 * 60_000L..40 * 60_000L)
        PlayerPrefs(ctx).motion = false; send(PlayerService.TIMER, 30)
        almostOver()
        send(PlayerService.TIMER_MORE, 10)
        assertTrue("к остатку: ${now.timerLeftMs}", now.timerLeftMs in 10 * 60_000L..10 * 60_000L + 20_000)
    }

    /** Вывод уже встал по таймеру, событие об этом в очереди, а перед ним - REFRESH: это остановка таймером, а не чтение без звука. */
    @Test fun refreshAtTimerStopKeepsStop() {
        PlayerPrefs(ctx).timerPause = true
        timed()
        val slow = CountDownLatch(1); val passed = CountDownLatch(1)
        PlayerService.ioForTest { slow.await(20, TimeUnit.SECONDS) }
        // ответ будет, когда правки применены: до этого не дождаться. Второй проход главного потока - команда уже у сервиса
        val refreshed = ask(PlayerService.REFRESH); onMain {}
        PlayerService.ioForTest { passed.countDown() }
        shift += 70_000
        onMain {
            PlayerService.tickForTest()
            slow.countDown(); passed.await(10, TimeUnit.SECONDS)   // REFRESH в очереди главного потока
            val t = SystemClock.elapsedRealtime()
            while (!svc.loop!!.waiting && SystemClock.elapsedRealtime() - t < 20_000) Thread.sleep(5)
        }
        waitFor("остановка", 3000) { !now.playing }
        assertEquals("правки взяты", 0, refreshed.get(10, TimeUnit.SECONDS).resultCode)
        assertNotNull("проспанное записано", now.slept)
        waitFor("это остановка таймера", 5000) { entry().stoppedByTimer }
        val n = states.size
        Thread.sleep(500); assertTrue("молчит", states.drop(n).none { it.playing })
        playTo()
    }

    /** Пауза на паузе ничего не меняет: play после таймера идет от метки сна, сколько ни жми. */
    @Test fun pausesAfterTimerKeepSleepMark() {
        PlayerPrefs(ctx).timerPause = true
        timed(); expireAndStop()
        val mark = now.slept!!.first
        repeat(2) { onMain { controller.pause() } }
        assertEquals(mark, now.slept!!.first)
        shift += 90_000
        val n = states.size
        playTo()
        val l = doc.chapters.flatMap { it.paras }.flatMap { p -> Sentences.starts(p.text, Prefs(ctx).rules(), ru.kost.ruvoice.text.Layers.RU).map { it + p.start } }.distinct()
        assertEquals(l[maxOf(0, l.indexOfLast { it <= mark } - 2)], states.drop(n).first { it.playing && it.wordEnd > it.offset }.offset)
    }

    /** Минуту после остановки по таймеру встряхивание продолжает с места остановки, таймер снова на полный срок. */
    @Test fun shakeAfterTimerResumes() {
        PlayerPrefs(ctx).motion = true
        timed(); expireAndStop()
        val at = now.offset
        assertEquals("минуту ждет встряхивания на паузе", Player.STATE_READY, state)
        shift += 58_000
        assertTrue("датчик включен", onMain { PlayerService.motionForTest() })
        assertTrue("0:59 продолжает", now.playing)
        assertEquals("с места остановки, не с метки", at, now.offset)
        assertTrue("таймер на полный срок: ${now.timerLeftMs}", now.timerLeftMs in 55_000..60_000)
        assertNull(now.slept)
        waitFor("отметка снята", 5000) { !entry().stoppedByTimer }
        waitFor("звучит") { now.wordEnd > now.offset }

        expireAndStop()
        shift += 61_000
        onMain { PlayerService.motionForTest() }
        assertFalse("1:01 уже нет", now.playing)
        assertEquals("минута вышла: стоп", Player.STATE_IDLE, state)
        assertFalse("датчик отпущен", onMain { PlayerService.motionForTest() })
    }

    /** Ждать встряхивания 5 минут: на четвертой оно еще продолжает. */
    @Test fun shakeWaitsAsLongAsAsked() {
        PlayerPrefs(ctx).apply { motion = true; shakeSec = 300 }
        timed(); expireAndStop(); val at = now.offset
        shift += 4 * 60_000L
        assertTrue(onMain { PlayerService.motionForTest() }); assertTrue("4:00 продолжает", now.playing); assertEquals(at, now.offset)
    }

    /** "Играть" после остановки таймером заводит его снова на тот же срок: в ту же минуту и утром, но не после паузы
     * рукой. Стоял у последней закладки - прежний срок. */
    @Test fun playAfterTimerStartsItAgain() {
        PlayerPrefs(ctx).apply { timerAgain = true; timerPause = true; timerMinutes = 45 }
        timed(1); PlayerPrefs(ctx).timerMinutes = 45
        fun minutes(n: Int) = (n - 1) * 60_000L..n * 60_000L
        for (pause in listOf(0L, 8 * 3600_000L)) {
            expireAndStop(); assertEquals(0L, now.timerLeftMs)
            shift += pause; playTo(); assertTrue("через $pause мс: ${now.timerLeftMs}", now.timerLeftMs in minutes(1))
        }
        send(PlayerService.TIMER, 0); onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        playTo(); assertEquals("паузу ставил человек", 0L, now.timerLeftMs)
        send(PlayerService.SEEK, 0); send(PlayerService.MARK, starts(1)[1])
        PlayerPrefs(ctx).run { timerMinutes = 45; resumeFromAsleep = false }
        send(PlayerService.TIMER, PlayerRules.TO_MARK); assertEquals(PlayerRules.TO_MARK.toLong(), now.timerLeftMs)
        waitFor("остановка у закладки") { !now.playing }
        playTo(); assertTrue("закладок больше нет: ${now.timerLeftMs}", now.timerLeftMs in minutes(45))
    }

    /** После паузы рукой датчик выключен; команда в ту же минуту его отпускает. */
    @Test fun shakeOnlyAfterTimer() {
        PlayerPrefs(ctx).apply { motion = true; timerPause = true }
        timed()
        onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        assertFalse("пауза рукой", onMain { PlayerService.motionForTest() })
        playTo(); expireAndStop()
        onMain { controller.setPlaybackSpeed(1.5f) }; waitFor("темп") { now.tempo == 1.5f }
        assertFalse("после команды", onMain { PlayerService.motionForTest() })
        assertFalse(now.playing)
    }

    /** Наушники сняли в ту же минуту: книга не заиграет из динамика. */
    @Test fun shakeOffWhenUnplugged() {
        PlayerPrefs(ctx).motion = true
        timed()
        for (unplug in listOf<() -> Unit>({ PlayerService.noisyForTest(ctx) }, { PlayerService.devicesForTest(false) })) {
            send(PlayerService.TIMER, 1)
            expireAndStop()
            onMain(unplug)
            assertFalse("датчик отпущен", onMain { PlayerService.motionForTest() })
            assertFalse(now.playing)
            assertEquals("минуту не ждет: стоп", Player.STATE_IDLE, state)
            playTo()
        }
    }

    /** Встает до первого звука следующей главы, продолжает с ее начала. */
    @Test fun timerToChapterEnd() {
        open(file("a.fb2", "Туман", p("Раз и два. Три и четыре."), ch2))
        PlayerPrefs(ctx).apply { timerPause = true; resumeFromAsleep = false }
        playTo(); send(PlayerService.TIMER, -1)
        assertEquals(-1L, now.timerLeftMs)
        val n = states.size
        waitFor("остановка") { !now.playing }
        assertTrue("из следующей главы ни слова", states.drop(n).none { it.playing && it.offset >= chapter(1) })
        assertEquals("глава дочитана", chapter(1), now.offset)
        assertNotNull(now.slept); assertEquals(0L, now.timerLeftMs)
        waitFor("это остановка таймера", 5000) { entry().stoppedByTimer }
        playTo(chapter(1))
        assertEquals("заголовок главы не пропал", chapter(1), states.dropLastWhile { !it.playing }.takeLastWhile { it.playing }.first { it.wordEnd > it.offset }.offset)
        waitFor("читает дальше") { now.offset >= starts(3)[1] }
    }

    /** Книга затихает, и на наушниках нажали паузу: читает дальше, срок полный, громкость прежняя; второе нажатие - пауза. "Стоп",
     * который шлет и машина, выключенная настройка и нажатие раньше последней минуты - обычная пауза. */
    @Test fun headsetPauseWhileFadingExtends() {
        timed(30)
        fun press(code: Int) = onMain { PlayerService.buttonForTest(
            MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.android.bluetooth", 1, 1002, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false),
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, code))) }
        fun almost() { shift += now.timerLeftMs - 40_000; tick(); waitFor("затихает", 5000) { onMain { PlayerService.volumeForTest } < 0.9f } }
        val full = 29 * 60_000L..30 * 60_000L
        almost(); assertTrue(press(KeyEvent.KEYCODE_MEDIA_PAUSE)); assertTrue(now.playing); assertTrue("срок: ${now.timerLeftMs}", now.timerLeftMs in full)
        assertEquals(1f, onMain { PlayerService.volumeForTest }, 0.001f)
        assertFalse("второе отдано плееру: пауза", press(KeyEvent.KEYCODE_MEDIA_PAUSE))
        almost(); press(KeyEvent.KEYCODE_HEADSETHOOK); waitFor("одна кнопка", 3000) { now.timerLeftMs in full }; assertTrue(now.playing)
        press(KeyEvent.KEYCODE_HEADSETHOOK); waitFor("и вторая пауза", 3000) { !now.playing }
        playTo(); almost(); press(KeyEvent.KEYCODE_MEDIA_STOP); assertFalse("стоп - пауза", now.playing)
        PlayerPrefs(ctx).pressExtends = false
        playTo(); almost(); assertFalse("выключено", press(KeyEvent.KEYCODE_MEDIA_PAUSE)); press(KeyEvent.KEYCODE_HEADSETHOOK); waitFor("пауза", 3000) { !now.playing }
    }

    /** Положили экраном вниз - пауза, и сама она не кончится. Датчик слушают, только пока читают и просили. */
    @Test fun faceDownPauses() {
        open(); playTo()
        assertFalse("выключено - датчик не нужен", onMain { PlayerService.faceDownForTest() })
        PlayerPrefs(ctx).faceDownPause = true; PlayerService.prefsChanged()
        assertTrue(onMain { PlayerService.faceDownForTest(up = false) }); assertTrue("и до того лежал так же", now.playing)
        assertTrue(onMain { PlayerService.faceDownForTest() }); waitFor("пауза", 3000) { !now.playing }
        assertFalse("на паузе датчик отпущен", onMain { PlayerService.faceDownForTest() })
        Thread.sleep(1500); assertFalse(now.playing)
    }

    /** "Где я": глава, процент и остаток словами, в последней главе до конца главы не говорится; кнопка наушников и команда ни чтения, ни
     * паузы не меняют. Выключили настройку - кнопка снова обычная. */
    @Test fun saysWhereWeAre() {
        val p = PlayerPrefs(ctx); p.whereAloud = true; p.headset += HeadsetKey.STOP to HeadsetAct.WHERE
        timed(30)
        fun text() = onMain { svc.whereForTest() }
        assertTrue(text(), Regex("Глава 1\\. \\d+ процент(а|ов)?, до конца главы \\d+ минут[аы]?, до конца книги \\d+ минут[аы]?\\.").matches(text()))
        fun press() = onMain { PlayerService.buttonForTest(
            MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.android.bluetooth", 1, 1002, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false),
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP))) }
        assertTrue(press()); assertTrue(now.playing)
        val at = now.offset; waitFor("предложение снова с начала") { now.offset == starts(1).last { it <= at } || now.offset > starts(1)[2] }
        send(PlayerService.SEEK, chapter(1)); onMain { controller.pause() }; waitFor("пауза", 5000) { !now.playing }
        assertTrue(text(), Regex("Глава 2\\. \\d+ процент(а|ов)?, до конца книги \\d+ минут[аы]?\\.").matches(text()))
        val stood = now.offset; send(PlayerService.WHERE); Thread.sleep(6000); assertFalse(now.playing); assertEquals(stood, now.offset)
        p.whereAloud = false; assertEquals(HeadsetAct.PAUSE, p.headset.getValue(HeadsetKey.STOP))
    }

    /** За минуту до конца срока от главы осталось немного: вместо затихания она дочитывается. Касание возвращает срок в минутах, а
     * после остановки он же заводится снова. До конца главы дольше выбранного - затихает и встает, как без настройки. */
    @Test fun timerFinishesShortChapter() {
        PlayerPrefs(ctx).apply { motion = true; timerPause = true; timerChapterMin = 5 }
        timed(30)
        fun almost() { tick(); shift += now.timerLeftMs - 50_000; tick() }
        almost(); assertEquals("до конца главы", -1L, now.timerLeftMs)
        assertEquals("не затихает", 1f, onMain { PlayerService.volumeForTest }, 0.001f)
        PlayerService.awake(); waitFor("срок снова", 2000) { now.timerLeftMs in 29 * 60_000L..30 * 60_000L }
        almost(); assertEquals(-1L, now.timerLeftMs)
        val n = states.size
        shift += 120_000; tick(); assertTrue("старый срок вышел, глава читается", now.playing)
        waitFor("остановка") { !now.playing }
        assertEquals("глава дочитана", chapter(1), now.offset); assertTrue(states.drop(n).none { it.playing && it.offset >= chapter(1) })
        assertTrue(onMain { PlayerService.motionForTest() }); assertTrue(now.playing)
        assertTrue("встряхнули: срок в минутах: ${now.timerLeftMs}", now.timerLeftMs in 29 * 60_000L..30 * 60_000L)
        open(file("long.fb2", "Долгая", (1..60).joinToString("") { ch1 })); playTo(); send(PlayerService.TIMER, 30)
        almost(); assertTrue("глава длинная: ${now.timerLeftMs}", now.timerLeftMs in 1..50_000)
        waitFor("затихает", 3000) { onMain { PlayerService.volumeForTest } < 0.95f }
    }

    /** До закладки: встает перед ее предложением посреди абзаца. Ближнюю сняли - до следующей, снова завели и прыгнули за последнюю - таймера нет,
     * чтение идет. Привычный срок прежний. */
    @Test fun timerToBookmark() {
        open(); PlayerPrefs(ctx).apply { motion = true; timerPause = true; resumeFromAsleep = false; timerMinutes = 45 }
        assertFalse("закладок нет", onMain { PlayerService.markAhead() })
        val near = starts(1)[1]; val far = starts(2)[1]
        for (at in listOf(far, near)) send(PlayerService.MARK, at)
        waitFor("впереди есть", 2000) { onMain { PlayerService.markAhead() } }
        playTo(); send(PlayerService.TIMER, PlayerRules.TO_MARK)
        assertEquals(PlayerRules.TO_MARK.toLong(), now.timerLeftMs); assertEquals(45, PlayerPrefs(ctx).timerMinutes)
        assertTrue(line, line.startsWith(ctx.getString(R.string.player_sleep_mark) + " · "))
        send(PlayerService.TIMER_MORE); assertEquals("прибавить нечего", PlayerRules.TO_MARK.toLong(), now.timerLeftMs)
        assertEquals("ближняя", near, svc.loop!!.stopAt)
        PlayerService.store(ctx).update(now.uri!!) { e -> PlayerRules.unmark(e, e.bookmarks.first { it.offset == near }, 1) }; PlayerService.marksChanged()
        waitFor("следующая", 2000) { svc.loop!!.stopAt == far }
        val n = states.size
        waitFor("остановка") { !now.playing }
        assertEquals(far, now.offset); assertTrue("из предложения закладки ни слова", states.drop(n).none { it.playing && it.offset >= far }); assertEquals(0L, now.timerLeftMs)
        assertTrue(onMain { PlayerService.motionForTest() }); assertTrue(now.playing)
        assertTrue("встряхнули у последней закладки: прежний срок, а не чтение до утра", now.timerLeftMs in 44 * 60_000L..45 * 60_000L)
        send(PlayerService.TIMER, PlayerRules.TO_MARK); assertEquals("за последней", 0L, now.timerLeftMs)
        send(PlayerService.SEEK, 0); send(PlayerService.TIMER, PlayerRules.TO_MARK); assertEquals(PlayerRules.TO_MARK.toLong(), now.timerLeftMs)
        playTo(); send(PlayerService.SEEK, chapter(1)); assertEquals("прыгнули за последнюю", 0L, now.timerLeftMs); assertTrue(now.playing)
    }

    /** Две главы: первая граница не останавливает, на второй книга встает. "Еще глава" и касание считают от нынешнего места,
     * кнопка шторки без таймера заводит прежний срок. */
    @Test fun timerCountsChapters() {
        open(file("a.fb2", "Туман", p("Раз и два."), p("Три и четыре. Пять и шесть."), p("Семь и восемь."), ch2))
        PlayerPrefs(ctx).timerPause = true
        fun name() = onMain { controller.mediaButtonPreferences.last().displayName.toString() }
        playTo(); send(PlayerService.TIMER, -2)
        assertEquals(-2L, now.timerLeftMs)
        assertTrue(line, line.startsWith(ctx.resources.getQuantityString(R.plurals.player_sleep_chapters, 2, 2) + " · "))
        waitFor("кнопка главы", 2000) { name() == ctx.getString(R.string.player_timer_chapter) }
        waitFor("вторая глава") { now.offset > chapter(1) }
        assertTrue(now.playing); assertEquals("одна осталась", -1L, now.timerLeftMs)
        send(PlayerService.TIMER_MORE, 10); assertEquals("еще глава", -2L, now.timerLeftMs)
        assertEquals("привычный срок прежний", -2, PlayerPrefs(ctx).timerMinutes)
        waitFor("третья глава") { now.offset > chapter(2) }
        val n = states.size
        waitFor("остановка") { !now.playing }
        assertEquals("три главы дочитаны", chapter(3), now.offset); assertTrue(states.drop(n).none { it.playing && it.offset >= chapter(3) })
        assertEquals(0L, now.timerLeftMs)
        waitFor("подпись срока", 2000) { name() == ctx.getString(R.string.player_timer_on, ctx.resources.getQuantityString(R.plurals.reader_timer_chapters, 2, 2)) }
        send(PlayerService.TIMER_ON); assertEquals("на прежний срок", -2L, now.timerLeftMs); assertFalse("чтения не начинает", now.playing)
        repeat(5) { send(PlayerService.TIMER_MORE, 10) }; assertEquals("больше пяти не бывает", -5L, now.timerLeftMs)
        PlayerPrefs(ctx).timerMinutes = 45; send(PlayerService.TIMER_ON); assertEquals("идущий не меняет", -5L, now.timerLeftMs)
        send(PlayerService.TIMER, 0); PlayerPrefs(ctx).timerMinutes = 45; onMain { PlayerService.prefsChanged() }
        waitFor("подпись нового срока", 2000) { name().contains("45") }
        send(PlayerService.TIMER_ON); assertTrue("${now.timerLeftMs}", now.timerLeftMs in 44 * 60_000L..45 * 60_000L)
    }

    /** Предупреждение за 15 секунд: за полминуты звук еще полный, а тик приходит к самому сроку, а не через 10 секунд. */
    @Test fun warnsWhenAsked() {
        PlayerPrefs(ctx).run { timerWarning = 2; timerWarnSec = 15 }
        timed(10)
        shift += now.timerLeftMs - 19_000; tick()
        assertEquals("рано", 1f, onMain { PlayerService.volumeForTest }, 0.01f)
        waitFor("затихает", 7000) { onMain { PlayerService.volumeForTest } < 0.95f }
        assertTrue("${now.timerLeftMs}", now.timerLeftMs > 12_000)
    }

    /** Касание и громкость таймер не заводят: срок идет, а место, где человек не спал, запоминается. "Перед остановкой" - только там. */
    @Test fun touchOnlyMarks() {
        val p = PlayerPrefs(ctx).apply { timerTouch = 1; timerVolume = false; timerWarning = 2 }
        timed(10)
        shift += 120_000; tick()
        val left = now.timerLeftMs
        PlayerService.awake()
        assertTrue("касание посреди срока: ${now.timerLeftMs}", onMain { now.timerLeftMs } <= left)
        assertTrue("место запомнили", onMain { PlayerService.marksForTest }.last().run { !stir && offset >= starts(1)[1] })
        shift += now.timerLeftMs - 40_000; tick()
        onMain { PlayerService.volumeForTest(ctx, 5, 4) }; assertTrue("громкость: ${now.timerLeftMs}", now.timerLeftMs <= 40_000)
        PlayerService.awake(); waitFor("перед остановкой касание продлевает", 2000) { now.timerLeftMs > 9 * 60_000 }
        p.timerTouch = 2; shift += now.timerLeftMs - 40_000; tick()
        PlayerService.awake(); assertTrue("нет: ${now.timerLeftMs}", onMain { now.timerLeftMs } <= 40_000)
        onMain { controller.seekToNext() }; waitFor("команда продлевает всегда", 2000) { now.timerLeftMs > 9 * 60_000 }
    }

    /** Клавиша громкости - касание, и с погашенным экраном: срок снова полный, предупреждение снято. Программа ставит сразу нужную. */
    @Test fun volumeKeyPostponesTimer() {
        PlayerPrefs(ctx).timerWarning = 2
        timed()
        fun almost() { shift += now.timerLeftMs - 10_000; tick(); waitFor("затихает", 5000) { onMain { PlayerService.volumeForTest } < 0.9f } }
        almost(); val left = now.timerLeftMs
        onMain { PlayerService.volumeForTest(ctx, 5, 9); PlayerService.volumeForTest(ctx, 5, 6, AudioManager.STREAM_NOTIFICATION) }
        assertTrue("не человек: ${now.timerLeftMs}", now.timerLeftMs <= left)
        try {
            onMain { PlayerService.screenForTest(ctx, false); PlayerService.volumeForTest(ctx, 5, 4) }
            assertTrue("срок заново: ${now.timerLeftMs}", now.timerLeftMs > 50_000); assertEquals("громкость вернулась", 1f, onMain { PlayerService.volumeForTest }, 0.01f)
        } finally { onMain { PlayerService.screenForTest(ctx, true) } }
        onMain { controller.pause() }; waitFor("пауза") { !now.playing }
        val paused = now.timerLeftMs; onMain { PlayerService.volumeForTest(ctx, 5, 6) }
        assertEquals("на паузе громкость ничего не меняет", paused, now.timerLeftMs)
    }

    /** "Стоп" на гарнитуре - пауза: карточка, таймер и передний план остаются. Тот же код от своей карточки (смахнули) закрывает. */
    @Test fun stopKeyPauses() {
        timed(10)
        fun press(pkg: String) = onMain { PlayerService.buttonForTest(
            MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, 1, 1, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false),
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP))) }
        assertFalse("своя карточка - как прежде", press(ctx.packageName)); assertTrue(now.playing)
        assertTrue(press("com.android.bluetooth")); assertFalse(now.playing)
        assertEquals(Player.STATE_READY, state); assertTrue("таймер на месте: ${now.timerLeftMs}", now.timerLeftMs > 9 * 60_000L)
        Thread.sleep(500); assertTrue("передний план держится", foreground)
        playTo(); assertTrue(now.timerLeftMs > 9 * 60_000L)
    }

    /** "До конца главы" при каждом запуске: встала на конце главы, "играть" читает следующую, и таймер стоит до ее конца. */
    @Test fun playAfterChapterEndReadsNext() {
        PlayerPrefs(ctx).apply { timerEveryStart = true; timerMinutes = -1 }
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        val uri = file("a.fb2", "Туман", p("Раз и два."), p("Три и четыре."), ch2)
        open(uri); playTo()
        waitFor("конец первой") { !now.playing }
        assertEquals(chapter(1), now.offset); assertFalse("сейчас \"играть\" ведет не к отметке", now.asleep)
        var n = states.size
        playTo(chapter(1))
        assertTrue("вернулась в прочитанную", states.drop(n).none { it.playing && it.offset < chapter(1) })
        assertEquals(-1L, now.timerLeftMs); assertNull(now.slept)
        waitFor("конец второй") { !now.playing }
        assertEquals(chapter(2), now.offset)

        // не с отметки и позже минуты: отступ назад не уводит в прочитанную главу
        PlayerPrefs(ctx).resumeFromAsleep = false
        shift += 5 * 60_000
        n = states.size
        playTo(chapter(2))
        assertTrue("отступила в прочитанную", states.drop(n).none { it.playing && it.offset < chapter(2) })
        assertEquals(-1L, now.timerLeftMs)
    }

    /** Нажали "играть" ночью после таймера: место прежнее, а таймер снова на тот же срок. После паузы, утром и снятый - нет. */
    /** После остановки таймером play заводит его снова, только если включен переключатель "при каждом запуске". */
    @Test fun timerFollowsSwitchAfterStop() {
        val hour = 60 * 60_000L
        timed(7)
        fun fall() { shift += now.timerLeftMs + 1000; tick(); waitFor("остановка по таймеру") { !now.playing } }
        fall(); val at = now.offset
        playTo()
        assertEquals("в первую минуту - с места остановки", at, states.dropLastWhile { it.playing }.last().offset)
        assertEquals("переключатель выключен", 0L, now.timerLeftMs)

        PlayerPrefs(ctx).timerEveryStart = true
        send(PlayerService.TIMER, 7); fall(); shift += 9 * hour
        playTo(); assertTrue("включен, утром: ${now.timerLeftMs}", now.timerLeftMs in 6 * 60_000L..7 * 60_000L)
    }

    /** Темп книги умножается на темп из настроек RuVoice, и сразу, как только его там сменили. */
    @Test fun engineRateMultipliesTempo() {
        val engine = Prefs(ctx); val was = engine.rate
        try {
            engine.rate = 2f
            open(file("a.fb2", "Туман", p("Раз и два."), ch2))
            onMain { controller.setPlaybackSpeed(1.5f) }
            waitFor("вместе ×3") { svc.loop!!.tempo == 3f }
            waitFor("на кнопке свой темп") { now.tempo == 1.5f }
            onMain { engine.rate = 6f }; waitFor("не дальше ×6") { svc.loop!!.tempo == 6f }
            onMain { engine.rate = 1f }; waitFor("снова свой") { svc.loop!!.tempo == 1.5f }
        } finally { engine.rate = was }
    }

    /** Касание пришло, когда вывод уже встал перед следующей главой, а сервис об этом еще не знает. */
    @Test fun touchAtChapterEndDoesNotStartNext() {
        open(file("a.fb2", "Туман", p("Раз и два."), ch2))
        PlayerPrefs(ctx).timerPause = true
        playTo(); send(PlayerService.TIMER, -1)
        val n = states.size
        onMain { val t = SystemClock.elapsedRealtime(); while (!svc.loop!!.waiting && SystemClock.elapsedRealtime() - t < 20_000) Thread.sleep(5); PlayerService.awake() }
        waitFor("остановка", 5000) { !now.playing }
        assertEquals(chapter(1), now.offset)
        assertTrue("из следующей главы ни слова", states.drop(n).none { it.playing && it.offset >= chapter(1) })
    }

    /** Таймер переживает смену книги: минуты идут, "до конца главы" - уже про главу новой. */
    @Test fun timerSurvivesBookChange() {
        timed(10)
        shift += 180_000
        open(file("b.fb2", "Другая", p("Раз и два."), ch2))
        assertTrue("осталось ${now.timerLeftMs}", now.timerLeftMs in 360_000..420_000)
        playTo()
        assertTrue("play - команда, срок заново: ${now.timerLeftMs}", now.timerLeftMs > 540_000)
        send(PlayerService.TIMER, -1)
        PlayerPrefs(ctx).timerPause = true
        open(file("c.fb2", "Третья", p("Три и четыре."), ch2), play = true)
        assertEquals(-1L, now.timerLeftMs)
        waitFor("конец главы новой книги") { now.uri != null && !now.playing && now.slept != null }
        assertEquals(chapter(1), now.offset)
    }

    @Test fun timerEveryStartAndFade() {
        PlayerPrefs(ctx).apply { timerEveryStart = true; timerMinutes = 1; timerWarning = 2; timerPause = true }
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        open(); playTo()
        assertTrue("заведен на play", now.timerLeftMs in 1..60_000)
        shift += 30_000; tick()
        waitFor("затихает", 3000) { PlayerService.volumeForTest in 0.4f..0.6f }
        send(PlayerService.TIMER, 1)
        assertEquals("сброс вернул громкость", 1f, PlayerService.volumeForTest, 0.001f)
        expireAndStop(); assertEquals(0L, now.timerLeftMs)
        playTo(); assertTrue("и на следующий play", now.timerLeftMs > 0)
    }

    // --- гарнитура, экран, картинки ---

    @Test fun noisyPauses() {
        open(); playTo()
        onMain { PlayerService.noisyForTest(ctx) }
        assertFalse(now.playing)
        playTo(); focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        onMain { PlayerService.noisyForTest(ctx) }
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("наушники выдернули во время звонка", now.playing)
    }

    /** Сервис жив и видел подключение. Поднятый самой кнопкой его не видел и играет всегда. */
    @Test fun autoPlayAfterConnectIgnoredWhileServiceAlive() {
        fun press(pkg: String, version: Int, code: Int = KeyEvent.KEYCODE_MEDIA_PLAY, repeat: Int = 0) = onMain {
            val c = MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, 1, 1, version, 0, true, Bundle.EMPTY, false)
            PlayerService.buttonForTest(c, Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(1, 1, KeyEvent.ACTION_DOWN, code, repeat)))
        }
        val bt = "com.android.bluetooth"
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        val legacy = MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION
        PlayerService.store(ctx).put(BookEntry("content://нет", "Т", "А", 0, 1, emptyList(), null, false, emptyList(), System.currentTimeMillis() - 31 * 60_000L))
        assertFalse("когда подключили, неизвестно: играть", press(bt, legacy))
        onMain { PlayerService.devicesForTest(true) }
        assertTrue("машина подключилась и жмет play сама", press(bt, legacy))
        assertFalse("из шторки можно", press("com.android.systemui", 1005001300))
        assertFalse("другие кнопки не трогаем", press(bt, legacy, KeyEvent.KEYCODE_MEDIA_PAUSE))
        shift += 11_000
        assertFalse("через 11 секунд это человек", press(bt, legacy))
        assertTrue("удержание не дергает паузу", press(bt, legacy, repeat = 3))
        onMain { PlayerService.devicesForTest(true) }
        PlayerService.store(ctx).update("content://нет") { it.copy(pausedAt = System.currentTimeMillis() - 29 * 60_000L) }
        assertFalse("пауза 29 минут: играть", press(bt, legacy))
    }

    /** "Второе нажатие после подключения": машина шлет play дважды подряд и молчит, человек нажимает еще раз и слышит книгу. */
    @Test fun secondPressAfterConnectStarts() {
        fun press(repeat: Int = 0, action: Int = KeyEvent.ACTION_DOWN) = onMain {
            val c = MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.android.bluetooth", 1, 1, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false)
            PlayerService.buttonForTest(c, Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(1, 1, action, KeyEvent.KEYCODE_MEDIA_PLAY, repeat)))
        }
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        PlayerService.store(ctx).put(BookEntry("content://нет", "Т", "А", 0, 1, emptyList(), null, false, emptyList(), System.currentTimeMillis() - 31 * 60_000L))
        onMain { PlayerService.devicesForTest(true) }
        assertTrue(press()); shift += 3000; assertTrue("выключено: второе тоже не действует", press())
        PlayerPrefs(ctx).apply { secondPress = true; secondPressSec = 20 }
        shift += 60_000; onMain { PlayerService.devicesForTest(true) }
        assertTrue("первое", press()); shift += 500; assertTrue("повтор от машины", press())
        shift += 2000; assertTrue("удержание", press(repeat = 1)); assertTrue("отпустили", press(action = KeyEvent.ACTION_UP))
        assertFalse("второе", press())
        shift += 100; onMain { PlayerService.devicesForTest(true) }
        shift += 15_000; assertTrue("новое подключение - счет сначала", press())
        shift += 6000; assertFalse("срок вышел", press())
    }

    @Test fun screenOffStopsWordUpdates() {
        open(); playTo()
        try {
            onMain { PlayerService.screenForTest(ctx, false) }
            val n = states.size; val at = now.offset
            waitFor("место пишется", 20_000) { entry().position > starts(2)[0] }
            assertTrue("слов не присылает", states.drop(n).size <= 3)
            onMain { PlayerService.screenForTest(ctx, true) }
            assertTrue("при включении сразу где мы", now.offset > at)
        } finally { onMain { PlayerService.screenForTest(ctx, true) } }
    }

    private fun png(color: Int): String {
        val b = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return Base64.encodeToString(ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray(), Base64.DEFAULT)
    }
    /** Цвет середины обложки, которую видит контроллер. */
    private fun art(): Int? = onMain { controller.mediaMetadata.artworkData }?.let { d ->
        val b = BitmapFactory.decodeByteArray(d, 0, d.size)
        assertTrue("не больше 512: ${b.width}x${b.height}", b.width <= 512 && b.height <= 512)
        assertTrue("JPEG", ru.kost.ruvoice.book.BookImages.isJpeg(d))
        b.getPixel(b.width / 2, b.height / 2)
    }

    private fun red(c: Int?) = c != null && Color.red(c) > 200 && Color.blue(c) < 60
    private fun blue(c: Int?) = c != null && Color.blue(c) > 200 && Color.red(c) < 60
    /** Книга с красной обложкой и синей иллюстрацией посередине. */
    private fun openPictures() {
        books.mkdirs()
        val f = File(books, "pic.fb2")
        f.writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook xmlns:l=\"http://www.w3.org/1999/xlink\"><description><title-info><book-title>Т</book-title><coverpage><image l:href=\"#c\"/></coverpage><lang>ru</lang></title-info></description>" +
            "<body><section><p>До картинки.</p><image l:href=\"#i\"/><p>После картинки.</p></section></body>" +
            "<binary id=\"c\" content-type=\"image/png\">${png(Color.RED)}</binary><binary id=\"i\" content-type=\"image/png\">${png(Color.BLUE)}</binary></FictionBook>")
        val uri = FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", f)
        open(uri)
        waitFor("обложка", 5000) { red(art()) }
    }

    /** "Ждать меня" на картинке: стоит, а таймер идет и может кончиться; играть и ход по книге ведут дальше, погасший экран - тоже, через 10 с. */
    @Test fun waitsAtImage() {
        PlayerPrefs(ctx).apply { imageStop = -1; timerPause = true }
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        openPictures(); send(PlayerService.TIMER, 30)
        val at = doc.images.keys.single(); val after = at + 1
        fun stand() { send(PlayerService.SEEK, 0); playTo(); waitFor("встала") { !now.playing }; assertEquals("на картинке", at, now.offset) }
        stand(); val left = now.timerLeftMs
        shift += 60_000; tick(); assertTrue("таймер идет: ${now.timerLeftMs}", now.timerLeftMs <= left - 60_000)
        playTo(after); waitFor("книга кончилась") { !now.playing }
        stand(); send(PlayerService.SEEK, after); waitFor("ход ведет дальше", 5000) { now.playing && now.offset >= after }
        stand(); onMain { PlayerService.screenForTest(ctx, false) }
        try {
            Thread.sleep(5000); assertFalse(now.playing)
            waitFor("экран погас: дальше сама", 10_000) { onMain { controller.playWhenReady } }
        } finally { onMain { PlayerService.screenForTest(ctx, true) } }
        send(PlayerService.TIMER, 1); stand(); expire(); waitFor("таймер кончился на картинке", 3000) { now.timerLeftMs == 0L }; assertFalse(now.playing)
        waitFor("остановил таймер", 3000) { entry().stoppedByTimer }
    }

    /** Стоит на картинке, наушники сняли, экран погас: в кармане из динамика не заиграет. */
    @Test fun noPlugAtImage() {
        PlayerPrefs(ctx).imageStop = -1
        openPictures(); send(PlayerService.SEEK, 0); playTo(); waitFor("встала") { !now.playing }
        onMain { PlayerService.devicesForTest(false); PlayerService.screenForTest(ctx, false) }
        try { Thread.sleep(13_000); assertFalse(onMain { controller.playWhenReady }); assertFalse(now.playing) }
        finally { onMain { PlayerService.screenForTest(ctx, true) } }
    }

    /** Картинка сменилась на паузе: сервис остается на переднем плане, гарнитура работает. */
    @Test fun artworkOnPauseKeepsForeground() {
        openPictures()
        playTo(); onMain { controller.pause() }
        waitFor("пауза") { !now.playing }
        send(PlayerService.SEEK, doc.length - 2)
        waitFor("иллюстрация", 5000) { blue(art()) }
        Thread.sleep(700)
        assertTrue(foreground)
        // готовая сразу картинка и есть защита: дождавшись ее, media3 снял бы передний план; маленькая успевает и так
        val noise = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply { val r = java.util.Random(1); setPixels(IntArray(512 * 512) { r.nextInt() }, 0, 512, 0, 0, 512, 512) }
        val jpeg = ByteArrayOutputStream().also { noise.compress(Bitmap.CompressFormat.JPEG, 100, it) }.toByteArray()
        val c = MediaSession.ControllerInfo.createTestOnlyControllerInfo(ctx.packageName, 1, 1, 1, 0, true, Bundle.EMPTY, false)
        assertTrue("картинка для уведомления не готова сразу", onMain { svc.onGetSession(c).bitmapLoader.decodeBitmap(jpeg).isDone })
    }

    // --- несколько файлов подряд ---

    private fun txt(name: String, text: String): Uri { books.mkdirs(); return FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", File(books, name).apply { writeText(text) }) }
    /** Пачка из файлов; первый открыт без звука. Прав на них не дают: в списке копии. */
    private fun queue(vararg uris: Uri): List<BookEntry> {
        var r: Result<PlayerService.Companion.Added>? = null
        onMain { PlayerService.addAll(ctx, uris.toList()) { r = it } }
        waitFor("пачка в списке") { r != null }
        assertEquals(0, r!!.getOrThrow().failed)
        open(r!!.getOrThrow().first)
        assertFalse("звук запускает человек", now.playing)
        return PlayerService.store(ctx).all().sortedBy { it.order }
    }
    private fun two() = queue(txt("Глава 10.txt", "Семь и восемь. Девять и десять."), txt("Глава 2.txt", "Раз и два. Три и четыре."))
    private val reading get() = now.uri != null && now.playing && now.wordEnd > now.offset

    /** Кончился один файл - читается второй: плеер ни разу не передумал играть, передний план не снят, таймер не начат заново. */
    @Test fun queuePlaysNext() {
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        val (a, b) = two()
        assertEquals("порядок по числу", listOf("Глава 2", "Глава 10"), listOf(a.title, b.title)); assertEquals(a.uri, now.uri)
        playTo(); send(PlayerService.TIMER, 10); shift += 60_000
        waitFor("на переднем плане", 5000) { foreground }
        val stops = CopyOnWriteArrayList<Boolean>(); val grounds = CopyOnWriteArrayList<Boolean>()
        val l = object : Player.Listener { override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) { stops += on } }
        onMain { controller.addListener(l) }
        waitFor("первый кончился") { now.uri != a.uri }
        val end = SystemClock.elapsedRealtime()
        waitFor("второй файл") { grounds += foreground; reading && now.uri == b.uri }
        android.util.Log.i("RuVoiceTest", "тишина между файлами: ${SystemClock.elapsedRealtime() - end} мс")
        assertEquals("playWhenReady не падал", emptyList<Boolean>(), stops.toList()); assertTrue("передний план не снимался", grounds.all { it })
        assertTrue("таймер идет дальше: ${now.timerLeftMs}", now.timerLeftMs in 1..540_000)
        assertFalse(onMain { svc.loadLock.isHeld })
        waitFor("конец пачки") { onMain { controller.playbackState } == Player.STATE_ENDED }
        assertFalse(now.playing); assertEquals(b.uri, now.uri)
        waitFor("первый дочитан и не играет", 5000) { PlayerService.store(ctx).all().none { it.playing } }
    }

    /** Так настроено: следующий файл называют и ждут, play начинает его; таймер до конца главы важнее. */
    @Test fun queueAsksForNext() {
        PlayerPrefs(ctx).nextFile = false
        val (a, b) = two()
        send(PlayerService.TIMER, -1); playTo()
        waitFor("таймер") { !now.playing && now.timerLeftMs == 0L }; Thread.sleep(1000); assertNull("уснувшему не предлагают", now.next)
        playTo(); waitFor("конец файла") { onMain { controller.playbackState } == Player.STATE_ENDED }
        assertEquals(ctx.getString(R.string.player_next_file, b.title), now.next)
        Thread.sleep(1000); assertEquals("сам не начинается", a.uri, now.uri); assertFalse(now.playing)
        onMain { controller.play() }; waitFor("второй") { reading && now.uri == b.uri }; assertNull(now.next)
    }

    /** Время вышло на последней фразе, пауза на ней же, "до конца главы": второй файл не начинается, а "играть" ведет к нему. */
    @Test fun queueStopsWhenAsked() {
        PlayerPrefs(ctx).timerPause = true
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        val (a, b) = two()
        val last = starts(doc.chapters.flatMap { it.paras }.count { it.text.isNotEmpty() } - 1).last()
        send(PlayerService.TIMER, 1); playTo(last); send(PlayerService.TIMER, 1)
        waitFor("последняя фраза") { now.offset >= last }
        expireAndStop(); Thread.sleep(1000)
        assertEquals(a.uri, now.uri); assertFalse(now.playing)

        playTo(last); onMain { controller.pause() }; Thread.sleep(1500)
        assertEquals(a.uri, now.uri); assertFalse(now.playing)

        send(PlayerService.TIMER, -1); onMain { controller.play() }
        waitFor("конец главы и файла") { !now.playing && now.timerLeftMs == 0L }
        Thread.sleep(1000)
        assertEquals(a.uri, now.uri); assertFalse(now.playing); assertEquals("книга не кончилась", Player.STATE_READY, state)
        onMain { controller.play() }
        waitFor("играть - к следующему") { reading && now.uri == b.uri }
        assertEquals("без переключателя таймер сам не возвращается", 0L, now.timerLeftMs)
        assertEquals("начало чтения этого файла", 0, PlayerService.store(ctx).get(b.uri)!!.sessionStart?.offset)
    }

    /** Таймер на две главы, а файл - одна: читается и второй, а перед третьим книга встает. */
    @Test fun queueCountsChapters() {
        PlayerPrefs(ctx).timerPause = true
        val q = queue(txt("1.txt", "Раз и два."), txt("2.txt", "Три и четыре."), txt("3.txt", "Пять и шесть."))
        send(PlayerService.TIMER, -2); playTo()
        waitFor("второй файл") { reading && now.uri == q[1].uri }
        assertEquals("осталась одна", -1L, now.timerLeftMs)
        waitFor("конец второго") { !now.playing && now.timerLeftMs == 0L }
        Thread.sleep(1000)
        assertEquals(q[1].uri, now.uri); assertFalse(now.playing)
    }

    /** Файл кончился, а следующий еще не найден: пауза и снятые наушники (фокус уже отдан, система о них не предупредит)
     * действуют, и "играть" потом ведет к следующему. */
    @Test fun queueStopsBetweenFiles() {
        val q = queue(txt("1.txt", "Раз и два."), txt("2.txt", "Три и четыре."), txt("3.txt", "Пять и шесть."))
        for ((i, stop) in listOf<() -> Unit>({ controller.pause() }, { PlayerService.devicesForTest(false) }).withIndex()) {
            val slow = CountDownLatch(1)
            PlayerService.ioForTest { slow.await(30, TimeUnit.SECONDS) }
            if (i == 0) onMain { controller.play() }
            waitFor("файл ${i + 1} кончился") { onMain { svc.loadLock.isHeld } }
            onMain(stop); slow.countDown(); Thread.sleep(1000)
            assertEquals(q[i].uri, now.uri); assertFalse(now.playing); assertFalse(onMain { controller.playWhenReady }); assertEquals(Player.STATE_READY, state)
            onMain { controller.play() }
            waitFor("файл ${i + 2}") { reading && now.uri == q[i + 1].uri }
        }
    }

    /** Следующего файла больше нет: тишина с причиной и названием, третий не читается. */
    @Test fun queueStopsOnMissingFile() {
        val q = queue(txt("1.txt", "Раз и два."), txt("2 мост.txt", "Три и четыре."), txt("3.txt", "Пять и шесть."))
        assertTrue(File(Uri.parse(q[1].uri).path!!).delete())
        playTo()
        waitFor("ошибка") { onMain { PlayerService.stuck } }
        val why = onMain { controller.playerError }!!.message!!
        assertEquals(ctx.getString(ru.kost.ruvoice.R.string.player_next_failed, "2 мост", ctx.getString(ru.kost.ruvoice.R.string.reader_lost)), why)
        Thread.sleep(1000)
        assertFalse(onMain { controller.playWhenReady }); assertNull(now.uri); assertFalse(now.playing)
        assertEquals("место первого цело", q.map { it.uri }.toSet(), PlayerService.store(ctx).all().map { it.uri }.toSet())
    }

    /** Файлы без постоянного права скопированы и открываются после перезапуска плеера, когда исходных уже нет. */
    @Test fun queueCopiesSurviveRestart() {
        val q = queue(txt("1.txt", "Раз и два."), txt("2.txt", "Три и четыре."), txt("3.txt", "Пять и шесть."))
        assertTrue(q.all { it.uri.startsWith("file:") })
        shutDown(); books.deleteRecursively(); connect()
        for (e in q) { open(Uri.parse(e.uri)); assertEquals(e.uri, now.uri) }
        assertEquals("пачка цела", q.map { it.queue to it.order }, PlayerService.store(ctx).all().sortedBy { it.order }.map { it.queue to it.order })
    }

    private fun copies() = (File(ctx.filesDir, "books").listFiles().orEmpty().toSet() - before).map { Uri.fromFile(it).toString() }.toSet()

    /** Файл пачки не отдается (канал без писателя): место книги, которая звучит, пишется, другая открывается, а от пачки ничего не остается. */
    @Test fun queueHangsAlone() {
        open(); playTo()
        val pipe = File(books, "2.txt"); android.system.Os.mkfifo(pipe.path, 384)
        var r: Result<PlayerService.Companion.Added>? = null
        onMain { PlayerService.addAll(ctx, listOf(txt("1.txt", "Раз и два."), Uri.fromFile(pipe))) { r = it } }
        try {
            waitFor("первый скопирован", 5000) { copies().size == 2 + 1 }   // копия открытой, копия первого и начатая второго
            val at = entry().pausedAt
            waitFor("место пишется", 20_000) { entry().pausedAt > at }
            assertNull(r)
            val t = SystemClock.elapsedRealtime()
            open(file("b.fb2", "Другая"))
            assertTrue("другая ждала пачку", SystemClock.elapsedRealtime() - t < 10_000)
            assertTrue("$r", r!!.exceptionOrNull() is InterruptedException)
        } finally { java.io.RandomAccessFile(pipe, "rw").close() }
        waitFor("копии пачки убраны", 5000) { copies() == PlayerService.store(ctx).all().map { it.uri }.toSet() }
        assertEquals(setOf("Туман", "Другая"), PlayerService.store(ctx).all().map { it.title }.toSet())
    }

    /** Пачка повисла, те же файлы выбрали снова. Первая просыпается, пока вторая еще копирует: общий файл цел, а взятое только первой убирает вторая. */
    @Test fun queuePickedAgainWhileFirstHangs() {
        val a = txt("1.txt", "Раз и два."); val x = txt("0.txt", "Только в первой.")
        val pipes = listOf("2.txt", "3.txt").map { n -> File(books, n).also { android.system.Os.mkfifo(it.path, 384) } }
        val got = CopyOnWriteArrayList<Result<PlayerService.Companion.Added>>()
        onMain { PlayerService.addAll(ctx, listOf(x, a, Uri.fromFile(pipes[0]))) { got += it } }
        try {
            waitFor("первая висит", 5000) { copies().size == 3 }
            onMain { PlayerService.addAll(ctx, listOf(a, Uri.fromFile(pipes[1]))) { got += it } }
            assertTrue(got.single().exceptionOrNull() is InterruptedException)
            waitFor("вторая висит", 5000) { copies().size == 4 }
        } finally { java.io.RandomAccessFile(pipes[0], "rw").close() }
        try {
            waitFor("первая кончилась", 5000) { copies().count { it.endsWith(".tmp") } == 1 }
            Thread.sleep(500)
            assertEquals("копии первой не тронуты", 2, copies().count { it.endsWith(".txt") }); assertEquals(1, got.size)
        } finally { java.io.RandomAccessFile(pipes[1], "rw").close() }
        waitFor("вторая в списке", 5000) { got.size == 2 }
        val all = PlayerService.store(ctx).all()
        assertEquals(listOf("1", "3"), all.sortedBy { it.order }.map { it.title }); assertEquals(all.map { it.uri }.toSet(), copies())
    }

    /** Файл по прежнему uri сменился, а список не записался: запись смотрит на прежнюю копию, и та цела. */
    @Test fun queueKeepsOldCopyWhenNotSaved() {
        val old = queue(txt("1.txt", "Раз и два."), txt("2.txt", "Три и четыре."))
        val was = copies(); val wall = File(books, "wall").apply { writeText("") }
        PlayerService.storeFileForTest = File(wall, "books.json")
        var r: Result<PlayerService.Companion.Added>? = null
        onMain { PlayerService.addAll(ctx, listOf(txt("1.txt", "Другое."), txt("2.txt", "Тоже другое."))) { r = it } }
        waitFor("не записалось") { r != null }
        assertTrue("$r", r!!.exceptionOrNull() is java.io.IOException)
        PlayerService.storeFileForTest = storeFile
        assertEquals(was, copies()); assertEquals("Раз и два.", File(Uri.parse(old[0].uri).path!!).readText())
    }

    /** Один файл выбрали дважды под разными именами, и он же открыт: запись одна, лишних копий нет, прежняя закрыта - ее место
     * писалось бы в никуда. */
    @Test fun queueSameFileOnce() {
        open(txt("а.txt", "Раз и два. Три и четыре."))
        var r: Result<PlayerService.Companion.Added>? = null
        onMain { PlayerService.addAll(ctx, listOf(txt("0.txt", "Пять."), txt("1.txt", "Раз и два. Три и четыре."), txt("2.txt", "Раз и два. Три и четыре."))) { r = it } }
        waitFor("пачка") { r != null }
        val all = PlayerService.store(ctx).all()
        assertEquals(2, all.size); assertEquals(all.map { it.uri }.toSet(), copies()); assertNull(now.uri)
    }

    /** Место на диске кончилось, список книг не записать: книга все равно открывается, а "Убрать" удаляет ее копию и не роняет процесс. */
    @Test fun fullDiskOpensAndRemoves() {
        books.mkdirs(); val wall = File(books, "wall").apply { writeText("") }
        PlayerService.storeFileForTest = File(wall, "books.json")
        open(); playTo()
        val uri = Uri.parse(now.uri)
        assertEquals(setOf("$uri"), copies())
        PlayerService.remove(ctx, uri)
        waitFor("копии нет", 5000) { copies().isEmpty() }
        val done = CountDownLatch(1); PlayerService.ioForTest { done.countDown() }
        assertTrue("поток файлов жив", done.await(5, TimeUnit.SECONDS)); assertNull(now.uri)
    }

    /** Книга и свой текст в списке, а записать его больше нельзя: файлы целы; диск полон - копии книги нет, свой текст цел все равно. */
    @Test fun removeKeepsFilesWithoutList() {
        val dir = File(ctx.cacheDir, "test-store").apply { mkdirs() }; val words = "Свой текст, другого такого нет."
        PlayerService.storeFileForTest = File(dir, "books.json")
        try {
            open(); playTo(); val uri = Uri.parse(now.uri); val own = BookFiles.addText(ctx, words); val store = PlayerService.store(ctx)
            store.put(BookEntry("$own", "Свой", "", 0, 1, emptyList(), null, false, emptyList())); waitFor("книга в списке", 5000) { store.get("$uri") != null }
            fun remove(): Boolean { var ok: Boolean? = null; PlayerService.remove(ctx, listOf(uri, own)) { ok = it.isSuccess }; waitFor("убрали или сказали", 10_000) { ok != null }; return ok!! }
            assertTrue(dir.setWritable(false))
            assertFalse(remove()); assertNull(now.uri); assertEquals("место есть: файлы целы", setOf("$uri", "$own"), copies())
            PlayerService.fullForTest = true
            assertFalse(remove()); assertEquals("диск полон", setOf("$own"), copies()); assertEquals(words, File(own.path!!).readText())
            assertTrue(dir.setWritable(true)); assertTrue(remove()); assertEquals(emptySet<String>(), copies()); assertNull(store.get("$own"))
        } finally { PlayerService.fullForTest = false; dir.setWritable(true); PlayerService.storeFileForTest = storeFile; dir.deleteRecursively() }
    }

    @Test fun artworkFollowsIllustrations() {
        openPictures()
        assertNull(now.image)
        val img = doc.images.keys.max()
        send(PlayerService.SEEK, doc.length - 2)
        waitFor("иллюстрация держится после своего абзаца", 5000) { blue(art()) }
        assertEquals(doc.images[img], now.image)
        send(PlayerService.SEEK, 0)
        waitFor("до картинки - обложка", 5000) { red(art()) }
        PlayerPrefs(ctx).illustrationArtwork = false
        send(PlayerService.SEEK, doc.length - 2); Thread.sleep(500)
        assertTrue("выключено: обложка", red(art()))
        assertEquals("экрану книги иллюстрация нужна все равно", doc.images[img], now.image)
    }
}
