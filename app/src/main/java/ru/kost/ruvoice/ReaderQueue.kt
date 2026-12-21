package ru.kost.ruvoice

import java.util.concurrent.Future

/** Очередь кусков читалок и заготовка следующего куска: одна на сервис, задачи синтеза видят её через [SynthJob.queue]. */
class ReaderQueue {
    /** Кусок читалки, со спанами: заготовка читает их, как сам запрос. [settled] — speak фреймворка вернулся. */
    class Item(val uid: Int, val text: CharSequence) { internal var settled = false }

    /** Куски, поставленные читалками в очередь, которые фреймворк ещё не отдал в onSynthesizeText. */
    val queued = ArrayDeque<Item>()
    /** Начало следующего куска, посчитанное заранее: сегменты в synthPool, [key] — текст и настройки, с которыми считали. */
    internal class Prefetch(val uid: Int, val key: String, val texts: List<String>) {
        val futures = ArrayList<Future<SynthJob.SegOut?>>()
        val ms = java.util.concurrent.atomic.AtomicLong()
        @Volatile var dead = false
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

    /** speak вернулся; [ok] false — фреймворк кусок не взял. */
    fun settled(item: Item, ok: Boolean) {
        synchronized(queued) { item.settled = true; if (!ok) queued.remove(item) }
        if (ok) prefetcher?.let { (u, f) -> if (u == item.uid) f() }
    }

    /** Начался запрос [text]: снимает его и прежние куски той же читалки (их фреймворк уже не отдаст). */
    fun take(uid: Int, text: String) {
        synchronized(queued) {
            var left = queued.indexOfFirst { it.uid == uid && it.text.toString() == text } + 1
            queued.removeAll { left-- > 0 && it.uid == uid }
        }
    }

    /** Следующий кусок читалки. */
    fun next(uid: Int): Item? = synchronized(queued) { queued.firstOrNull { it.uid == uid } }

    /** Под замком queued: приложение сбросило очередь — его куски и заготовка больше не придут. Кроме того, чей speak ещё
     * не вернулся: QUEUE_FLUSH внутри speak останавливает прежний запрос (onStop), а сам кусок только встаёт в очередь. */
    fun forgetApp(uid: Int) {
        queued.removeAll { it.uid == uid && it.settled }
        if (prefetch?.uid == uid) dropPrefetch()
    }

    /** Под замком queued. */
    fun dropPrefetch() {
        prefetch?.let { p -> p.dead = true; p.futures.forEach { it.cancel(false) } }
        prefetch = null
    }

    private companion object {
        /** Moon+ ставит в очередь всю страницу разом, строкой на предложение: предел — только от утечки, если
         * куски так и не дойдут до onSynthesizeText. */
        const val MAX = 1000
    }
}
