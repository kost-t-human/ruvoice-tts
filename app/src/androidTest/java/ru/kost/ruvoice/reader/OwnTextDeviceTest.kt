package ru.kost.ruvoice.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.media3.session.SessionCommand
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.OwnText
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Текст из "Поделиться", из меню выделения и из буфера. */
@RunWith(AndroidJUnit4::class)
class OwnTextDeviceTest : BookScreen() {
    private val text = paras(12).joinToString("\n")
    private val json get() = File(ctx.cacheDir, "test-books.json").readText()
    private fun send(t: String) = Intent(Intent.ACTION_SEND).setType("text/plain").setClass(ctx, ReaderActivity::class.java).putExtra(Intent.EXTRA_TEXT, t)
    private fun process(t: String) = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").setComponent(ComponentName(ctx, "ru.kost.ruvoice.Listen"))
        .putExtra(Intent.EXTRA_PROCESS_TEXT, t as CharSequence).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    private inline fun <reified A> top(): A? = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<A>().firstOrNull() }
    private fun opened() = waitFor("открыт текст") { now.uri?.let(OwnText::mine) == true && top<ReaderActivity>()?.pv?.page != null }

    /** Активность, поднятую не сценарием, закрыть: она держит сервис. */
    @After fun close() {
        main { for (s in listOf(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)) ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(s).toList().forEach { it.finish() } }
        ins.waitForIdleSync()
    }

    @Test fun sharedTextOpensSilentlyOnceAndLeavesNoWords() {
        ActivityScenario.launch<ReaderActivity>(send("\"$text\"\n https://site.ru/a")).use { sc ->
            opened()
            assertTrue("заиграло само", states.none { it.playing })
            val e = store.all().single()
            assertEquals(text, File(Uri.parse(e.uri).path!!).readText())
            assertTrue(e.title, Regex(ctx.getString(R.string.own_text_title, "\\d\\d?\\D\\d\\d?, \\d+:\\d\\d.*")).matches(e.title))
            // закладка и место начала чтения: слов нет в записи, но они есть в окне
            sc.onActivity { it.findViewById<View>(R.id.play).performClick() }
            waitFor("слово", 90_000) { now.playing && now.wordEnd > now.offset }
            seek(500); waitFor("место") { now.offset >= 450 }
            command(PlayerService.MARK)
            waitFor("закладка") { store.all().single().run { bookmarks.size == 1 && places.isNotEmpty() && sessionStart != null } }
            sc.onActivity { it.findViewById<View>(R.id.play).performClick() }
            waitFor("пауза") { !now.playing }
            for (w in text.split(Regex("[^\\p{L}]+")).filter { it.length > 3 }) assertFalse("в записи слово $w", w in json)
            sc.onActivity { it.findViewById<View>(R.id.contents).performClick() }
            val at = store.all().single().bookmarks[0].offset
            tapOn(withText(R.string.reader_tab_marks), isDialog())
            onView(withSubstring(ReaderRules.firstWords(PlayerService.doc!!, at, 3).trimEnd('…', '.'))).inRoot(isDialog()).check(matches(isDisplayed()))
            sc.onActivity { it.closeWindows() }
            // тот же текст снова: та же запись, то же место
            val place = now.offset
            sc.onActivity { it.startActivity(send(text)) }
            Thread.sleep(1500); opened()
            assertEquals(place, now.offset); assertEquals(1, store.all().size)
            // дочитанный - с начала
            seek(text.length - 5); waitFor("конец") { BookRules.finished(store.all().single()) }
            sc.onActivity { it.startActivity(send(text)) }
            waitFor("сначала") { now.offset == 0 }
            assertFalse(now.playing); assertEquals(1, store.all().size)
        }
    }

    /** Свой текст по заголовку не делится: образец - его строка, а список книг уходит в облачную копию. */
    @Test fun ownTextIsNotSplit() {
        val lines = (1..4).flatMap { listOf("День $it") + paras(3, seed = it) }.joinToString("\n")
        ActivityScenario.launch<ReaderActivity>(send(lines)).use {
            opened(); val a = top<ReaderActivity>()!!; val doc = PlayerService.doc!!
            main { a.pv.onLongPress!!(doc.chapters[0].paras.first { "День" in it.text }.start + 1, a.pv.width / 2f, a.pv.height / 3f) }
            assertTrue("панель пуста", offers(a, android.R.string.copy)); assertFalse(offers(a, R.string.reader_head))
            main { a.closeWindows(); a.contents() }; Thread.sleep(500)
            onView(withText(R.string.reader_heads_hint)).inRoot(isDialog()).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
            main { a.closeWindows() }
        }
    }

    @Test fun selectedTextReadsAndRotationKeepsOneEntry() {
        val t = SystemClock.elapsedRealtime()
        ctx.startActivity(process(text))
        opened()
        waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        Log.i("OwnTextTest", "до первого слова ${SystemClock.elapsedRealtime() - t} мс")
        val a = top<ReaderActivity>()!!
        main { a.recreate() }
        waitFor("новое окно") { top<ReaderActivity>().let { it != null && it !== a && it.pv.page != null } }
        assertTrue(now.playing); assertEquals(1, store.all().size)
        val n = states.size; Thread.sleep(1500)
        assertTrue("чтение началось заново", states.drop(n).none { it.offset == 0 } && now.offset > 0)
        // другой текст поверх играющего без просьбы не звучит
        ctx.startActivity(send("Другой текст. Он молчит.").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("второй") { store.all().size == 2 && now.uri == store.all()[0].uri }
        assertFalse(now.playing)
    }

    /** Большая книга еще разбирается: присланный текст ее не ждет, а она в список не попадает. */
    @Test fun textDoesNotWaitForBookBeingOpened() {
        val big = file("big.fb2", fb2("Долгая книга", List(60) { paras(700, seed = it) }))
        PlayerService.open(ctx, big, null, true)
        waitFor("открывается") { now.playing && now.uri == null }
        Thread.sleep(300)
        assertNull("книга мала для теста", now.uri)
        ctx.startActivity(send(text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        opened()
        assertEquals(listOf(now.uri), store.all().map { it.uri }); assertFalse(now.playing)
    }

    /** Пока выделенный текст записывается, прислали другой: первый поверх него не открывается и не звучит. */
    @Test fun newerRequestWins() {
        val gate = CountDownLatch(1)
        PlayerService.ioForTest { gate.await(30, TimeUnit.SECONDS) }
        try {
            ctx.startActivity(process(text))
            waitFor("первый") { top<ReaderActivity>()?.kept?.adding == 1 }
            ctx.startActivity(send("Другой текст. Он молчит.").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("второй") { top<ReaderActivity>()?.kept?.adding == 2 }
        } finally { gate.countDown() }
        opened()
        Thread.sleep(1000)
        assertEquals("оба в списке", 2, store.all().size)
        assertEquals("Другой текст. Он молчит.", File(Uri.parse(now.uri).path!!).readText())
        assertTrue("зазвучало", states.none { it.playing }); assertEquals(0, top<ReaderActivity>()!!.kept.adding)
    }

    /** Передумали слушать, пока выделенный текст записывается: он открывается, но молчит. */
    @Test fun pauseBeforeTextOpens() {
        val gate = CountDownLatch(1)
        PlayerService.ioForTest { gate.await(30, TimeUnit.SECONDS) }
        try {
            ctx.startActivity(process(text))
            waitFor("пишется") { top<ReaderActivity>()?.kept?.adding == 1 }
            val a = top<ReaderActivity>()!!
            main {
                val b = a.findViewById<View>(R.id.play)
                assertEquals(ctx.getString(R.string.player_pause), b.contentDescription)
                b.performClick()
                assertEquals(ctx.getString(R.string.player_play), b.contentDescription)
            }
        } finally { gate.countDown() }
        opened()
        Thread.sleep(1500)
        assertTrue("зазвучало", states.none { it.playing }); assertEquals(1, store.all().size)
    }

    @Test fun fileBeatsCaption() {
        val i = Intent(Intent.ACTION_SEND).setType("application/x-fictionbook+xml").setClass(ctx, ReaderActivity::class.java)
            .putExtra(Intent.EXTRA_STREAM, file("a.fb2", fb2("Старый мост", listOf(paras(3))))).putExtra(Intent.EXTRA_TEXT, "Подпись к файлу")
        ActivityScenario.launch<ReaderActivity>(i).use {
            waitFor("книга") { now.uri != null }
            assertEquals(listOf("Старый мост"), store.all().map { it.title }); assertFalse(now.playing)
        }
    }

    /** "Сразу читать": присланный текст звучит, поворот второй раз не начинает, другой текст поверх играющего читается вместо него. */
    @Test fun sharedReadsAtOnceWhenAsked() {
        PlayerPrefs(ctx).readShared = true
        ctx.startActivity(send(text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        opened(); waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        val a = top<ReaderActivity>()!!; val first = now.uri
        main { a.findViewById<View>(R.id.play).performClick() }; waitFor("пауза") { !now.playing }
        main { a.recreate() }
        waitFor("новое окно") { top<ReaderActivity>().let { it != null && it !== a && it.pv.page != null } }
        Thread.sleep(1500); assertFalse("поворот прочитал заново", now.playing)
        ctx.startActivity(send(text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); waitFor("тот же текст снова читает") { now.playing && now.uri == first }
        ctx.startActivity(send("Другой текст. Он тоже звучит.").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("второй читает", 90_000) { now.uri != null && now.uri != first && now.playing && now.wordEnd > now.offset }
        assertEquals(2, store.all().size)
    }

    /** "Сразу читать" и файлы: один, пачка (первый из нее); "Открыть с помощью" молчит. */
    @Test fun sharedFilesReadAtOnceWhenAsked() {
        PlayerPrefs(ctx).readShared = true
        val one = file("a.fb2", fb2("Старый мост", listOf(paras(3))))
        val new = { i: Intent -> ctx.startActivity(i.setClass(ctx, ReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        new(Intent(Intent.ACTION_VIEW, one)); waitFor("книга") { now.uri != null }; Thread.sleep(1500); assertFalse("открыли, а не поделились", now.playing)
        new(Intent(Intent.ACTION_SEND).setType("application/x-fictionbook+xml").putExtra(Intent.EXTRA_STREAM, one)); waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        val pack = arrayListOf(file("1.txt", "Раз и два. " + paras(1)[0]), file("2.txt", "Три и четыре."))
        new(Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain").putParcelableArrayListExtra(Intent.EXTRA_STREAM, pack))
        waitFor("читает первый из пачки", 90_000) { now.playing && now.wordEnd > now.offset && PlayerService.doc?.chapters?.first()?.paras?.first()?.text?.startsWith("Раз и два.") == true }
    }

    @Test fun linkAloneMakesNoBook() {
        ctx.startActivity(process("https://site.ru/a"))
        waitFor("список") { top<BooksActivity>() != null }
        onView(withText(R.string.books_link_only)).inRoot(isDialog()).check(matches(isDisplayed()))
        assertEquals(0, store.all().size)
    }

    @Test fun pasteReadsAndRemoveDeletesText() {
        ActivityScenario.launch(BooksActivity::class.java).use { sc ->
            sc.moveToState(Lifecycle.State.RESUMED)
            val clip = ctx.getSystemService(ClipboardManager::class.java)
            waitFor("окно в фокусе") { var f = false; sc.onActivity { f = it.hasWindowFocus() }; f }
            val had = main { clip.primaryClip }
            try {
                main { clip.setPrimaryClip(ClipData.newPlainText("", " \n ")) }
                sc.onActivity { it.findViewById<View>(R.id.paste).performClick() }
                waitFor("отказ") { runCatching { onView(withId(com.google.android.material.R.id.snackbar_text)).check { v, _ -> assertEquals(ctx.getString(R.string.books_no_text), (v as TextView).text.toString()) } }.isSuccess }
                assertEquals(0, store.all().size)
                main { clip.setPrimaryClip(ClipData.newPlainText("", text)) }
                sc.onActivity { it.findViewById<View>(R.id.paste).performClick() }
                waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
            } finally { main { if (had != null) clip.setPrimaryClip(had) else clip.setPrimaryClip(ClipData.newPlainText("", "")) } }
            val uri = Uri.parse(store.all().single().uri); val f = File(uri.path!!)
            assertTrue(f.exists())
            PlayerService.remove(ctx, uri)
            waitFor("удален") { !f.exists() && store.all().isEmpty() }
        }
    }

    private fun seek(offset: Int) = PlayerService.open(ctx, Uri.parse(store.all().first().uri), offset, false)
    private fun command(name: String) {
        val link = main { PlayerLink(ctx) }
        try { main { link.run { it.sendCustomCommand(SessionCommand(name, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY) } }; Thread.sleep(500) } finally { main { link.release() } }
    }
}
