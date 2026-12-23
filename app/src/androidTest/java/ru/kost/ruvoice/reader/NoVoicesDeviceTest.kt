package ru.kost.ruvoice.reader

import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Lite сразу после установки: ни одного голоса. Только с `-e novoices 1`, на сборке lite и без папки files/packs: запрос чтеца не висит и
 * не роняет процесс, книга говорит, чего нет, настройки предлагают голоса. */
@RunWith(AndroidJUnit4::class)
class NoVoicesDeviceTest : BookScreen() {
    @Before fun noVoices() {
        assumeTrue("только с -e novoices 1", InstrumentationRegistry.getArguments().getString("novoices") != null)
        assertEquals("голосов нет", emptyList<String>(), Speaker.names(SileroModels.speakers(ctx), Packs.installed(ctx.filesDir)))
    }
    @After fun notReader() { ScreenReaders.selfAs = null }

    @Test fun readerRequestEnds() {
        ScreenReaders.selfAs = ScreenReaders.Caller("ru.kost.novoice.sr", "sr", true)
        val ready = CountDownLatch(1); val tts = TextToSpeech(ctx, { ready.countDown() }, "ru.kost.ruvoice")
        try {
            assertTrue("движок отвечает", ready.await(30, TimeUnit.SECONDS)); tts.language = Locale("ru", "RU")
            var end: String? = null
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { end = "done" }
                @Deprecated("") override fun onError(id: String?) { end = "error" }
                override fun onError(id: String?, code: Int) { end = "error $code" }
            })
            for (i in 1..3) { end = null; if (tts.speak("Кнопка Назад", TextToSpeech.QUEUE_FLUSH, Bundle(), "n$i") == TextToSpeech.SUCCESS) waitFor("ответ на запрос $i", 10_000) { end != null } }
        } finally { tts.shutdown() }
    }

    @Test fun bookSaysNoVoice() = asReader {
        val book = file("a.fb2", fb2("Старый мост", listOf(paras(20))))
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(book)).use {
            seen(withText(R.string.reader_no_voice), RootMatchers.DEFAULT); seen(withText(R.string.reader_get_voice), RootMatchers.DEFAULT)
        }
    }

    @Test fun settingsOfferVoices() = asReader {
        ActivityScenario.launch<SettingsActivity>(Intent(ctx, SettingsActivity::class.java)).use { seen(withText(R.string.packs_title), RootMatchers.isDialog()) }
    }
}
