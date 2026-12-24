package ru.kost.ruvoice

import android.speech.tts.TextToSpeech
import java.util.concurrent.Future

/** Очередь кусков читалок и заготовка следующего куска: одна на сервис, задачи синтеза видят её через [SynthJob.queue]. */
class ReaderQueue {
    /** Кусок читалки, со спанами: заготовка читает их, как сам запрос. [speaking] — поток, в котором speak фреймворка ещё
     * не вернулся (принят ли кусок, неизвестно); null — принят. Под замком queued. */
    class Item(val uid: Int, val text: CharSequence) { internal var speaking: Thread? = Thread.currentThread() }

    /** Куски, поставленные читалками в очередь, которые фреймворк ещё не отдал в onSynthesizeText. */
    val queued = ArrayDeque<Item>()
    /** Начало следующего куска, посчитанное заранее: сегменты в synthPool, [key] — текст и настройки, с которыми считали. */
    internal class Prefetch(val uid: Int, val key: String, val texts: List<String>) {
        val futures = ArrayList<Future<SynthJob.SegOut?>>()
        val ms = java.util.concurrent.atomic.AtomicLong()
        @Volatile var dead = false
        /** Заготовку взял запрос: сняли его - считать дальше незачем. */
        @Volatile var owner: (() -> Boolean)? = null
        val stopped get() = dead || owner?.invoke() == true
        /** Другой движок не ответил, читал голос RuVoice: в кэш фраз такое не идет. */
        @Volatile var missed = false
    }
    internal var prefetch: Prefetch? = null // под замком queued
    /** Ставит запрос, отдавший последний сегмент (uid читалки и как заготовить её следующий кусок). Binder зовёт его,
     * когда кусок этой читалки пришёл позже. */
    @Volatile var prefetcher: Pair<Int, () -> Unit>? = null

    /** Перед speak фреймворка: на простаивающем движке запрос этого куска начинается раньше, чем speak вернулся, и записанный
     * после него кусок остался бы в очереди — запрос заготовил бы сам себя вместо следующего. Сам speak — без замка, после
     * него [settled]. [flush] — QUEUE_FLUSH: сбрасывает очередь только этого приложения, фраза TalkBack книгу не трогает. */
    fun enqueue(uid: Int, text: CharSequence, flush: Boolean): Item = Item(uid, text).also {
        synchronized(queued) {
            if (flush) forgetApp(uid)
            queued.addLast(it)
            while (queued.size > MAX) queued.removeFirst()
        }
    }

    /** speak вернулся; [ok] false — фреймворк кусок не взял. Заготовку зовём и тогда: первым мог стать принятый кусок за ним. */
    fun settled(item: Item, ok: Boolean) {
        synchronized(queued) { item.speaking = null; if (!ok) queued.remove(item) }
        prefetcher?.let { (u, f) -> if (u == item.uid) f() }
    }

    /** Начался запрос [text]: снимает его и прежние куски той же читалки (их фреймворк уже не отдаст). */
    fun take(uid: Int, text: String) {
        synchronized(queued) {
            var left = queued.indexOfFirst { it.uid == uid && it.text.toString() == text } + 1
            queued.removeAll { left-- > 0 && it.uid == uid }
        }
    }

    /** Следующий кусок читалки; null и тогда, когда он ещё не принят: заготовку поставит [settled]. */
    fun next(uid: Int): Item? = synchronized(queued) { queued.firstOrNull { it.uid == uid }?.takeIf { it.speaking == null } }

    /** Под замком queued: приложение сбросило очередь — его куски и заготовка больше не придут. Кроме куска, чей speak идёт в
     * этом же потоке: QUEUE_FLUSH внутри speak останавливает прежний запрос (onStop), а сам кусок только встаёт в очередь.
     * stop() приходит в другом потоке и сбрасывает всё. */
    fun forgetApp(uid: Int) {
        queued.removeAll { it.uid == uid && it.speaking !== Thread.currentThread() }
        if (prefetch?.uid == uid) dropPrefetch()
    }

    /** Под замком queued. */
    fun dropPrefetch() {
        prefetch?.let { p -> p.dead = true; p.futures.forEach { it.cancel(false) } }
        prefetch = null
    }

    /** Заготовка для начавшегося запроса [uid] с ключом [key]; не подошла — снимается. [key] null — запросу заготовка не положена. */
    internal fun takePrefetch(uid: Int, key: String?): Prefetch? = synchronized(queued) {
        prefetch?.takeIf { it.uid == uid && it.key == key && !it.dead }.also { if (it == null) dropPrefetch() else prefetch = null }
    }

    companion object {
        /** Moon+ ставит в очередь всю страницу разом, строкой на предложение: предел — только от утечки, если
         * куски так и не дойдут до onSynthesizeText. */
        private const val MAX = 1000

        /** Ответ speak по первому числу: 0 — исключения нет, дальше [result]; -127 (app ops) и -128 (StrictMode) — заголовок, который
         * Parcel.writeNoException ставит вместо нуля или перед ним: исключения тоже нет, сам заголовок не разбираем. */
        internal fun accepted(head: Int, result: () -> Int): Boolean = when (head) { 0 -> result() == TextToSpeech.SUCCESS; -127, -128 -> true; else -> false }
    }
}
