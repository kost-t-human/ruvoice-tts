package ru.kost.ruvoice

import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Обновление поверх прежней версии: настройки, списки, профили и голос на месте. Этот же файл кладут в дерево прежней версии и собирают
 * там: -e upgrade seed на ней (настройки человека затирает, ТОЛЬКО на эмуляторе), установка новой поверх, -e upgrade check на новой.
 * Пак голосов - /data/local/tmp/ruvoice-pack-cis_ru.zip. */
@RunWith(AndroidJUnit4::class)
class UpgradeDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val step = InstrumentationRegistry.getArguments().getString("upgrade")
    private val kept = File(ctx.filesDir, "upgrade.json")

    @Test fun seed() {
        assumeTrue(step == "seed"); assumeTrue("только на эмуляторе", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val pack = File("/data/local/tmp/ruvoice-pack-cis_ru.zip").inputStream().use { Packs.install(it, ctx.filesDir) }
        val p = Prefs(ctx); val pr = Profiles(ctx); pr.list()
        Dicts.file(ctx.filesDir, Dicts.Kind.STRESS, Dicts.MAIN).writeText("# мое\nкозлев к+озлев\nмосту мост+у\n")
        Dicts.file(ctx.filesDir, Dicts.Kind.STRESS, "Мои слова").writeText("берегиня берег+иня\n")
        Dicts.file(ctx.filesDir, Dicts.Kind.REPLACE, Dicts.MAIN).writeText("ООО=общество\n")
        Dicts.file(ctx.filesDir, Dicts.Kind.REPLACE, "Старые").writeText("ЗАО=закрытое общество\n")
        p.setOff(Dicts.Kind.REPLACE, setOf("Старые"))
        val word = Dicts.file(ctx.filesDir, Dicts.Kind.STRESS, Dicts.SYSTEM).useLines { l -> l.first { it.isNotBlank() && !it.startsWith("#") } }
        Dicts.addRemoved(ctx.filesDir, Dicts.Kind.STRESS, word); Dicts.rebuildSystem(ctx.filesDir, Dicts.Kind.STRESS)
        p.voice = pack.id + "/" + pack.speakers.keys.first()
        p.rate = 1.3f; p.pitch = 0.9f; p.paragraphPauseMs = 700; p.commaPauseMs = 50; p.volume = 1.5f; p.srRate = 1.4f; p.quoteOn = true; p.quoteRate = 0.9f
        p.idleMinutes = 20; p.setRule("symbol_names", true); p.setRule("yo", false); p.srForce = setOf("com.example.reader")
        val books = pr.add("Книги"); p.rate = 0.8f; pr.bind(books.id, p.voice)
        pr.add("Дорога"); p.rate = 1.1f
        assertTrue("голос говорит", spoken() > 20_000)
        kept.writeText(JSONObject().put("all", JSONObject(p.exportJson())).put("removed", word).put("voice", p.voice).put("sr", JSONArray(p.srForce.toList())).toString())
    }

    @Test fun check() {
        assumeTrue(step == "check")
        val was = JSONObject(kept.readText()); val p = Prefs(ctx)
        val bad = ArrayList<String>(); same("", was.getJSONObject("all"), JSONObject(p.exportJson()), bad)
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
        assertEquals(was.getString("voice"), p.voice); assertEquals(was.getJSONArray("sr").getString(0), p.srForce.single())
        assertEquals(listOf("Книги", "Дорога"), Profiles(ctx).list().filter { !it.main }.map { it.name }); assertEquals("Дорога", Profiles(ctx).active().name)
        val word = was.getString("removed")
        assertTrue("убранное слово вернулось", Dicts.file(ctx.filesDir, Dicts.Kind.STRESS, Dicts.SYSTEM).useLines { l -> l.none { it == word } })
        assertEquals("бер+егиня".length, p.userDict().getValue("берегиня").length); assertEquals("к+озлев", p.userDict()["козлев"])
        assertTrue("голос говорит", spoken() > 20_000)
    }

    /** Все, что было, есть и сейчас и то же самое; новое не в счет, системный словарь у версии свой. */
    private fun same(at: String, was: Any?, now: Any?, bad: MutableList<String>) {
        when (was) {
            is JSONObject -> for (k in was.keys()) if (k !in setOf("version", "app", "date", Dicts.SYSTEM)) { if (now !is JSONObject || !now.has(k)) bad += "$at/$k: нет" else same("$at/$k", was.get(k), now.get(k), bad) }
            is JSONArray -> if (now !is JSONArray || now.length() != was.length()) bad += "$at: $was -> $now" else for (i in 0 until was.length()) same("$at/$i", was.get(i), now.get(i), bad)
            is Number -> if (now !is Number || Math.abs(was.toDouble() - now.toDouble()) > 1e-6) bad += "$at: $was -> $now"
            else -> if (was != now) bad += "$at: ${was.toString().take(80)} -> ${now.toString().take(80)}"
        }
    }

    /** Байт в файле, который записала служба голосом из настроек. */
    private fun spoken(): Long {
        val ready = CountDownLatch(1); val done = CountDownLatch(1); val f = File(ctx.cacheDir, "upgrade.wav")
        val tts = TextToSpeech(ctx, { ready.countDown() }, ctx.packageName)
        try {
            assertTrue(ready.await(60, TimeUnit.SECONDS))
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) = done.countDown()
                @Deprecated("Deprecated in Java") override fun onError(id: String?) = done.countDown()
            })
            tts.synthesizeToFile("Старый смотритель запер ворота.", null, f, "1")
            assertTrue("не дождались", done.await(120, TimeUnit.SECONDS)); return f.length()
        } finally { tts.shutdown(); f.delete() }
    }
}
