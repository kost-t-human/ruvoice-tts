package ru.kost.ruvoice

import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Чужая читалка через TextToSpeech, без звука: остановка, сброс очереди, перелистывание, отказ синтеза. Каждый кусок обязан
 * кончиться ровно одним ответом, а следующий за ним - прочитаться: без ответа читалка замолкает до перезапуска. */
@RunWith(AndroidJUnit4::class)
class ReaderClientDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val long = "Поздним вечером старый смотритель запер тяжелые ворота, а потом долго стоял у воды. Над рекой поднимался туман. Собака лаяла у сарая."
    private val short = "Утром все стихло."

    /** Один клиент и все, что ему ответили: "кусок:ответ". */
    private inner class Client {
        val said = CopyOnWriteArrayList<String>()
        private val ready = CountDownLatch(1)
        val tts = TextToSpeech(ctx, { ready.countDown() }, "ru.kost.ruvoice")
        init {
            assertTrue("движок не подключился", ready.await(60, TimeUnit.SECONDS)); tts.language = Locale("ru", "RU")
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) { said += "$id:start" }
                override fun onDone(id: String) { said += "$id:done" }
                @Deprecated("") override fun onError(id: String) { said += "$id:error" }
                override fun onError(id: String, code: Int) { said += "$id:error" }
                override fun onStop(id: String, interrupted: Boolean) { said += "$id:stop" }
            })
        }
        fun say(id: String, text: String, flush: Boolean = false) = assertEquals(TextToSpeech.SUCCESS,
            tts.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }, id))
        fun wait(what: String, sec: Int = 60): Long {
            val t = SystemClock.elapsedRealtime()
            while (what !in said) { if (SystemClock.elapsedRealtime() - t > sec * 1000) fail("нет $what: $said"); Thread.sleep(5) }
            return SystemClock.elapsedRealtime() - t
        }
        /** Ровно один конец у каждого куска. */
        fun ends(vararg ids: String) { Thread.sleep(300); for (id in ids) assertEquals("$id: $said", 1, said.count { it.startsWith("$id:") && !it.endsWith(":start") }) }
    }
    private val clients = ArrayList<Client>()
    private fun client() = Client().also { clients += it }

    @Before fun warm() { client().run { say("warm", short); wait("warm:done", 120); said.clear() } }
    @After fun close() { SileroModels.beforeMel = null; SynthJob.beforePrepare = null; clients.forEach { it.tts.shutdown() } }

    @Test fun stopThenSpeak() = clients[0].run {
        say("a", long); wait("a:start"); Thread.sleep(400); tts.stop()
        assertTrue("остановка долгая", wait("a:stop", 5) < 1000)
        say("b", short); val ms = wait("b:start"); wait("b:done"); Log.i("RuVoiceTest", "после остановки: $ms мс"); ends("a", "b")
        // остановка раньше первого звука, много раз подряд
        for (i in 0 until 10) { say("c$i", long); Thread.sleep(i * 30L); tts.stop() }
        say("d", short); wait("d:done"); ends("d")
    }

    @Test fun flushDropsQueue() = clients[0].run {
        for (i in 0..3) say("a$i", long)
        wait("a0:start"); Thread.sleep(300)
        say("b", short, flush = true); say("c", short); wait("b:done"); wait("c:done")
        ends("a0", "a1", "a2", "a3", "b", "c"); assertFalse("$said", said.any { it.startsWith("a") && it.endsWith(":done") })
        assertTrue("$said", said.indexOf("b:done") < said.indexOf("c:done"))
    }

    @Test fun fastPaging() = clients[0].run {
        for (i in 0 until 12) { say("p$i", long, flush = true); Thread.sleep(80) }
        say("last", short, flush = true); wait("last:done"); ends("last"); assertFalse("$said", said.any { it.startsWith("p") && it.endsWith(":done") })
    }

    /** Отказ синтеза: читалке отвечают, а следующий кусок, уже стоящий в очереди, и новый читаются. */
    @Test fun failureThenNext() = clients[0].run {
        for (broken in listOf({ f: (() -> Unit)? -> SileroModels.beforeMel = f }, { f: (() -> Unit)? -> SynthJob.beforePrepare = f })) {
            said.clear(); SileroTtsService.phrases.clear()
            broken { throw IllegalStateException("test") }
            say("a", long); val t = SystemClock.elapsedRealtime()
            while (said.none { it == "a:done" || it == "a:error" } && SystemClock.elapsedRealtime() - t < 20_000) Thread.sleep(5)
            Log.i("RuVoiceTest", "отказ: $said"); broken(null)
            say("b", short); wait("b:done"); ends("a", "b")
            SileroTtsService.phrases.clear()
            var n = 0; broken { if (n++ == 0) throw OutOfMemoryError("test") }
            say("c", long); say("d", short); wait("d:done"); ends("c", "d"); broken(null)
        }
    }

    /** Две программы: одна сбросила свою очередь - кусок другой цел. */
    @Test fun twoClients() {
        val a = clients[0]; val b = client()
        a.say("a", short); b.say("b", short); b.say("c", short); a.wait("a:start")
        a.tts.stop(); b.wait("b:done"); b.wait("c:done"); a.ends("a"); b.ends("b", "c")
    }
}
