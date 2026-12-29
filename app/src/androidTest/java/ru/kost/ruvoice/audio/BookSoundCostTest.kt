package ru.kost.ruvoice.audio

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sin

/** Обработка идет в потоке вывода, пока играет прошлый кусок: на длинную фразу она не должна уходить дольше запаса трека. */
@RunWith(AndroidJUnit4::class)
class BookSoundCostTest {
    @Test fun roomIsCheap() {
        val sr = 48000; val phrase = ShortArray(sr * 10) { (8000 * sin(it * 0.03)).toInt().toShort() }; val state = DoubleArray(BookSound.STATE)
        val ms = List(4) { val t = System.nanoTime(); BookSound(2f, true, 8, 35).apply(phrase, sr, state); (System.nanoTime() - t) / 1_000_000 }
        Log.i("RuVoiceTest", "комната на 10 с звука, мс: $ms")
        assertTrue("$ms", ms.drop(1).minOrNull()!! < 300)
    }
}
