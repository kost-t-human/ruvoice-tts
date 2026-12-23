package ru.kost.ruvoice.player

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.reader.BookScreen
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Книга в шторке, когда плеера нет: система поднимает сервис браузером и спрашивает последнюю. */
@RunWith(AndroidJUnit4::class)
class ResumptionDeviceTest : BookScreen() {
    private fun entry(uri: String, title: String, author: String, at: Long) = BookEntry(uri, title, author, 10, at, emptyList(), null, false, emptyList(), length = 1000)

    private fun <T> browse(f: (MediaBrowser) -> T): T {
        val b = MediaBrowser.Builder(ctx, SessionToken(ctx, ComponentName(ctx, PlayerService::class.java))).buildAsync().get(30, TimeUnit.SECONDS)
        try { return f(b) } finally { main { b.release() } }
    }
    /** Тот же вопрос, что задает шторка; null - отказ. */
    private fun recent(b: MediaBrowser): MediaItem? = main { b.getChildren("androidx.media3.session.recent.root", 0, 1, null) }.get(10, TimeUnit.SECONDS)
        .let { r -> if (r.resultCode == LibraryResult.RESULT_SUCCESS) r.value!!.single() else null }

    @Test fun lastBookWithoutOpeningIt() {
        assertFalse(PlayerService.runningForTest)
        store.put(entry("content://b", "Туман", "Петров", 2000)); store.put(entry("content://a", "Старый мост", "", 1000))
        store.put(entry(PlayerRules.LOST + "x", "Без файла", "Петров", 3000))
        browse { b ->
            val m = recent(b)!!
            assertEquals("content://b", m.mediaId)
            assertEquals("Туман", m.mediaMetadata.title.toString()); assertEquals(ctx.getString(R.string.books_percent, 1) + " · Петров", m.mediaMetadata.artist.toString()); assertNull(m.mediaMetadata.artworkData)
            PlayerService.remove(ctx, Uri.parse("content://b"))
            waitFor("убрана") { store.all().size == 2 }
            recent(b)!!.mediaMetadata.run { assertEquals("Старый мост", title.toString()); assertEquals("автора нет", ctx.getString(R.string.books_percent, 1), artist.toString()) }
            assertNull("книга открыта ради карточки", PlayerService.selfForTest!!.run { bookUri ?: loop })
            assertEquals(Player.STATE_IDLE, main { b.playbackState }); assertTrue(states.none { it.uri != null || it.playing })
        }
        waitFor("сервис ушел") { !PlayerService.runningForTest }
    }

    @Test fun emptyListIsRefusal() = browse { b ->
        assertNull(recent(b)); assertNull(recent(b))
        assertTrue(PlayerService.runningForTest && main { b.isConnected })
        main { b.play() }; Thread.sleep(500)
        // у самого контроллера playWhenReady после play остается true: сервису нечего менять, и ответа с состоянием нет
        assertFalse(main { PlayerService.selfForTest!!.wantsPlay })
    }

    /** media3 пускает назвавшегося шторкой мимо onConnect: пока он подключен, карточка молчит. */
    @Test fun impostorIsNoticed() = browse { _ ->
        val shade = "com.android.systemui"; val uid = ctx.packageManager.getApplicationInfo(shade, 0).uid; val app = android.os.Process.myUid()
        fun c(pkg: String, uid: Int) = MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, -1, uid, 0, 0, true, Bundle.EMPTY, false)
        fun found(vararg l: MediaSession.ControllerInfo) = main { PlayerService.selfForTest!!.impostor(l.toList()) }
        assertFalse(found()); assertFalse(found(c(shade, uid), c(ctx.packageName, app), c("com.android.bluetooth", 1002))); assertFalse(found(c(shade, 1_000_000 + uid)))
        assertTrue(found(c(shade, app + 1))); assertTrue(found(c(shade, uid), c(shade, app + 1))); assertTrue(found(c(shade, -1)))
        assertFalse("настоящие подключения этого телефона", main { PlayerService.selfForTest!!.run { impostor(onGetSession(c(ctx.packageName, app)).connectedControllers) } })
    }

    /** Каталог - только своим и шторке; назваться шторкой мало, смотрим uid. */
    @Test fun strangersHaveNoLibrary() = browse { _ ->
        val shade = "com.android.systemui"; val uid = ctx.packageManager.getApplicationInfo(shade, 0).uid
        fun commands(pkg: String, uid: Int, trusted: Boolean = true) = main { PlayerService.connectForTest(MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, 1, uid, 1, 0, trusted, Bundle.EMPTY, false)) }
        val library = listOf(SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT, SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN, SessionCommand.COMMAND_CODE_LIBRARY_SUBSCRIBE,
            SessionCommand.COMMAND_CODE_LIBRARY_GET_ITEM, SessionCommand.COMMAND_CODE_LIBRARY_SEARCH)
        val chapter = SessionCommand(PlayerService.CHAPTER, Bundle.EMPTY)
        for (c in listOf(commands(shade, uid), commands(shade, 10 * 100_000 + uid % 100_000)))   // и у второго пользователя телефона
            assertTrue(library.all { c.availableSessionCommands.contains(it) } && c.availableSessionCommands.contains(chapter))
        val app = android.os.Process.myUid()
        for (c in listOf(commands("com.android.bluetooth", 1002), commands(shade, app + 1), commands(shade, 100_000 + app), commands(shade, 1), commands(shade, -1), commands("ru.kost.ruvoice", app + 1, false))) {
            assertTrue(library.none { c.availableSessionCommands.contains(it) }); assertFalse(c.availableSessionCommands.contains(chapter))
            assertTrue("играть и пауза", c.isAccepted && c.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
            assertTrue("закладка", c.availableSessionCommands.contains(SessionCommand(PlayerService.MARK, Bundle.EMPTY)))
        }
    }

    /** После остановки книги карточка с ее обложкой; у книги без обложки чужой нет, убрали книгу - картинки не осталось. */
    @Test fun coverIsKeptWithBook() {
        val png = Bitmap.createBitmap(900, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.let { p -> ByteArrayOutputStream().also { p.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }
        val red = fb2("Мост", listOf(paras(3)), extra = "<binary id=\"c\" content-type=\"image/png\">${Base64.encodeToString(png, Base64.DEFAULT)}</binary>")
            .replace("<lang>", "<coverpage><image l:href=\"#c\"/></coverpage><lang>")
        fun opened(name: String, text: String, title: String) {
            PlayerService.open(ctx, file(name, text), null, false)
            waitFor("открыта $title") { states.lastOrNull()?.uri != null && PlayerService.doc?.title == title }
            CountDownLatch(1).let { io -> PlayerService.ioForTest { io.countDown() }; assertTrue(io.await(10, TimeUnit.SECONDS)) }
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        }
        opened("a.fb2", red, "Мост")
        val art = browse { recent(it) }!!.mediaMetadata.artworkData!!
        val pic = BitmapFactory.decodeByteArray(art, 0, art.size)
        assertTrue("${pic.width}x${pic.height}", maxOf(pic.width, pic.height) <= 512 && Color.red(pic.getPixel(9, 9)) > 200)
        opened("b.fb2", fb2("Без обложки", listOf(paras(3))), "Без обложки")
        assertNull(browse { recent(it) }!!.run { assertEquals("Без обложки", mediaMetadata.title.toString()); mediaMetadata.artworkData })
        val had = File(ctx.cacheDir, "books").listFiles()!!.filter { it.name.endsWith(".jpg") && it.readBytes().contentEquals(art) }
        assertEquals(1, had.size)
        PlayerService.remove(ctx, Uri.parse(store.all().first { it.title == "Мост" }.uri))
        waitFor("картинка удалена") { !had[0].exists() }
    }
}
