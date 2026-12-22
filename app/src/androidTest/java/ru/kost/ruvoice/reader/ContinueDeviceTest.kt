package ru.kost.ruvoice.reader

import android.content.Intent
import android.content.pm.ShortcutManager
import android.net.Uri
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import java.io.File

/** Ярлык "Продолжить книгу" значка "RuVoice Книги". */
@RunWith(AndroidJUnit4::class)
class ContinueDeviceTest : BookScreen() {
    private inline fun <reified A> top(): A? = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<A>().firstOrNull() }

    @After fun close() {
        main { for (s in listOf(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)) ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(s).toList().forEach { it.finish() } }
        ins.waitForIdleSync()
    }

    /** Нажать ярлык: намерение берется из него самого, флаги - как у лаунчера. */
    private fun press() {
        val s = ctx.getSystemService(ShortcutManager::class.java).manifestShortcuts.single { it.id == "continue" }
        assertEquals(ctx.packageName + ".Books", s.activity!!.className)
        assertEquals(ctx.getString(R.string.books_continue), s.shortLabel.toString())
        // у ярлыка из манифеста getIntent() приложению намерения не отдает: собрать то же, что в shortcuts.xml
        ctx.startActivity(Intent("ru.kost.ruvoice.CONTINUE").setClassName(ctx, "ru.kost.ruvoice.reader.ReaderActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    private fun closed(name: String, title: String): Uri {
        PlayerService.open(ctx, file(name, fb2(title, listOf(paras(12), paras(12, seed = 3)))), null, false)
        waitFor("открыта $title") { now.uri != null && PlayerService.doc?.title == title }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        return Uri.parse(store.all().first { it.title == title }.uri)
    }

    /** Читает последнюю открытую с ее места; второй раз - ничего не обрывает. */
    @Test fun readsLastFromItsPlace() {
        val a = closed("a.fb2", "Старый мост"); closed("b.fb2", "Туман")
        val at = store.get(a.toString())!!.length / 2
        store.update(a.toString()) { it.copy(openedAt = System.currentTimeMillis() + 1000, position = at) }
        store.put(store.get(a.toString())!!.copy(uri = PlayerRules.LOST + "x", title = "Без файла", openedAt = System.currentTimeMillis() + 2000))
        states.clear(); press()
        waitFor("читает", 90_000) { states.any { it.playing && it.wordEnd > it.offset } }
        assertEquals(a.toString(), now.uri)
        assertTrue("не с места: ${now.offset}", states.first { it.wordEnd > it.offset }.offset in at - 200..at + 200)
        waitFor("страница") { top<ReaderActivity>()?.pv?.page != null }
        val n = states.size; press(); Thread.sleep(1500)
        assertTrue("оборвалось", states.drop(n).all { it.playing && it.offset >= at - 200 })
    }

    /** Файла последней книги нет: экран говорит, почему тихо. */
    @Test fun lostFileSaysWhy() {
        File(closed("a.fb2", "Старый мост").path!!).delete()
        press()
        waitFor("причина") { top<ReaderActivity>()?.let { a -> main { a.findViewById<View>(R.id.toBooks).isShown } } == true }
        assertTrue(states.none { it.playing && it.uri != null })
        assertEquals("запись цела", 1, store.all().size)
    }

    @Test fun emptyListInvites() {
        press()
        waitFor("список") { top<BooksActivity>()?.let { a -> main { a.findViewById<View>(R.id.open).isShown } } == true }
        assertTrue(states.none { it.playing })
    }
}
