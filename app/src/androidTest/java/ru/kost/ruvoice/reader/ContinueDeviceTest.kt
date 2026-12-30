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
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import java.io.File

/** Ярлык "Продолжить книгу" значка "RuVoice Книги". */
@RunWith(AndroidJUnit4::class)
class ContinueDeviceTest : BookScreen() {
    private inline fun <reified A> top(): A? = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<A>().firstOrNull() }

    @After fun close() {
        ReaderActivity.calmForTest = null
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

    /** Второй ярлык: тем же путем, каким его откроет лаунчер. Экран закрыт наружу, намерение от своего имени. */
    private fun listen() {
        val s = ctx.getSystemService(ShortcutManager::class.java).manifestShortcuts.single { it.id == "listen" }
        assertEquals(ctx.getString(R.string.books_listen), s.shortLabel.toString()); assertTrue(s.isEnabled)
        ctx.startActivity(Intent("ru.kost.ruvoice.LISTEN").setClassName(ctx, "ru.kost.ruvoice.reader.ListenActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    /** Читает с сохраненного места, экрана книги не видно, окно ушло само; второй раз ничего не обрывает, с паузы - продолжает. */
    @Test fun listensUnseen() {
        val a = closed("a.fb2", "Старый мост"); val at = store.get("$a")!!.length / 2
        store.update("$a") { it.copy(position = at) }
        states.clear(); listen()
        waitFor("читает", 90_000) { states.any { it.playing && it.wordEnd > it.offset } }
        assertTrue("не с места", states.first { it.wordEnd > it.offset }.offset in at - 200..at + 200)
        waitFor("окно ушло") { top<ListenActivity>() == null }; assertNull("экран книги", top<ReaderActivity>())
        val n = states.size; listen(); Thread.sleep(1500)
        assertTrue("оборвалось", states.drop(n).all { it.playing }); assertNull(top<ListenActivity>())
        main { PlayerService.selfForTest!!.userPause() }; waitFor("пауза") { !now.playing }
        listen(); waitFor("с паузы") { now.playing }; waitFor("окно ушло") { top<ListenActivity>() == null }; assertNull(top<ReaderActivity>())
    }

    /** Касание уведомления и "открыть программу" от прошивки (островок Xiaomi): книга, пока она в плеере, или что выбрано; без книги - движок. */
    @Test fun noteOpensWhatChosen() {
        val app = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)!!; assertEquals(OpenActivity::class.java.name, app.component!!.className)
        ctx.startActivity(app); waitFor("без книги движок") { top<SettingsActivity>() != null }; close()
        PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(12)))), null, false); waitFor("открыта") { PlayerService.doc?.title == "Старый мост" }
        fun note() = main { PlayerService.selfForTest!!.noteForTest }.send()
        for (tap in listOf({ ctx.startActivity(app) }, ::note)) {
            PlayerPrefs(ctx).noteOpens = 0; tap(); waitFor("книга") { top<ReaderActivity>() != null }; close()
            PlayerPrefs(ctx).noteOpens = 1; tap(); waitFor("библиотека") { top<BooksActivity>() != null }; close()
            PlayerPrefs(ctx).noteOpens = 2; tap(); waitFor("движок") { top<SettingsActivity>() != null }; close()
        }
        PlayerPrefs(ctx).noteOpens = 0
    }

    /** Файла нет: экран книги говорит, почему тихо. Книг нет вовсе: список. */
    @Test fun listenShowsScreenWhenSilent() {
        File(closed("a.fb2", "Старый мост").path!!).delete()
        listen(); waitFor("причина", 14_000) { top<ReaderActivity>()?.let { a -> main { a.findViewById<View>(R.id.toBooks).isShown } } == true }
        close(); store.all().forEach { store.remove(it.uri) }; ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        listen(); waitFor("список") { top<BooksActivity>() != null }
    }

    private fun closed(name: String, title: String): Uri {
        PlayerService.open(ctx, file(name, fb2(title, listOf(paras(12), paras(12, seed = 3)))), null, false)
        waitFor("открыта $title") { states.lastOrNull()?.uri != null && PlayerService.doc?.title == title }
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

    /** Поворот, пока ждем экранного чтеца: просьба не пропадает. */
    @Test fun rotationKeepsRequest() {
        val a = closed("a.fb2", "Старый мост")
        ReaderActivity.calmForTest = 2500; states.clear(); press()
        waitFor("экран") { top<ReaderActivity>() != null }
        val old = top<ReaderActivity>()!!; main { old.recreate() }
        waitFor("новое окно") { top<ReaderActivity>().let { it != null && it !== old } }
        assertTrue("поворот опоздал", states.none { it.playing })
        waitFor("читает", 90_000) { states.any { it.playing && it.wordEnd > it.offset } }
        assertEquals(a.toString(), now.uri)
    }

    /** Список был пуст, но пока ждали, открыли книгу: ее экран не закрывается и сам не читает. */
    @Test fun newerRequestWins() {
        ctx.startActivity(view(file("a.fb2", fb2("Старый мост", listOf(paras(3))))))
        waitFor("первая") { top<ReaderActivity>()?.pv?.page != null && now.uri != null }
        store.remove(now.uri!!)
        ReaderActivity.calmForTest = 1500
        ctx.startActivity(Intent("ru.kost.ruvoice.CONTINUE").setClassName(ctx, "ru.kost.ruvoice.reader.ReaderActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(500)
        ctx.startActivity(view(file("b.fb2", fb2("Туман", listOf(paras(3))))))
        waitFor("вторая") { PlayerService.doc?.title == "Туман" }
        Thread.sleep(2500)
        assertNotNull("экран закрылся", top<ReaderActivity>()); assertFalse(now.playing)
    }
    private fun view(uri: Uri) = Intent(ctx, ReaderActivity::class.java).setData(uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Ярлык самой книги: открывает ее, а не последнюю, на своем месте и молча. Убранная без файла - список книг. */
    @Test fun pinnedBook() {
        val a = closed("a.fb2", "Старый мост"); closed("b.fb2", "Туман"); val at = store.get("$a")!!.length / 2
        store.update("$a") { it.copy(position = at) }; states.clear()
        fun press() = ctx.startActivity(ReaderActivity.pinned(ctx, a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        press(); waitFor("открыта", 60_000) { states.lastOrNull()?.uri == "$a" && top<ReaderActivity>()?.pv?.page != null }
        assertTrue("место ${now.offset}", now.offset in at - 200..at + 200); assertFalse(now.playing)
        val shown = top<ReaderActivity>()!!; main { shown.finish() }   // открытый экран держит сервис
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        store.remove("$a"); File(a.path!!).delete()
        press(); waitFor("список") { top<BooksActivity>() != null }
    }

    @Test fun emptyListInvites() {
        press()
        waitFor("список") { top<BooksActivity>()?.let { a -> main { a.findViewById<View>(R.id.open).isShown } } == true }
        assertTrue(states.none { it.playing })
    }
}
