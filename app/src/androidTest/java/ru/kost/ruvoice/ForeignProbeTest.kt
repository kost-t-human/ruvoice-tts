package ru.kost.ruvoice

import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Замер чужого движка: -e pkg <пакет>. Время до первого звука, RTF, приходят ли звук частями и места слов. */
class ForeignProbeTest {
    @Test fun measure() {
        val args = InstrumentationRegistry.getArguments()
        val pkg = args.getString("pkg"); assumeTrue(pkg != null)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val init = CountDownLatch(1); val t = TextToSpeech(ctx, { init.countDown() }, pkg)
        init.await(20, TimeUnit.SECONDS)
        val say = { s: String -> Log.i("PROBE", s); Unit }
        say("язык ${t.setLanguage(Locale("ru", "RU"))}, голос ${t.voice?.name}, голосов ${t.voices?.size}: " + t.voices.orEmpty().take(80).joinToString { "${it.name}/${it.locale}" })
        val texts = (args.getString("texts")?.split("|")) ?: listOf("Да.", "Он закрыл дверь на замок.",
            "Он закрыл дверь на зам+ок и пошёл по лестнице вниз, не оглядываясь.",
            "Утром я проснулся рано и решил приготовить завтрак, на кухне было тихо, только чайник шумел на плите, а за окном медленно светало.",
            "Он открыл старый з+амок на холме, где триста лет назад жил князь со своей дочерью, и долго стоял у ворот, слушая ветер.")
        for (text in texts) {
            val done = CountDownLatch(1); var first = 0L; var bytes = 0L; var parts = 0; var hz = 0; var ranges = 0; var err = ""
            val f = File(ctx.cacheDir, "probe.wav")
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onBeginSynthesis(id: String?, r: Int, format: Int, ch: Int) { hz = r }
                override fun onAudioAvailable(id: String?, a: ByteArray?) { if (first == 0L) first = SystemClock.elapsedRealtime(); bytes += a!!.size; parts++ }
                override fun onRangeStart(id: String?, s: Int, e: Int, frame: Int) { ranges++ }
                override fun onDone(id: String?) { done.countDown() }
                @Deprecated("") override fun onError(id: String?) { err = "ошибка"; done.countDown() }
                override fun onError(id: String?, code: Int) { err = "ошибка $code"; done.countDown() }
            })
            val t0 = SystemClock.elapsedRealtime()
            t.synthesizeToFile(text, null, f, "p$t0")
            val ok = done.await(60, TimeUnit.SECONDS); val ms = SystemClock.elapsedRealtime() - t0
            val audio = if (hz > 0) bytes * 1000 / 2 / hz else 0
            say("%s симв. %d: первый звук %d мс, всего %d мс, звук %d мс, RTF %.2f, частей %d, слов %d, %d Гц %s".format(if (ok) "готово" else "НЕ ДОЖДАЛИСЬ", text.length, if (first == 0L) -1 else first - t0, ms, audio, if (audio > 0) ms.toFloat() / audio else 0f, parts, ranges, hz, err))
        }
        t.shutdown()
    }

    /** Как движок понимает знаки ударения: длина и отпечаток звука для вариантов слова. И порядок событий одной фразы. */
    @Test fun signs() {
        val args = InstrumentationRegistry.getArguments()
        val pkg = args.getString("pkg"); assumeTrue(pkg != null)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val p = EnglishProxy.create(ctx, Locale("ru", "RU"))
        fun wav(t: String) = p.synth(t, pkg!!, "", 1f, 1f, EnglishProxy.BOOKS) { false }
        try {
            wav("Да.")
            for ((t, r) in listOf("Он закрыл дверь на замок и пошёл." to 1f, "Он закрыл дверь на замок и пошёл." to 0.8f, "Он закр+ыл дверь на зам+ок и пошёл." to 1f, "Он закры\u0301л дверь на замо\u0301к и пошёл." to 1f)) {
                val order = StringBuilder(); var n = 0
                p.synth(t, pkg!!, "", r, 1f, EnglishProxy.BOOKS, EnglishProxy.Live({ a, _ -> n += a.size }, { s, f -> order.append(" $s@$f(после $n)") })) { false }
                Log.i("PROBE", "порядок ×$r $t:$order, всего $n")
            }
            for (w in args.getString("words").orEmpty().split(",").filter { it.isNotEmpty() }) {
                val v = w.indices.filter { w[it] in BookAccent.VOWELS }
                val forms = listOf("как есть" to w) + listOf("плюс" to "+%s", "знак" to "%s\u0301", "апостроф" to "%s'", "заглавная" to "^").flatMap { (name, f) ->
                    v.map { i -> "$name ${i + 1}" to w.substring(0, i) + (if (f == "^") w[i].uppercase() else f.format(w[i])) + w.substring(i + 1) } }
                Log.i("PROBE", "$w: " + forms.joinToString("; ") { (name, t) -> wav("Это $t.").let { a -> if (a == null) "$name нет" else "$name ${a.pcm.size * 1000L / a.sampleRate} мс #${a.pcm.contentHashCode() and 0xffff}" } })
            }
        } finally { p.release() }
    }

    /** Записи вариантов ударения в files/probe - разбирать на компьютере: -e pkg, -e tag, -e texts "имя=текст|...". */
    @Test fun record() {
        val args = InstrumentationRegistry.getArguments()
        val pkg = args.getString("pkg"); assumeTrue(pkg != null && args.getString("texts") != null)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.filesDir, "probe").apply { mkdirs() }; val p = EnglishProxy.create(ctx, Locale("ru", "RU"))
        try { for (x in args.getString("texts")!!.split("|")) {
            val a = p.synth(x.substringAfter("=").replace("_", " "), pkg!!, args.getString("voice").orEmpty(), 1f, 1f, EnglishProxy.BOOKS) { false } ?: continue
            File(dir, "${args.getString("tag")}-${x.substringBefore("=")}.wav").writeBytes(ru.kost.ruvoice.audio.Wav.build(a.pcm, a.sampleRate))
        } } finally { p.release() }
    }
}
