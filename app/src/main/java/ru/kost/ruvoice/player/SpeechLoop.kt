package ru.kost.ruvoice.player

import android.app.ActivityManager
import android.content.Context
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
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.Aloud
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Lists
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.audio.BookSound
import ru.kost.ruvoice.audio.ChapterSound
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.audio.Tempo
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.BookSynth.Companion.failure
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Signs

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
    /** Картинка прочитана, и чтение на ней стоит ([PlayerPrefs.imageStop]): [waits] - на паузе до resume, иначе пойдет дальше само. */
    fun onImage(waits: Boolean) {}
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
    /** Задач, где английский должен был прочитать другой движок, а прочитан он по-русски. */
    @Volatile var enMissed = 0
    @Volatile var tracks = 0
}

/** Цикл чтения книги: поток синтеза ([BookSynth.Run]) идет по абзацам (сквозь главы) и кладет звук в [AudioQueue], поток
 * вывода берет из нее, растягивает темпом и пишет в AudioTrack, подсвечивает слова по голове воспроизведения.
 * Очередь - лента с местом чтения: пауза и переход к тому, что на ней есть, только переставляют его, синтез идет дальше.
 * Переход мимо ленты и refresh - новая сессия со своей лентой и потоками; старая гаснет сама.
 * Звук, фокус и позиция в BookStore - у хозяина (сервиса); здесь [volume], команды и [heardOffset].
 * [edits]: правки произношения книги, читаются на каждый абзац (refresh() после правки). [ownVoice]: свой голос книги, "" - нет.
 * [skips]: что не читать. [leadIn]: тишина перед первым звуком ([PlayerRules.leadIn]). [signs]: выбор книги для "10:10", математики и ходов. [lists]: списки вместо включенных. [ours]: проба голоса RuVoice, другой движок не читает. */
class SpeechLoop(ctx: Context, private val doc: BookDoc, private val prefs: PlayerPrefs,
                 private val edits: () -> List<ParaEdit>, private val listener: SpeechListener,
                 private val capacityMs: Int = 45000,
                 private val ownVoice: () -> String = { "" }, private val signs: () -> Signs = { Signs() }, private val skips: () -> List<SkipRule> = { emptyList() },
                 private val leadIn: () -> Int = { prefs.leadIn }, lists: Lists? = null, private val ours: Boolean = false) {
    private val app = ctx.applicationContext
    private val engine = Prefs(app)
    /** Своя тройка книги; ударения считает общая с сервисом (SileroModels.player). */
    private val models = SileroModels.player(app)
    private val sr = engine.sampleRate
    val stats = LoopStats()
    private val book = BookSynth(app, doc, engine, sr, { prefs.footnotes }, edits, ::voice, stats, signs = signs, skips = skips, lists = lists, ahead = if (lists == null) Ahead(Ahead.root(app), doc) else null, ours = ours, aloud = true)
    private val paras get() = book.paras
    /** Он же будит вывод: всякая смена состояния, от которой зависит его сон, зовет notifyAll. */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val lock = Object()
    @Volatile private var session: Session? = null
    private var held = false
    /** Сколько сыгранного держит лента. */
    private val keepMs = if (app.getSystemService(ActivityManager::class.java).isLowRamDevice) KEEP_LOW_RAM_MS else KEEP_MS
    /** Последняя команда - переход: его задержку в журнал. Под lock. */
    private var moving = false
    /** Позиция, с которой resume() начнет после автостопа ([PlayerPrefs.holdMinutes] паузы), -1 нет. */
    private var autoResume = -1
    /** Когда в последний раз звучало (lead_in после тишины). */
    @Volatile private var soundAt = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val unload = IdleUnload(app, engine, handler)
    private val wake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:player")
        .apply { setReferenceCounted(false) }
    @Volatile private var wakeAt = 0L
    // фраза таймера ждет места в выводе; под lock
    private var phraseId = 0
    private var phraseBy = 0L
    @Volatile private var phrase: List<Chunk>? = null

    /** false: запас очереди 120 с (реже просыпаться), true: [capacityMs]. */
    @Volatile var screenOn = true
        set(v) { field = v; synchronized(lock) { session?.applyCapacity(); lock.notifyAll() } }
    /** Темп со следующего куска: [PlayerPrefs.pace]. */
    @Volatile var tempo = prefs.pace
    /** Громкость и тембр книги из настроек: с того, что еще не записано в трек, то есть через полсекунды. */
    @Volatile var sound = prefs.sound
    /** Свои звуки перед новой главой, готовые для трека: каждой главе следующий по очереди. */
    @VisibleForTesting @Volatile var chimes = emptyList<ShortArray>(); private set
    private val chapterStarts by lazy { Chapters.starts(doc) }
    /** Взять их из настроек. Читает с диска, не на главном потоке; пропал или испорчен - книга идет без него. */
    fun loadChime() { chimes = ChapterSound.chosen(ChapterSound.dir(app), prefs.chapterSound).mapNotNull { ChapterSound.load(it, sr, engine.volume) } }
    /** Громкость вывода (приглушение, затухание по таймеру), сразу. */
    @Volatile var volume = 1f
        set(v) { field = v; synchronized(lock) { session?.track?.setVolume(v) } }
    @VisibleForTesting @Volatile var testSynthDelayFactor = 0f
    /** AudioTrack по частоте; тесты подменяют (ошибка создания трека). */
    @VisibleForTesting @Volatile var trackFactory: (Int) -> AudioTrack = { newTrack(app, it) }
    /** Зовется потоком вывода перед сном при полном буфере трека. */
    @VisibleForTesting @Volatile var testNapHook: (() -> Unit)? = null
    /** Зовется потоком вывода между громкостью нового трека и его публикацией (под замком). */
    @VisibleForTesting @Volatile var testBeforePublish: (() -> Unit)? = null
    /** Зовется потоком вывода между последним звуком книги и ее концом. */
    @VisibleForTesting @Volatile var testBeforeEnd: (() -> Unit)? = null
    @VisibleForTesting val holdsModels: Boolean get() = synchronized(lock) { held }
    @VisibleForTesting fun testTrack(): AudioTrack? = session?.track
    /** Сколько звука готово впереди, мс до растяжки темпом. */
    @VisibleForTesting val aheadMs: Int get() = session?.queue?.bufferedMs ?: 0
    @VisibleForTesting @Volatile var lastChunkSamples = 0; private set
    @VisibleForTesting @Volatile var synthThreadId = 0; private set
    @VisibleForTesting @Volatile var outputThreadId = 0; private set
    /** Начало последнего прозвучавшего слова; после play/seek - начало предложения, с которого играем. */
    @Volatile var heardOffset = -1; private set
    /** Конец того же слова, -1 после play/seek. */
    @Volatile private var heardEnd = -1
    /** Просьба таймера остановиться: голова трека в ее момент (что звучало, то и дочитать), -1 просьбы нет. Под lock. */
    @Volatile private var stopHead = -1L
    /** Таймер до конца главы или до закладки: встать, как [stopAtSentenceEnd], перед первым звуком предложения с этого места
     * книги; -1 нет. Если оно уже записано в трек, не сработает. */
    @Volatile var stopAt = -1

    // --- предложения ---
    private fun paraIndex(offset: Int) = book.paraIndex(offset)
    private fun startsOf(i: Int) = book.startsOf(i)
    fun sentenceStart(offset: Int): Int = book.sentenceStart(offset)
    private fun nextSentence(s: Int) = walk(s, ::after)
    private fun prevSentence(s: Int) = walk(s, ::before)
    /** Следующее предложение по [step] мимо тех, что молчат: шаг назад на такое вернул бы к тому же. Дальше ничего - [s]. */
    private fun walk(s: Int, step: (Int) -> Int): Int { var t = s; while (true) { val n = step(t); if (n == t) return s; t = n; if (!muted(t)) return t } }
    /** Предложение [s] молчит целиком: по правилам [skips] или букв в нем нет ("..."). Картинка без подписи не молчит: на ней стоят. */
    fun muted(s: Int): Boolean {
        val p = paras[paraIndex(s)]; val off = SkipRules.spans(p, skips())
        return (off.isNotEmpty() || p.kind != ParaKind.IMAGE) && (s - p.start until sentenceEnd(s) - p.start).none { k -> p.text[k].isLetterOrDigit() && off.none { k in it } }
    }
    private fun after(s: Int): Int { val i = paraIndex(s); return startsOf(i).firstOrNull { it > s } ?: (i + 1 until paras.size).firstOrNull(::voiced)?.let { paras[it].start } ?: s }
    /** Смена сцены и молчащая картинка беззвучны: шаг назад на них вернул бы к тому же предложению. */
    private fun voiced(i: Int) = paras[i].kind != ParaKind.SCENE && doc.images[paras[i].start]?.decorative != true && !(paras[i].kind == ParaKind.IMAGE && prefs.imagesSilent)
    private fun before(s: Int): Int {
        val i = paraIndex(s); val a = startsOf(i)
        return a.lastOrNull { it < s } ?: (i - 1 downTo 0).firstOrNull(::voiced)?.let { startsOf(it).last() } ?: s
    }
    private fun sentenceEnd(s: Int): Int = book.sentenceEnd(s)
    private fun bare(a: Int, b: Int) = book.bare(a, b)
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
    /** Читать с начала предложения, в котором [fromOffset] ("читать отсюда"), [exact] - прямо с этого слова: всегда запускает звук. */
    fun play(fromOffset: Int, exact: Boolean = false) = begin(fromOffset, false, exact = exact)

    /** Звучит сноска, вставленная после своей метки: место метки, иначе null. Слова вставки начинаются на метке, а за нее
     * заходит только знак книги, приклеенный к последнему. */
    val inNote: Int? get() {
        val at = heardOffset
        if (at < 0 || !bare(at, heardEnd)) return null
        val p = paras[paraIndex(at)]
        return at.takeIf { p.notes.any { n -> p.start + n.at == at && doc.notes[n.id] != null } }
    }
    /** Чтение сносок или ходов словами включили или выключили, сменили паузы или высоту: звучащее предложение доигрывает как начато, следующие уже по-новому. */
    fun notesChanged() = synchronized(lock) {
        val s = session
        if (s == null || s.paused) { if (active) refresh() } else { s.swap = true; lock.notifyAll() }
    }
    private fun reads(n: NoteRef) = prefs.footnotes && doc.notes[n.id] != null
    /** Сноску [note] ([inNote]) не дочитывать: дальше с того, что стоит за меткой. */
    fun playAfterNote(note: Int) = begin(note, false, afterNote = true)

    /** Читать с начала предложения ([afterNote] и [exact] - ровно отсюда): место есть на ленте - с нее, иначе (и при [anew]) новой сессией.
     * [exact] - всегда новой: слово из середины готового звука начиналось бы с хвоста прежнего.
     * [paused]: стоит на паузе, синтез дозаполняет очередь по правилу экрана. [since]: от чего считать задержку первого звука. */
    private fun begin(fromOffset: Int, paused: Boolean, afterNote: Boolean = false, anew: Boolean = false,
                      since: Long = SystemClock.elapsedRealtime(), exact: Boolean = false): Unit = synchronized(lock) {
        generation++
        autoResume = -1; stopHead = -1
        handler.removeCallbacks(unload)
        if (paras.isEmpty()) { session?.close(); session = null; listener.onEnd(); return }
        val from = if (afterNote || exact) fromOffset else sentenceStart(fromOffset.coerceIn(0, doc.length))
        heardOffset = from; heardEnd = -1
        stats.firstAudioMs = -1; stats.resumeAudioMs = -1
        moving = session != null && !anew
        if (paused) wake.release() else keepAwake(true)
        if (!anew && !exact && session?.moveTo(from, paused, afterNote) == true) return
        session?.close()
        if (!held) { models.hold(); held = true }
        stats.fill3sMs = -1; stats.fromTape = false
        session = Session(from, paused, afterNote, since).also { it.start() }
    }

    /** На паузе (и после автостопа) остаемся на паузе, во время чтения читаем дальше. */
    private fun restart(offset: Int, anew: Boolean = false, exact: Boolean = false) = synchronized(lock) { begin(offset, session?.paused ?: (autoResume >= 0), anew = anew, exact = exact) }

    fun seekTo(offset: Int, exact: Boolean = false) = restart(offset, exact = exact)
    /** Голос, правки или сноски сменились: посчитанное не годится. */
    fun refresh() = restart(anchor(), anew = true)
    /** На паузе уходили в другое приложение: голос чужого движка "как в нем самом" там могли сменить, а движок об этом не говорит. Посчитанное
     * прежним голосом выбрасываем, дальше читает нынешний. Картинку, на которой стояли, уже показали. */
    fun renew() { if (waiting && engine.fgVoice.isEmpty() && EnglishProxy.reader(app, engine, true) != null) synchronized(lock) { restart(session?.takeIf { it.picture }?.let { nextSentence(it.pauseSentence) } ?: anchor(), anew = true) } }

    private fun anchor(): Int = if (paras.isEmpty()) 0 else synchronized(lock) {
        session?.takeIf { it.paused }?.pauseSentence ?: autoResume.takeIf { it >= 0 } ?: sentenceStart(heardOffset.coerceAtLeast(0))
    }

    /** Растет на каждой команде, после которой прежние события (слова, конец, ошибка) устарели. Меняется под замком, в
     * колбэке это поколение его сессии. */
    @Volatile var generation = 0; private set

    /** Чтение идет, на паузе или встало само после долгой паузы: [seekTo] и [refresh] оставят его там же. false: не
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

    /** Предупреждение таймера голосом книги, за [leadMs] до остановки: звучит перед следующим абзацем, а если он не начался
     * за треть этого времени, перед следующим предложением (абзац бывает длиннее минуты). false: уже не надо. */
    fun warnTimer(on: Boolean, leadMs: Long = 60_000) {
        val id = synchronized(lock) { phrase = null; ++phraseId }
        if (on) Thread({
            val sec = (leadMs / 1000).toInt()
            val text = if (sec == 60) res.getString(R.string.tts_timer_warning) else res.getString(R.string.tts_timer_warning_in,
                if (sec < 60) res.getQuantityString(R.plurals.ps_seconds, sec, sec) else res.getQuantityString(R.plurals.ps_minutes_back, sec / 60, sec / 60))
            val chunks = book.say(text) ?: return@Thread
            synchronized(lock) { if (id == phraseId) { phrase = chunks; phraseBy = SystemClock.elapsedRealtime() + minOf(PHRASE_WAIT_MS, leadMs / 3) } }
        }, "player-phrase").start()
    }

    /** Слова книги для своих фраз - на ее языке. */
    val res get() = book.res
    @Volatile private var tellId = 0
    /** Сказать [text] голосом книги. Читаем - фраза прерывает книгу, и та идет дальше с начала прерванного предложения; на паузе
     * звучит сама по себе, пауза остается. Любая команда ее отменяет, новая фраза тоже; null - просто отменить. [over] - на паузе
     * договорили или раздумали; с чужого потока. */
    fun tell(text: String?, over: () -> Unit = {}) {
        val (id, g) = synchronized(lock) { ++tellId to generation }
        if (text == null) { over(); return }
        fun due() = id == tellId && g == generation
        models.hold()
        Thread({
            try {
                synchronized(lock) { if (session?.paused != false) wake.acquire(60_000) }
                val chunks = book.say(text) ?: return@Thread
                val apart = synchronized(lock) {
                    val s = session
                    if (!due()) false else if (s == null || s.paused) true else { s.tell(chunks); false }
                }
                if (apart) sayApart(chunks, ::due)
            } catch (e: Throwable) { Log.e(SileroModels.TAG, failure("своя фраза", e)) } finally {
                models.unhold()
                synchronized(lock) { if (session?.paused != false) wake.release(); if (!held) scheduleUnload() }
                over()
            }
        }, "player-tell").start()
    }

    /** Движок говорит [s] сам, на нынешнем темпе; false - прервали или не вышло. */
    private fun say(s: Aloud, begun: () -> Unit, stopped: () -> Boolean): Boolean {
        val wait = engine.fgWaitS.coerceIn(Prefs.FG_WAIT_MIN, Prefs.FG_WAIT_MAX) * 1000L
        return EnglishProxy.foreign(app, s.locale, true).aloud(s.text, s.pkg, s.voice, s.rate * tempo, s.pitch, EnglishProxy.Timeouts(init = wait, base = wait, perChar = 0), begun, stopped)
    }

    /** Фраза своим треком, мимо ленты: книга стоит. */
    private fun sayApart(chunks: List<Chunk>, due: () -> Boolean) {
        if (chunks.any { it.say != null }) { for (c in chunks) c.say?.let { if (due()) say(it, {}) { !due() } }; return }
        val k = tempo
        val t = trackFactory(sr)
        try {
            val lead = ShortArray(sr * PlayerRules.leadIn(leadIn(), bluetooth(t)) / 1000)
            val parts = listOf(lead) + chunks.map { if (it.speech && k != 1f) Tempo.stretch(it.pcm, sr, k) else it.pcm }
            val pcm = sound.apply(ShortArray(parts.sumOf { it.size }).also { all -> parts.fold(0) { at, p -> p.copyInto(all, at); at + p.size } }, sr, DoubleArray(BookSound.STATE))
            t.setVolume(volume); t.play()
            var off = 0
            while (due() && off < pcm.size) { val n = t.write(pcm, off, minOf(sr / 10, pcm.size - off)); if (n <= 0) break; off += n }
            val until = SystemClock.elapsedRealtime() + 3000
            while (due() && head(t) < off && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50)
            soundAt = SystemClock.elapsedRealtime()
            hush(t)
        } finally { t.release() }
    }

    /** Книгу открыли: модель голоса и списки замен грузятся заранее. Так и не заиграла - выгрузится по простою, как после stop. */
    fun preload() = Thread({
        try {
            testBeforeLoad?.invoke()
            val name = voice() ?: Voices.currentName(app) ?: return@Thread
            // списки замен разбираются секунды, их ждет первая же фраза; вторым потоком, как SileroTtsService.warmUp
            val other = if (ours) null else EnglishProxy.reader(app, engine, true); val lang = Speaker.lang(name, Voices.packs(app))
            Thread({ runCatching { engine.userDict(lang); if (other == null) engine.replacements(lang) else { engine.ownReplacements(lang); engine.systemReplacements(lang) } }
                .onFailure { Log.w(SileroModels.TAG, "плеер: прогрев списков", it) } }, "player-dicts").start()
            val pack = Voices.packOf(app, name)
            // читает другой движок: от нас только ударения, а его самого будим заранее
            if (other == null) models.ensureLoaded(pack) else Thread({ runCatching { EnglishProxy.foreign(app, Layers.of(lang).locale, true).run { if (engine.fgAloud) join(other.pkg, engine.fgWarm.init) else warm(other.pkg, engine.fgVoice, engine.fgWarm) } } }, "player-other").start()
            // ударениям могло не хватить памяти, а тройка книги уже загружена: выгрузка по простою нужна и ей
            try { SileroModels.shared(app).ensureStress(pack, player = true) } finally { scheduleUnload() }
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
        otherVoice = if (wanted.isEmpty() || v == wanted || engine.fgOn && !ours) null else v ?: Voices.currentName(app)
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
        if (Build.VERSION.SDK_INT >= 31) types += setOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER)
        if (Build.VERSION.SDK_INT >= 24) t.routedDevice?.let { return it.type in types }
        return app.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
    }

    /** [frame]: кадр трека, с которого кусок записан (с последнего flush), -1 еще не писался. */
    private class Played(val c: Chunk, val sent: Int) { var frame = -1L }
    private class Word(val frame: Long, val start: Int, val end: Int)

    private inner class Session(val from: Int, startPaused: Boolean, val afterNote: Boolean, val t0: Long) {
        val queue = AudioQueue(capacityMs, sr, keepMs)
        @Volatile var alive = true
        private var synth = run(from, afterNote)
        private fun run(from: Int, afterNote: Boolean = false) = book.Run(queue, from, afterNote, { testSynthDelayFactor }) { keepAwake(this) }
        /** Впереди на ленте речь по старой настройке: заменить ее, как только видно начало следующего предложения. */
        @Volatile var swap = false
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
        /** Стоит на прочитанной картинке ([look]). */
        var picture = false; private set

        // --- место чтения на ленте; все под lock ---
        /** Звук прежнего места стоп, место чтения уже новое. */
        fun cut(paused: Boolean) {
            cuts++; this.paused = paused; told = null; picture = false
            goAt = SystemClock.elapsedRealtime(); pausedAt = goAt
            track?.let(::hush)
            applyCapacity()
            lock.notifyAll()
        }

        /** Фраза, которую сказать раньше ленты ([SpeechLoop.tell]). */
        private var told: List<Chunk>? = null
        fun tell(chunks: List<Chunk>) {
            val s = sentenceStart(heardOffset.coerceAtLeast(0))
            heardOffset = s; heardEnd = -1
            rewind(s)
            resumed = true; replay = true
            cut(false)
            told = chunks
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

        /** Под lock, на потоке вывода. Первое предложение, которое еще не взято с ленты, и все за ним - заново новым синтезом. На
         * ленте его еще нет - не сейчас. */
        private fun swapTail() {
            fun starts(c: Chunk) = if (c.sourceStart < 0) emptyList() else (c.ranges.map { it.second } + c.sourceStart).map(::sentenceStart)
            var fresh: BookSynth.Run? = null
            val done = queue.swapTail { items, pos ->
                val now = items.subList(0, pos).lastOrNull { it.sourceStart >= 0 }?.let { starts(it).max() } ?: return@swapTail null
                val s = items.subList(pos, items.size).firstNotNullOfOrNull { c -> starts(c).filter { it > now }.minOrNull() } ?: return@swapTail null
                val at = Tape.sentence(items, s, ::bare)?.takeIf { it.i >= pos } ?: return@swapTail null
                Triple(items.indexOfFirst { now in starts(it) }, at, run(s).also { fresh = it })
            }
            if (!done) return
            swap = false; edge = true   // запаса впереди больше нет: ждать его - не недобор
            synth.cancel(); synth = fresh!!; synthesize()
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
            synthesize()
            Thread(::output, "player-out").apply { isDaemon = true }.start()
        }
        private fun synthesize() { val s = synth; Thread({ synthThreadId = Process.myTid(); s.run() }, "player-synth").apply { isDaemon = true }.start() }
        /** Под lock. Трек сразу на паузу: записанное в его буфер не доигрывает, пока вывод спит (flush и release - в
         * потоке вывода). */
        fun close() { alive = false; queue.close(); synth.cancel(); runCatching { track?.let(::hush) }; lock.notifyAll() }
        fun applyCapacity() {
            queue.capacityMs = if (paused && !screenOn) 0 else if (screenOn) capacityMs else SCREEN_OFF_MS
        }

        // --- вывод ---
        private var frames = 0L          // записано в AudioTrack с последнего flush
        private var fillFrom = 0L        // кадр, с которого трек копит полный буфер, прежде чем зазвучать: после flush 0, после недобора - его место
        private var started = false
        private val filter = DoubleArray(BookSound.STATE)   // хвост тембра с прошлого куска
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
                synchronized(lock) { if (interrupted()) null else told.also { told = null } }?.let { l -> val at = sentenceStart(heardOffset); l.forEach { play(t, Played(it, at)) } }
                if (want >= 0) { awaitWanted(); continue }
                if (need != NONE) {
                    val ready = if (need == START) queue.awaitReady(startMs(), 2, POLL_MS) else queue.awaitReady(UNDERRUN_MS, Int.MAX_VALUE, POLL_MS)
                    tick(t)
                    if (!ready) continue
                    need = NONE
                }
                val playing = started && head(t) < frames
                if (edge && queue.bufferedMs >= START_MS) edge = false
                if (swap) synchronized(lock) { if (alive && !interrupted()) swapTail() }
                // под lock: взятое не с того места, куда уже ушла команда, потерялось бы
                val q = synchronized(lock) { if (interrupted()) null else queue.take(::cutAt) }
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
                    else if (playing) { if (edge && short(t)) { if (soon(t)) continue; fill(t) }; nap(t) }
                    else queue.awaitReady(0, 0, POLL_MS)
                    continue
                }
                if (q.sourceStart >= 0) lastSent = sentenceStart(q.sourceStart)
                val c = Played(q, lastSent)
                // конец главы раньше обрыва: следующая глава могла упасть на первом же предложении, а таймер просил только эту
                if (stopAt in 0..place(q) && history.any { it.c.para >= 0 } && history.none { place(it.c) >= stopAt } &&
                    (drain(t) || stopHere(sentenceStart(place(q)), q))) continue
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
                // история пуста после паузы, перехода и на старте: там к главе пришли не чтением подряд
                // первая глава, до которой дочитали, - вторая в книге
                ChapterSound.turn(chimes, chapterStarts.count { it <= q.para } - 2)?.let { s -> if (history.lastOrNull { it.c.para >= 0 }?.let { q.para >= 0 && Chapters.crossed(chapterStarts, it.c.para, q.para) } == true)
                    play(t, Played(Chunk(s, false, emptyList(), -1), history.last().sent)) }
                play(t, c)
                if (q.paraEnd && stopHead < 0) doc.images[q.para]?.let { if (it.key.isNotEmpty() && !it.decorative) look(t, c) }
            }
        }

        /** Картинка [c] прочитана: дать на нее посмотреть. Место паузы - она сама, чтобы страница не ушла, а resume пойдет дальше нее. */
        private fun look(t: AudioTrack, c: Played) {
            val sec = PlayerRules.imageStop(prefs.imageStop, screenOn)
            if (sec == 0 || stopAt >= 0 && nextSentence(c.c.para) >= stopAt || drain(t)) return   // у таймера тут своя остановка
            synchronized(lock) {
                if (!alive || interrupted() || stopHead >= 0) return
                if (sec < 0) {
                    paused = true; cuts++; pausedAt = SystemClock.elapsedRealtime(); pauseSentence = c.c.para; picture = true
                    applyCapacity(); wake.release()
                }
                listener.onImage(sec < 0)
            }
            if (sec <= 0) return
            // по секунде: таймер сна и смена настроек ждать остаток не заставят
            val swapping = swap; val second = ShortArray(sr)
            play(t, Played(Chunk(second, false, emptyList(), -1, para = c.c.para), c.sent))
            repeat(sec - 1) { if (stopHead >= 0 || swap && !swapping || !frames(t, second)) return }
        }

        /** Сколько звука накопить на старте: синтез успевает с запасом и отдает его частями - меньше. */
        private fun startMs() = models.frameCost.let { c -> val k = maxOf(1f, tempo); if (c > 0 && c * QUICK * k < SileroModels.FRAME_MS) (START_QUICK_MS * k).toInt() else START_MS }

        /** Место куска в книге; у тишины - ее абзац, -1 не из книги. */
        private fun place(c: Chunk) = maxOf(c.para, c.sourceStart)
        /** Где в куске из двух предложений начинается то, перед которым встать ([stopAt]); 0 - делить нечего. */
        private fun beforeStop(c: Chunk): Int = if (c.sourceStart !in 0 until stopAt) 0 else Tape.sentence(listOf(c), stopAt, ::bare)?.at ?: 0
        /** Где кусок разделить: перед остановкой, а тому, кто говорит сам, - по предложениям: на середине его слов места не видно. */
        private fun cutAt(c: Chunk): Int {
            val stop = beforeStop(c); if (c.say == null || c.sourceStart < 0) return stop
            val next = sentenceEnd(sentenceStart(c.sourceStart)).let { s -> c.ranges.firstOrNull { it.second >= s }?.first ?: 0 }
            return listOf(stop, next).filter { it > 0 }.minOrNull() ?: 0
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
            return prev.c.paraEnd || next.sent > prev.sent && SystemClock.elapsedRealtime() > phraseBy
        }

        /** Говорит движок, который играет звук сам: наш трек пуст, места слов - по часам. */
        private var aside = false
        /** Когда он договорил и сколько после этого велено молчать. */
        private var restUntil = 0L
        /** Во сколько раз он медленнее, чем прикинули: учится на каждой фразе. */
        private var slower = 1f

        /** Кусок, который движок говорит сам. Прерванный начнется снова с начала предложения. */
        private fun aloud(t: AudioTrack, p: Played, s: Aloud) {
            if (drain(t)) return
            val c = p.c; val k = tempo; p.frame = frames; fillFrom = frames; drained = true; aside = true
            val at = c.ranges.map { (n, a, b) -> Word(n.toLong(), a, b) }.ifEmpty { if (c.sourceStart >= 0) listOf(Word(0, c.sourceStart, c.sourceStart)) else emptyList() }
            var from = 0L; var i = 0
            fun follow() {
                val now = SystemClock.elapsedRealtime(); if (from == 0L) return
                soundAt = now; keepAwake(this)
                while (i < at.size && (i == 0 || (now - from) * k >= at[i].frame * 1000 / sr * slower)) { val w = at[i++]; synchronized(lock) { if (alive && !interrupted()) heard(w, shown = false) } }
            }
            val ok = say(s, {
                if (from == 0L) {
                    from = SystemClock.elapsedRealtime()
                    if (markPending) { markPending = false; if (markResume) stats.resumeAudioMs = from - markT0 else stats.firstAudioMs = from - markT0; markResume = false }
                    synchronized(lock) { if (alive && !interrupted()) listener.onSound() }
                    follow()
                }
            }) { follow(); !alive || interrupted() }
            restUntil = SystemClock.elapsedRealtime()
            if (ok) {
                val ms = ((restUntil - from) * k).toLong()
                if (s.text.length >= 20) slower = (slower + (ms.toFloat() * sr / 1000 / c.pcm.size).coerceIn(0.3f, 3f)) / 2
                if (c.ranges.isNotEmpty()) synchronized(lock) { if (alive && !interrupted()) listener.onProgress(c.ranges.last().third - c.ranges.first().second, ms) }
            } else if (c.sourceStart >= 0) synchronized(lock) {
                // не ответил: это предложение и минуту после него читает голос RuVoice, как и у движка, который отдает звук
                if (!alive || interrupted()) return
                val stop = stopHead >= 0
                begin(sentenceStart(c.sourceStart), false, anew = true)
                if (stop) stopHead = 0
            }
        }

        /** Пауза книги после его слов: она идет, пока он готовится к следующим. */
        private fun rest(c: Chunk) {
            restUntil += c.pcm.size * 1000L / sr; val swapping = swap
            while (true) {
                keepAwake(this)
                synchronized(lock) {
                    val left = restUntil - SystemClock.elapsedRealtime()
                    if (left <= 0 || !alive || interrupted() || stopHead >= 0 || swap && !swapping) return
                    lock.wait(minOf(left, 1000L))
                }
            }
        }

        /** Пишет кусок; прерванный паузой, переходом или закрытием - не до конца. */
        private fun write(t: AudioTrack, p: Played) {
            val c = p.c
            c.say?.let { aloud(t, p, it); return }
            if (aside && !c.speech && c.pcm.isNotEmpty() && c.pcm.all { it == 0.toShort() }) { p.frame = frames; rest(c); return }
            if (c.speech) aside = false
            var pcm = c.pcm; var ranges = c.ranges
            if (c.speech) {
                val k = tempo
                if (k != 1f) { pcm = Tempo.stretch(pcm, sr, k); ranges = ChunkTiming.scaleRanges(ranges, c.pcm.size, pcm.size) }
                lastChunkSamples = pcm.size
                // долгая тишина (пауза, недобор, первый play): выход уснул, первое слово съест подъем громкости
                if (SystemClock.elapsedRealtime() - soundAt > SileroTtsService.LEAD_GAP_MS && frames == head(t)) {
                    val ms = PlayerRules.leadIn(leadIn(), bluetooth(t))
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
            if (!frames(t, pcm, !c.speech && c.para >= 0 && pcm.size > sr * PlayerPrefs.MAX_PAUSE / 1000)) return
            if (c.speech && ranges.isNotEmpty()) synchronized(lock) {
                if (alive && !interrupted()) listener.onProgress(ranges.last().third - ranges.first().second, c.pcm.size * 1000L / sr)
            }
        }

        /** Неблокирующая запись с подсветкой по ходу; false: пауза или закрытие. Буфер полон, а вывод встал - ошибка. [idle] - длинная
         * пауза книги: таймер попросил встать или ее саму сменили - остаток не ждать. */
        private fun frames(t: AudioTrack, raw: ShortArray, idle: Boolean = false): Boolean {
            var off = 0; var s = sound
            val before = filter.copyOf()
            fun shape() = s.apply(raw, sr, before.copyInto(filter))
            var pcm = shape()
            val stall = Stall(STALL_MS); val swapping = swap
            while (off < pcm.size) {
                if (idle && (stopHead >= 0 || swap && !swapping)) return true
                if (s != sound) { s = sound; pcm = Pcm.join(pcm, shape(), off, sr * FADE_MS.toInt() / 1000) }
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
            // пока доигрывалось записанное, таймер могли продлить: граница теперь дальше этого куска
            if (!alive || interrupted() || stopHead < 0 && stopAt !in 0..(at?.let(::place) ?: -1)) return false
            stopHead = -1; stopAt = -1
            heardOffset = next; heardEnd = -1   // пауза сразу после продолжения не вернет к прошлому предложению
            if (at != null) queue.seek { items, _, _ -> items.indexOf(at).takeIf { it >= 0 }?.let(::Spot) } else rewind(next)
            paused = true; cuts++; pausedAt = SystemClock.elapsedRealtime(); pauseSentence = next
            runCatching { track?.pause() }
            applyCapacity(); wake.release()
            listener.onEnd()
            true
        }

        /** [shown] - слово можно подсветить: место точное. */
        private fun heard(w: Word, shown: Boolean = true) {
            if (w.end < 0) { listener.onSkip(w.start); return }
            heardOffset = w.start; heardEnd = w.end
            listener.onWord(w.start, if (shown) w.end else w.start)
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
            if (started && head(t) < frames && short(t)) frames(t, ShortArray((fillFrom + t.bufferSizeInFrames - frames).toInt()))
        }
        private fun short(t: AudioTrack) = frames < fillFrom + t.bufferSizeInFrames

        /** Следующая часть того же предложения вот вот придет: тишина легла бы посреди фразы. */
        private fun soon(t: AudioTrack): Boolean {
            val till = SystemClock.elapsedRealtime() + SOON_MS
            while (SystemClock.elapsedRealtime() < till) {
                val end = stopBoundary()?.let { (it.frame - head(t)) * 1000 / sr } ?: POLL_MS   // границу таймера не проспать
                if (interrupted() || queue.awaitReady(0, 0, end.coerceIn(SLICE_MS, POLL_MS))) return true
                tick(t)
            }
            return false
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
            frames = 0; fillFrom = 0; started = false; drained = false; words.clear(); filter.fill(0.0)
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
                    val idle = SystemClock.elapsedRealtime() - pausedAt
                    if (idle >= (testAutoStopMs ?: (prefs.holdMinutes * 60_000L))) {
                        // срок паузы вышел: как stop() с запоминанием места, resume() начнет с него заново
                        val s = if (picture) nextSentence(pauseSentence) else pauseSentence
                        close()
                        if (session === this) { session = null; autoResume = s; finish() }
                        return NONE
                    }
                    lock.wait(if (idle < 60_000) POLL_MS else 1000)   // команда разбудит и так, а пауза бывает часами
                }
            }
        }
    }

    companion object {
        private const val START = 0
        private const val UNDERRUN = 1
        private const val NONE = 2
        private const val START_MS = 3000
        private const val START_QUICK_MS = 1000
        private const val QUICK = 2.5f
        private const val UNDERRUN_MS = 8000
        private const val SCREEN_OFF_MS = 120_000
        /** Сыгранное на ленте: переход назад без синтеза. 120 с при 48 кГц - 11,5 МБ, столько же впереди при погашенном экране. */
        private const val KEEP_MS = 120_000
        private const val KEEP_LOW_RAM_MS = 30_000
        private const val POLL_MS = 50L
        private const val SOON_MS = 300L
        private const val SLICE_MS = 10L
        private const val NAP_MAX_MS = 200L
        private const val HISTORY_MAX = 64
        private const val FADE_MS = 10L
        /** Голова трека стоит столько - вывод не проснется. С запасом: Bluetooth просыпается секунды. */
        private const val STALL_MS = 10_000L

        private fun newTrack(app: Context, sr: Int): AudioTrack {
            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            return AudioTrack.Builder().setSessionId(EffectSession.id(app))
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

        /** То же, что после stop: модели книги держали не для чтения ([BookRecorder]). */
        internal fun unloadLater(app: Context, prefs: Prefs) {
            if (prefs.idleOn) Handler(Looper.getMainLooper()).let { it.postDelayed(IdleUnload(app, prefs, it), idleMs(prefs)) }
        }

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
                    if (models.releaseIfIdle(idle)) { EnglishProxy.releasePlayer(app); SileroTtsService.note("плеер: модели выгружены по простою") }
                }.start()
            }
        }
        private const val PHRASE_WAIT_MS = 20_000L
        private const val WAKE_MS = 10 * 60_000L
    }
}
