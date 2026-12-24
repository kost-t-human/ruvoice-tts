package ru.kost.ruvoice.reader

import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** Замер плавности листания: `-e perf 1` (еще `-e size 30`, `-e paper 1` - с картинкой под страницей), только на сборке с -Pbench (отладочная рисует в разы дольше). По каждой анимации касанием и
 *  пальцем и по свитку: кадры (мс до сдачи кадра), сколько из них позже срока, на сколько кадров картинка вставала. Метка PROBE. */
@RunWith(AndroidJUnit4::class)
class TurnPerfTest : BookScreen() {
    private class Frame(val vsync: Long, val total: Long, val ui: Long, val draw: Long, val render: Long, val gpu: Long, val parts: List<Long>)
    private val frames = CopyOnWriteArrayList<Frame>()
    private lateinit var a: ReaderActivity
    private val period by lazy { 1e9 / main { @Suppress("DEPRECATION") a.windowManager.defaultDisplay.refreshRate } }

    private fun send(act: Int, x: Float, y: Float, down: Long, at: Long) =
        MotionEvent.obtain(down, at, act, x, y, 0).let { it.source = InputDevice.SOURCE_TOUCHSCREEN; ins.uiAutomation.injectInputEvent(it, false); it.recycle() }
    private fun point(x: Float, y: Float) = main { IntArray(2).also(a.pv::getLocationOnScreen).let { (l, t) -> l + a.pv.width * x to t + a.pv.height * y } }
    private fun tap(x: Float) { val (px, py) = point(x, 0.5f); val t = SystemClock.uptimeMillis(); send(MotionEvent.ACTION_DOWN, px, py, t, t); SystemClock.sleep(40); send(MotionEvent.ACTION_UP, px, py, t, SystemClock.uptimeMillis()) }
    /** Палец с настоящей скоростью, событие на каждые 8 мс. */
    private fun drag(x0: Float, y0: Float, x1: Float, y1: Float, ms: Long) {
        val (ax, ay) = point(x0, y0); val (bx, by) = point(x1, y1); val t = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, ax, ay, t, t)
        while (true) { SystemClock.sleep(8); val now = SystemClock.uptimeMillis(); val k = ((now - t).toFloat() / ms).coerceAtMost(1f); send(if (k < 1f) MotionEvent.ACTION_MOVE else MotionEvent.ACTION_UP, ax + (bx - ax) * k, ay + (by - ay) * k, t, now); if (k == 1f) return }
    }

    private fun measure(name: String, times: Int = 8, rest: Long = 700, act: (Int) -> Unit) {
        val runs = ArrayList<List<Frame>>()
        for (i in 0 until times) { SystemClock.sleep(rest); frames.clear(); act(i); SystemClock.sleep(rest); runs += frames.sortedBy { it.vsync } }
        val all = runs.flatten(); if (all.isEmpty()) { say("$name: кадров нет"); return }
        val t = all.map { it.total / 1e6 }.sorted(); val u = all.map { it.ui / 1e6 }.sorted(); val g = all.map { it.gpu / 1e6 }.sorted(); val d = all.map { it.draw / 1e6 }.sorted(); val c = all.map { it.render / 1e6 }.sorted()
        // между соседними кадрами одного движения; разрыв больше 100 мс - это уже пауза между движениями
        val gaps = runs.flatMap { r -> r.zipWithNext { x, y -> (y.vsync - x.vsync) / period }.filter { it * period < 1e8 } }.map { Math.round(it) - 1 }
        fun List<Double>.at(k: Double) = "%.1f".format(this[((size - 1) * k).toInt()])
        say("$name: кадров ${all.size}, мс p50 ${t.at(0.5)} p90 ${t.at(0.9)} p99 ${t.at(0.99)} макс ${t.at(1.0)}; главный поток p50 ${u.at(0.5)} p90 ${u.at(0.9)} макс ${u.at(1.0)}; из него рисует p50 ${d.at(0.5)} p90 ${d.at(0.9)}; поток отрисовки p50 ${c.at(0.5)} p90 ${c.at(0.9)}; GPU p50 ${g.at(0.5)} p90 ${g.at(0.9)}; " +
            "дольше ${"%.1f".format(period / 1e6)} мс: ${all.count { it.total > period }}; пропущено ${gaps.sum()} (подряд до ${gaps.maxOrNull() ?: 0}); первый кадр ${runs.mapNotNull { r -> r.firstOrNull()?.let { it.total / 1e6 } }.sorted().at(0.5)}")
        say("$name, самые долгие: ${worst(runs)}")
    }
    /** Три кадра, дольше всего занявшие главный поток: в котором движении, каким по счету и на чем стояли. */
    private fun worst(runs: List<List<Frame>>) = runs.flatMapIndexed { i, r -> r.mapIndexed { k, f -> Triple(i, k, f) } }.sortedByDescending { it.third.ui }.take(3)
        .joinToString("; ") { (i, k, f) -> "движение $i кадр $k из ${runs[i].size}: ждал, касание, анимация, верстка, рисование ${f.parts.map { it / 1_000_000 }}, до видеокарты ${f.render / 1_000_000}" }
    private fun say(s: String) { Log.i("PROBE", s) }

    @Test fun turns() {
        val args = InstrumentationRegistry.getArguments(); assumeTrue(args.getString("perf") != null)
        say("отладочная: ${ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0}")
        val r = ReadingPrefs(ctx); args.getString("size")?.let { r.fontSizeSp = it.toFloat() }
        args.getString("theme")?.let { r.theme = ReaderTheme.valueOf(it) }
        val papers = java.io.File(ctx.cacheDir, "papers-test"); if (args.getString("paper") != null) {
            Paper.testDir = papers; val k = java.util.Random(1)
            val pic = android.graphics.Bitmap.createBitmap(540, 1200, android.graphics.Bitmap.Config.ARGB_8888).apply { setPixels(IntArray(540 * 1200) { val v = 170 + k.nextInt(60); (0xFF shl 24) or (v shl 16) or (v - 20 shl 8) or (v - 60) }, 0, 540, 0, 0, 540, 1200) }
            r.paperDay = Paper.add(ctx, papers, file("узор.png", java.io.ByteArrayOutputStream().also { pic.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()), emptySet())
        }
        val uri = file("perf.fb2", fb2("Замер", listOf(paras(400, 6), paras(100, 6))))
        val thread = HandlerThread("frames").apply { start() }
        val take = Window.OnFrameMetricsAvailableListener { _, m, _ ->
            fun v(k: Int) = m.getMetric(k)
            frames += Frame(v(FrameMetrics.INTENDED_VSYNC_TIMESTAMP), v(FrameMetrics.TOTAL_DURATION), listOf(FrameMetrics.UNKNOWN_DELAY_DURATION, FrameMetrics.INPUT_HANDLING_DURATION, FrameMetrics.ANIMATION_DURATION, FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.DRAW_DURATION).sumOf(::v), v(FrameMetrics.DRAW_DURATION), v(FrameMetrics.SYNC_DURATION) + v(FrameMetrics.COMMAND_ISSUE_DURATION),
                if (android.os.Build.VERSION.SDK_INT >= 31) v(FrameMetrics.GPU_DURATION) else 0,
                listOf(FrameMetrics.UNKNOWN_DELAY_DURATION, FrameMetrics.INPUT_HANDLING_DURATION, FrameMetrics.ANIMATION_DURATION, FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.DRAW_DURATION).map(::v))
        }
        fun open(test: () -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
            sc.onActivity { a = it; it.window.addOnFrameMetricsAvailableListener(take, Handler(thread.looper)) }
            waitFor("сверстано") { main { a.pv.page != null && !a.pv.book!!.estimated() } }
            main { val to = a.pv.book!!.length / 3; if (a.pv.scroll) a.pv.reveal(to, byVoice = false) else a.pv.page = a.pv.book!!.pageAt(to) }; SystemClock.sleep(1500)
            test()
        }
        try {
            open {
                say("сама смена страницы, мс: " + (0 until 12).map { i -> SystemClock.sleep(600); main { val t = System.nanoTime(); a.pv.onZone!!(if (i % 2 == 0) Zone.NEXT else Zone.PREV); "%.1f".format((System.nanoTime() - t) / 1e6) } })
                for (look in args.getString("look")?.split(".")?.map(TurnLook::valueOf) ?: TurnLook.entries.toList()) {
                    r.turnLook = TurnLook.NONE; main { a.pv.page = a.pv.book!!.pageAt(a.pv.book!!.length / 3) }   // подряд уходят далеко вперед
                    r.turnLook = look
                    repeat(3) { tap(0.9f); SystemClock.sleep(600) }   // разогреть
                    // как читают: страницу листают раз в полминуты, и видеокарта за это время свою память уже отдала
                    if (args.getString("slow") != null) { measure("$look, палец после паузы", rest = 6500) { if (it % 2 == 0) drag(0.85f, 0.5f, 0.15f, 0.5f, 450) else drag(0.15f, 0.5f, 0.85f, 0.5f, 450) }; continue }
                    measure("$look, касание") { tap(if (it % 2 == 0) 0.9f else 0.1f) }
                    measure("$look, касания подряд") { repeat(4) { tap(0.9f); SystemClock.sleep(160) } }
                    measure("$look, палец") { if (it % 2 == 0) drag(0.85f, 0.5f, 0.15f, 0.5f, 450) else drag(0.15f, 0.5f, 0.85f, 0.5f, 450) }
                }
            }
            r.scroll = true
            if (args.getString("look") == null || args.getString("scroll") != null) open {
                measure("свиток, палец") { if (it % 2 == 0) drag(0.5f, 0.8f, 0.5f, 0.25f, 600) else drag(0.5f, 0.25f, 0.5f, 0.8f, 600) }
                measure("свиток, бросок", rest = 1800) { drag(0.5f, 0.8f, 0.5f, 0.3f, 120) }
                measure("свиток, касание") { tap(if (it % 2 == 0) 0.9f else 0.1f) }
            }
        } finally { thread.quitSafely(); Paper.testDir = null; papers.deleteRecursively() }
    }
}
