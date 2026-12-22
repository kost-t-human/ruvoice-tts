package ru.kost.ruvoice.player

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.AudioClock
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.SynthRequest
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.audio.Tempo
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.text.Layers
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** Колбэки идут с потока вывода (THREAD_PRIORITY_URGENT_AUDIO) под замком плеера, onError и с потока синтеза, onEnd и
 * с потока, позвавшего pause() или stopAtSentenceEnd():
 * только запостить в main и вернуться, ничего не ждать и не делать долгого. Звать команды SpeechLoop отсюда можно. */
interface SpeechListener {
    /** Пошло слово. Концы равны - звучит кусок без слов с подсветкой (число), известно только его место. */
    fun onWord(bookStart: Int, bookEnd: Int)
    fun onSentence(bookStart: Int, bookEnd: Int)
    /** После play, seek или resume пошла речь (не lead_in и не тишина). */
    fun onSound() {}
    /** Звук дошел до предложения (или абзаца), которое дважды не вышло прочитать: оно пропущено. Повтор после паузы зовет
     * с тем же местом снова. */
    fun onSkip(bookStart: Int) {}
    /** Звук кончился раньше, чем посчитан следующий: тишина, пока не наберется запас. */
    fun onUnderrun() {}
    /** После каждого куска речи; [audioMs] - звук до растяжки темпом. */
    fun onProgress(chars: Int, audioMs: Long)
    /** Конец книги или остановка таймером: на границе предложения (stopAtSentenceEnd) или перед [SpeechLoop.stopAt]. */
    fun onEnd()
    /** Чтение оборвалось (нет голоса, ошибка вывода или синтеза): сессия закрыта, модели отпущены, onEnd не будет. */
    fun onError(e: Throwable) {}
}

/** Читать нечем: ни голоса книги, ни запасного, или модель не грузится. */
class NoVoiceException(cause: Throwable? = null) : IllegalStateException("голос книги недоступен", cause)

class LoopStats {
    @Volatile var underruns = 0
    /** play или переход -> первый звук речи (голова AudioTrack прошла его первый сэмпл), -1 не было. */
    @Volatile var firstAudioMs = -1L
    /** Этот звук был готов на ленте; false - его ждали от синтеза. */
    @Volatile var fromTape = false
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
 * Очередь - лента с местом чтения: пауза и переход к тому, что на ней есть, только переставляют его, синтез идет дальше.
 * Переход мимо ленты и refresh - новая сессия со своей лентой и потоками; старая гаснет сама.
 * Звук, фокус и позиция в BookStore - у хозяина (сервиса); здесь [volume], команды и [heardOffset].
 * [edits]: правки произношения книги, читаются на каждый абзац (refresh() после правки). [ownVoice]: свой голос книги, "" - нет. */
class SpeechLoop(ctx: Context, private val doc: BookDoc, private val prefs: PlayerPrefs,
                 private val edits: () -> List<ParaEdit>, private val listener: SpeechListener,
                 private val capacityMs: Int = 45000,
                 private val ownVoice: () -> String = { "" }) {
    private val app = ctx.applicationContext
    private val engine = Prefs(app)
    /** Своя тройка книги; ударения считает общая с сервисом (SileroModels.player). */
    private val models = SileroModels.player(app)
    private val sr = engine.sampleRate
    private val paras = doc.chapters.flatMap { it.paras }
    private val layer = Layers.of(doc.lang)
    private val rules by lazy { engine.rules() }
    private val starts = HashMap<Int, IntArray>()
    private val clock = AudioClock()
    /** Он же будит вывод: всякая смена состояния, от которой зависит его сон, зовет notifyAll. */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val lock = Object()
    @Volatile private var session: Session? = null
    private var held = false
    /** Сколько сыгранного держит лента. */
    private val keepMs = if (app.getSystemService(ActivityManager::class.java).isLowRamDevice) KEEP_LOW_RAM_MS else KEEP_MS
    /** Последняя команда - переход: его задержку в журнал. Под lock. */
    private var moving = false
    /** Позиция, с которой resume() начнет после автостопа (10 минут паузы), -1 нет. */
    private var autoResume = -1
    /** Когда в последний раз звучало (lead_in после тишины). */
    @Volatile private var soundAt = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val unload = IdleUnload(app, engine, handler)
    private val wake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:player")
        .apply { setReferenceCounted(false) }
    @Volatile private var wakeAt = 0L
    // слова сносок и картинок по языку книги, не интерфейса
    private val bookRes = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale(doc.lang)) })
    private val noteStart = bookRes.getString(R.string.tts_note_start)
    private val noteEnd = bookRes.getString(R.string.tts_note_end)
    private val image = bookRes.getString(R.string.tts_illustration)
    private val timerPhrase = bookRes.getString(R.string.tts_timer_warning)
    private val failedPhrase = bookRes.getString(R.string.tts_failed)
    private val chapterStarts = Chapters.starts(doc)
    // фраза таймера ждет места в выводе; под lock
    private var phraseId = 0
    private var phraseAt = 0L
    @Volatile private var phrase: List<Chunk>? = null

    val stats = LoopStats()
    /** false: запас очереди 120 с (реже просыпаться), true: [capacityMs]. */
    @Volatile var screenOn = true
        set(v) { field = v; synchronized(lock) { session?.applyCapacity(); lock.notifyAll() } }
    /** Темп со следующего куска. */
    @Volatile var tempo = prefs.tempo.coerceIn(0.5f, 3f)
        set(v) { field = v.coerceIn(0.5f, 3f) }
    /** Громкость вывода (приглушение, затухание по таймеру), сразу. */
    @Volatile var volume = 1f
        set(v) { field = v; synchronized(lock) { session?.track?.setVolume(v) } }
    @VisibleForTesting @Volatile var testSynthDelayFactor = 0f
    /** AudioTrack по частоте; тесты подменяют (ошибка создания трека). */
    @VisibleForTesting @Volatile var trackFactory: (Int) -> AudioTrack = ::newTrack
    /** Зовется потоком вывода перед сном при полном буфере трека. */
    @VisibleForTesting @Volatile var testNapHook: (() -> Unit)? = null
    /** Зовется потоком вывода между громкостью нового трека и его публикацией (под замком). */
    @VisibleForTesting @Volatile var testBeforePublish: (() -> Unit)? = null
    /** Зовется потоком вывода между последним звуком книги и ее концом. */
    @VisibleForTesting @Volatile var testBeforeEnd: (() -> Unit)? = null
    @VisibleForTesting val holdsModels: Boolean get() = synchronized(lock) { held }
    @VisibleForTesting fun testTrack(): AudioTrack? = session?.track
    @VisibleForTesting @Volatile var lastChunkSamples = 0; private set
    @VisibleForTesting @Volatile var synthThreadId = 0; private set
    @VisibleForTesting @Volatile var outputThreadId = 0; private set
    /** Начало последнего прозвучавшего слова; после play/seek - начало предложения, с которого играем. */
    @Volatile var heardOffset = -1; private set
    /** Конец того же слова, -1 после play/seek. */
    @Volatile private var heardEnd = -1
    /** Просьба таймера остановиться: голова трека в ее момент (что звучало, то и дочитать), -1 просьбы нет. Под lock. */
    @Volatile private var stopHead = -1L
    /** Таймер до конца главы: встать, как [stopAtSentenceEnd], перед первым звуком абзаца с этого места книги; -1 нет.
     * Если этот абзац уже записан в трек, не сработает. */
    @Volatile var stopAt = -1

    // --- предложения: начала по Sentences.starts, сквозные смещения ---
    private fun paraIndex(offset: Int): Int {
        val i = paras.binarySearchBy(offset) { it.start }
        return (if (i >= 0) i else -i - 2).coerceIn(0, paras.lastIndex)
    }
    private fun startsOf(i: Int): IntArray = synchronized(starts) {
        starts.getOrPut(i) { Sentences.starts(paras[i].text, rules, layer).map { it + paras[i].start }.ifEmpty { listOf(paras[i].start) }.toIntArray() }
    }
    fun sentenceStart(offset: Int): Int { val s = startsOf(paraIndex(offset)); return s.lastOrNull { it <= offset } ?: s[0] }
    private fun nextSentence(s: Int): Int { val i = paraIndex(s); return startsOf(i).firstOrNull { it > s } ?: (i + 1 until paras.size).firstOrNull(::voiced)?.let { paras[it].start } ?: s }
    /** Смена сцены беззвучна: шаг назад на нее вернул бы к тому же предложению. */
    private fun voiced(i: Int) = paras[i].kind != ParaKind.SCENE && doc.images[paras[i].start]?.decorative != true
    private fun prevSentence(s: Int): Int {
        val i = paraIndex(s); val a = startsOf(i)
        return a.lastOrNull { it < s } ?: (i - 1 downTo 0).firstOrNull(::voiced)?.let { startsOf(it).last() } ?: s
    }
    private fun sentenceEnd(s: Int): Int { val i = paraIndex(s); return startsOf(i).firstOrNull { it > s } ?: (paras[i].start + paras[i].text.length) }
    /** Между [a] и [b] в книге читать нечего. Метка сноски без букв ("[1]") не читается. */
    private fun bare(a: Int, b: Int): Boolean {
        val j = paraIndex(b)
        return a <= b && (paraIndex(a)..j).all { i ->
            val p = paras[i]; val n = p.text.length
            (i == j || p.kind != ParaKind.IMAGE) && ((a - p.start).coerceIn(0, n) until (b - p.start).coerceIn(0, n)).none { k ->
                p.text[k].isLetterOrDigit() && p.notes.none { k in it.at - it.label.length until it.at && it.label.none(Char::isLetter) }
            }
        }
    }
    /** Предложение, в котором [offset]. */
    fun sentenceAt(offset: Int): IntRange = sentenceStart(offset).let { it until sentenceEnd(it) }
    /** Начало предложения через [n] от того, в котором [offset]; n < 0 - назад. */
    fun skipFrom(offset: Int, n: Int): Int {
        var s = sentenceStart(offset)
        repeat(kotlin.math.abs(n)) { s = if (n > 0) nextSentence(s) else prevSentence(s) }
        return s
    }
    /** Начала предложений вокруг [offset], не меньше [back] до того, в котором он (или с начала книги): для AwakeMarks.resumeOffset. */
    fun startsBack(offset: Int, back: Int): IntArray {
        var i = paraIndex(offset); var a = startsOf(i)
        while (i > 0 && a.count { it <= offset } <= back) a = startsOf(--i) + a
        return a
    }

    // --- команды ---
    /** Читать с начала предложения, в котором [fromOffset] ("читать отсюда"): всегда запускает звук. */
    fun play(fromOffset: Int) = begin(fromOffset, false)

    /** Звучит сноска, вставленная после своей метки: место метки, иначе null. Слова вставки начинаются на метке, а за нее
     * заходит только знак книги, приклеенный к последнему. */
    val inNote: Int? get() {
        val at = heardOffset
        if (at < 0 || !bare(at, heardEnd)) return null
        val p = paras[paraIndex(at)]
        return at.takeIf { p.notes.any { n -> p.start + n.at == at && reads(n) } }
    }
    private fun reads(n: NoteRef) = prefs.footnotes && doc.notes[n.id] != null
    /** Сноску [note] ([inNote]) не дочитывать: дальше с того, что стоит за меткой. */
    fun playAfterNote(note: Int) = begin(note, false, afterNote = true)

    /** Читать с начала предложения ([afterNote] - ровно отсюда): место есть на ленте - с нее, иначе (и при [anew]) новой сессией.
     * [paused]: стоит на паузе, синтез дозаполняет очередь по правилу экрана. [since]: от чего считать задержку первого звука. */
    private fun begin(fromOffset: Int, paused: Boolean, afterNote: Boolean = false, anew: Boolean = false,
                      since: Long = SystemClock.elapsedRealtime()): Unit = synchronized(lock) {
        generation++
        autoResume = -1; stopHead = -1
        handler.removeCallbacks(unload)
        if (paras.isEmpty()) { session?.close(); session = null; listener.onEnd(); return }
        val from = if (afterNote) fromOffset else sentenceStart(fromOffset.coerceIn(0, doc.length))
        heardOffset = from; heardEnd = -1
        stats.firstAudioMs = -1; stats.resumeAudioMs = -1
        moving = session != null && !anew
        if (paused) wake.release() else keepAwake(true)
        if (!anew && session?.moveTo(from, paused, afterNote) == true) return
        session?.close()
        if (!held) { models.hold(); held = true }
        stats.fill3sMs = -1; stats.fromTape = false
        session = Session(from, paused, afterNote, since).also { it.start() }
    }

    /** На паузе (и после автостопа) остаемся на паузе, во время чтения читаем дальше. */
    private fun restart(offset: Int, anew: Boolean = false) = synchronized(lock) { begin(offset, session?.paused ?: (autoResume >= 0), anew = anew) }

    fun seekTo(offset: Int) = restart(offset)
    /** Голос, правки или сноски сменились: посчитанное не годится. */
    fun refresh() = restart(anchor(), anew = true)

    private fun anchor(): Int = if (paras.isEmpty()) 0 else synchronized(lock) {
        session?.takeIf { it.paused }?.pauseSentence ?: autoResume.takeIf { it >= 0 } ?: sentenceStart(heardOffset.coerceAtLeast(0))
    }

    /** Растет на каждой команде, после которой прежние события (слова, конец, ошибка) устарели. Меняется под замком, в
     * колбэке это поколение его сессии. */
    @Volatile var generation = 0; private set

    /** Чтение идет, на паузе или встало само после 10 минут паузы: [seekTo] и [refresh] оставят его там же. false: не
     * начато, остановлено, кончилась книга или была ошибка, seekTo и refresh запустили бы звук. */
    val active: Boolean get() = synchronized(lock) { session != null || autoResume >= 0 }

    /** Стоит на паузе: своей или по просьбе таймера. */
    val waiting: Boolean get() = synchronized(lock) { session?.paused ?: (autoResume >= 0) }

    /** Звук стоп, очередь сохраняется. Возвращает начало прерванного предложения. Ждущая просьба таймера этим
     * выполнена: onEnd, resume() просто читает дальше. */
    fun pause(): Int = synchronized(lock) {
        val s = session ?: return@synchronized anchor()
        if (!s.paused) {
            generation++
            s.pauseSentence = sentenceStart(heardOffset.coerceAtLeast(0))
            s.rewind(s.pauseSentence)
            s.cut(true)
            wake.release()
            if (stopHead >= 0) { stopHead = -1; listener.onEnd() }
        }
        s.pauseSentence
    }

    /** false: продолжать нечего (см. [active]), нужен play(). */
    fun resume(): Boolean = synchronized(lock) {
        val s = session
        if (s == null) { if (autoResume < 0) return@synchronized false; play(autoResume); return@synchronized true }
        if (!s.paused) return@synchronized true
        generation++
        s.paused = false; s.resumed = true; s.goAt = SystemClock.elapsedRealtime()
        s.applyCapacity()
        keepAwake(true)
        lock.notifyAll()
        true
    }

    fun stop() = synchronized(lock) {
        generation++
        session?.close(); session = null
        autoResume = -1
        finish()
    }

    /** Дочитать предложение, которое сейчас слышно, потом onEnd; уже записанное начало следующего выбрасывается.
     * Плеер встает на паузу перед следующим предложением: pause() вернет его начало, resume() пойдет с него.
     * Уже на паузе: onEnd сразу. */
    fun stopAtSentenceEnd() = synchronized(lock) {
        val s = session
        if (s?.paused ?: (autoResume >= 0)) { listener.onEnd(); return@synchronized }
        if (stopHead < 0) stopHead = s?.track?.let(::head) ?: 0
        lock.notifyAll()
    }

    /** Таймер передумал (движение, касание): дочитывать и вставать не надо. Уже встал - нужен resume(). */
    fun cancelStop() = synchronized(lock) { stopHead = -1 }

    /** Предупреждение таймера голосом книги: звучит перед следующим абзацем, а если он не начался за [PHRASE_WAIT_MS],
     * перед следующим предложением (абзац бывает длиннее минуты). false: уже не надо. */
    fun warnTimer(on: Boolean) {
        val id = synchronized(lock) { phrase = null; ++phraseId }
        if (on) Thread({
            val chunks = say(timerPhrase) ?: return@Thread
            synchronized(lock) { if (id == phraseId) { phrase = chunks; phraseAt = SystemClock.elapsedRealtime() } }
        }, "player-phrase").start()
    }

    /** Своя фраза (не текст книги) голосом книги с паузой после нее; null - не вышло. */
    private fun say(text: String): List<Chunk>? {
        val q = AudioQueue(60_000, sr)
        val sink = PlayerSink(q, { -1 })
        try {
            SynthJob(app, null, pool, AudioClock().apply { lastAudioAt = System.currentTimeMillis() }).run(SynthRequest(text, null, null,
                100, 100, Process.myUid(), null, player = true, rateOverride = 1f, sampleRate = sr), sink, who = voice() to null)
        } catch (e: Throwable) { Log.e(SileroModels.TAG, "плеер: своя фраза", e); return null }   // и нехватка памяти: из-за фразы процесс не падает
        if (sink.failed) return null
        return generateSequence { q.take() }.map { Chunk(it.pcm, it.speech, emptyList(), -1) }.toList() +
            Chunk(ShortArray(sr * engine.paragraphPauseMs / 1000), false, emptyList(), -1)
    }

    /** Книгу открыли: модель голоса и списки замен грузятся заранее. Так и не заиграла - выгрузится по простою, как после stop. */
    fun preload() = Thread({
        try {
            testBeforeLoad?.invoke()
            val name = voice() ?: Voices.currentName(app) ?: return@Thread
            // списки замен разбираются секунды, их ждет первая же фраза; вторым потоком, как SileroTtsService.warmUp
            Thread({ runCatching { val lang = Speaker.lang(name, Voices.packs(app)); engine.userDict(lang); engine.replacements(lang) }
                .onFailure { Log.w(SileroModels.TAG, "плеер: прогрев списков", it) } }, "player-dicts").start()
            val pack = Voices.packOf(app, name)
            models.ensureLoaded(pack)
            // ударениям могло не хватить памяти, а тройка книги уже загружена: выгрузка по простою нужна и ей
            try { SileroModels.shared(app).ensureStress(pack) } finally { scheduleUnload() }
        } catch (e: Throwable) {   // и нехватка памяти: рядом может быть тройка читалки, ее речь не должна пропасть с процессом
            Log.e(SileroModels.TAG, failure("загрузка модели", e))
            listener.onError(if (e is Exception) NoVoiceException(e) else e)
        }
    }, "player-preload").start()

    /** Выбранного голоса книги больше нет (удалили пак): имя того, который читает вместо него; иначе null. Сама настройка
     * остается, вернется пак - вернется и голос. */
    @Volatile var otherVoice: String? = null; private set

    /** Голос плеера, null - из общих настроек. */
    private fun voice(): String? {
        val own = ownVoice(); val books = prefs.voice; val wanted = own.ifEmpty { books }
        val v = PlayerRules.voice(own, books) { Voices.known(app, it) }
        otherVoice = if (wanted.isEmpty() || v == wanted) null else v ?: Voices.currentName(app)
        return v
    }

    /** Пауза трека посреди слова без щелчка: громкость в ноль и [FADE_MS], чтобы вывод успел ее свести. Вернет ее следующий
     * t.play(). Кусок начинается с тишины или с подъема (Pcm.fadeEdges), старту затухание не нужно. */
    private fun hush(t: AudioTrack) {
        if (t.playState == AudioTrack.PLAYSTATE_PLAYING) { t.setVolume(0f); SystemClock.sleep(FADE_MS) }
        t.pause()
    }

    private fun head(t: AudioTrack) = t.playbackHeadPosition.toLong() and 0xffffffffL

    private fun scheduleUnload() { if (engine.idleOn) { handler.removeCallbacks(unload); handler.postDelayed(unload, idleMs(engine)) } }

    /** Сессия кончилась: модели отпустить, выгрузка по простою, журнал. Под lock. */
    private fun finish() {
        if (held) {
            models.unhold(); held = false
            scheduleUnload()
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
    /** Продление из потоков сессии: под lock и только если она жива и не на паузе (pause() снимает замок). */
    private fun keepAwake(s: Session) {
        if (SystemClock.elapsedRealtime() - wakeAt > 60_000L) synchronized(lock) { if (s.alive && !s.paused) keepAwake() }
    }

    /** Звук идет в Bluetooth: после тишины lead_in длиннее. */
    private fun bluetooth(t: AudioTrack): Boolean {
        val types = mutableSetOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        if (Build.VERSION.SDK_INT >= 28) types += AudioDeviceInfo.TYPE_HEARING_AID
        if (Build.VERSION.SDK_INT >= 31) types += AudioDeviceInfo.TYPE_BLE_HEADSET
        if (Build.VERSION.SDK_INT >= 24) t.routedDevice?.let { return it.type in types }
        return app.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
    }

    /** [frame]: кадр трека, с которого кусок записан (с последнего flush), -1 еще не писался. */
    private class Played(val c: Chunk, val sent: Int) { var frame = -1L }
    private class Word(val frame: Long, val start: Int, val end: Int)

    private inner class Session(val from: Int, startPaused: Boolean, val afterNote: Boolean, val t0: Long) {
        val queue = AudioQueue(capacityMs, sr, keepMs)
        @Volatile var alive = true
        @Volatile var job: SynthJob? = null
        @Volatile var track: AudioTrack? = null   // null под lock до release()
        // меняются под lock
        @Volatile var paused = startPaused
        /** Счетчик перестановок места чтения (пауза, переход): они быстрее опроса вывода, а доходят до него все равно (flush). */
        @Volatile var cuts = 0
        var pausedAt = SystemClock.elapsedRealtime()
        /** Команда, после которой звучать: resume ([resumed]) или переход. */
        var goAt = 0L
        var resumed = false
        /** Место чтения переставлено на готовое: звучать сразу, запаса не ждать. */
        var replay = false
        /** Предложение, которое синтез сейчас считает: вывод ждет его начала на ленте, -1 нет. */
        @Volatile var want = -1
        var pauseSentence = if (startPaused) from else -1

        // --- место чтения на ленте; все под lock ---
        /** Звук прежнего места стоп, место чтения уже новое. */
        fun cut(paused: Boolean) {
            cuts++; this.paused = paused
            goAt = SystemClock.elapsedRealtime(); pausedAt = goAt
            track?.let(::hush)
            applyCapacity()
            lock.notifyAll()
        }

        /** Переход на предложение [s] ([afterNote] - на то, что за сноской с меткой [s]) без новой сессии; false - нужна она. */
        fun moveTo(s: Int, paused: Boolean, afterNote: Boolean): Boolean {
            if (!alive) return false
            var ready = false
            if (!queue.seek { items, _, _ ->
                    val at = if (afterNote) Tape.afterNote(items, s, ::bare) else Tape.sentence(items, s, ::bare)
                    ready = at != null
                    at ?: Spot(items.size).takeIf { !afterNote && nextIs(items, s) }
                }) return false
            want = if (ready) -1 else s
            stats.fromTape = ready
            resumed = false; replay = true; pauseSentence = s
            cut(paused)
            return true
        }

        /** Синтез сейчас считает предложение [s]: оно сразу за последним куском ленты. Бросить и начать заново вышло бы дольше.
         * Между ними читаемая сноска (или лента кончается внутри нее) - ждать пришлось бы и ее, это не сейчас. */
        private fun nextIs(items: List<Chunk>, s: Int): Boolean {
            if (items.lastOrNull()?.last == true) return false
            val c = items.lastOrNull { it.sourceStart >= 0 } ?: return s == from
            val w = c.ranges.lastOrNull() ?: return false
            val p = paras[paraIndex(w.second)]
            return nextSentence(sentenceStart(w.second)) == s && bare(w.third, s) && p.notes.none { p.start + it.at in w.third until s && reads(it) }
        }

        /** Предложение [want] дошло до ленты - играть с него. Не прочиталось или границу не видно - новая сессия с него. */
        private fun awaitWanted() {
            if (!queue.awaitReady(0, 0, POLL_MS)) return
            synchronized(lock) {
                if (!alive || interrupted()) return
                val s = want
                var ready = false
                val kept = queue.seek { items, _, pos ->
                    val at = Tape.sentence(items, s, ::bare)
                    ready = at != null
                    at ?: Spot(items.size).takeIf { (pos until items.size).none { items[it].last || items[it].sourceStart >= s } }
                }
                if (ready) want = -1 else if (!kept) {
                    // не команда человека: просьба таймера и начало отсчета задержки прежние
                    val stop = stopHead >= 0
                    begin(s, false, anew = true, since = goAt)
                    if (stop) stopHead = 0
                    moving = !resumed
                }
            }
        }

        /** Повтор после паузы: место чтения на начало предложения [s], но не раньше, чем начато чтение подряд. Границы Sentences и
         * синтеза разошлись (правка убрала точку), начала не найти - на последний кусок не позже него, нет и такого - все сыгранное. */
        fun rewind(s: Int) {
            if (want < 0) queue.seek { items, floor, pos ->
                val played = floor until pos
                fun sent(i: Int) = items[i].sourceStart.let { if (it < 0) Int.MAX_VALUE else sentenceStart(it) }
                Tape.sentence(items, s, ::bare)?.takeIf { it.i in played }
                    ?: Spot(played.firstOrNull { sent(it) == s } ?: played.lastOrNull { sent(it) <= s } ?: floor)
            }
        }

        /** Ошибка синтеза или вывода: сессия закрыта, модели и замок отпущены, хозяину onError. */
        fun fail(e: Throwable) = synchronized(lock) {
            Log.e(SileroModels.TAG, failure("чтение", e))
            if (!alive) return@synchronized
            close()
            if (session === this) { session = null; finish() }
            listener.onError(e)
        }

        fun start() {
            applyCapacity()
            Thread(::synth, "player-synth").apply { isDaemon = true }.start()
            Thread(::output, "player-out").apply { isDaemon = true }.start()
        }
        /** Под lock. Трек сразу на паузу: записанное в его буфер не доигрывает, пока вывод спит (flush и release - в
         * потоке вывода). */
        fun close() { alive = false; queue.close(); job?.cancel(); runCatching { track?.let(::hush) }; lock.notifyAll() }
        fun applyCapacity() {
            queue.capacityMs = if (paused && !screenOn) 0 else if (screenOn) capacityMs else SCREEN_OFF_MS
        }

        // --- синтез ---
        private fun synth() {
            synthThreadId = Process.myTid()
            var i = paraIndex(from); var off = from - paras[i].start; var first = true
            var failed = -1   // предложение, которое не вышло: второй раз - пропуск
            var row = 0       // пропусков подряд, между которыми ничего не прозвучало
            try {
                while (alive && i < paras.size) {
                    val p = paras[i]
                    fun build(from: Int, afterNote: Boolean) = TtsTexts.build(p, from, doc, prefs.footnotes, edits(), noteStart, noteEnd, image, afterNote)
                    val tts = build(off, afterNote && p.start + off == from)
                    if (tts.text.isNotBlank()) {
                        // начало абзаца так, как оно звучало бы: дальше может идти середина реплики
                        val before = if (off == 0) null else build(0, false).let { b -> b.text.take((0..b.text.length).firstOrNull { b.toSource(it) >= off } ?: 0) }
                        val sink = PlayerSink(queue, { p.start + tts.toSource(it) }, testSynthDelayFactor, p.start)
                        val e = speak(tts.text, before, voice(), first, sink)   // голос на каждый абзац: пак могли удалить посреди книги
                        first = false
                        if (!alive) return
                        if (sink.spoke) row = 0
                        if (e != null) {
                            if (e is Error || e is NoVoiceException) { giveUp(e, p.start, aloud = false); return }
                            // место упавшего: начало его предложения, а если часть предложения уже прозвучала - с нее дальше
                            val known = sink.at >= 0
                            val at = if (known) sink.at else maxOf(sink.sounded, p.start + off)
                            val s = sentenceStart(at)
                            if (s != failed) {
                                failed = s
                                off = (if (sink.sounded >= 0 && sentenceStart(sink.sounded) == s) at else maxOf(s, p.start + off)) - p.start
                                continue
                            }
                            SileroTtsService.note("плеер: пропущено место $s")
                            if (!queue.put(Chunk(ShortArray(0), false, emptyList(), s, para = p.start, skip = true))) return
                            if (++row == FAILS_MAX) { giveUp(IllegalStateException("не прочитано подряд: $row"), p.start, aloud = true); return }
                            off = if (known) sentenceEnd(s) - p.start else p.text.length
                            if (off < p.text.length) continue
                        }
                    }
                    val next = paras.getOrNull(i + 1)
                    val pause = PlayerRules.pauseFactor(p.kind, next != null && next.start in chapterStarts)
                    if ((tts.text.isNotBlank() || pause > 1) &&
                        !queue.put(Chunk(ShortArray(sr * engine.paragraphPauseMs / 1000 * pause), false, emptyList(), -1, paraEnd = true, para = p.start))) return
                    i++; off = 0
                }
            } catch (e: Throwable) { giveUp(e, paras[i].start, aloud = false); return }
            if (alive) queue.put(Chunk(ShortArray(0), false, emptyList(), -1, last = true))
        }

        /** Задача синтеза одного текста ([before] - начало его абзаца); не null - сбой ([Error] и [NoVoiceException] повторять незачем). */
        private fun speak(text: String, before: String?, voice: String?, fast: Boolean, sink: PlayerSink): Throwable? {
            val j = SynthJob(app, null, pool, clock).also { job = it }
            if (!alive) return null
            keepAwake(this)
            clock.lastAudioAt = System.currentTimeMillis()   // задачи плеера lead_in не делают
            val e = try {
                val st = j.run(SynthRequest(text, null, null, 100, 100, Process.myUid(), null,
                    player = true, fastStart = fast, rateOverride = 1f, sampleRate = sr, before = before), sink, who = voice to null)
                if (st != null) { stats.synthMs += st.synthMs; stats.audioMs += st.audioMs }
                if (!sink.failed) return null
                when (sink.errorCode) {
                    TextToSpeech.ERROR_NOT_INSTALLED_YET -> NoVoiceException()
                    TextToSpeech.ERROR_SERVICE -> OutOfMemoryError()
                    else -> IllegalStateException("ошибка ${sink.errorCode}")
                }
            } catch (e: Throwable) { ((e as? ExecutionException)?.cause ?: e).also { Log.e(SileroModels.TAG, failure("задача синтеза", it)) } }
            return if (e is Exception && !models.loaded) NoVoiceException(e) else e
        }

        /** Дальше абзаца [para] не читаем: посчитанное доигрывается, [aloud] - и фраза об этом голосом, потом onError. */
        private fun giveUp(e: Throwable, para: Int, aloud: Boolean) {
            if (aloud) say(failedPhrase)?.forEach { if (!queue.put(it)) return }
            queue.put(Chunk(ShortArray(0), false, emptyList(), -1, last = true, para = para, error = e))
        }

        // --- вывод ---
        private var frames = 0L          // записано в AudioTrack с последнего flush
        private var fillFrom = 0L        // кадр, с которого трек копит полный буфер, прежде чем зазвучать: после flush 0, после недобора - его место
        private var started = false
        private val words = ArrayDeque<Word>()
        private val history = ArrayList<Played>()    // записанные в трек от начала услышанного предложения
        private var lastSent = from  // предложение последнего взятого куска со словами
        private var heardSent = -1
        // замер первого звука: кадр начала первого куска речи после play или resume
        private var markPending = true; private var markFrame = -1L; private var markT0 = 0L; private var markResume = false
        private var drained = false
        private var edge = false     // место чтения поставлено у края готового, запас еще не набрался: недобор ожидаем
        private var handled = 0      // перестановок места обработано выводом
        private fun interrupted() = paused || cuts != handled

        private fun output() {
            var t: AudioTrack? = null
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                outputThreadId = Process.myTid()
                t = trackFactory(sr)
                stats.tracks++
                // громкость и публикация трека одним куском под lock: смена volume между ними не теряется
                synchronized(lock) { t.setVolume(volume); testBeforePublish?.invoke(); if (alive) track = t }
                loop(t)
            } catch (e: Throwable) { fail(e) } finally {
                synchronized(lock) { track = null }
                t?.let { runCatching { it.pause(); it.flush() }; it.release() }
            }
        }

        private fun loop(t: AudioTrack) {
            markT0 = t0
            var need = START
            while (alive) {
                if (interrupted()) { need = cutWait(t); continue }
                if (want >= 0) { awaitWanted(); continue }
                if (need != NONE) {
                    val ready = if (need == START) queue.awaitReady(START_MS, 2, POLL_MS) else queue.awaitReady(UNDERRUN_MS, Int.MAX_VALUE, POLL_MS)
                    tick(t)
                    if (!ready) continue
                    need = NONE
                }
                val playing = started && head(t) < frames
                if (edge && queue.bufferedMs >= START_MS) edge = false
                // под lock: взятое не с того места, куда уже ушла команда, потерялось бы
                val q = synchronized(lock) { if (interrupted()) null else queue.take() }
                if (q == null) {
                    tick(t)
                    if (interrupted()) continue
                    // звук кончился, а впереди пусто: недобор, ждать запаса; сразу после перехода к краю готового - как на старте
                    if (started && head(t) >= frames && !drained) {
                        drained = true; fillFrom = frames
                        if (edge) need = START else {
                            stats.underruns++; need = UNDERRUN
                            Log.i(SileroModels.TAG, "плеер: недобор, жду запаса")
                            synchronized(lock) { if (alive && !interrupted()) listener.onUnderrun() }
                        }
                        edge = false
                    }
                    // в треке еще есть звук: ждать на lock (nap), чтобы не проспать границу и просьбу таймера
                    else if (playing) { if (edge) fill(t); nap(t) }
                    else queue.awaitReady(0, 0, POLL_MS)
                    continue
                }
                if (q.sourceStart >= 0) lastSent = sentenceStart(q.sourceStart)
                val c = Played(q, lastSent)
                // конец главы раньше обрыва: следующая глава могла упасть на первом же предложении, а таймер просил только эту
                if (stopAt in 0..q.para && (history.lastOrNull { it.c.para >= 0 }?.c?.para ?: Int.MAX_VALUE) < stopAt &&
                    (drain(t) || stopHere(q.para, q))) continue
                if (q.last) { if (drain(t) || !end(q.error)) continue; return }
                // таймер: следующее за услышанным предложение еще не записано - доиграть записанное и встать на
                // паузу перед ним (уже записанное начало ловит tick по голове трека)
                // (history пуста - после play или resume еще ничего не звучало, останавливаться рано)
                if (stopHead >= 0 && history.isNotEmpty() && c.sent > stopTarget() && (drain(t) || stopHere(c.sent, q))) continue
                // фраза таймера звучит мимо ленты: после паузы и перехода ее нет
                if (phrase != null && phraseHere(c)) {
                    val sent = history.last().sent
                    synchronized(lock) { phrase.also { phrase = null } }?.forEach { play(t, Played(it, sent)) }
                }
                play(t, c)
            }
        }

        private fun play(t: AudioTrack, c: Played) {
            history += c
            // долго нет слов с подсветкой (одни числа, тишина): история не растет без конца
            if (history.size > HISTORY_MAX) history.subList(0, history.size - HISTORY_MAX).clear()
            write(t, c)
        }

        /** Перед [next] место для фразы таймера: конец абзаца, а заждались - и конец предложения. */
        private fun phraseHere(next: Played): Boolean {
            val prev = history.lastOrNull() ?: return false
            return prev.c.paraEnd || next.sent > prev.sent && SystemClock.elapsedRealtime() - phraseAt > PHRASE_WAIT_MS
        }

        /** Пишет кусок; прерванный паузой, переходом или закрытием - не до конца. */
        private fun write(t: AudioTrack, p: Played) {
            val c = p.c
            var pcm = c.pcm; var ranges = c.ranges
            if (c.speech) {
                val k = tempo
                if (k != 1f) { pcm = Tempo.stretch(pcm, sr, k); ranges = ChunkTiming.scaleRanges(ranges, c.pcm.size, pcm.size) }
                lastChunkSamples = pcm.size
                // долгая тишина (пауза, недобор, первый play): выход уснул, первое слово съест подъем громкости
                if (SystemClock.elapsedRealtime() - soundAt > SileroTtsService.LEAD_GAP_MS && frames == head(t)) {
                    val ms = if (bluetooth(t)) LEAD_IN_A2DP_MS else SileroTtsService.LEAD_IN_MS
                    if (!frames(t, ShortArray(sr * ms / 1000))) return
                }
                if (markPending) { markFrame = frames; markPending = false }
            }
            p.frame = frames
            val base = frames
            for ((at, s, e) in ranges) words.addLast(Word(base + at, s, e))
            // без слов: число (концы равны) или место пропущенного предложения (-1)
            if (ranges.isEmpty() && c.sourceStart >= 0) words.addLast(Word(base, c.sourceStart, if (c.skip) -1 else c.sourceStart))
            drained = false
            if (!frames(t, pcm)) return
            if (c.speech && ranges.isNotEmpty()) synchronized(lock) {
                if (alive && !interrupted()) listener.onProgress(ranges.last().third - ranges.first().second, c.pcm.size * 1000L / sr)
            }
        }

        /** Неблокирующая запись с подсветкой по ходу; false: пауза или закрытие. Буфер полон, а вывод встал - ошибка. */
        private fun frames(t: AudioTrack, pcm: ShortArray): Boolean {
            var off = 0
            val stall = Stall(STALL_MS)
            while (off < pcm.size) {
                synchronized(lock) {
                    if (!alive || interrupted()) return false
                    if (!started) { t.setVolume(volume); t.play(); started = true }
                }
                val n = t.write(pcm, off, pcm.size - off, AudioTrack.WRITE_NON_BLOCKING)
                if (n < 0) throw IllegalStateException("AudioTrack.write $n")
                off += n; frames += n
                tick(t)
                if (stall.stuck(head(t), SystemClock.elapsedRealtime()) && n == 0) throw IllegalStateException("вывод встал")
                if (n == 0) nap(t)
            }
            return true
        }

        /** Буфер трека полон: спать, пока в нем не останется ~150 мс, но не дольше следующего слова (при включенном
         * экране подсветка), границы таймера и 200 мс. Вместо опроса каждые 10 мс. Команды будят (lock.notifyAll). */
        private fun nap(t: AudioTrack) {
            testNapHook?.invoke()
            synchronized(lock) {
                if (!alive || interrupted()) return
                val h = head(t)
                var ms = (frames - h) * 1000 / sr - 150
                if (screenOn) words.firstOrNull()?.let { ms = minOf(ms, (it.frame - h) * 1000 / sr) }
                stopBoundary()?.let { ms = minOf(ms, (it.frame - h) * 1000 / sr) }
                lock.wait(ms.coerceIn(SLICE_MS, NAP_MAX_MS))
            }
        }

        /** Подсветка по голове, замеры, замок процессора. */
        private fun tick(t: AudioTrack) {
            val h = head(t)
            val now = SystemClock.elapsedRealtime()
            if (!alive) return
            if (started && h < frames) soundAt = now
            if (markFrame >= 0 && h > markFrame) synchronized(lock) {
                if (alive && !interrupted()) {
                    if (markResume) stats.resumeAudioMs = now - markT0 else {
                        stats.firstAudioMs = now - markT0
                        if (moving) SileroTtsService.note("плеер: переход ${stats.firstAudioMs} мс, ${if (stats.fromTape) "с ленты" else "от синтеза"}")
                    }
                    listener.onSound()
                }
                markFrame = -1; markResume = false
            }
            if (stats.fill3sMs < 0 && queue.speechPut * 1000 >= 3000L * sr) stats.fill3sMs = now - t0
            // таймер: голова дошла до начала уже записанного следующего предложения - стоп до его первого слова
            stopBoundary()?.let { b -> if (h >= b.frame) { stopHere(b.sent, b.c); return } }
            if (words.isNotEmpty() && words.first().frame <= h) synchronized(lock) {
                while (alive && !interrupted() && words.isNotEmpty() && words.first().frame <= h) heard(words.removeFirst())
            }
            if (started) keepAwake(this)
        }

        /** Предложение, которое таймер дает дочитать: чей кусок звучал в момент просьбы, или последнее услышанное по
         * словам (кусок из двух предложений). history не пуста. */
        private fun stopTarget(): Int = maxOf(heardSent, (history.lastOrNull { it.frame in 0..stopHead } ?: history.first()).sent)
        /** Первый уже записанный кусок следующего за услышанным предложения, если таймер просит стоп. */
        private fun stopBoundary(): Played? =
            if (stopHead < 0 || history.isEmpty()) null else stopTarget().let { s -> history.firstOrNull { it.sent > s && it.frame >= 0 } }

        /** Стоп таймера перед предложением [next]: пауза (resume начнет с его куска [at], без него - с начала предложения),
         * записанное дальше выбрасывается, onEnd. false: просьбы уже нет (выполнила pause() или сняла другая команда). */
        private fun stopHere(next: Int, at: Chunk? = null): Boolean = synchronized(lock) {
            if (!alive || interrupted() || stopHead < 0 && stopAt < 0) return false
            stopHead = -1; stopAt = -1
            if (at != null) queue.seek { items, _, _ -> items.indexOf(at).takeIf { it >= 0 }?.let(::Spot) } else rewind(next)
            paused = true; cuts++; pausedAt = SystemClock.elapsedRealtime(); pauseSentence = next
            runCatching { track?.pause() }
            applyCapacity(); wake.release()
            listener.onEnd()
            true
        }

        private fun heard(w: Word) {
            if (w.end < 0) { listener.onSkip(w.start); return }
            heardOffset = w.start; heardEnd = w.end
            listener.onWord(w.start, w.end)
            if (!alive || interrupted()) return   // из onWord позвали stop/seek/pause
            val s = sentenceStart(w.start)
            if (s != heardSent) {
                heardSent = s
                listener.onSentence(s, sentenceEnd(s))
                val k = history.indexOfFirst { it.sent == s }
                if (k > 0) history.subList(0, k).clear()
            }
        }

        /** После play, flush или простоя без данных трек молчит, пока не наберет полный буфер: короткий хвост ("Да." после
         * паузы или недобора) не зазвучал бы никогда, добить тишиной. */
        private fun fill(t: AudioTrack) {
            val buf = t.bufferSizeInFrames
            if (started && head(t) < frames && frames < fillFrom + buf) frames(t, ShortArray((fillFrom + buf - frames).toInt()))
        }

        /** Доиграть записанное; true: прервано паузой или переходом. Вывод встал совсем ([Stall]) - дальше не ждет. */
        private fun drain(t: AudioTrack): Boolean {
            fill(t)
            val stall = Stall(STALL_MS)
            while (alive && started && head(t) < frames) {
                if (interrupted()) return true
                if (stall.stuck(head(t), SystemClock.elapsedRealtime())) { Log.w(SileroModels.TAG, "плеер: вывод встал, конец без доигрывания"); break }
                tick(t); nap(t)
            }
            tick(t)
            return interrupted()
        }

        /** Конец книги или, с [error], обрыв. false: пауза успела раньше (и сама ответила onEnd на просьбу таймера) или таймер
         * просил встать как раз перед обрывом (ошибку найдет следующий play); сессия живет дальше. */
        private fun end(error: Throwable?): Boolean {
            testBeforeEnd?.invoke()
            return synchronized(lock) {
                if (!alive) return@synchronized true
                if (interrupted()) return@synchronized false
                if (error != null) { if (stopHead >= 0 && stopHere(lastSent)) return@synchronized false; fail(error); return@synchronized true }
                close()
                if (session === this) { session = null; finish() }
                listener.onEnd()
                true
            }
        }

        /** Место чтения переставлено (пауза, переход): буфер AudioTrack выбросить, на паузе ждать. Возвращает, какого запаса ждать. */
        private fun cutWait(t: AudioTrack): Int {
            synchronized(lock) { t.pause(); t.flush() }   // под замком: команда еще сводит громкость (hush)
            frames = 0; fillFrom = 0; started = false; drained = false; words.clear()
            val sounded = history.isNotEmpty()
            history.clear(); heardSent = -1
            while (true) {
                synchronized(lock) {
                    if (!alive) return NONE
                    if (!paused) {
                        handled = cuts
                        markResume = resumed; markPending = true; markFrame = -1; markT0 = goAt
                        if (stopHead > 0) stopHead = 0   // просьба пришла до flush: голова была старая
                        edge = queue.bufferedMs < START_MS
                        return (if (replay || sounded) NONE else START).also { replay = false }
                    }
                    if (SystemClock.elapsedRealtime() - pausedAt >= (testAutoStopMs ?: AUTO_STOP_MS)) {
                        // 10 минут паузы: как stop() с запоминанием места, resume() начнет с него заново
                        val s = pauseSentence
                        close()
                        if (session === this) { session = null; autoResume = s; finish() }
                        return NONE
                    }
                    lock.wait(POLL_MS)
                }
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
        /** Сыгранное на ленте: переход назад без синтеза. 120 с при 48 кГц - 11,5 МБ, столько же впереди при погашенном экране. */
        private const val KEEP_MS = 120_000
        private const val KEEP_LOW_RAM_MS = 30_000
        private const val POLL_MS = 50L
        private const val SLICE_MS = 10L
        private const val NAP_MAX_MS = 200L
        private const val HISTORY_MAX = 64
        private const val FAILS_MAX = 3
        private const val FADE_MS = 10L
        /** Голова трека стоит столько - вывод не проснется. С запасом: Bluetooth просыпается секунды. */
        private const val STALL_MS = 10_000L

        /** Строка журнала: в сообщении исключения бывает текст книги, его не пишем. */
        private fun failure(stage: String, e: Throwable) = SynthJob.playerFailure(stage, e, "", emptyList(), null)

        private fun newTrack(sr: Int): AudioTrack {
            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            return AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(minBuf, sr))   // 500 мс моно 16 бит = sr байт
                .setTransferMode(AudioTrack.MODE_STREAM).build()
        }

        /** Через сколько мс выгружать модели книги по простою; 0 - сейчас. Ими пользовались недавно - через остаток. */
        @VisibleForTesting fun unloadDelay(now: Long, lastUseAt: Long, idleMs: Long): Long = (idleMs - (now - lastUseAt)).coerceAtLeast(0)

        private fun idleMs(prefs: Prefs) = testIdleMs ?: (prefs.idleMinutes.coerceAtLeast(1) * 60_000L)
        /** Простой до выгрузки и срок паузы до автостопа в тестах. */
        @VisibleForTesting @Volatile var testIdleMs: Long? = null
        @VisibleForTesting @Volatile var testAutoStopMs: Long? = null
        /** Зовется в [preload] перед загрузкой модели. */
        @VisibleForTesting @Volatile var testBeforeLoad: (() -> Unit)? = null

        /** Выгрузка тройки книги и английского клиента книги по простою после stop. Модели сервиса здесь ни при чем, их
         * держит он сам. Окончательно (другая книга уже читает, недавняя проба) перепроверяет SileroModels под своим
         * монитором. Ссылок на SpeechLoop и книгу нет: отложенный Runnable их не держит. */
        private class IdleUnload(val app: Context, val prefs: Prefs, val handler: Handler) : Runnable {
            override fun run() {
                val models = SileroModels.player(app)
                val idle = idleMs(prefs)
                val wait = unloadDelay(SystemClock.elapsedRealtime(), models.lastUseAt, idle)
                if (wait > 0) handler.postDelayed(this, wait)
                else Thread {
                    if (models.releaseIfIdle(idle)) { EnglishProxy.player(app).release(); SileroTtsService.note("плеер: модели выгружены по простою") }
                }.start()
            }
        }
        private const val LEAD_IN_A2DP_MS = 600
        private const val PHRASE_WAIT_MS = 20_000L
        private const val AUTO_STOP_MS = 10 * 60_000L
        private const val WAKE_MS = 10 * 60_000L
        /** Пул задач синтеза плеера: другой, чем поток, который зовет run (run ставит следующий сегмент в пул и ждет). */
        private val pool by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "player-pool").apply { isDaemon = true } } }
    }
}
