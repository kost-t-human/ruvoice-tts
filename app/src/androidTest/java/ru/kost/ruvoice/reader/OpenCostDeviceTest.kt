package ru.kost.ruvoice.reader

import android.net.Uri
import android.os.SystemClock
import android.text.TextPaint
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.book.BookCache
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.SpeechListener
import ru.kost.ruvoice.player.SpeechLoop
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Сколько ждать первую страницу: txt в [mb] мегабайт (-e mb 1,20), разбор, из кэша, верстка рядом с загрузкой голоса и без нее. -e bench 1 */
@RunWith(AndroidJUnit4::class)
class OpenCostDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private fun out(s: String) { Log.i("RuVoiceTest", s); println(s) }

    private fun firstPage(doc: BookDoc, at: Int): Long {
        val done = CountDownLatch(1); val t = SystemClock.elapsedRealtime(); lateinit var bp: BookPages
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            bp = BookPages(doc, 620, 1300, ReadingPrefs(ctx), TextPaint(TextPaint.ANTI_ALIAS_FLAG), { if (bp.pageAt(at) != null) done.countDown() }); bp.pageAt(at)
        }
        done.await(60, TimeUnit.SECONDS); return (SystemClock.elapsedRealtime() - t).also { bp.close(); Thread.sleep(300) }
    }

    @Test fun open() {
        assumeTrue(args.getString("bench") == "1")
        val words = "Поздним вечером старый смотритель запер ворота над рекой поднимался туман и лодки у причала было уже не различить собака лаяла у сарая хозяйка зажгла лампу".split(' ')
        for (mb in args.getString("mb", "1,20").split(',').map { it.toInt() }) {
            val f = File(ctx.filesDir, "books/bench-open-$mb.txt").apply { parentFile!!.mkdirs() }
            try {
                val r = java.util.Random(1)
                f.bufferedWriter(charset("windows-1251")).use { w ->
                    var n = 0; var k = 0
                    while (n < mb shl 20) { val s = (if (k++ % 400 == 0) "Глава ${k / 400 + 1}\n\n" else "") + List(12 + r.nextInt(60)) { words[r.nextInt(words.size)].lowercase() + if (it % 11 == 10) "." else "" }.joinToString(" ") + ".\n"; w.write(s); n += s.length }
                }
                val uri = Uri.fromFile(f)
                fun load(): Pair<BookDoc, Long> { val t = SystemClock.elapsedRealtime(); val b = BookFiles.load(ctx, uri, "bench"); return (b.doc to SystemClock.elapsedRealtime() - t).also { b.close() } }
                val (doc, a) = load(); val (_, b) = load(); val (_, c) = load()
                val mid = doc.length / 2
                out("BENCH $mb МБ: разбор $a мс, из кэша $b и $c мс, глав ${doc.chapters.size}, страница ${firstPage(doc, 0)}, в середине ${firstPage(doc, mid)}, еще раз ${firstPage(doc, mid)} мс")
                val quiet = object : SpeechListener {
                    override fun onWord(bookStart: Int, bookEnd: Int) {}
                    override fun onSentence(bookStart: Int, bookEnd: Int) {}
                    override fun onProgress(chars: Int, audioMs: Long) {}
                    override fun onEnd() {}
                    override fun onError(e: Throwable) {}
                }
                ru.kost.ruvoice.SileroModels.player(ctx).release(); ru.kost.ruvoice.SileroModels.shared(ctx).release()
                val l = SpeechLoop(ctx, doc, PlayerPrefs(ctx), { emptyList() }, quiet)
                l.preload(); out("BENCH $mb МБ: страница рядом с загрузкой голоса ${firstPage(doc, mid)} мс"); l.stop()
            } finally { f.delete(); File(ctx.cacheDir, "books").let { d -> val mine = BookCache.file(d, Uri.fromFile(f).toString(), "").name.removeSuffix(".bin"); d.listFiles()?.filter { it.name.startsWith(mine) }?.forEach { it.delete() } } }
        }
    }
}
