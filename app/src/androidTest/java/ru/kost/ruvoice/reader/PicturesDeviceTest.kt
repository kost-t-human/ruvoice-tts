package ru.kost.ruvoice.reader

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.PlayerService
import java.io.ByteArrayOutputStream

/** Обложка в "О книге" и просмотр картинок книги по очереди: у открытой книги и у той, которую не открывали. */
@RunWith(AndroidJUnit4::class)
class PicturesDeviceTest : BookScreen() {
    private fun bin(id: String, color: Int) = "<binary id=\"$id\" content-type=\"image/png\">" + Base64.encodeToString(ByteArrayOutputStream().also {
        Bitmap.createBitmap(400, 600, Bitmap.Config.RGB_565).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 90, it) }.toByteArray(), Base64.NO_WRAP) + "</binary>"
    private fun book(cover: Boolean) = fb2("Картинки", listOf(listOf("Начало.", "<image l:href=\"#a.png\" alt=\"Карта острова\"/>") + paras(6) + "<image l:href=\"#b.png\"/>" + paras(3)), extra = bin("c.png", Color.RED) + bin("a.png", Color.GREEN) + bin("b.png", Color.BLUE))
        .let { if (cover) it.replace("</lang>", "</lang><coverpage><image l:href=\"#c.png\"/></coverpage>") else it }
        .replace("</title-info>", "<annotation>" + (1..30).joinToString("") { "<p>Абзац описания номер $it.</p><empty-line/>" } + "</annotation></title-info>")
    private fun top() = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }
    private fun view(): ImageActivity { waitFor("просмотр") { (top() as? ImageActivity)?.picture?.zoom != null }; return top() as ImageActivity }
    private fun ImageActivity.said() = main { picture.contentDescription.toString() }
    private fun ImageActivity.press(id: Int) = main { findViewById<View>(id).run { assertTrue(isShown); performClick() } }
    private fun ImageActivity.has(id: Int) = main { findViewById<View>(id).isShown }
    private val two get() = ctx.getString(R.string.book_illustration) + ctx.getString(R.string.list_comma) + ctx.getString(R.string.picture_place, 2, 2)
    private val one get() = ctx.getString(R.string.reader_image_alt, "Карта острова") + ctx.getString(R.string.list_comma) + ctx.getString(R.string.picture_place, 1, 2)

    /** Книгу не открывали: обложка сразу, соседние картинки - когда она прочтется; поворот их не теряет. */
    @Test fun closedBook() {
        val uri = file("p.fb2", book(cover = true)).toString()
        val i = android.content.Intent(ctx, ImageActivity::class.java).putExtra("uri", uri)
        ActivityScenario.launch<ImageActivity>(i).use { sc ->
            var a = view(); assertEquals(ctx.getString(R.string.about_cover), a.said()); assertTrue(!a.has(R.id.previous))
            waitFor("книга прочлась", 30_000) { a.has(R.id.next) }
            if (android.os.Build.VERSION.SDK_INT >= 26) main { a.findViewById<View>(R.id.zoomIn).run {
                val t = android.os.SystemClock.uptimeMillis(); for (what in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_CANCEL)) android.view.MotionEvent.obtain(t, t, what, 5f, 5f, 0).let { dispatchTouchEvent(it); it.recycle() }
                assertEquals("подсказка по долгому нажатию", ctx.getString(R.string.reader_zoom_in), "$tooltipText")
            } }
            a.press(R.id.next); assertEquals(one, a.said()); a.press(R.id.next); assertEquals(two, a.said()); assertTrue(!a.has(R.id.next)); assertTrue("книга в плеере не открыта", PlayerService.doc == null)
            sc.recreate(); a = view(); waitFor("та же картинка") { a.said() == two && a.has(R.id.previous) }
            // пальцем: вправо - прежняя
            val r = main { IntArray(2).also(a.picture::getLocationOnScreen).let { p -> listOf(p[0] + a.picture.width * 0.2f, p[0] + a.picture.width * 0.9f, p[1] + a.picture.height * 0.4f) } }
            ins.uiAutomation.executeShellCommand("input swipe ${r[0].toInt()} ${r[2].toInt()} ${r[1].toInt()} ${r[2].toInt()} 120").close(); waitFor("провели") { a.said() == one }
        }
    }

    /** Обложки нет: в окне первая картинка, и сказано, что это она; второй раз она в просмотре не стоит. Описание свернуто. */
    @Test fun aboutShowsFirstPicture() {
        val uri = file("p.fb2", book(cover = false)).toString()
        ActivityScenario.launch(BooksActivity::class.java).use { sc ->
            lateinit var b: BooksActivity; sc.onActivity { b = it }
            if (android.os.Build.VERSION.SDK_INT >= 26) for (id in listOf(R.id.shelfFilter, R.id.libraryBy, R.id.shelfSort)) main { b.findViewById<View>(R.id.library).findViewById<View>(id).run { assertTrue(!tooltipText.isNullOrEmpty()); assertEquals("$contentDescription", "$tooltipText") } }
            val i = AboutDialog.read(b, uri); assertTrue(i.cover != null && !i.named)
            val d = main { AboutDialog.show(b, i, "Картинки", "Петров", {}) }
            val text = main { d.findViewById<TextView>(R.id.aboutText) }
            waitFor("свернуто") { main { d.findViewById<View>(R.id.aboutMore).isShown && text.maxLines == 3 } }; assertTrue("пустых строк нет", "\n\n" !in text.text)
            seen(withText(R.string.about_picture), isDialog()); tapOn(withText(R.string.about_more), isDialog()); waitFor("целиком") { main { text.lineCount >= 30 && !d.findViewById<View>(R.id.aboutMore).isShown } }
            main { d.findViewById<View>(R.id.aboutPicture).performClick() }
            val a = view(); waitFor("первая из двух", 30_000) { a.said() == one && a.has(R.id.next) && !a.has(R.id.previous) }
            a.press(R.id.close); waitFor("список") { top() is BooksActivity }; main { d.dismiss() }
        }
    }
}
