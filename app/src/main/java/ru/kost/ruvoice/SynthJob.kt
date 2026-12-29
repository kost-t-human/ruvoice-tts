package ru.kost.ruvoice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.Spanned
import android.text.style.TtsSpan
import android.util.Log
import ru.kost.ruvoice.SileroTtsService.Companion.EN_VOICE
import ru.kost.ruvoice.SileroTtsService.Companion.LEAD_GAP_MS
import ru.kost.ruvoice.SileroTtsService.Companion.LEAD_IN_MS
import ru.kost.ruvoice.SileroTtsService.Companion.SR_MAX_RATE
import ru.kost.ruvoice.SileroTtsService.Companion.note
import ru.kost.ruvoice.SileroTtsService.Companion.noteOnce
import ru.kost.ruvoice.SileroTtsService.Companion.phrases
import ru.kost.ruvoice.SileroTtsService.Companion.playerLevel
import ru.kost.ruvoice.SileroTtsService.Companion.sileroLevel
import ru.kost.ruvoice.SileroTtsService.Companion.visible
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.audio.Tempo
import ru.kost.ruvoice.player.NameStress
import ru.kost.ruvoice.text.*
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue

/** Куда задача синтеза отдаёт звук и подсветку: читалке через SynthesisCallback (сервис) или плееру.
 *
 * Контракт задач плеера ([SynthRequest.player]):
 * - [done] — каждый сегмент озвучен или читать в нём нечего (одни знаки);
 * - любой сбой — один [error] после звука, посчитанного до сбоя, и без [done], либо исключение из [SynthJob.run]
 *   (не загрузилась модель, нехватка памяти вне forward): вызывающий считает его той же ошибкой. Нехватка памяти в
 *   forward — [error] с ERROR_SERVICE, прочее — ERROR_SYNTHESIS;
 * - отмена ([SynthJob.cancel], false из [start], [audio], [silence]) — ни [error], ни [done]: run() возвращает null.
 *
 * У запросов сервиса упавший сегмент пропускается, и запрос доходит до [done]. */
interface Sink {
    fun start(sampleRate: Int): Boolean
    fun audio(pcm: ShortArray): Boolean        // false: слушатель ушел
    fun silence(samples: Int): Boolean         // паузы и lead_in; CallbackSink пишет нули
    fun range(sample: Long, start: Int, end: Int)
    fun done()
    fun error(code: Int)
    /** Тишина lead_in отдана: «первый звук через» в журнале сервиса — от речи. */
    fun leadInDone() {}
    /** Только у задач плеера: дальше звук сегмента, который начинается здесь в тексте запроса, или [error] на нем.
     * -1 — места не нашлось (слова подменили замены). */
    fun segment(start: Int) {}
    /** Только у задач с [SynthRequest.aloud]: звука нет, говорить будет движок, места на это примерно [samples]. */
    fun aloud(say: Aloud, samples: Int): Boolean = false
    /** Готового звука мало, и его ждут: длинный сегмент пусть идет частями ([Pipeline.headFirst]). */
    val hurry: Boolean get() = false
    /** Сколько мс слушания готово впереди; null - слушают по мере счета, посчитает сама задача. От этого зависят части, которыми
     * считается звук ([SileroModels.Parts]). */
    val aheadMs: Int? get() = null
    /** Темп, которым звук ускорят после задачи. */
    val tempo: Float get() = 1f
    /** Части растянут порознь: делить только в тихих местах. */
    val apart: Boolean get() = false
}

/** [player] — запрос плеера книги: мимо кэша фраз, без fast_start, без заготовки, не экранный чтец. */
class SynthRequest(val text: CharSequence?, val voiceName: String?, val language: String?,
                   val speechRate: Int, val pitch: Int, val callerUid: Int, val params: Bundle?,
                   val player: Boolean = false,
                   /** явное fast_start для задачи (главнее выключения по player); null: как раньше */
                   val fastStart: Boolean? = null,
                   /** если не null, темп = он, без prefs.rate/srRate и speechRate (плеер шлет 1f) */
                   val rateOverride: Float? = null,
                   /** частота звука; null: из настроек (у плеера вывод уже открыт на своей, настройку могут сменить посреди книги) */
                   val sampleRate: Int? = null,
                   /** начало абзаца до [text], если читаем не с начала: по нему видно, открыта ли реплика (Pipeline.replyOpen) */
                   val before: String? = null,
                   /** пак голоса не загрузился - исключение, а не штатный голос (запись книги) */
                   val strictVoice: Boolean = false,
                   /** ударения имен из самой книги ([NameStress]) */
                   val names: Map<String, String> = emptyMap(),
                   /** списки вместо включенных: послушать правку до записи */
                   val lists: Lists? = null,
                   /** паузы и высота вместо настроек RuVoice (свои у книги) */
                   val tone: Tone? = null,
                   /** как читать "10:10", математику и ходы партий вместо правил; null - как в правилах */
                   val signs: Signs? = null,
                   /** слушают в динамик: годится и движок, который играет звук сам ([Prefs.fgAloud]) */
                   val aloud: Boolean = false,
                   /** сноски в [text] со своим голосом, темпом и высотой; null - как все остальное */
                   val aside: Aside? = null,
                   /** читать самим и при включенном "Читать другим движком": проба голоса RuVoice */
                   val ours: Boolean = false,
                   /** кто должен читать вместо голоса RuVoice ([SynthJob.who]): оказался другой - ERROR_NOT_INSTALLED_YET, а не чужой голос; null - кто угодно */
                   val fg: String? = null)

/** Куски [ranges] текста читает голос [voice] (пустой или не из пака голоса книги - ее же голос), темп и высота - множители. */
class Aside(val ranges: List<IntRange>, val voice: String, val rate: Float, val pitch: Float)

/** Когда ушёл последний звук (lead_in и pause_min): один на сервис, на все его запросы; у плеера свой. */
class AudioClock { @Volatile var lastAudioAt = 0L }

/** Что сервису нужно для итоговой строки журнала. [fromPrefetch] -1 — заготовки не было. [enMissed] — английский кусок до другого
 * движка не дошёл и прочитан по-русски. */
class SynthStats(val chars: Int, val segments: Int, val audioMs: Long, val synthMs: Long,
                 val fromPrefetch: Int, val enCount: Int, val enPkg: String?, val callerPkg: String?, val screenReader: Boolean,
                 val perf: Perf.Snap?,   // не null — в журнал замер Perf.describe от этого снимка
                 val enMissed: Boolean,
                 /** весь текст читал другой движок */ val other: String? = null)

/** Голоса по именам, без SileroData. */
internal object Voices {
    fun packs(c: Context) = Packs.installed(c.filesDir)

    /** Тройка моделей голоса; пак, который не грузится (битый файл, чужой рантайм) — читаем штатным
     * голосом этот запрос, в prefs ничего не меняем; [strict] — исключение. [models] — чья тройка: сервиса или плеера
     * ([SileroModels.player]). */
    fun load(c: Context, s: Speaker, models: SileroModels = SileroModels.shared(c), strict: Boolean = false): Speaker {
        try { models.ensureLoaded(s.pack); return s } catch (e: Exception) {
            if (s.pack == null || strict) throw e
            Log.e(SileroModels.TAG, "пак ${s.pack.id} не загрузился, читаю штатным голосом", e)
            // lite: без встроенной модели читать нечем
            return Speaker.default(models.data, packs(c))?.also { models.ensureLoaded(it.pack) } ?: throw e
        }
    }

    // Вопросы о голосах — по одним именам (SileroModels.speakers), без models.data: система задаёт их при подключении
    // читалки и шлёт первую фразу после ответа, а полный разбор данных на A32 — ~10 с.
    fun voiceNames(c: Context) = Speaker.names(SileroModels.speakers(c), packs(c))
    fun known(c: Context, name: String?) = Speaker.exists(name, SileroModels.speakers(c), packs(c))
    /** Имя голоса из настроек без SileroData. */
    fun currentName(c: Context): String? = Speaker.currentName(Prefs(c).voice, SileroModels.speakers(c), packs(c))

    /** Голос, который просит запрос (voiceName), если он у нас есть; null — голос из настроек. */
    fun asked(c: Context, voiceName: String?): String? = Speaker.fromTtsName(voiceName, voiceNames(c), packs(c)).takeIf { known(c, it) }

    /** Пак голоса по имени — как Speaker.resolve, без SileroData: null — штатная модель. */
    fun packOf(c: Context, name: String): Pack? {
        val i = name.indexOf('/')
        if (i >= 0) return packs(c).firstOrNull { it.id == name.substring(0, i) }
        return if (Speaker.builtin) null else packs(c).firstOrNull { it.id == Speaker.RU_PACK }
    }
}

/** Один запрос синтеза: текст → звук и подсветка в [Sink]. Создаётся на каждый запрос, отменяется только своим [cancel]. */
class SynthJob(private val context: Context, val queue: ReaderQueue?, val pool: ExecutorService, val clock: AudioClock,
               /** Перед загрузкой голоса, на потоке [run], и перед каждым сегментом, на потоке [pool]: здесь можно ждать, моделей
                * задача еще не держит. */
               private val onSegment: () -> Unit = {}) {
    /** Отменена: клиент ушёл, onStop сервиса или следующий запрос сервиса. Её сегменты, ещё стоящие в пуле, видят это. */
    @Volatile private var stopped = false
    fun cancel() { stopped = true }
    fun gone(): Boolean = stopped

    private val models: SileroModels by lazy { SileroModels.shared(context) }
    private val prefs: Prefs by lazy { Prefs(context) }

    /** Текст запроса с подставленными TtsSpan (SpanSay): TYPE_TEXT пунктуации TalkBack, телефоны,
     * время, даты, деньги, «по цифрам» и прочие размеченные приложением куски. [lang] — язык голоса: русскими
     * словами разворачиваем только для русского (SpanSay). */
    private fun spokenText(cs: CharSequence?, lang: String): SpanText.Mapped {
        val t = cs?.toString().orEmpty()
        if (cs !is Spanned) return SpanText.mapped(t, emptyList())
        val spans = cs.getSpans(0, cs.length, TtsSpan::class.java).mapNotNull { sp ->
            val type = spanTypes[sp.type] ?: return@mapNotNull null
            val b = sp.args
            val args = spanArgs.entries.associate { (k, v) -> v to b.get(k)?.let { x -> spanValues[x.toString()] ?: x } }
            runCatching { SpanSay.say(type, args, lang) }.getOrNull()?.let { Triple(cs.getSpanStart(sp), cs.getSpanEnd(sp), it) }
        }
        return SpanText.mapped(t, spans)
    }

    /** null — запрос кончился раньше итоговой строки журнала (ошибка, слушатель ушёл, ответ из кэша фраз).
     * [t0] — начало запроса для журнала; [who] — голос запроса (Voices.asked) и вызывающий, уже посчитанные сервисом,
     * null — считаем здесь. */
    fun run(req: SynthRequest, sink: Sink, t0: Long = System.currentTimeMillis(), who: Pair<String?, ScreenReaders.Caller?>? = null): SynthStats? {
        // Голос запроса — по именам; models.data и модель — после кэша фраз: готовая фраза звучит сразу, и после
        // перезапуска процесса тоже, пока разбираются данные (~10 с на A32)
        val asked = if (who != null) who.first else Voices.asked(context, req.voiceName)
        val wantedName = asked ?: Voices.currentName(context) ?: run {
            Log.e(SileroModels.TAG, "голосов нет: сборка без модели и без пака"); sink.error(TextToSpeech.ERROR_NOT_INSTALLED_YET); return null
        }
        val caller = if (who != null) who.second else ScreenReaders.caller(context, req.callerUid)
        // профиль по голосу читалки включает сервис до run: он нужен до чтения настроек ниже
        val sr = req.sampleRate ?: prefs.sampleRate
        // Экранный чтец (TalkBack и др.) — свои правила, темп и высота поверх общих (секция «Чтение с экрана»); у плеера нет
        val screenReader = !req.player && caller != null && ScreenReaders.isScreenReader(prefs, caller)
        // до load() и models.threads: пока чтец грузит модель и готовит текст, книга не берет следующий forward.
        // Отпускаем, как только модель чтецу больше не нужна: кэш-хит, последний сегмент посчитан, конец задачи
        val urgent = java.util.concurrent.atomic.AtomicBoolean(screenReader)   // последний сегмент посчитан - узнает поток пула
        fun endUrgent() { if (urgent.getAndSet(false)) models.gate.urgentEnd() }
        if (screenReader) models.gate.urgentBegin()
        try {
            caller?.let { prefs.rememberCaller(it) }
            // TtsSpan (пунктуация TalkBack «Все») — текстом; смещения rangeStart считаются по нему же
            val lang = Speaker.lang(wantedName, Voices.packs(context))
            val spoken = spokenText(req.text, lang)
            val reqText = spoken.text
            // Отпечаток настроек, словарей и паков для ключей кэша фраз и заготовки — один на запрос и до чтения самих настроек:
            // заготовка считается по правилам этого запроса, и с отпечатком на момент её постановки изменённая посреди чтения
            // настройка вступала бы в силу на предложение-два позже. Длинной фразе чтеца ключи не нужны: файлы словарей —
            // лишние мс на жест; у плеера ни кэша, ни заготовки
            val stamps = if (req.player || screenReader && reqText.length > PhraseCache.MAX_TEXT) "" else listOf(prefs.stamp(), prefs.dictStamp(), wantedName,
                Voices.packs(context).joinToString(",") { "${it.id}:${java.io.File(it.dir, "pack.json").lastModified()}" }).joinToString("\u0001")
            // TalkBack шлёт темп до ×6 (и умножает на системный) — потолок ×6, книгам тот же (ползунок «Голос» до ×6)
            val rate = if (screenReader) SrSpeed.of(prefs, req.speechRate / 100f) else (req.rateOverride ?: (req.speechRate / 100f * prefs.rate)).coerceIn(0.5f, SR_MAX_RATE)
            val tone = req.tone ?: prefs.tone
            val pitch = (req.pitch / 100f * (if (screenReader) prefs.srPitch else tone.pitch)).coerceIn(0.5f, 2f)
            // громкость читалки (KEY_PARAM_VOLUME) применяет сам плеер Android; наша — поверх, в звуке модели.
            // У чтеца своя громкость — множитель поверх общей: крутят общую, слышно и в TalkBack
            val volume = (prefs.volume * (if (screenReader) prefs.srVolume else 1f)).coerceIn(0.25f, Pcm.MAX_GAIN)
            // настройки слушают слово «как модель», без пользовательского словаря
            val noDict = req.params?.getString("ruvoice.nodict") == "1"
            // наш же запрос к другому движку вернулся к нам
            if (!req.player && req.params?.getString(EnglishProxy.MARK) == "1") { noteOnce("другой движок отдал текст обратно RuVoice"); sink.error(TextToSpeech.ERROR_SERVICE); return null }
            val baseRules = prefs.rules()
            val noPauses = screenReader && baseRules.on("sr_pauses_off")
            // поле ввода чтец помечает своим словом роли — там текст как написан (Rules.editField)
            // плееру fast_start не нужен: следующий кусок он считает заранее сам
            val rules = (if (req.player) baseRules.with("fast_start", false)
                else if (!screenReader) baseRules else baseRules.screenReader().let { if (it.on("sr_edit_field") && Rules.isEditField(reqText, prefs.srEditMarkers)) it.editField() else it }).let { r -> req.fastStart?.let { r.with("fast_start", it) } ?: r }
                .let { r -> req.signs?.rules(r) ?: r }
            // правило verbose_log: книжный запрос — в журнал как пришёл (невидимые знаки и ударения кодами), с голосом и темпом:
            // видно, что прислала читалка. Фразы экранного чтеца не пишем — там переписка; книгу плеера тоже
            if (!screenReader && !req.player && rules.on("verbose_log")) note("от ${caller?.pkg ?: "?"}: голос $wantedName, темп %.2f, высота %.2f: «%s»".format(rate, pitch, visible(reqText)))
            // сбор имён («Проверка») идёт по русским словарям и морфологии: голосу другого языка не собираем
            val auditNames = prefs.auditNames && !noDict && lang == "ru"
            var written = 0L // сэмплов отдано читалке — точка отсчёта markerInFrames
            val soundsTo = java.util.concurrent.atomic.AtomicLong(System.nanoTime()) // когда отзвучит все отданное
            val computed = java.util.concurrent.atomic.AtomicLong()                  // посчитано, но еще не отдано, сэмплов
            /** До вызова sink: он стоит, пока слушают прежнее. */
            fun giving(samples: Int) = soundsTo.set(maxOf(soundsTo.get(), System.nanoTime()) + samples * 1_000_000_000L / sr)
            /** Сколько мс готового звука впереди того, что слушают. */
            fun ahead(): Int = (maxOf(0L, soundsTo.get() - System.nanoTime()) / 1_000_000 + computed.get() * 1000 / sr).toInt()
                .let { if (screenReader) minOf(it, SR_AHEAD_MS) else it }
            var audioMs = 0L // длительность отданного звука — для журнала
            // Чистое время синтеза: в него не входит ожидание плеера (audioAvailable блокирует, пока
            // непроигранного больше 500 мс), поэтому RTF = синтез / звук показывает, успевает ли телефон.
            val synthMs = java.util.concurrent.atomic.AtomicLong()
            val perf = Perf.snap()
            if (!sink.start(sr)) { cancel(); return null }
            val continuous = System.currentTimeMillis() - clock.lastAudioAt <= LEAD_GAP_MS
            if (rules.on("lead_in") && !continuous) { val sil = Pcm.silence(sr, LEAD_IN_MS); if (!sink.silence(sil.size)) return null; written += sil.size; sink.leadInDone() }
            // Правило pause_min: пауза между предложениями — не меньше заданной. Тишину, которую модель уже оставила
            // в конце куска, засчитываем и добавляем только остаток; тишину в начале куска после паузы срезаем до
            // LEAD_KEEP_MS — иначе длина паузы гуляла бы вместе с краями звука модели. Реплику с тире не трогаем:
            // пауза перед ней намеренная (dashPauseMs). При нулевой паузе предложения правило ничего не меняет.
            val pauseMin = rules.on("pause_min") && !screenReader && tone.sentenceMs > 0
            val keep = sr * LEAD_KEEP_MS / 1000
            fun dash(t: String) = t.trimStart().firstOrNull()?.let { it in "–—-" } == true
            var cutNext = pauseMin && continuous && !dash(reqText) // срезать тишину в начале следующего звука
            var owed = 0  // сэмплов паузы, ещё не отданных перед следующим звуком
            var trail = 0 // тишина в конце последнего отданного звука, сэмплов
            fun leadCut(pcm: ShortArray) = if (cutNext) (Pcm.silentEdges(pcm).first - keep).coerceAtLeast(0) else 0
            // Все читает другой движок ("Читать другим движком"): голос RuVoice тогда только запасной, и его модель не грузим
            val locale = Layers.of(lang).locale
            val fg = foreignFor(req, screenReader)
            val foreign = fg?.let { EnglishProxy.foreign(context, locale, req.player) }
            val fgVoice = prefs.fgVoice; val fgQuoteVoice = prefs.fgQuoteVoice
            val aloud = fg != null && prefs.fgAloud
            fun fgDown() = if (aloud) foreign!!.failed(fg!!.pkg) else foreign!!.down(fg!!.pkg, screenReader)
            if (req.fg != null && req.fg != if (fg == null) "" else who(fg.pkg, fgVoice, fgQuoteVoice)) { sink.error(TextToSpeech.ERROR_NOT_INSTALLED_YET); return null }
            // Короткая фраза уже звучала с теми же голосом, темпом и настройками — отдаём готовый звук.
            // Сбор имён («Проверка»), прослушивание без словаря и плеер книги идут мимо кэша.
            val cacheKey = if (!req.player && reqText.length <= PhraseCache.MAX_TEXT && !noDict && !auditNames)
                listOf(BuildConfig.VERSION_CODE, stamps, fg?.pkg, sr, rate, pitch, screenReader, reqText).joinToString("\u0001") else null
            // фразы чтеца — ещё и с диска (правило sr_phrase_disk): переживают перезапуск процесса
            val diskCache = screenReader && baseRules.on("sr_phrase_disk")
            if (screenReader && !diskCache) phrases.clearDisk()
            fun playHit(hit: PhraseCache.Entry) {
                endUrgent()
                // в кэше начало без среза: срез зависит от того, шло ли чтение подряд
                val cut = leadCut(hit.pcm)
                for (k in hit.ranges.indices step 3) sink.range(written + (hit.ranges[k] - cut).coerceAtLeast(0), hit.ranges[k + 1], hit.ranges[k + 2])
                if (!sink.audio(if (cut > 0) hit.pcm.copyOfRange(cut, hit.pcm.size) else hit.pcm)) return
                sink.done()
                note("запрос ${req.text!!.length} симв. из кэша, ${System.currentTimeMillis() - t0} мс, звук ${hit.pcm.size * 1000L / sr} мс" +
                    (caller?.let { ", от ${it.pkg}" + if (screenReader) " (экранный чтец)" else "" } ?: ""))
            }
            val cached = cacheKey?.let { phrases.get(it, diskCache) }
            // книге готовый звук отдаём ниже, после заготовки следующего куска: иначе за каждым повторным «— Да.» следующая
            // фраза считалась с нуля, 2–3 с тишины на A32 вместо 0,3 (17.12.2026)
            if (cached != null && (screenReader || !rules.on("prefetch") || fg == null && !models.loaded)) { playHit(cached); return null }
            val d = models.data
            val wanted = Speaker.resolve(wantedName, d, Voices.packs(context)) ?: run { sink.error(TextToSpeech.ERROR_NOT_INSTALLED_YET); return null }
            // у плеера своя тройка: forward книги не прерывается, и фраза чтеца на общей тройке ждала бы его досчета
            val tts = if (req.player) SileroModels.player(context) else models
            onSegment()
            if (gone()) return null
            val voice = if (fg == null) Voices.load(context, wanted, tts, req.strictVoice) else wanted
            if (fg != null && !fgDown()) tts.releaseVoice()
            val sym = voice.sym
            SileroModels.useThreads(context, if (rules.on("fast_cores")) SileroModels.fastCores else Runtime.getRuntime().availableProcessors())
            // Текстовый слой — по языку пака голоса (не по сборке): ru — прежний русский путь, be — белорусский
            val layer = Layers.of(voice.lang)
            val dict = if (noDict) emptyMap() else req.lists?.dict ?: prefs.userDict(voice.lang)
            // вкладка «Проверка»: имена — по исходному тексту сегмента
            val audit = prefs.audit; val known = Audit.known(d, dict)
            val names = if (voice.lang == "ru") req.names.filterKeys { !known(it) } else emptyMap()
            val stress = Stress(d, models, if (names.isEmpty()) dict else NameStress.Under(names, dict), rules, layer = layer)
            // другому движку - слова книги: системные замены только подсказывают, как их прочесть (ForeignText)
            val replacements = if (fg == null) req.lists?.replacements ?: prefs.replacements(voice.lang) else req.lists?.own ?: prefs.ownReplacements(voice.lang)
            val hints = if (fg == null) null else if (req.lists != null) req.lists.system else prefs.systemReplacements(voice.lang)
            fun hinted(t: String) = hints?.apply(t)?.let { if (rules.on("yo_text")) YoDict.keepTextYo(it, t) else it } ?: t
            val fgRules = ForeignText.rules(prefs, rules)
            val fgStress by lazy { Stress(d, models, if (names.isEmpty()) dict else NameStress.Under(names, dict), fgRules, layer = layer) }
            val fgLook = ForeignText.look(prefs, voice.lang, d)
            val fgRate = prefs.fgRate.coerceIn(0.5f, 2f); val fgPitch = prefs.fgPitch.coerceIn(0.5f, 2f); val fgVolume = prefs.fgVolume.coerceIn(0.5f, 3f)
            val fgLimits = if (screenReader) EnglishProxy.screenReader(prefs.enSrTimeoutMs.coerceIn(EnglishProxy.SR_TIMEOUT_MIN, EnglishProxy.SR_TIMEOUT_MAX))
                else (prefs.fgWaitS.coerceIn(Prefs.FG_WAIT_MIN, Prefs.FG_WAIT_MAX) * 1000L).let { EnglishProxy.Timeouts(init = it, base = it, perChar = 100) }
            // Голос/темп/питч прямой речи — читаем один раз на запрос, как replacements.
            val quoteVoice = Speaker.resolve(prefs.quoteVoice, d, Voices.packs(context))?.takeIf { it.pack?.id == voice.pack?.id }
            val quoteRate = prefs.quoteRate
            val quotePitch = prefs.quotePitch
            val aside = req.aside
            val asideVoice = aside?.voice?.ifEmpty { null }?.let { Speaker.resolve(it, d, Voices.packs(context)) }?.takeIf { it.pack?.id == voice.pack?.id }
            // реплика внутри сноски - ее голосом: свой голос у сноски затем, чтобы не путать ее с книгой
            fun voiceOf(seg: Segment) = (if (seg.aside) asideVoice else if (seg.speech) quoteVoice else null) ?: voice
            fun rateOf(seg: Segment) = if (seg.aside) aside!!.rate else if (seg.speech) quoteRate else 1f
            fun pitchOf(seg: Segment) = if (seg.aside) aside!!.pitch else if (seg.speech) quotePitch else 1f
            // Английские куски — другому движку, отдельно для экранного чтеца и для книг (en_proxy_sr / en_proxy_books),
            // только выбранному пользователем; нет его — читаем по-русски, как раньше
            val enOn = baseRules.on(if (screenReader) "en_proxy_sr" else "en_proxy_books")
            val enEngine = if (enOn) EnglishProxy.chosen(context, prefs.enEngine) else null
            if (enOn && enEngine == null) noteOnce("английский: движок «${prefs.enEngine.ifEmpty { "не выбран" }}» не найден, читаю по-русски")
            // у плеера свой прокси (свой TextToSpeech чужого движка): synth под монитором, фраза чтеца книгу не ждет
            val english = if (req.player) EnglishProxy.player(context) else EnglishProxy.shared(context)
            val enVoice = prefs.enVoice
            val enRate = prefs.enRate.coerceIn(0.5f, 2f)
            val enPitch = prefs.enPitch.coerceIn(0.5f, 2f)
            val enVolume = prefs.enVolume.coerceIn(0.5f, 2f)
            val enLimits = if (screenReader) EnglishProxy.screenReader(prefs.enSrTimeoutMs.coerceIn(EnglishProxy.SR_TIMEOUT_MIN, EnglishProxy.SR_TIMEOUT_MAX))
                else EnglishProxy.BOOKS
            // читалка попросила английский (setLanguage, голос EN_VOICE) — вся латиница другому движку, с первого слова
            val askedEnglish = req.language == "eng" || req.voiceName == EN_VOICE
            val enWords = if (enEngine == null) 0 else if (askedEnglish) English.MIN_WORDS
                else (if (screenReader) prefs.enMinWordsSr else prefs.enMinWords).coerceIn(English.MIN_WORDS, English.MAX_WORDS)
            // withMorph — до загрузки акцентора и мимо монитора моделей: первый абзац книги готовится той же таблицей, что и остальные
            fun planOf(t: String, before: String? = null, base: Rules = rules) = voice.pack.withMorph { Pipeline.plan(if (screenReader && layer === Layers.RU && base.on("sr_time")) Clock.apply(t) else t, d, if (noPauses) 0 else tone.sentenceMs, if (noPauses) 0 else tone.paragraphMs, replacements, base, enWords,
                maxOf(tone.commaMs, English.JOIN_MS), layer, sym.allowed, before != null && Pipeline.replyOpen(before, d, replacements, base, layer, sym.allowed)) }
            // в сообщении исключения бывает текст книги (Ssml: <break time="…">): плееру — своя строка журнала и error()
            var segments = try {
                if (aside == null) planOf(reqText, req.before)
                else Pipeline.withAsides(reqText, aside.ranges, req.before) { t, before, first -> planOf(t, before, if (first) rules else rules.with("fast_start", false)) }
            } catch (e: Exception) {
                if (!req.player) throw e
                Log.e(SileroModels.TAG, playerFailure("разбор", e, reqText, emptyList(), null))
                if (!gone()) sink.error(TextToSpeech.ERROR_SYNTHESIS)
                return null
            }
            // заготовка годится, если считана с тем же голосом, высотой и настройками; темп и громкость — при отдаче, а у другого движка они уже в звуке
            fun keyOf(t: String) = prefetchKey(noDict, auditNames, stamps, fg?.let { "${it.pkg} $rate $volume" }, sr, pitch, askedEnglish, screenReader, t)
            // запрос экранного чтеца заготовку книги не трогает
            // заготовку читает другой движок со сроком книги: фраза чтеца стояла бы за ней в пуле
            if (screenReader && prefs.fgOn && queue != null) synchronized(queue.queued) { queue.dropPrefetch() }
            val pre = if (screenReader || req.player || queue == null) null else queue.takePrefetch(req.callerUid, keyOf(reqText))?.also { it.owner = { gone() } }
            // Паузы после запятой и на тире — явная длительность самого знака в кадрах модели (Marks.frames);
            // ноль — как решит модель. Дефис/минус в пробелах Normalizer.punctuation уже свёл к «–».
            val pauseFrames = HashMap<Char, Long>()
            fun pause(ms: Int, vararg chars: Char) { if (ms > 0) for (c in chars) if (c in sym.symbolToId) pauseFrames[c] = Marks.frames(ms) }
            pause(tone.commaMs, ',', *(if (rules.on("pause_semicolon")) charArrayOf(';', ':') else charArrayOf()))
            pause(tone.dashMs, '–', '—')
            // Слова запроса для подсветки читаемого слова (rangeStart): ключ и смещения в тексте.
            // SSML-теги и маркеры заменяются пробелами той же длины, чтобы смещения не поехали.
            val srcText = reqText.let { if (rules.on("ssml") && Ssml.isSsml(it)) Ssml.blankTags(it) else it }
                .let { Marks.blank(it) }
            // смещения — в тексте клиента: подставленное из TtsSpan слово указывает на свой знак
            val srcWords = nonSpace.findAll(srcText).map { Triple(Marks.key(it.value), spoken.orig(it.range.first), spoken.orig(it.range.last) + 1) }.toList()
            val ours = listOf("quote_note" to listOf(rules.quoteOpen, rules.quoteClose), "bracket_note" to listOf(rules.bracketOpen, rules.bracketClose), "caps_note" to listOf(rules.caps),
                "caps_part" to listOf(rules.capsPart, "заглавной буквой"), "kaomoji" to Kaomoji.WORDS)   // второе CapsNote говорит об одной букве
                .filter { rules.on(it.first) }.flatMap { it.second }.flatMap { it.split(' ').map(Marks::key) }.toSet()
            val matcher = Marks.Matcher(srcWords.map { it.first }, ours = ours)
            // начало сегмента для плеера: по словам самого сегмента, до чтения чисел словами (matcher идет по словам модели)
            val places by lazy { Marks.Matcher(srcWords.map { it.first }, ours = ours) }
            fun segmentStart(seg: Segment): Int = nonSpace.findAll(Marks.blank(seg.text)).toList()
                .map { places.next(Marks.key(it.value)) }.firstOrNull { it >= 0 }?.let { srcWords[it].second } ?: -1
            val recorder = cacheKey?.let { PhraseCache.Recorder() }
            var enCount = 0
            // английский кусок не дошёл до движка (не ответил, минута после сбоя) и прочитан по-русски — такую фразу
            // не кэшируем: иначе она и после того, как движок ожил, звучала бы по-русски, с диска — и после перезапуска
            var enFallback = false
            var fgCount = 0
            var broken = false   // кусок не прочитан или оборван: такую фразу тоже не кэшируем
            // Английский кусок чужим движком: готовый PCM на нашей частоте и слова с долей позиции для подсветки.
            // Громкость подтягиваем к Silero (у Google голос заметно громче), поверх — поправки пользователя.
            // null — не вышло; тогда сегмент читает Silero, латиница транслитерируется, как без правила.
            fun proxySegment(seg: Segment, engine: EnglishProxy.Engine): SegOut.Proxied? {
                val text = Marks.parse(seg.text, 0).text.trim()
                if (text.isEmpty()) return null
                val segRate = rate * enRate * rateOf(seg)
                // общий ползунок высоты (и чтеца) только для Silero, у английского свой: высота приложения × enPitch (жалоба 18.12.2026)
                val segPitch = (req.pitch / 100f * enPitch).coerceIn(0.5f, 2f) * pitchOf(seg)
                val a = english.synth(text, engine.pkg, enVoice, segRate, segPitch, enLimits) { gone() } ?: return null
                val audio = Pcm.toFloat(Pcm.resample(a.pcm, a.sampleRate, sr))
                Pcm.gain(audio, Pcm.englishGain(Pcm.matchGain(if (req.player) playerLevel else sileroLevel, Pcm.voicedRms(audio, sr)), enVolume, volume), sr)
                Pcm.fadeEdges(audio, sr, 5)
                enCount++
                return SegOut.Proxied(Pcm.toPcm16(audio), nonSpace.findAll(text).map { Marks.key(it.value) to Math.round(it.range.first.toDouble() / text.length * audio.size).toInt() }.toList())
            }
            /** Текст куска для другого движка; пусто - читать нечего. */
            fun foreignText(seg: Segment): String {
                val src = Marks.parse(seg.text, 0).text
                val out = ForeignText.make(src, fgLook) { t ->
                    val x = hinted(t); val prepared = voice.pack.withMorph { layer.prepare(x, sym.allowed, fgRules) }
                    if (prepared.none { it != '+' && it in sym.alphabet }) "" else {
                        fun say() = synchronized(models) { models.ensureStress(voice.pack, req.player); fgStress.apply(prepared, x) }
                        (if (screenReader) models.gate.run(true) { say() } else say()).also { if (auditNames) audit.names(t, it, known) }
                    }
                }
                return if (out.any { it.isLetterOrDigit() }) out else ""
            }
            /** Кусок другим движком: звук частями в [live] (тогда ответ [SegOut.Streamed]) или целиком; null - читать нечего или отменили, [SegOut.Missed] -
             * движок не ответил, читать голосу RuVoice. */
            fun foreignSegment(seg: Segment, engine: EnglishProxy.Engine, dead: () -> Boolean, live: LinkedBlockingQueue<Any>?): SegOut? {
                if (dead()) return null
                if (fgDown()) return SegOut.Missed
                beforePrepare?.invoke()
                val text = try { foreignText(seg) } catch (e: Exception) { Log.e(SileroModels.TAG, "другой движок: текст не подготовлен", e); return SegOut.Missed }
                if (text.isEmpty() || dead()) return null
                if (req.player && !screenReader) toModel?.invoke(text)
                if (!screenReader && !req.player && rules.on("verbose_log")) note("другому движку: «${visible(text)}»")
                val segRate = rate * fgRate * rateOf(seg); val segVoice = if (seg.speech && fgQuoteVoice.isNotEmpty()) fgQuoteVoice else fgVoice
                val segPitch = (req.pitch / 100f * fgPitch).coerceIn(0.5f, 2f) * pitchOf(seg)
                if (aloud) {
                    val n = Aloud.samples(text, segRate, sr); fgCount++
                    return SegOut.Said(Aloud(text, engine.pkg, segVoice, segRate, segPitch, locale), n, nonSpace.findAll(text).map { Marks.key(it.value) to Math.round(it.range.first.toDouble() * n / text.length).toInt() }.toList())
                }
                val spoken = Spoken(text, sr, segRate, volume * fgVolume, sink.apart) { part ->
                    if (req.player) playerLevel = level(playerLevel, part) else sileroLevel = level(sileroLevel, part)
                }
                val got = ArrayList<SegOut.Proxied>(); var some = false
                fun give(p: SegOut.Proxied?) { if (p == null) return; some = true; if (live == null) got += p else { computed.addAndGet(p.pcm.size.toLong()); live.put(p) } }
                foreign!!.synth(text, engine.pkg, segVoice, segRate, segPitch, fgLimits, EnglishProxy.Live({ pcm, hz -> give(spoken.add(pcm, hz)) }, spoken::word), dead)
                    ?: return if (dead()) null else if (some && live != null) SegOut.Cut else SegOut.Missed
                give(spoken.end()); fgCount++
                return if (live != null) SegOut.Streamed else SegOut.Proxied(joined(got.map { it.pcm }), got.flatMap { it.words })
            }
            // плеер — под монитором своей тройки, мимо гейта; гейт делят запросы сервиса на общей тройке
            fun <T> gated(block: () -> T): T = when {
                req.player -> synchronized(tts, block)
                screenReader -> models.gate.run(true) { synchronized(models, block) }
                else -> synchronized(models, block)
            }
            // Звук сегмента и токены для подсветки; null — нечего читать или отменили; Failed — упало.
            fun synthSegment(seg: Segment, dead: () -> Boolean = { gone() }, acc: java.util.concurrent.atomic.AtomicLong = synthMs, live: LinkedBlockingQueue<Any>? = null): SegOut? {
                if (dead()) return null
                val nice = android.os.Process.getThreadPriority(android.os.Process.myTid())
                if (req.player) android.os.Process.setThreadPriority(PLAYER_NICE)
                val tSeg = System.currentTimeMillis()
                try {
                beforePrepare?.invoke()
                // Замены Pipeline.plan уже применил к seg.text; тип предложения классифицируется
                // по этому же тексту — так и надо.
                val questions = layer.questions(d)
                var text = if (rules.on("exclaim")) Marks.exclaim(seg.text) else seg.text
                if (rules.on("question") && SentenceType.classify(text, questions, rules) == "general_q") text = Marks.question(text, verb = questions::verb)
                val marks = Marks.parse(text, rules.focusLevel)
                val prepared = voice.pack.withMorph { layer.prepare(marks.text, sym.allowed, rules) }
                if (prepared.none { it != '+' && it in sym.alphabet }) return null
                // Монитор тройки (tts) — тот же, что у SileroModels.release()/ensureLoaded() (оба @Synchronized
                // на this), поэтому выгрузка по простою не может destroy() модуль посреди forward.
                // Гейт до монитора: фраза чтеца раньше ждущих в нем. Книга читалки через сервис гейт не берет: она в том же
                // однопоточном synthPool, что и чтец, и ее заготовка, ждущая urgentBegin чтеца, заняла бы пул под ним.
                return gated {
                    // перебили, пока ждали гейт или монитор: ни загрузки, ни mel
                    if (dead()) return@gated null
                    try {
                        tts.ensureLoaded(voice.pack)
                        // акцентор и BERT общие (models): плеер берет их монитор только на ударения, акцентор ставит под свой пак
                        val (accented, endDot) = synchronized(models) {
                            if (dead()) return@gated null   // отменили, пока ждали чтеца на его мониторе
                            models.ensureStress(voice.pack, req.player); stress.modelEnd(stress.apply(prepared, marks.text))
                                .let { (t, dot) -> (if (voiceOf(seg).types) stress.dashGlue(t) else t) to dot }   // мерено только на v5_5_ru
                        }
                        if (auditNames) audit.names(seg.text, accented, known)
                        val segVoice = voiceOf(seg)
                        val spoken = stress.ending(stress.onset(stress.stretchShort(accented), segVoice.base), segVoice.base)
                        val forModel = stress.forModel(spoken)
                        if (req.player && !screenReader) toModel?.invoke(forModel)   // чтец и другие программы в это время говорят свое
                        if (!screenReader && !req.player && rules.on("verbose_log")) note("в модель: «${visible(forModel)}»")
                        val seq = sym.sequence(forModel)
                        // Тип предложения один раз: у модели с types он уходит в type_ids (v5_5_ru умеет сама),
                        // у паков без types не на русском — в контур высоты ниже. Правило «интонация» выключено — всегда st.
                        val sentenceType = SentenceType.classify(marks.text, questions, rules)
                        val typeIds = if (voice.types) SentenceType.typeIds(prepared, sentenceType, seq.size, d) else LongArray(seq.size)
                        val curPitch = pitch * pitchOf(seg)
                        val al = Marks.align(marks.words, spoken, seq.size, sym)
                        for (i in al.pitches.indices) al.pitches[i] *= curPitch
                        if (segVoice.types) stress.dashHold(forModel, al.rates, segVoice.base)   // мерено только на v5_5_ru
                        // У пака без types входа «тип предложения» нет вовсе (11 аргументов forward против 13):
                        // вопрос звучал бы утверждением, а «!» до модели не доходит. Контур высоты ставим по символам —
                        // только голосам не на русском: cis_ru звучит, как звучал.
                        // ponytail: сила 2 подобрана автором на слух; вынести в настройку, если после прослушивания попросят
                        if (!voice.types && voice.lang != "ru" && rules.on("intonation")) Intonation.apply(sentenceType, 2, al.pitches)
                        // seq = sos + forModel + eos, индексы совпадают с durs напрямую; по spoken их брать нельзя: «кк» там ещё две буквы
                        val symbDurs = stress.signPauses(forModel, pauseFrames) +
                            (if (endDot) mapOf((seq.size - 2).toLong() to 1L) else emptyMap()) + al.symbDurs + stress.abbrevGap(forModel)
                        val said = Marks.tokens(accented, sym); val segRate = rate * rateOf(seg)
                        SegOut.Model(tts.synthesize(seq, segVoice.id, sr, al.rates, al.pitches, typeIds, al.focus, symbDurs, voice.types, dead,
                            live?.let { q -> SileroModels.Parts({ durs, frames -> q.put(SegOut.Begun(durs, frames, said)) }, { left -> window(left, tts.frameCost, SileroModels.FRAME_MS / segRate / sink.tempo, sink.aheadMs ?: ahead()) }, { computed.addAndGet((it.size / segRate).toLong()); q.put(it) }) }), said)
                    } catch (e: java.util.concurrent.CancellationException) {
                        null // запрос перебили между мелом и бэкбоном
                    } catch (e: Throwable) {
                        // Throwable, не Exception: OOM на длинном forward не должен убивать сервис.
                        if (req.player) Log.e(SileroModels.TAG, playerFailure("синтез", e, reqText, segments, seg))
                        else Log.e(SileroModels.TAG, "синтез не удался: «${seg.text.take(60)}»", e)
                        // сервис читает дальше без сегмента, плеер должен узнать: иначе абзац молча пропал бы
                        if (!dead()) SegOut.Failed(if (e is OutOfMemoryError) TextToSpeech.ERROR_SERVICE else TextToSpeech.ERROR_SYNTHESIS) else null
                    }
                }
                } catch (e: Exception) {
                    // подготовка текста (слой, тип предложения, разметка) упала — сервис пропускает сегмент, а не весь запрос,
                    // плееру это ошибка, как сбой forward; Error (OOM) не глушим: он вылетит из run()
                    if (req.player) Log.e(SileroModels.TAG, playerFailure("подготовка", e, reqText, segments, seg))
                    else Log.e(SileroModels.TAG, "подготовка не удалась: «${seg.text.take(60)}»", e)
                    return if (!dead()) SegOut.Failed(TextToSpeech.ERROR_SYNTHESIS) else null
                } finally {
                    if (req.player) android.os.Process.setThreadPriority(nice)
                    acc.addAndGet(System.currentTimeMillis() - tSeg)
                }
            }
            // Сегмент N+1 считается, пока звук сегмента N уходит плееру: audioAvailable блокирует,
            // пока непроигранного звука больше 500 мс (SynthesisPlaybackQueueItem), и без опережения
            // перед каждым куском была бы пауза в его время счёта.
            // Сбой у плеера кончает задачу: поставленный вслед сегмент не нужен, а при нехватке памяти и вреден.
            val fell = java.util.concurrent.atomic.AtomicBoolean()
            fun unit(seg: Segment, live: LinkedBlockingQueue<Any>): SegOut? {
                if (fell.get()) return null
                onSegment()
                if (gone()) return null
                if (seg.en && enEngine != null) {
                    val t = System.currentTimeMillis()
                    val p = try { proxySegment(seg, enEngine) } finally { synthMs.addAndGet(System.currentTimeMillis() - t) }
                    if (p != null || gone()) return p
                    enFallback = true
                }
                if (fg != null) {
                    val t = System.currentTimeMillis()
                    // запись никто не слушает: паузу после сбоя не ждем, пробуем еще раз. И не частями: обрывок остался бы в файле
                    val out = if (req.strictVoice) null else live
                    val p = try {
                        foreignSegment(seg, fg, { gone() }, out).let { if (it === SegOut.Missed && req.strictVoice && !gone()) { foreign!!.fail(null); foreignSegment(seg, fg, { gone() }, out) } else it }
                    } finally { synthMs.addAndGet(System.currentTimeMillis() - t) }
                    if (p !== SegOut.Missed && p !== SegOut.Cut) return p
                    if (gone()) return null
                    enFallback = true
                    // в файл книги чужой голос посреди фразы не пишем
                    if (req.strictVoice) { fell.set(true); return SegOut.Failed(TextToSpeech.ERROR_NETWORK_TIMEOUT) }
                    return synthSegment(seg.copy(text = hinted(seg.text)), live = live).also { if (req.player && it is SegOut.Failed) fell.set(true) }
                }
                return synthSegment(seg, live = live).also { if (req.player && it is SegOut.Failed) fell.set(true) }
            }
            /** [unit] в пул; звук по частям идет в [live], за последней - [END], чем бы счет ни кончился. */
            fun submit(seg: Segment, live: LinkedBlockingQueue<Any>, last: Boolean): Future<SegOut?> =
                object : FutureTask<SegOut?>(Callable { unit(seg, live) }) { override fun done() { if (last) endUrgent(); live.offer(END) } }.also { pool.execute(it) }   // done - и у снятой, не начатой; put на прерванном потоке бросил бы
            // сегмент из заготовки, если она посчитана для этого же сегмента
            fun ready(i: Int) = pre?.takeIf { i < it.futures.size && it.texts[i] == segments[i].text }?.futures?.get(i)
            // Свои сегменты все в работе — заранее считаем начало следующего куска той же читалки, пока звучат наши.
            // Английские сегменты не заготавливаем: чужой движок ждёт своей очереди.
            // Текст готовим без замка очереди: его ждёт speak чтеца, перебивающий эту книгу. Пока готовили, кусок могли
            // снять (начался сам или сброшен) или заготовить из другого потока — тогда наш план не нужен.
            val prefetchNext = fun() {
                val item = synchronized(queue!!.queued) { queue.next(req.callerUid).takeIf { queue.prefetch == null } } ?: return
                val text = spokenText(item.text, lang).text
                // упал разбор чужого куска — ошибку даст его собственный запрос, а не этот и не speak читалки
                val segs = try { planOf(text) } catch (e: Exception) { return }
                val p = ReaderQueue.Prefetch(req.callerUid, keyOf(text) ?: return, segs.map { it.text })
                synchronized(queue.queued) {
                    if (queue.prefetch != null || queue.next(req.callerUid) !== item) return
                    for (s in segs.take(PREFETCH_SEGS)) {
                        if (s.en && enEngine != null) break
                        p.futures += pool.submit(Callable<SegOut?> {
                            if (fg == null) synthSegment(s, { p.stopped }, p.ms) else {
                                val t = System.currentTimeMillis()
                                val r = try { foreignSegment(s, fg, { p.stopped }, null) } finally { p.ms.addAndGet(System.currentTimeMillis() - t) }
                                if (r === SegOut.Missed) { p.missed = true; synthSegment(s.copy(text = hinted(s.text)), { p.stopped }, p.ms) } else r
                            }
                        })
                    }
                    queue.prefetch = p
                }
                note("заготовка ${text.length} симв.: ${p.futures.size} из ${segs.size} сегм.")
            }
            // Звук куска читалке: сначала недоданная пауза (минус тишина, что осталась в начале звука), потом звук без лишней
            // тишины в начале; подсветку ([words]: сэмпл от начала звука, начало и конец слова) сдвигаем на срезанное.
            // Первый звук запроса в кэш фраз — без среза: срез зависит от того, шло ли чтение подряд.
            var firstAudio = true
            fun emit(raw: ShortArray, words: List<Triple<Int, Int, Int>>): Boolean {
                val cut = leadCut(raw)
                if (pauseMin) {
                    val pad = owed - (Pcm.silentEdges(raw).first - cut)
                    if (pad > 0) { val sil = ShortArray(pad); recorder?.audio(sil); giving(pad); if (!sink.silence(sil.size)) return false; written += sil.size }
                    owed = 0
                }
                val pcm = if (cut > 0) raw.copyOfRange(cut, raw.size) else raw
                val recCut = if (firstAudio) 0 else cut
                for ((at, s, e) in words) {
                    recorder?.range((at - recCut).coerceAtLeast(0), s, e)
                    sink.range(written + (at - cut).coerceAtLeast(0), s, e)
                }
                recorder?.audio(if (firstAudio) raw else pcm)
                giving(pcm.size)
                if (!sink.audio(pcm)) return false
                written += pcm.size
                audioMs += pcm.size * 1000L / sr
                trail = if (pauseMin) Pcm.silentEdges(pcm).second else 0
                cutNext = false; firstAudio = false
                return true
            }
            // Звук сегмента слушателю, целиком или частями по мере счета.
            // Границы слов: сумма durs до первого символа слова × сэмплов на кадр, после Sonic — в пропорции длин. Слово, которого
            // нет в запросе (число, сокращение, латиница), подсветку не двигает.
            class Voiced(private val seg: Segment) {
                var begun = false; private set
                val segRate = rate * rateOf(seg)
                private val tempo = Tempo.Stream(sr, segRate)
                private var words = emptyList<Triple<Int, Int, Int>>()   // от начала сегмента
                private var total = 0; private var got = 0               // сэмплов до Sonic: всего и пришло
                private var given = 0                                    // после Sonic отдано
                private var rest = FloatArray(0)
                fun begin(durs: FloatArray, frames: Int, tokens: List<Marks.Token>) {
                    begun = true; total = frames * (sr / 80)
                    val cum = DoubleArray(durs.size + 1); for (i in durs.indices) cum[i + 1] = cum[i] + durs[i]
                    val perFrame = total / cum.last() / segRate
                    words = tokens.mapNotNull { t ->
                        matcher.next(t.key).takeIf { it >= 0 }?.let { j -> Triple(Math.round(cum[t.seqStart] * perFrame).toInt(), srcWords[j].second, srcWords[j].third) }
                    }
                }
                fun add(part: FloatArray): Boolean {
                    got += part.size
                    val last = got >= total; val all = if (rest.isEmpty()) part else rest + part
                    val cut = if (last || !sink.apart) all.size else Pcm.quietCut(all, sr)
                    val piece = all.copyOf(cut)   // копия: громкость мерят по исходному звуку модели
                    rest = if (cut == all.size) FloatArray(0) else all.copyOfRange(cut, all.size)
                    Pcm.gain(piece, volume, sr)
                    Pcm.fadeEdges(piece, sr, 5, start = given == 0, end = last)
                    val pcm = tempo.add(Pcm.toPcm16(piece), last)
                    if (pcm.isEmpty()) return true
                    val (lead, tail) = Pcm.silentEdges(pcm)
                    if (given == 0 || last) Log.d(SileroModels.TAG, "unit ${total * 1000L / sr} мс" + (if (given == 0) ", тишина в начале ${lead * 1000L / sr} мс" else "") + if (last) ", в конце ${tail * 1000L / sr} мс" else "")
                    val before = trail; val until = given + pcm.size
                    val ok = emit(pcm, words.filter { it.first >= given && (last || it.first < until) }.map { (at, s, e) -> Triple(at - given, s, e) })
                    if (given > 0 && lead == pcm.size && pauseMin) trail = before + pcm.size   // вся часть - тишина за прежней
                    given = until
                    return ok
                }
            }
            /** Звук другого движка; [words] - места от начала сегмента, до этой части отдано [given]. */
            fun give(x: SegOut.Proxied, given: Int): Boolean {
                if (x.pcm.isEmpty()) return true
                val before = trail
                val ok = emit(x.pcm, x.words.mapNotNull { (key, at) -> matcher.next(key).takeIf { it >= 0 }?.let { j -> Triple((at - given).coerceIn(0, x.pcm.size), srcWords[j].second, srcWords[j].third) } })
                if (given > 0 && pauseMin && Pcm.silentEdges(x.pcm).first == x.pcm.size) trail = before + x.pcm.size
                return ok
            }
            val canPrefetch = queue != null && !req.player && !screenReader && !noDict && !auditNames && rules.on("prefetch")
            // Сразу как поставлен последний свой сегмент: пул однопоточный, заготовка считается следом за ним,
            // пока звучат наши. Позже (на последнем сегменте) — уже после emit предпоследнего, то есть почти в конце
            // звука, и длинный первый сегмент следующего куска не успевал (A32, zhora: пауза 3,4 с, 10.10.2026).
            val startPrefetch = { if (canPrefetch) { queue!!.prefetcher = req.callerUid to prefetchNext; prefetchNext() } }
            if (cached != null) { pre?.dead = true; pre?.futures?.forEach { it.cancel(false) }; startPrefetch(); playHit(cached); return null }
            var next: Future<SegOut?>? = null; var nextLive: LinkedBlockingQueue<Any>? = null
            /** Сегмент [i] в счет, если есть. */
            fun prepare(i: Int) {
                val seg = segments.getOrNull(i)
                nextLive = if (seg == null || ready(i) != null) null else LinkedBlockingQueue()
                next = if (seg != null) (ready(i) ?: submit(seg, nextLive!!, i == segments.lastIndex)).also { if (i == segments.lastIndex) startPrefetch() } else null
            }
            // выход посреди запроса (чтец перебил) — заранее поставленный сегмент не нужен
            try { var si = -1; while (++si < segments.size) {
                if (next == null && sink.hurry) segments = Pipeline.headFirst(segments, si)
                val seg = segments[si]
                if (gone()) { next?.cancel(false); break }
                if (next == null) prepare(si)
                val live = nextLive; val work = next!!; next = null
                // следующий - до отдачи этого: sink стоит, пока не дослушают. Кому звука ждать, тому резать ли его, видно только после
                val late = sink.hurry
                if (!late) prepare(si + 1)
                val voiced = Voiced(seg)
                var given = 0   // сэмплов от другого движка
                val word = matcher.pos; val place = if (fg != null && req.player) places.pos else 0
                // другой движок оборвался на середине, и предложение с начала читает голос RuVoice: слова ищем снова
                fun again() { if (given > 0) { matcher.pos = word; if (req.player) places.pos = place; given = 0 } }
                while (live != null) {
                    val x = live.take()
                    if (x === END) break
                    if (x is SegOut.Proxied) {
                        if (given == 0 && req.player) sink.segment(segmentStart(seg))
                        computed.addAndGet(-x.pcm.size.toLong())
                        if (!give(x, given)) return null
                        given += x.pcm.size
                    }
                    else if (x is SegOut.Begun) { again(); if (req.player) sink.segment(segmentStart(seg)); voiced.begin(x.durs, x.frames, x.tokens) }
                    else { computed.addAndGet(-((x as FloatArray).size / voiced.segRate).toLong()); if (!voiced.add(x)) return null }
                }
                val res = work.get()
                if (res is SegOut.Model && !voiced.begun) again()
                if (req.player && !voiced.begun && given == 0) segmentStart(seg).let { if (res != null) sink.segment(it) }
                if (res is SegOut.Failed) { if (req.player) { if (!gone()) sink.error(res.code); return null } else broken = true }
                if (si == segments.lastIndex) endUrgent()
                if (late) { if (sink.hurry) segments = Pipeline.headFirst(segments, si + 1); prepare(si + 1) }
                if (res is SegOut.Proxied && !give(res, 0)) return null
                if (res is SegOut.Said) {
                    if (owed > 0) { if (!sink.silence(owed)) return null; written += owed; owed = 0 }
                    for ((key, at) in res.words) matcher.next(key).takeIf { it >= 0 }?.let { j -> sink.range(written + at, srcWords[j].second, srcWords[j].third) }
                    if (!sink.aloud(res.say, res.samples)) return null
                    written += res.samples; audioMs += res.samples * 1000L / sr; trail = 0; cutNext = false; firstAudio = false
                }
                if (res is SegOut.Model) {
                    // средняя громкость Silero — мерка для английского от другого движка
                    Pcm.voicedRms(res.synth.audio, sr).takeIf { it > 0f }?.let { r -> if (req.player) playerLevel = level(playerLevel, r) else sileroLevel = level(sileroLevel, r) }
                    if (!voiced.begun) { voiced.begin(res.synth.durs, res.synth.audio.size / (sr / 80), res.tokens); if (!voiced.add(res.synth.audio)) return null }
                }
                if (seg.breakMs > 0) {
                    val n = samples(sr, seg.breakMs)
                    if (pauseMin) { owed += (n - trail).coerceAtLeast(0); trail = 0; cutNext = !dash(segments.getOrNull(si + 1)?.text.orEmpty()) }
                    else { val sil = ShortArray(n); recorder?.audio(sil); giving(n); if (!sink.silence(sil.size)) return null; written += sil.size }
                }
            } } finally { next?.cancel(false); pre?.dead = true; pre?.futures?.forEach { it.cancel(false) } }
            if (req.player && gone()) return null   // done() у плеера — только дочитанное (контракт Sink)
            // остаток паузы после последнего куска: тишину в начале следующего запроса срежет он сам
            if (owed > 0) { val sil = ShortArray(owed); recorder?.audio(sil); if (!sink.silence(sil.size)) return null; written += sil.size }
            sink.done()
            pre?.let { synthMs.addAndGet(it.ms.get()) }
            // в кэш — только доведённое до конца: оборванный TalkBack-ом звук был бы неполным
            if (recorder != null && cacheKey != null && !gone() && !enFallback && pre?.missed != true && !broken && audioMs > 0) phrases.put(cacheKey, recorder.entry(), diskCache)
            // читалке уже сказано, что фраза кончилась: ошибка диска здесь не ошибка чтения
            try { audit.flush() } catch (e: IOException) { Log.w(SileroModels.TAG, "имена не записаны", e) }
            return SynthStats(req.text!!.length, segments.size, audioMs, synthMs.get(), pre?.futures?.size ?: -1, enCount, enEngine?.pkg, caller?.pkg, screenReader,
                // синтез не успевает — чем занят телефон (Perf); с «Подробным журналом» — всегда. Сам замер — у сервиса, после ms
                perf.takeIf { rules.on("verbose_log") || audioMs > 0 && synthMs.get() >= Perf.SLOW_RTF * audioMs }, enFallback, fg?.pkg?.takeIf { fgCount > 0 || pre != null })
        } finally { endUrgent() }
    }

    /** Движок, который читает этот запрос вместо голоса RuVoice; null - читаем сами. Запрос самого этого движка читаем сами: иначе круг. */
    private fun foreignFor(req: SynthRequest, screenReader: Boolean): EnglishProxy.Engine? {
        if (!prefs.fgOn || req.ours || screenReader && !prefs.fgSr || prefs.fgAloud && !req.aloud) return null
        val e = EnglishProxy.reader(context, prefs, req.aloud)
        if (e == null) { noteOnce("другой движок: «${prefs.fgEngine.ifEmpty { "не выбран" }}» не найден, читает голос RuVoice"); return null }
        val uid = runCatching { context.packageManager.getApplicationInfo(e.pkg, 0).uid }.getOrNull()
        return e.takeIf { uid != req.callerUid }
    }

    /** Готовый сегмент: звук модели Silero с токенами для подсветки или английский кусок от другого
     * движка — звук на нашей частоте и слова (ключ, сэмпл от начала сегмента). */
    internal sealed class SegOut {
        class Model(val synth: SileroModels.Synth, val tokens: List<Marks.Token>) : SegOut()
        /** Звук [Model] пошел частями: дальше в очереди они. */
        class Begun(val durs: FloatArray, val frames: Int, val tokens: List<Marks.Token>)
        class Proxied(val pcm: ShortArray, val words: List<Pair<String, Int>>) : SegOut()
        /** Прочтет сам движок, когда до этого места дойдет чтение; [words] - как у [Proxied], по доле длины в [samples]. */
        class Said(val say: Aloud, val samples: Int, val words: List<Pair<String, Int>>) : SegOut()
        /** Другой движок прочел сегмент, звук ушел частями ([Proxied]) в очередь. */
        object Streamed : SegOut()
        /** Другой движок сегмент не прочел. */
        object Missed : SegOut()
        /** То же, но начало уже прозвучало. */
        object Cut : SegOut()
        /** Подготовка текста или forward упали (исключение, нехватка памяти в forward). Плееру это ошибка, служба читает дальше. */
        class Failed(val code: Int) : SegOut()
    }

    companion object {
        private val END = Any()
        /** Другой движок и его голоса одной строкой; "" - читает RuVoice. */
        fun who(engine: String, voice: String, quote: String) = "$engine|$voice|$quote"
        /** Сэмплов в [ms]: пауза бывает и больше 44 с (SSML - до минуты), в Int произведение не влезает. */
        internal fun samples(sr: Int, ms: Int): Int = (sr.toLong() * ms / 1000).toInt()
        /** Части подряд одним массивом. */
        internal fun joined(parts: List<ShortArray>): ShortArray { val out = ShortArray(parts.sumOf { it.size }); var at = 0; for (p in parts) { p.copyInto(out, at); at += p.size }; return out }
        private fun level(was: Float, now: Float) = if (was == 0f) now else was * 0.8f + now * 0.2f
        /** Окно меньше не окупает своих полей. */
        private const val MIN_WINDOW = 40
        /** Когда не торопят: снятый счет замирает не дольше, чем на окно, а поля стоят меньше десятой доли. */
        private const val CALM_WINDOW = 600
        /** Меньше готового впереди - запас еще только набирается. */
        private const val CALM_AHEAD_MS = 5_000
        /** Чтеца перебивают на каждом жесте, и новая фраза ждет конца окна: окна короткие, сколько бы ни было готово. */
        private const val SR_AHEAD_MS = 500
        /** Запас к замеренной скорости. */
        private const val SPARE = 1.4f
        /** Сколько кадров считать дальше из [left]: чем больше готового звука впереди ([aheadMs]), тем больше, но чтобы успеть, пока он
         * играет. [cost] - мс счета на кадр, [playMs] - сколько кадр звучит. Телефон не успевает и считать, и играть - все сразу, одной
         * паузой в начале, а не заиканием. */
        internal fun window(left: Int, cost: Float, playMs: Float, aheadMs: Int): Int {
            val need = cost * SPARE
            // остаток успеет весь, пока играет готовое: одно окно вместо двух дешевле на их поля
            if (cost <= 0f || playMs <= need || aheadMs < CALM_AHEAD_MS && (left + SileroModels.REACH) * cost * 1.15f <= aheadMs) return left
            val least = maxOf(MIN_WINDOW, Math.ceil(2.0 * SileroModels.REACH * need / (playMs - need)).toInt())
            return if (least >= left) left else ((aheadMs / need).toInt() - 2 * SileroModels.REACH).coerceIn(least, maxOf(least, CALM_WINDOW))
        }
        /** Сколько тишины оставить в начале куска после паузы (pause_min): запас перед взрывным согласным. */
        private const val LEAD_KEEP_MS = 20
        /** Сколько первых сегментов следующего куска считать заранее: дальше успевает конвейер самого запроса. */
        private const val PREFETCH_SEGS = 2
        /** Приоритет (nice) потока, считающего книгу плеера: фраза чтеца делит с книгой те же ядра. A32, книга из предложений
         * ~230 симв., бэкбон чтеца с книгой 167-198 мс при 9 и 223-256 при 0 (без книги 160-184), первый звук 360-460 против
         * 560, RTF книги 0,26 против 0,17. Не 10 и выше: с 10 Android переводит поток в фоновую группу (малые ядра). */
        private const val PLAYER_NICE = 9
        /** Остановка пула задач: стоящие в нем сегменты отменяем, иначе задача, ждущая их get(), висела бы вечно
         * и не сняла бы urgentBegin чтеца (книга плеера стояла бы до перезапуска процесса). */
        fun shutdown(pool: ExecutorService) = pool.shutdownNow().forEach { (it as? Future<*>)?.cancel(false) }
        /** Строка журнала о сбое сегмента [seg] книги (null — до деления на сегменты): без ее текста и без сообщения исключения (в нем
         * бывает кусок текста). Верхние кадры стека и первый свой — чтобы отличить отказ диска от отказа forward.
         * Смещение в [text] запроса; сегмент, измененный заменами, в нем не найти — тогда конец предыдущего найденного. */
        internal fun playerFailure(stage: String, e: Throwable, text: String, segments: List<Segment>, seg: Segment?): String {
            var end = 0; var at = 0
            for (s in segments) {
                val i = text.indexOf(s.text, end)
                at = if (i >= 0) i else end
                if (s === seg) break
                if (i >= 0) end = i + s.text.length
            }
            val frames = e.stackTrace.let { st -> (st.take(3) + listOfNotNull(st.firstOrNull { it.className.startsWith("ru.kost.") })).distinct() }
                .joinToString(" < ") { "${it.className.substringAfterLast('.')}:${it.lineNumber}" }
            return listOfNotNull("плеер: сбой, этап: $stage", e.javaClass.simpleName, "сегмент со смещения $at".takeIf { seg != null }, frames).joinToString(", ")
        }
        /** Ключ заготовки; null — запрос её ни ставит, ни берёт: без словаря ([noDict]) готовый звук был бы со словарём, а сбору
         * имён ([auditNames]) нужен сам проход ударений. */
        internal fun prefetchKey(noDict: Boolean, auditNames: Boolean, vararg parts: Any?): String? =
            if (noDict || auditNames) null else parts.joinToString("\u0001")
        /** Подмена сбоя подготовки текста в тестах: зовется перед каждым сегментом. */
        @androidx.annotation.VisibleForTesting @Volatile var beforePrepare: (() -> Unit)? = null
        /** Что ушло в модель: текст книги в журнал не пишется, тесту больше неоткуда узнать. */
        @androidx.annotation.VisibleForTesting @Volatile var toModel: ((String) -> Unit)? = null
        private val nonSpace = Regex("\\S+")
        // TtsSpan → короткие имена SpanSay (без префиксов android.type./android.arg.)
        private val spanTypes = mapOf(TtsSpan.TYPE_TEXT to "text", TtsSpan.TYPE_CARDINAL to "cardinal",
            TtsSpan.TYPE_ORDINAL to "ordinal", TtsSpan.TYPE_DECIMAL to "decimal", TtsSpan.TYPE_FRACTION to "fraction",
            TtsSpan.TYPE_MEASURE to "measure", TtsSpan.TYPE_TIME to "time", TtsSpan.TYPE_DATE to "date",
            TtsSpan.TYPE_TELEPHONE to "telephone", TtsSpan.TYPE_ELECTRONIC to "electronic", TtsSpan.TYPE_MONEY to "money",
            TtsSpan.TYPE_DIGITS to "digits", TtsSpan.TYPE_VERBATIM to "verbatim")
        private val spanArgs = mapOf(TtsSpan.ARG_TEXT to "text", TtsSpan.ARG_NUMBER to "number",
            TtsSpan.ARG_INTEGER_PART to "integer_part", TtsSpan.ARG_FRACTIONAL_PART to "fractional_part",
            TtsSpan.ARG_NUMERATOR to "numerator", TtsSpan.ARG_DENOMINATOR to "denominator", TtsSpan.ARG_UNIT to "unit",
            TtsSpan.ARG_HOURS to "hours", TtsSpan.ARG_MINUTES to "minutes", TtsSpan.ARG_WEEKDAY to "weekday",
            TtsSpan.ARG_DAY to "day", TtsSpan.ARG_MONTH to "month", TtsSpan.ARG_YEAR to "year",
            TtsSpan.ARG_COUNTRY_CODE to "country_code", TtsSpan.ARG_NUMBER_PARTS to "number_parts", TtsSpan.ARG_EXTENSION to "extension",
            TtsSpan.ARG_PROTOCOL to "protocol", TtsSpan.ARG_USERNAME to "username", TtsSpan.ARG_PASSWORD to "password",
            TtsSpan.ARG_DOMAIN to "domain", TtsSpan.ARG_PORT to "port", TtsSpan.ARG_PATH to "path",
            TtsSpan.ARG_QUERY_STRING to "query_string", TtsSpan.ARG_FRAGMENT_ID to "fragment_id",
            TtsSpan.ARG_CURRENCY to "currency", TtsSpan.ARG_QUANTITY to "quantity", TtsSpan.ARG_DIGITS to "digits",
            TtsSpan.ARG_VERBATIM to "verbatim", TtsSpan.ARG_GENDER to "gender", TtsSpan.ARG_ANIMACY to "animacy",
            TtsSpan.ARG_MULTIPLICITY to "multiplicity", TtsSpan.ARG_CASE to "case")
        private val spanValues = mapOf(TtsSpan.GENDER_MALE to "male", TtsSpan.GENDER_FEMALE to "female",
            TtsSpan.GENDER_NEUTRAL to "neutral", TtsSpan.ANIMACY_ANIMATE to "animate", TtsSpan.ANIMACY_INANIMATE to "inanimate",
            TtsSpan.MULTIPLICITY_SINGLE to "single", TtsSpan.MULTIPLICITY_DUAL to "plural", TtsSpan.MULTIPLICITY_PLURAL to "plural",
            TtsSpan.CASE_NOMINATIVE to "nominative", TtsSpan.CASE_GENITIVE to "genitive", TtsSpan.CASE_DATIVE to "dative",
            TtsSpan.CASE_ACCUSATIVE to "accusative", TtsSpan.CASE_INSTRUMENTAL to "instrumental",
            TtsSpan.CASE_LOCATIVE to "locative", TtsSpan.CASE_ABLATIVE to "genitive", TtsSpan.CASE_VOCATIVE to "nominative")
    }
}
