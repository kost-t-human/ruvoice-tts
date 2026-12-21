package ru.kost.ruvoice

import java.util.concurrent.Future

/** Очередь кусков читалок и заготовка следующего куска: одна на сервис, задачи синтеза видят её через [SynthJob.queue]. */
class ReaderQueue {
    /** Куски, поставленные читалками в очередь (uid, текст), которые фреймворк ещё не отдал в onSynthesizeText. */
    val queued = ArrayDeque<Pair<Int, CharSequence>>() // со спанами: заготовка читает их, как сам запрос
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

    /** Под замком queued: приложение сбросило очередь — его куски и заготовка больше не придут. */
    fun forgetApp(uid: Int) {
        queued.removeAll { it.first == uid }
        if (prefetch?.uid == uid) dropPrefetch()
    }

    /** Под замком queued. */
    fun dropPrefetch() {
        prefetch?.let { p -> p.dead = true; p.futures.forEach { it.cancel(false) } }
        prefetch = null
    }
}
