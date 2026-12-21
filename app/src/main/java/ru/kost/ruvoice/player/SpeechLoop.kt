package ru.kost.ruvoice.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.AudioClock
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.SynthRequest
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.audio.Tempo
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.text.Layers
import java.util.concurrent.Executors

interface SpeechListener {
    fun onWord(bookStart: Int, bookEnd: Int)
    fun onSentence(bookStart: Int, bookEnd: Int)
    /** После каждого куска речи; [audioMs] - звук до растяжки темпом. */
    fun onProgress(chars: Int, audioMs: Long)
    /** Конец книги или остановка на границе предложения (stopAtSentenceEnd). */
    fun onEnd()
}

class LoopStats {
    @Volatile var underruns = 0
    /** play -> первый звук речи (голова AudioTrack прошла его первый сэмпл), -1 не было. */
    @Volatile var firstAudioMs = -1L
    /** resume -> первый звук продолжения. */
    @Volatile var resumeAudioMs = -1L
    /** play -> в очереди поставлено 3000 мс речи. */
    @Volatile var fill3sMs = -1L
    @Volatile var synthMs = 0L
    @Volatile var audioMs = 0L
    @Volatile var tracks = 0
}

/** Цикл чтения книги: поток синтеза зовет SynthJob по абзацам (сквозь главы) и кладет звук в [AudioQueue], поток
 * вывода берет из нее, растягивает темпом и пишет в AudioTrack, подсвечивает слова по голове воспроизведения.
 * Каждый play/seek/refresh - новая сессия со своей очередью и потоками; старая гаснет сама. Пауза держит очередь
 * и сыгранные куски от начала текущего предложения: resume играет с него без пересчета.
 * Звук, фокус и позиция в BookStore - у хозяина (сервиса); здесь [volume], команды и [heardOffset].
 * [edits]: правки произношения книги, читаются на каждый абзац (refresh() после правки). */
class SpeechLoop(ctx: Context, private val doc: BookDoc, private val prefs: PlayerPrefs,
                 private val edits: () -> List<ParaEdit>, private val listener: SpeechListener,
                 private val capacityMs: Int = 45000) {
    private val app = ctx.applicationContext
    private val engine = Prefs(app)
    private val models = SileroModels.shared(app)
    private val sr = engine.sampleRate
    private val paras = doc.chapters.flatMap { it.paras }
    private val layer = Layers.of(doc.lang)
    private val rules by lazy { engine.rules() }
    private val starts = HashMap<Int, IntArray>()
    private val clock = AudioClock()
    private val lock = Any()
    private var session: Session? = null
    private var held = false
    /** Позиция, с которой resume() начнет после автостопа (10 минут паузы), -1 нет. */
    private var autoResume = -1
    /** Когда в последний раз звучало (lead_in после тишины). */
    @Volatile private var soundAt = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val unload = Runnable { Thread { if (models.releaseIfIdle()) SileroTtsService.note("плеер: модели выгружены по простою") }.start() }
    private val wake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:player")
        .apply { setReferenceCounted(false) }
    @Volatile private var wakeAt = 0L
    private val noteStart = app.getString(R.string.tts_note_start)
    private val noteEnd = app.getString(R.string.tts_note_end)
    private val image = app.getString(R.string.tts_illustration)

    val stats = LoopStats()
    /** false: запас очереди 120 с (реже просыпаться), true: [capacityMs]. */
    @Volatile var screenOn = true
        set(v) { field = v; synchronized(lock) { session?.applyCapacity() } }
    /** Темп со следующего куска. */
    @Volatile var tempo = prefs.tempo.coerceIn(0.5f, 3f)
        set(v) { field = v.coerceIn(0.5f, 3f) }
    /** Громкость вывода (приглушение, затухание по таймеру), сразу. */
    @Volatile var volume = 1f
        set(v) { field = v; session?.track?.setVolume(v) }
    @VisibleForTesting @Volatile var testSynthDelayFactor = 0f
    @VisibleForTesting @Volatile var lastChunkSamples = 0; private set
    @VisibleForTesting @Volatile var synthThreadId = 0; private set
    @VisibleForTesting @Volatile var outputThreadId = 0; private set
    /** Начало последнего прозвучавшего слова; после play/seek - начало предложения, с которого играем. */
    @Volatile var heardOffset = -1; private set
    @Volatile private var stopAtEnd = false

    // --- предложения: начала по Sentences.starts, сквозные смещения ---
    private fun paraIndex(offset: Int): Int {
        val i = paras.binarySearchBy(offset) { it.start }
        return (if (i >= 0) i else -i - 2).coerceIn(0, paras.lastIndex)
    }
    private fun startsOf(i: Int): IntArray = synchronized(starts) {
        starts.getOrPut(i) { Sentences.starts(paras[i].text, rules, layer).map { it + paras[i].start }.ifEmpty { listOf(paras[i].start) }.toIntArray() }
    }
    fun sentenceStart(offset: Int): Int { val s = startsOf(paraIndex(offset)); return s.lastOrNull { it <= offset } ?: s[0] }
    private fun nextSentence(s: Int): Int { val i = paraIndex(s); return startsOf(i).firstOrNull { it > s } ?: paras.getOrNull(i + 1)?.start ?: s }
    private fun prevSentence(s: Int): Int {
        val i = paraIndex(s); val a = startsOf(i)
        return a.lastOrNull { it < s } ?: if (i > 0) startsOf(i - 1).last() else s
    }
    private fun sentenceEnd(s: Int): Int { val i = paraIndex(s); return startsOf(i).firstOrNull { it > s } ?: (paras[i].start + paras[i].text.length) }

    // --- команды ---
    fun play(fromOffset: Int) = synchronized(lock) {
        session?.close()
        autoResume = -1; stopAtEnd = false
        handler.removeCallbacks(unload)
        if (paras.isEmpty()) { session = null; listener.onEnd(); return@synchronized }
        if (!held) { models.hold(); held = true }
        val from = sentenceStart(fromOffset.coerceIn(0, doc.length))
        heardOffset = from
        stats.firstAudioMs = -1; stats.resumeAudioMs = -1; stats.fill3sMs = -1
        keepAwake(true)
        session = Session(from).also { it.start() }
    }

    fun seekTo(offset: Int) = play(offset)
    fun refresh() = play(anchor())
    fun skipSentences(n: Int) {
        var s = anchor()
        repeat(kotlin.math.abs(n)) { s = if (n > 0) nextSentence(s) else prevSentence(s) }
        play(s)
    }

    private fun anchor(): Int = if (paras.isEmpty()) 0 else synchronized(lock) {
        session?.takeIf { it.paused }?.pauseSentence ?: autoResume.takeIf { it >= 0 } ?: sentenceStart(heardOffset.coerceAtLeast(0))
    }

    /** Звук стоп, очередь сохраняется. Возвращает начало прерванного предложения. */
    fun pause(): Int = synchronized(lock) {
        val s = session ?: return@synchronized anchor()
        if (!s.paused) {
            s.paused = true; s.pauses++; s.pausedAt = SystemClock.elapsedRealtime()
            s.pauseSentence = sentenceStart(heardOffset.coerceAtLeast(0))
            s.track?.pause()
            s.applyCapacity()
            wake.release()
        }
        s.pauseSentence
    }

    fun resume() = synchronized(lock) {
        val s = session
        if (s == null) { if (autoResume >= 0) play(autoResume); return@synchronized }
        if (!s.paused) return@synchronized
        s.paused = false; s.resumedAt = SystemClock.elapsedRealtime()
        s.applyCapacity()
        keepAwake(true)
    }

    fun stop() = synchronized(lock) {
        session?.close(); session = null
        autoResume = -1
        finish()
    }

    /** Доиграть до ближайшей границы предложения, потом onEnd (плеер на паузе: resume() идет дальше). */
    fun stopAtSentenceEnd() { stopAtEnd = true }

    /** Сессия кончилась: модели отпустить, выгрузка по простою, журнал. Под lock. */
    private fun finish() {
        if (held) {
            models.unhold(); held = false
            if (engine.idleOn) handler.postDelayed(unload, engine.idleMinutes.coerceAtLeast(1) * 60_000L)
            SileroTtsService.note("плеер: звук ${stats.audioMs} мс, синтез ${stats.synthMs} мс" +
                (if (stats.audioMs > 0) ", RTF %.2f".format(stats.synthMs.toDouble() / stats.audioMs) else "") +
                ", недоборов ${stats.underruns}, первый звук ${stats.firstAudioMs} мс")
        }
        wake.release()
    }

    /** Замок процессора на время синтеза и звука: 10 минут страховки, продлевается не чаще раза в минуту. */
    private fun keepAwake(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (force || now - wakeAt > 60_000L) { wake.acquire(WAKE_MS); wakeAt = now }
    }

    private fun a2dp(): Boolean = app.getSystemService(AudioManager::class.java)
        .getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }

    private class Played(val c: Chunk, val sent: Int)
    private class Word(val frame: Long, val start: Int, val end: Int)

    private inner class Session(val from: Int) {
        val queue = AudioQueue(capacityMs, sr)
        @Volatile var alive = true
        @Volatile var job: SynthJob? = null
        @Volatile var track: AudioTrack? = null
        // меняются под lock
        @Volatile var paused = false
        /** Счетчик пауз: пауза и resume быстрее опроса вывода все равно доходят до него (flush и повтор). */
        @Volatile var pauses = 0
        var pausedAt = 0L
        var resumedAt = 0L
        var pauseSentence = -1
        val t0 = SystemClock.elapsedRealtime()

        fun start() {
            applyCapacity()
            Thread(::synth, "player-synth").apply { isDaemon = true }.start()
            Thread(::output, "player-out").apply { isDaemon = true }.start()
        }
        fun close() { alive = false; queue.close(); job?.cancel() }
        fun applyCapacity() {
            queue.capacityMs = if (paused && !screenOn) 0 else if (screenOn) capacityMs else SCREEN_OFF_MS
        }

        // --- синтез ---
        private fun synth() {
            synthThreadId = Process.myTid()
            val voice = prefs.voice.ifEmpty { null }?.takeIf { Voices.known(app, it) }
            var i = paraIndex(from); var off = from - paras[i].start; var first = true
            try {
                while (alive && i < paras.size) {
                    val p = paras[i]
                    val tts = TtsTexts.build(p, off, doc, prefs.footnotes, edits(), noteStart, noteEnd, image)
                    if (tts.text.isNotBlank()) {
                        val j = SynthJob(app, null, pool, clock).also { job = it }
                        if (!alive) break
                        if (!paused) keepAwake()
                        clock.lastAudioAt = System.currentTimeMillis()   // задачи плеера lead_in не делают
                        val sink = PlayerSink(queue, { p.start + tts.toSource(it) }, testSynthDelayFactor)
                        val st = j.run(SynthRequest(tts.text, null, null, 100, 100, Process.myUid(), null,
                            player = true, fastStart = first, rateOverride = 1f), sink, who = voice to null)
                        first = false
                        if (st != null) { stats.synthMs += st.synthMs; stats.audioMs += st.audioMs }
                        if (sink.failed || !alive) break
                        if (!queue.put(Chunk(ShortArray(sr * engine.paragraphPauseMs / 1000), false, emptyList(), -1, paraEnd = true))) break
                    }
                    i++; off = 0
                }
            } catch (e: Throwable) {
                Log.e(SileroModels.TAG, "плеер: синтез", e)
            }
            if (alive) queue.put(Chunk(ShortArray(0), false, emptyList(), -1, last = true))
        }

        // --- вывод ---
        private var frames = 0L          // записано в AudioTrack с последнего flush
        private var started = false
        private val words = ArrayDeque<Word>()
        private val pending = ArrayDeque<Played>()   // к повтору после паузы, раньше очереди
        private val history = ArrayList<Played>()    // сыгранные от начала услышанного предложения
        private var lastSent = -1    // предложение последнего взятого куска со словами
        private var curSent = -1     // предложение последнего записанного куска речи со словами
        private var heardSent = -1
        // замер первого звука: кадр начала первого куска речи после play или resume
        private var markPending = true; private var markFrame = -1L; private var markT0 = 0L; private var markResume = false
        private var drained = false
        private var handled = 0      // пауз обработано выводом
        private fun interrupted() = paused || pauses != handled

        private fun output() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            outputThreadId = Process.myTid()
            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(minBuf, sr))   // 500 мс моно 16 бит = sr байт
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            stats.tracks++
            t.setVolume(volume)
            track = t
            try { loop(t) } catch (e: Throwable) { Log.e(SileroModels.TAG, "плеер: вывод", e) } finally {
                runCatching { t.pause(); t.flush() }; t.release(); track = null
            }
        }

        private fun head(t: AudioTrack) = t.playbackHeadPosition.toLong() and 0xffffffffL

        private fun loop(t: AudioTrack) {
            markT0 = t0
            var need = START
            while (alive) {
                if (interrupted()) { handled = pauses; pauseWait(t); need = if (pending.isEmpty()) START else NONE; continue }
                var c = pending.removeFirstOrNull()
                if (c == null) {
                    if (need != NONE) {
                        val ready = if (need == START) queue.awaitReady(START_MS, 2, POLL_MS) else queue.awaitReady(UNDERRUN_MS, Int.MAX_VALUE, POLL_MS)
                        tick(t)
                        if (!ready) continue
                        need = NONE
                    }
                    val q = queue.take(POLL_MS)
                    if (q == null) {
                        tick(t)
                        // звук кончился, а очереди нет: недобор, ждать запаса
                        if (started && head(t) >= frames && !drained) { drained = true; stats.underruns++; need = UNDERRUN
                            Log.i(SileroModels.TAG, "плеер: недобор, жду запаса") }
                        continue
                    }
                    if (q.ranges.isNotEmpty()) lastSent = sentenceStart(q.ranges[0].second)
                    c = Played(q, lastSent)
                }
                if (c.c.last) { if (drain(t)) { pending.addFirst(c); continue }; end(); return }
                // таймер: на границе предложения стоп, плеер встает на паузу перед новым предложением
                if (stopAtEnd && c.c.ranges.isNotEmpty() && curSent >= 0 && c.sent != curSent) {
                    if (drain(t)) { pending.addFirst(c); continue }
                    pending.addFirst(c)
                    synchronized(lock) {
                        if (!alive) return
                        stopAtEnd = false
                        paused = true; pauses++; pausedAt = SystemClock.elapsedRealtime(); pauseSentence = c.sent
                        history.clear(); applyCapacity(); wake.release()
                        listener.onEnd()
                    }
                    continue
                }
                history += c
                if (!write(t, c)) continue
            }
        }

        /** Пишет кусок; false: прервано паузой или закрытием. */
        private fun write(t: AudioTrack, p: Played): Boolean {
            val c = p.c
            var pcm = c.pcm; var ranges = c.ranges
            if (c.speech) {
                if (ranges.isNotEmpty()) curSent = p.sent
                val k = tempo
                if (k != 1f) { pcm = Tempo.stretch(pcm, sr, k); ranges = ChunkTiming.scaleRanges(ranges, c.pcm.size, pcm.size) }
                lastChunkSamples = pcm.size
                // долгая тишина (пауза, недобор, первый play): выход уснул, первое слово съест подъем громкости
                if (SystemClock.elapsedRealtime() - soundAt > SileroTtsService.LEAD_GAP_MS && frames == head(t)) {
                    val ms = if (a2dp()) LEAD_IN_A2DP_MS else SileroTtsService.LEAD_IN_MS
                    if (!frames(t, ShortArray(sr * ms / 1000))) return false
                }
                if (markPending) { markFrame = frames; markPending = false }
            }
            val base = frames
            for ((at, s, e) in ranges) words.addLast(Word(base + at, s, e))
            drained = false
            if (!frames(t, pcm)) return false
            if (c.speech && ranges.isNotEmpty()) listener.onProgress(ranges.last().third - ranges.first().second, c.pcm.size * 1000L / sr)
            return true
        }

        /** Неблокирующая запись с подсветкой по ходу; false: пауза или закрытие. */
        private fun frames(t: AudioTrack, pcm: ShortArray): Boolean {
            var off = 0
            while (off < pcm.size) {
                synchronized(lock) {
                    if (!alive || interrupted()) return false
                    if (!started) { t.play(); started = true }
                }
                val n = t.write(pcm, off, pcm.size - off, AudioTrack.WRITE_NON_BLOCKING)
                if (n < 0) { Log.e(SileroModels.TAG, "плеер: AudioTrack.write $n"); return false }
                off += n; frames += n
                tick(t)
                if (n == 0) Thread.sleep(SLICE_MS)
            }
            return true
        }

        /** Подсветка по голове, замеры, замок процессора. */
        private fun tick(t: AudioTrack) {
            val h = head(t)
            val now = SystemClock.elapsedRealtime()
            if (!alive) return
            if (started && h < frames) soundAt = now
            if (markFrame >= 0 && h > markFrame) {
                if (markResume) stats.resumeAudioMs = now - markT0 else stats.firstAudioMs = now - markT0
                markFrame = -1; markResume = false
            }
            if (stats.fill3sMs < 0 && queue.speechPut * 1000 >= 3000L * sr) stats.fill3sMs = now - t0
            if (words.isNotEmpty() && words.first().frame <= h) synchronized(lock) {
                while (alive && !paused && words.isNotEmpty() && words.first().frame <= h) heard(words.removeFirst())
            }
            if (started && !paused) keepAwake()
        }

        private fun heard(w: Word) {
            heardOffset = w.start
            listener.onWord(w.start, w.end)
            val s = sentenceStart(w.start)
            if (s != heardSent) {
                heardSent = s
                listener.onSentence(s, sentenceEnd(s))
                val k = history.indexOfFirst { it.sent == s }
                if (k > 0) history.subList(0, k).clear()
            }
        }

        /** Доиграть записанное; true: прервано паузой. */
        private fun drain(t: AudioTrack): Boolean {
            while (alive && started && head(t) < frames) { if (interrupted()) return true; tick(t); Thread.sleep(SLICE_MS) }
            tick(t)
            return interrupted()
        }

        private fun end() = synchronized(lock) {
            if (!alive) return@synchronized
            close()
            if (session === this) { session = null; finish() }
            listener.onEnd()
        }

        /** На паузе: буфер AudioTrack выбросить, к повтору - сыгранное от начала прерванного предложения. */
        private fun pauseWait(t: AudioTrack) {
            t.pause(); t.flush()
            frames = 0; started = false; words.clear()
            val k = synchronized(lock) { history.indexOfFirst { it.sent == pauseSentence } }
            if (k >= 0) pending.addAll(0, history.subList(k, history.size))
            history.clear(); heardSent = -1; curSent = -1
            while (true) {
                synchronized(lock) {
                    if (!alive) return
                    if (!paused) { markResume = true; markPending = true; markT0 = resumedAt; return }
                    if (SystemClock.elapsedRealtime() - pausedAt >= AUTO_STOP_MS) {
                        // 10 минут паузы: как stop() с запоминанием места, resume() начнет с него заново
                        val s = pauseSentence
                        close()
                        if (session === this) { session = null; autoResume = s; finish() }
                        return
                    }
                }
                Thread.sleep(POLL_MS)
            }
        }
    }

    companion object {
        private const val START = 0
        private const val UNDERRUN = 1
        private const val NONE = 2
        private const val START_MS = 3000
        private const val UNDERRUN_MS = 8000
        private const val SCREEN_OFF_MS = 120_000
        private const val POLL_MS = 50L
        private const val SLICE_MS = 10L
        private const val LEAD_IN_A2DP_MS = 600
        private const val AUTO_STOP_MS = 10 * 60_000L
        private const val WAKE_MS = 10 * 60_000L
        /** Пул задач синтеза плеера: другой, чем поток, который зовет run (run ставит следующий сегмент в пул и ждет). */
        private val pool by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "player-pool").apply { isDaemon = true } } }
    }
}
