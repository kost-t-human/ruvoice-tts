package ru.kost.ruvoice.player

import ru.kost.ruvoice.book.Spaces
import ru.kost.ruvoice.reader.ReadingPrefs
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Process
import android.speech.tts.TextToSpeech
import android.util.Log
import ru.kost.ruvoice.Aside
import ru.kost.ruvoice.AudioClock
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Lists
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.SynthRequest
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Signs
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Книга голосом, без вывода: предложения и цикл синтеза по абзацам ([Run]), один у чтения ([SpeechLoop]) и записи ([BookRecorder]).
 * [footnotes], [edits], [skips], [voice] и [signs] (выбор книги для "10:10", математики и ходов) читаются на каждый абзац. [ahead] - откуда брать абзацы, посчитанные заранее.
 * [lists] - читать по этим спискам, а не по включенным. [ours] - голосом RuVoice, хоть бы и включен другой движок. [aloud] - слушают в динамик:
 * годится и движок, который играет звук сам. */
class BookSynth(private val app: Context, private val doc: BookDoc, private val engine: Prefs, private val sr: Int,
                private val footnotes: () -> Boolean, private val edits: () -> List<ParaEdit>, private val voice: () -> String?,
                private val stats: LoopStats, private val pool: ExecutorService = playerPool,
                private val ahead: Ahead? = null, private val lists: Lists? = null, private val signs: () -> Signs = { Signs() }, private val ours: Boolean = false, private val aloud: Boolean = false, private val skips: () -> List<SkipRule> = { emptyList() }) {
    private val models = SileroModels.player(app)
    val paras = doc.chapters.flatMap { it.paras }
    private val layer = Layers.of(doc.lang)
    private val rules by lazy { engine.rules() }
    /** Действующий выбор: книги, за ним - плеера. Шахматную книгу узнаем сами, остальное без выбора решают правила движка.
     * У белорусского и украинского этих правил нет. */
    internal val chosen: Signs get() = (if (layer === Layers.RU) signs().or(player.signs) else Signs()).let { if (doc.chess && it.chess == 0) it.copy(chess = Signs.CHESS_ON) else it }
    /** Номер абзаца втрое и выбор ходов ([Signs.chess]), а когда лишние пробелы убраны ([tidy]) - обратный к нему: предложения там другие. */
    private val starts = HashMap<Int, IntArray>()
    private val look = ReadingPrefs(app)
    private val player = PlayerPrefs(app)
    private val tidy get() = look.tidySpaces
    private val clock = AudioClock()
    internal val names by lazy { if (layer === Layers.RU) NameStress.find(paras) else emptyMap() }
    /** Слова сносок и картинок по языку книги, не интерфейса. */
    val res: Resources = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale(doc.lang)) }).resources
    private val noteStart = res.getString(R.string.tts_note_start)
    private val noteEnd = res.getString(R.string.tts_note_end)
    private val image = res.getString(R.string.tts_illustration)
    private val failedPhrase = res.getString(R.string.tts_failed)
    private val chapterStarts = Chapters.starts(doc)

    // --- предложения: начала по Sentences.starts, сквозные смещения ---
    fun paraIndex(offset: Int): Int {
        val i = paras.binarySearchBy(offset) { it.start }
        return (if (i >= 0) i else -i - 2).coerceIn(0, paras.lastIndex)
    }
    fun startsOf(i: Int): IntArray = synchronized(starts) {
        val tidy = tidy; val moves = Signs(chess = chosen.chess); val k = i * 3 + moves.chess
        starts.getOrPut(if (tidy) k.inv() else k) { Sentences.starts(paras[i].text, moves.rules(rules), layer, tidy).map { it + paras[i].start }.ifEmpty { listOf(paras[i].start) }.toIntArray() }
    }
    fun sentenceStart(offset: Int): Int { val s = startsOf(paraIndex(offset)); return s.lastOrNull { it <= offset } ?: s[0] }
    fun sentenceEnd(s: Int): Int { val i = paraIndex(s); return startsOf(i).firstOrNull { it > s } ?: (paras[i].start + paras[i].text.length) }

    /** Между [a] и [b] в книге читать нечего. Метка сноски без букв ("[1]") не читается. */
    internal fun bare(a: Int, b: Int): Boolean {
        val j = paraIndex(b)
        return a <= b && (paraIndex(a)..j).all { i ->
            val p = paras[i]; val n = p.text.length; val off = SkipRules.spans(p, skips())
            (i == j || p.kind != ParaKind.IMAGE) && ((a - p.start).coerceIn(0, n) until (b - p.start).coerceIn(0, n)).none { k ->
                p.text[k].isLetterOrDigit() && p.notes.none { k in it.at - it.label.length until it.at && it.label.none(Char::isLetter) } && off.none { k in it }
            }
        }
    }

    /** Текст абзаца [p] с [from] для синтеза. */
    internal fun text(p: Para, from: Int, afterNote: Boolean = false): TtsText {
        val note = player.noteWords; val pic = player.imageWords
        return TtsTexts.build(p, from, doc, footnotes(), edits(), if (note < 2) noteStart else "", if (note == 0) noteEnd else "", if (pic == 2) "" else if (pic == 3) numbered(p) else image, afterNote, skips(), tidy, caption = pic != 1)
    }
    /** "Иллюстрация 7." */
    private fun numbered(p: Para) = doc.pictures.binarySearch(p.start).let { if (it < 0) image else "${image.dropLast(1)} ${it + 1}${image.last()}" }
    /** Движок, который читает вместо голоса RuVoice. */
    private val other get() = if (ours) null else EnglishProxy.reader(app, engine, aloud)
    /** От чего, кроме текста, зависит звук. Темпа нет: он - дело вывода. Английский движок еще раз: выбранный могли удалить и вернуть. */
    fun sound(): List<Any?> = chosen.let { c ->
        listOf(voice(), engine.bookStamp(player.tone), sr, Prefs.installTime(app), EnglishProxy.chosen(app, engine.enEngine)?.pkg, if (ours) "" else other?.pkg, if (c.chess == 0) null else c.chess == Signs.CHESS_ON) +
            if (c.pair > 0 || c.math > 0) listOf(c.pair, c.math) else emptyList()   // без выбора ключ прежний: готовый звук остается
    }
    /** Свой звук сносок абзаца [t]: абзацам без сносок и тем, чьи сноски звучат как книга, прежний ключ. */
    private fun own(t: TtsText): List<Any> = if (t.notes.isEmpty()) emptyList() else player.noteSound.orEmpty()
    private fun aside(t: TtsText): Aside? = if (t.notes.isEmpty() || player.noteSound == null) null else Aside(t.notes, player.noteVoice, player.noteTempo, player.notePitch)
    /** [Ahead.key] абзаца [i] по нынешним настройкам; null - он молчит. */
    fun key(i: Int, sound: List<Any?> = sound()): String? = text(paras[i], 0).takeIf { it.text.isNotBlank() }?.let { Ahead.key(it, sound + own(it)) }

    /** Своя фраза (не текст книги) голосом книги с паузой после нее; null - не вышло. */
    fun say(text: String): List<Chunk>? {
        val q = AudioQueue(Int.MAX_VALUE, sr)   // читают ее после синтеза: предел запер бы длинную фразу навсегда
        val sink = PlayerSink(q, { -1 })
        // длинные паузы - для книги: ответа с ними не дождаться, а очередь, которую здесь никто не читает, встала бы полной
        val tone = player.tone.let { it.copy(sentenceMs = minOf(it.sentenceMs, PlayerPrefs.MAX_PAUSE), paragraphMs = minOf(it.paragraphMs, PlayerPrefs.MAX_PAUSE)) }
        try {
            SynthJob(app, null, pool, AudioClock().apply { lastAudioAt = System.currentTimeMillis() }).run(SynthRequest(text, null, null,
                100, 100, Process.myUid(), null, player = true, rateOverride = 1f, sampleRate = sr, tone = tone, aloud = aloud), sink, who = voice() to null)
        } catch (e: Throwable) { Log.e(SileroModels.TAG, failure("своя фраза", e)); return null }   // и нехватка памяти: из-за фразы процесс не падает
        if (sink.failed) return null
        return generateSequence { q.take() }.map { Chunk(it.pcm, it.speech, emptyList(), -1, say = it.say) }.toList() +
            Chunk(ShortArray(sr * tone.paragraphMs / 1000), false, emptyList(), -1)
    }

    /** Чтение подряд с [from] до абзаца с места [until] в [queue] (сквозь главы), в конце кусок [Chunk.last]. [afterNote]: сноска с
     * меткой в [from] уже прочитана. [fast] - звука ждут: начало первого абзаца и длинные предложения, пока готового мало, считать короткими кусками. [strict] - не загрузился
     * пак голоса, так это сбой, а не штатный голос. [fg] - кто должен читать ([SynthRequest.fg]), [onSegment] - перед загрузкой голоса
     * и каждым предложением ([SynthJob]), [delay] - отладка ([PlayerSink]). */
    inner class Run(private val queue: AudioQueue, private val from: Int, private val afterNote: Boolean = false,
                    private val delay: () -> Float = { 0f }, private val until: Int = Int.MAX_VALUE, private val fast: Boolean = true, private val strict: Boolean = false,
                    private val fg: String? = null, private val onSegment: () -> Unit = {}) {
        @Volatile private var alive = true
        @Volatile private var job: SynthJob? = null
        /** Предложения книги, пропущенные после второго сбоя, по порядку. Чего и не собирались читать, сюда не входит. */
        val lost: List<IntRange> get() = missed
        private val missed = CopyOnWriteArrayList<IntRange>()
        /** Очередь закрывает хозяин, и раньше: [run] может ждать в ней места. */
        fun cancel() { alive = false; job?.cancel() }

        /** Весь цикл, на потоке хозяина. */
        fun run() {
            var i = paraIndex(from); var off = from - paras[i].start; var first = fast
            var failed = -1   // предложение, которое не вышло: второй раз - пропуск
            var bad = -1      // абзац, готовый звук которого не достался
            var row = 0       // пропусков подряд, между которыми ничего не прозвучало
            try {
                while (alive && i < paras.size && paras[i].start < until) {
                    val p = paras[i]
                    val tts = text(p, off, afterNote && p.start + off == from)
                    // с середины - только с начала предложения; после пропуска и сноски считаем сами
                    val saved = if (bad == i) null else if (off == 0) ahead?.read(p.start) { Ahead.key(tts, sound() + own(tts)) }
                        else if (failed < 0 && !afterNote && sentenceStart(p.start + off) == p.start + off) (p.start + off).let { s -> ahead?.read(p.start, { at, words -> at < s && words.none { it.second >= s } }) { text(p, 0).let { Ahead.key(it, sound() + own(it)) } }?.let { middle(it, s) } } else null
                    if (saved != null) {
                        try { for (c in saved) { if (!alive || !queue.put(c, this)) return; first = false; row = 0 } }
                        catch (e: Ahead.Spoiled) { Log.e(SileroModels.TAG, "готовый звук", e); bad = i; off = e.at - p.start; continue }
                    } else if (tts.text.isNotBlank()) {
                        // начало абзаца так, как оно звучало бы: дальше может идти середина реплики
                        val before = if (off == 0) null else text(p, 0).let { b -> b.text.take((0..b.text.length).firstOrNull { b.toSource(it) >= off } ?: 0) }
                        val say = aloud && engine.fgAloud && other != null   // сам он скажет сразу все, резать начало ему незачем
                        val sink = PlayerSink(queue, { p.start + tts.toSource(it) }, delay(), p.start, this, fast && !say, if (fast) player.pace else 1f)
                        sink.skip = { a, b -> tts.signAtNote(p, a, b) }
                        val e = speak(tts, before, voice(), first && !say, sink)   // голос на каждый абзац: пак могли удалить посреди книги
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
                            val end = if (known) sentenceEnd(s) - p.start else p.text.length
                            val ends = startsOf(i).drop(1) + (p.start + p.text.length)
                            missed += startsOf(i).zip(ends) { a, b -> a until b }.filter { it.first >= s && it.first < p.start + end && tts.says(it.first - p.start..it.last - p.start) }
                            if (!queue.put(Chunk(ShortArray(0), false, emptyList(), s, para = p.start, skip = true), this)) return
                            if (++row == FAILS_MAX) { giveUp(IllegalStateException("не прочитано подряд: $row"), p.start, aloud = true); return }
                            off = end
                            if (off < p.text.length) continue
                        }
                    }
                    val next = paras.getOrNull(i + 1)
                    val pause = PlayerRules.pauseAfter(p.kind, tts.text.isNotBlank(), SkipRules.spans(p, skips()).isNotEmpty(), next != null && next.start in chapterStarts, player.breakPauses)
                    // картинка молчит, но на ней просили постоять: место без звука, чтобы до нее дошла страница. Стоят на конце абзаца, он один
                    if (tts.text.isBlank() && p.kind == ParaKind.IMAGE && player.imageStop != 0 && doc.images[p.start]?.decorative == false &&
                        !queue.put(Chunk(ShortArray(0), false, emptyList(), p.start, paraEnd = pause == 0, para = p.start), this)) return
                    if (pause > 0 &&
                        !queue.put(Chunk(ShortArray((sr.toLong() * PlayerRules.pauseMs(player.tone.paragraphMs, pause, next == null) / 1000).toInt()), false, emptyList(), -1, paraEnd = true, para = p.start), this)) return
                    i++; off = 0
                }
            } catch (e: Throwable) { giveUp(e, paras[i].start, aloud = false); return }
            if (alive) queue.put(Chunk(ShortArray(0), false, emptyList(), -1, last = true), this)
        }

        /** Готовый абзац с предложения [s]; null - где оно в звуке, не видно. */
        private fun middle(all: Sequence<Chunk>, s: Int): Sequence<Chunk>? {
            val left = all.iterator()
            if (try { left.hasNext() } catch (e: Ahead.Spoiled) { false }) {
                val c = left.next()
                val at = Tape.sentence(listOf(c), s, ::bare)?.at ?: return null
                return sequenceOf(if (at == 0) c else Tape.split(c, at, sr).second) + left.asSequence()
            }
            return null
        }

        /** Задача синтеза текста [t] ([before] - начало его абзаца); не null - сбой ([Error] и [NoVoiceException] повторять незачем). */
        private fun speak(t: TtsText, before: String?, voice: String?, fast: Boolean, sink: PlayerSink): Throwable? {
            val j = SynthJob(app, null, pool, clock, onSegment).also { job = it }
            if (!alive) return null
            clock.lastAudioAt = System.currentTimeMillis()   // задачи плеера lead_in не делают
            val e = try {
                val st = j.run(SynthRequest(t.text, null, null, 100, 100, Process.myUid(), null,
                    player = true, fastStart = fast, rateOverride = 1f, sampleRate = sr, before = before, strictVoice = strict, names = names, lists = lists, tone = player.tone, signs = chosen, aside = aside(t), ours = ours, fg = fg, aloud = aloud), sink, who = voice to null)
                if (st != null) { stats.synthMs += st.synthMs; stats.audioMs += st.audioMs; if (st.enMissed) stats.enMissed++ }
                if (!sink.failed) return null
                when (sink.errorCode) {
                    TextToSpeech.ERROR_NOT_INSTALLED_YET -> NoVoiceException()
                    TextToSpeech.ERROR_SERVICE -> OutOfMemoryError()
                    else -> IllegalStateException("ошибка ${sink.errorCode}")
                }
            } catch (e: Throwable) { ((e as? ExecutionException)?.cause ?: e).also { Log.e(SileroModels.TAG, failure("задача синтеза", it)) } }
            // читает другой движок - модели голоса в памяти и нет
            return if (e is Exception && !models.loaded && other == null) NoVoiceException(e) else e
        }

        /** Дальше абзаца [para] не читаем: посчитанное доигрывается, [aloud] - и фраза об этом голосом, потом ошибка. */
        private fun giveUp(e: Throwable, para: Int, aloud: Boolean) {
            if (aloud) say(failedPhrase)?.forEach { if (!queue.put(it, this)) return }
            queue.put(Chunk(ShortArray(0), false, emptyList(), -1, last = true, para = para, error = e), this)
        }
    }

    companion object {
        private const val FAILS_MAX = 3
        /** Строка журнала: в сообщении исключения бывает текст книги, его не пишем. */
        internal fun failure(stage: String, e: Throwable) = SynthJob.playerFailure(stage, e, "", emptyList(), null)
        /** Пул задач синтеза плеера: другой, чем поток, который зовет run (run ставит следующий сегмент в пул и ждет). */
        private val playerPool by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "player-pool").apply { isDaemon = true } } }
    }
}
