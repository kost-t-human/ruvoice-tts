package ru.kost.ruvoice

import android.app.LocaleManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.Build
import android.media.AudioFormat
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.text.TextUtils
import android.util.Log
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.text.*
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.os.ConfigurationCompat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object Pipeline {
    // Маркер паузы {pause:N} (N — мс) на границе предложений режет текст сегмента на куски
    // с тишиной между ними (см. plan ниже); внутри предложения остаётся в тексте, и Marks
    // делает из него запятую заданной длины — фраза синтезируется целиком, с интонацией.
    private val pauseMarker = Marks.pauseRe
    private val sentenceTail = Regex("[.!?…]$|\\{pause:\\d+\\}$")
    private fun isBoundary(txt: String, m: MatchResult): Boolean {
        val before = txt.substring(0, m.range.first).trimEnd()
        val after = txt.substring(m.range.last + 1).trimStart()
        return before.isEmpty() || sentenceTail.containsMatchIn(before) || after.isEmpty() || pauseMarker.matchAt(after, 0) != null
    }
    // Прямая речь: после trim — тире/дефис с пробелом или открывающая кавычка.
    private val speechStart = Regex("^([—–-]\\s|[«\"“„])")
    // Тире + строчная буква в начале — авторский хвост, который Splitter отрезал по «!»/«?»
    // («— Привет! — сказал он.»), а не новая реплика.
    /** Неразрывный и узкие пробелы не у цифры («в\u00a0кому», «т.\u00a0е.») — обычный, до всего остального: так их видят
     * и regex-замены «~» с пробелом в ключе, и правила разбиения. У цифры («1\u00a0200\u00a0000», «5\u00a0км») — как есть:
     * по ним Normalizer.glueThousands склеивает разряды. Длина не меняется — смещения подсветки те же. */
    private val wordSpaceRe = Regex("(?<![0-9])[\u00a0\u202f\u2000-\u200a](?![0-9])")
    fun wordSpaces(t: String): String = twinLetters(if (t.none { it == '\u00a0' || it == '\u202f' || it in '\u2000'..'\u200a' }) t else wordSpaceRe.replace(t, " "))

    /** «ё» латинской буквой в русском слове («дожив\u00ebм») и «й», «ё», «ў», «ї» из двух знаков (тексты с Mac) — обычными буквами: чужую букву фильтр
     * алфавита выкидывал, «доживм», а «сейчас» читалось «сеичас». Знак, ставший лишним, — мягкий перенос: длина та же, а его нормализатор уберёт. */
    private val twinRe = Regex("(?<=[\u0400-\u04ff])[\u00eb\u00cb]|[\u00eb\u00cb](?=[\u0400-\u04ff])|[иИуУ]\u0306|[еЕіІ]\u0308")
    fun twinLetters(t: String): String = if (t.none { it == '\u00eb' || it == '\u00cb' || it == '\u0306' || it == '\u0308' }) t
        else twinRe.replace(t) { m -> when (m.value) { "\u00eb" -> "ё"; "\u00cb" -> "Ё"; else -> java.text.Normalizer.normalize(m.value, java.text.Normalizer.Form.NFC) + "\u00ad" } }

    /** Коды html в тексте читалки и в txt («M&amp;Ms», «&laquo;», «&#171;») — знаками, до деления на фразы. Только полный код,
     * с точкой с запятой. Чтецу экрана — как написано: код правят и вслух; SSML раскрывает свои коды сам. */
    private fun htmlCodes(t: String, rules: Rules): String = if ('&' !in t || rules.on(Rules.SCREEN_READER) || Ssml.isSsml(t)) t
        else Book.entityRe.replace(t) { m -> Book.entity(m.groupValues[1]) ?: m.value }

    private val authorStart = Regex("^[—–-]\\s+\\p{Ll}")
    // Реплика с авторской вставкой: «— Пойдём, — сказал он, — нам пора.» режется по « — » на
    // куски, чётные — речь, нечётные — автор. Перед таким тире всегда стоит знак («, —», «! —»,
    // «. —»), перед тире внутри самой реплики («— Нам пора — уже поздно.») — нет, по нему не режем.
    private val speechDash = Regex("(?<=[,.!?…»\"“”])\\s[—–-]\\s")
    // Авторская вставка внутри предложения (« — » + строчная): читалка отдаёт по предложению, и
    // «Как дела, — спросил он.» приходит без начала реплики — вставка и есть признак речи.
    // Экспериментально: «Он вышел, — и дверь хлопнула.» тоже попадёт в речь.
    private val authorInsert = Regex("(?<=[,.!?…»\"“”])\\s[—–-]\\s\\p{Ll}")
    private val closingQuote = Regex("[»\"”]$")
    /** cont — предложение идёт следом за незакрытой репликой (или перед авторским хвостом), это
     * её продолжение без тире/кавычки в начале. */
    private fun speechPieces(s: String, rules: Rules, cont: Boolean): List<Pair<String, Boolean>> {
        val t0 = s.trim()
        // маркер {prosody} перед репликой (из SSML) — не часть текста, тире ищем за ним
        val prefix = Marks.prosodyRe.matchAt(t0, 0)?.value ?: ""
        val t = t0.substring(prefix.length)
        if (!rules.on("speech") || authorStart.containsMatchIn(t)) return listOf(t0 to false)
        if (!speechStart.containsMatchIn(t) && !cont && !authorInsert.containsMatchIn(t)) return listOf(t0 to false)
        return speechDash.split(t).mapIndexed { i, p -> (if (i == 0) prefix + p else p) to (i % 2 == 0) }
    }

    /** Маркер {prosody:R:P} действует до следующего; после разбиения на предложения его надо
     * повторить в начале каждого следующего сегмента, пока не встретится сброс. */
    private fun carryProsody(segments: List<Segment>): List<Segment> {
        var state: String? = null
        return segments.map { seg ->
            val text = if (state != null && seg.text.isNotBlank() && Marks.prosodyRe.matchAt(seg.text, 0) == null) state + seg.text else seg.text
            Marks.prosodyRe.findAll(seg.text).lastOrNull()?.let { state = it.value.takeIf { v -> v != "{prosody}" } }
            if (text === seg.text) seg else seg.copy(text = text)
        }
    }

    // Запрос из одной буквы — так TalkBack шлёт букву под курсором, эхо ввода, клавишу экранной
    // клавиатуры: строчную как есть, заглавную по умолчанию как «прописная буква Б.»
    // (talkback: CompositorUtils.prependCapital, template_capital_letter в values-ru). Читаем имя
    // буквы. Внутри текста одиночную букву не трогаем — там «в», «с», «к» предлоги, «б», «ж» частицы.
    // Jieshuo шлёт заглавную как «Ц Заглавная» (logcat 25.09.2026); «заглавная» принимаем и перед буквой.
    // Символ под курсором Jieshuo шлёт с запятой: «y , » (21.12.2026) — без неё в конце «y» читалась словом, «й».
    private val loneLetter = Regex("""^\s*((?:(?:прописная|заглавная)(?:\s+буква)?\s+)?)(\p{L})(\s*,?\s+(?:заглавная|прописная)(?:\s+буква)?)?\s*[.,)]?\s*$""", RegexOption.IGNORE_CASE)

    /** englishWords > 0 — выделять английские куски от стольких слов в отдельные сегменты (Segment.en,
     * правила en_proxy_*): решает сервис, только когда есть движок для английского. 0 — не выделять,
     * «Книге с ударениями» они не нужны. englishJoinMs — пауза на стыке русского и английского, где
     * стоит знак (запятая, двоеточие, кавычка); без знака — короткая English.JOIN_MS (English.joins).
     * layer и allowed — язык и символы модели голоса: ими меряется длина куска (у белорусского пака «і», «ў»).
     * replyOpen — текст начинается посреди реплики ([replyOpen]): плеер книги читает абзац не с начала. */
    fun plan(text: CharSequence, d: SileroData, sentencePauseMs: Int, paragraphPauseMs: Int,
             replacements: Replacements = Replacements.parse(emptyList()), rules: Rules = Rules(), englishWords: Int = 0,
             englishJoinMs: Int = English.JOIN_PUNCT_MS, layer: TextLayer = Layers.RU, allowed: String = d.allowed,
             replyOpen: Boolean = false): List<Segment> {
        val src = wordSpaces(htmlCodes(text.toString(), rules)).let { t ->
            if (!rules.on("letter_name")) t else loneLetter.matchEntire(t)?.let { m ->
                m.groupValues[2][0].let { c -> layer.letterName(c, lone = m.groupValues[1].isEmpty() && m.groupValues[3].isEmpty()) }
                    ?.let { name ->
                        val pre = m.groupValues[1].lowercase()
                        val post = m.groupValues[3].lowercase().trim(' ', ',', '\t', '\n')
                        // «Заглавная А» — имя буквы вперёд, «+а, заглавная»: так звучит Jieshuo, и буква не теряется в начале;
                        // запятая — пауза между буквой и словом
                        if (pre.startsWith("заглавная")) "$name, ${pre.trim()}" else pre + name + if (post.isEmpty()) "" else ", $post"
                    } }
                // эхо ввода/удаления: «Удаление заглавная Р», «Р удалено» — буква с именем, иначе «ррр»;
                // у экранного чтеца всегда, у книг и приложений — тумблером letter_echo_all
                ?: (if (rules.on(Rules.LETTER_ECHO) || rules.on("letter_echo_all")) LetterEcho.rewrite(t, layer) else null)
                // одиночный знак (клавиша «#», знак под курсором) — по имени, иначе фильтр оставит тишину
                ?: t.trim().singleOrNull()?.let { layer.symbolName(it) } ?: t
        }
        // Последний абзац запроса намеренно без паузы абзаца — свою паузу до следующей
        // реплики читалка/пользователь и так делают между вызовами.
        val segments = if (rules.on("ssml") && Ssml.isSsml(src)) Ssml.parse(src) else
            Splitter.paragraphs(src, rules, layer).mapIndexed { i, p -> Segment(p, paragraph = true) }.let { if (it.isEmpty()) it else it.dropLast(1) + it.last().copy(paragraph = false) }
        // длина куска для модели: у чтеца предел куска меряется ею (Splitter.sentences), у быстрого старта — всегда
        val measured = HashMap<String, Int>()   // предел куска и быстрый старт спрашивают об одном и том же
        val measure = { s: String -> measured.getOrPut(s) { layer.prepare(Marks.parse(s, 0).text, allowed, rules).length } }
        val out = ArrayList<Segment>()
        for ((si, seg) in segments.withIndex()) {
            // Реплика в абзаце тянется через предложения, пока её не закроет авторский хвост или кавычка.
            var openReply = replyOpen && si == 0
            // Замены — до разбиения на предложения; маркер {pause:N} (пришедший из замены или
            // стоявший прямо в тексте) режет результат на куски, между которыми — пауза N мс.
            // «ё» только из текста: системные фразы ставят её по контексту («бедра в крови» → «б+ёдра»), автор написал «е»
            // Пояснения к заглавным и кавычкам - до замен: они регистр не хранят и кавычки могут убрать. О заглавных экранному чтецу - нет: капсом набраны кнопки
            val own = if (rules.on("kaomoji") && !rules.on("emoji_off") && layer === Layers.RU) Kaomoji.speak(seg.text) else seg.text
            val said = (if (!rules.on("caps_note") || rules.on(Rules.SCREEN_READER) || layer !== Layers.RU) own else CapsNote.apply(own, rules.caps, Audit.known(d, emptyMap())))
                .let { if (!rules.on("caps_part") || rules.on(Rules.SCREEN_READER) || layer !== Layers.RU) it else CapsNote.parts(it, rules.capsPart, Audit.known(d, emptyMap())) }
                // скобки раньше: слова о кавычках внутри них сами сошли бы за текст, и о «(«А»)» голос сказал бы, а подсветка нет
                .let { if (rules.on("bracket_note") && layer === Layers.RU) BracketNote.apply(it, rules.bracketOpen, rules.bracketClose, rules.brackets) else it }
                .let { if (rules.on("quote_note") && layer === Layers.RU) QuoteNote.apply(it, rules.quoteOpen, rules.quoteClose) else it }
            val txt = replacements.apply(said).let { if (rules.on("yo_text")) YoDict.keepTextYo(it, said) else it }
            val pieces = ArrayList<String>(); val pauses = ArrayList<Int>()
            var from = 0
            for (m in pauseMarker.findAll(txt)) {
                if (!isBoundary(txt, m)) continue
                pieces += txt.substring(from, m.range.first); from = m.range.last + 1
                pauses += m.groupValues[1].toLongOrNull()?.coerceIn(0, 10000)?.toInt() ?: 10000
            }
            pieces += txt.substring(from)
            for ((pi, piece) in pieces.withIndex()) {
                val lastPiece = pi == pieces.size - 1
                val sents = Splitter.sentences(piece, rules, measure.takeIf { rules.on(Rules.SCREEN_READER) }, layer)
                for ((i, s) in sents.withIndex()) {
                    val lastInPiece = i == sents.size - 1
                    // {pause:N} на конце абзаца — маркер про паузу предложения (ruling, task 26/п.11
                    // финального фикса), но если следом только пустой хвост (маркер и правда в конце
                    // текста абзаца, не разрывает его на два), пауза абзаца и флаг paragraph должны
                    // сохраниться, а не потеряться вместе с обычной веткой ниже.
                    val markerEndsParagraph =
                        lastInPiece && !lastPiece && pi + 1 == pieces.size - 1 && pieces[pi + 1].isBlank()
                    val last = (lastInPiece && lastPiece) || markerEndsParagraph
                    val breakMs = if (lastInPiece && !lastPiece)
                        pauses[pi] + (if (markerEndsParagraph && seg.paragraph) paragraphPauseMs else 0)
                        else sentencePauseMs + (if (last) seg.breakMs else 0) + (if (last && seg.paragraph) paragraphPauseMs else 0)
                    val parts = speechPieces(s, rules, openReply || sents.getOrNull(i + 1)?.let { authorStart.containsMatchIn(it.trim()) } == true)
                    openReply = parts.last().second && !closingQuote.containsMatchIn(parts.last().first.trimEnd())
                    for ((k, part) in parts.withIndex()) {
                        val lastPart = k == parts.size - 1
                        // английский кусок посреди реплики — свой сегмент с паузой на стыке (два движка одну фразу
                        // общей интонацией не свяжут — пауза делает стык паузой, а не обрывом); обрывки из одних
                        // знаков («», ») русскому движку читать нечего, их знак решает, какой будет пауза
                        val langs = if (englishWords <= 0 || Chess.marked(part.first)) listOf(English.Piece(part.first, false, 0))
                            else English.joins(English.split(part.first, englishWords), englishJoinMs)
                        for ((li, lp) in langs.withIndex()) {
                            val lastLang = li == langs.size - 1
                            out += Segment(lp.text, breakMs = if (!lastLang || !lastPart) lp.joinMs else breakMs,
                                paragraph = lastPart && lastLang && last && seg.paragraph, speech = part.second, en = lp.en)
                        }
                        if (langs.isEmpty() && lastPart && breakMs > 0) out += Segment("", breakMs = breakMs, paragraph = last && seg.paragraph)
                    }
                }
                if (sents.isEmpty()) {
                    if (!lastPiece) {
                        // кусок пуст — маркер в начале текста или два маркера подряд; пауза N уходит
                        // в предыдущий добавленный сегмент, а если его ещё нет — заводим пустой
                        val n = pauses[pi]
                        if (out.isNotEmpty()) out[out.size - 1] = out.last().copy(breakMs = out.last().breakMs + n)
                        else out += Segment("", breakMs = n)
                    } else if (seg.breakMs > 0) out += seg.copy(text = "")
                }
            }
        }
        if (rules.on("fast_start")) fastStart(out, measure)
        return carryProsody(out)
    }

    /** Открыта ли реплика там, где кончается [before] - уже прочитанное начало абзаца: тот же разбор, что у [plan]. Обрыв сразу
     * за тире («— Пойдём, — ») переключает: дальше автор или снова реплика. */
    fun replyOpen(before: String, d: SileroData, replacements: Replacements, rules: Rules, layer: TextLayer, allowed: String): Boolean {
        if (!rules.on("speech") || '\n' in before.takeLastWhile { it.isWhitespace() }) return false
        // начало могло и не прочитаться (битый тег): остаток абзаца из-за него не пропадает
        val last = try { plan(before, d, 0, 0, replacements, rules, layer = layer, allowed = allowed).lastOrNull { it.text.isNotBlank() } } catch (e: Exception) { null }
            ?: return false
        return (last.speech && !closingQuote.containsMatchIn(last.text.trimEnd())) != dashEnd.containsMatchIn(before)
    }

    /** Разбор текста [t], в котором куски [asides] (сноски) читаются отдельно от остального: своими сегментами с пометкой [Segment.aside].
     * [plan] - разбор куска; ему - начало абзаца до куска (null - кусок сам по себе) и первый ли кусок. Знаки, что стояли за
     * сноской, отдельно не читаются, но реплику закрывают. */
    internal fun withAsides(t: String, asides: List<IntRange>, before: String?, plan: (String, String?, Boolean) -> List<Segment>): List<Segment> {
        val out = ArrayList<Segment>(); val main = StringBuilder(before.orEmpty()); var at = 0
        fun put(raw: String, note: Boolean) {
            val s = if (note || at == 0) raw else raw.trimStart { it.isWhitespace() || it in ".,;:!?…»)”" }
            if (!note) main.append(raw, 0, raw.length - s.length)
            if (s.any { it.isLetterOrDigit() }) out += plan(s, main.toString().takeIf { !note && it.isNotEmpty() }, out.isEmpty()).let { l -> if (note) l.map { it.copy(aside = true) } else l }
            if (!note) main.append(s)
        }
        for (r in asides) {
            val from = r.first.coerceIn(at, t.length); val to = (r.last + 1).coerceIn(from, t.length)
            put(t.substring(at, from), false); at = to
            put(t.substring(from, to), true)
        }
        put(t.substring(at), false)
        return out
    }
    private val dashEnd = Regex("(?<=[,.!?…»\"“”])\\s[—–-]\\s*$")

    /** Первый сегмент запроса короче остальных: звук уходит читалке только после счёта всего
     * сегмента, и max_len символов на слабом телефоне — секунды тишины перед началом. Хвост
     * считается, пока играет голова. Режется как limit, по запятой, но один раз.
     * Длина — текста для модели, после нормализации: ссылка, эмодзи, число раздуваются в 2–3 раза
     * («t.me/c/123…» — «ти точка ме слэш си слэш один два три…»). Без раздувания разрез тот же, что по исходному. */
    private fun fastStart(out: ArrayList<Segment>, measure: (String) -> Int) {
        val i = out.indexOfFirst { it.text.isNotBlank() }
        if (i < 0) return
        val seg = out[i]; val t = seg.text
        // короткую фразу чтеца без цифр, латиницы и значков не нормализуем лишний раз — раздуваться в ней нечему
        if (t.length <= Rules.FAST_START_LEN && (!Splitter.mayInflate(t, Rules.FAST_START_LEN) || measure(t) <= Rules.FAST_START_LEN)) return
        val c = Splitter.cutMeasured(t, Rules.FAST_START_LEN, measure)
        if (c + 1 >= t.length) return   // запрос короче порога без запятой и пробела — резать негде
        out[i] = seg.copy(text = t.substring(c + 1).trim())
        out.add(i, Segment(Splitter.head(t, c), speech = seg.speech, en = seg.en, aside = seg.aside))
    }

    /** Сегмент [i] длиннее двух коротких - головой и хвостом, без паузы между ними: голова прозвучит раньше, и отмена ждет не
     * все предложение. Лучше по запятой, пусть и дальше: на ней стык не слышен. С пометками внутри не режем. */
    internal fun headFirst(segments: List<Segment>, i: Int): List<Segment> {
        val seg = segments.getOrNull(i) ?: return segments; val t = seg.text
        if (seg.en || t.length <= Rules.FAST_START_LEN * 2 || t.any { it == '{' || it == '*' } || Chess.marked(t)) return segments
        val c = Splitter.cut(t, Rules.FAST_START_LEN * 3 / 2).takeIf { t[it] == ',' && it >= Rules.FAST_START_LEN / 2 } ?: Splitter.cut(t, Rules.FAST_START_LEN)
        if (c + 1 >= t.length || t[c] != ' ' && t[c] != ',') return segments   // слово и ссылку не рвем
        return segments.take(i) + Segment(Splitter.head(t, c), speech = seg.speech, aside = seg.aside) + seg.copy(text = t.substring(c + 1).trim()) + segments.drop(i + 1)
    }

    /** Текст сегмента → слова для модели с ударениями (до Stress.forModel), тем же путём, что synthSegment. */
    fun accent(text: String, d: SileroData, stress: Stress, allowed: String, rules: Rules): String =
        marks(text, d, stress, rules).let { stress.apply(stress.layer.prepare(it.text, allowed, rules), it.text) }

    /** Пометки слов сегмента: свои, короткого восклицания и вопроса. */
    fun marks(text: String, d: SileroData, stress: Stress, rules: Rules): Marks.Parsed {
        var t = if (rules.on("exclaim")) Marks.exclaim(text) else text
        val q = stress.layer.questions(d)
        if (rules.on("question") && SentenceType.classify(t, q, rules) == "general_q") t = Marks.question(t, verb = q::verb)
        return Marks.parse(t, rules.focusLevel)
    }
}

class SileroTtsService : TextToSpeechService() {
    // by lazy: TextToSpeechService.onCreate() зовёт onLoadLanguage раньше тела нашего onCreate.
    private val models: SileroModels by lazy { SileroModels.shared(this) }
    private val prefs: Prefs by lazy { Prefs(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val synthPool = Executors.newSingleThreadExecutor()
    /** Задача текущего (или последнего) запроса: onStop приходит с binder-потока и отменяет её. Новый запрос отменяет
     * прошлую — её сегменты, посчитанные заранее и ещё стоящие в synthPool, видят отмену. Иначе они занимали бы synthPool
     * (английский — до срока ожидания движка) и новая фраза чтеца стояла бы за ними в тишине. */
    @Volatile private var current: SynthJob? = null
    /** Сколько запросов пришло за жизнь сервиса: прогрев не нужен, если фраза уже пришла. */
    private val requests = AtomicInteger()
    /** Куски читалок в очереди и заготовка следующего куска. */
    private val queue = ReaderQueue()
    /** uid приложения, чей запрос сейчас в onSynthesizeText: onStop фреймворк зовёт для текущего запроса. */
    @Volatile private var currentUid = -1
    private var foreground = false
    // Аудиовыход телефона уходит в standby через ~3 с тишины, а после пробуждения HAL плавно
    // поднимает громкость — первое слово фразы выходит тихим. Если с прошлого звука прошло
    // больше LEAD_GAP_MS, начинаем с LEAD_IN_MS тишины, чтобы подъём пришёлся на неё (правило lead_in).
    // ponytail: пороги под AOSP standby 3 с; сделать настройкой, если на другом телефоне не совпадёт.
    private val clock = AudioClock()
    /** Когда запрос отдал первый звук (0 — ещё не отдал): в журнале «первый звук через», задержка до речи. */
    private var firstAudioAt = 0L
    // Выгрузка на отдельном потоке: release() и synthesize() делят монитор models, поэтому
    // release() просто дождётся текущего forward, а не заблокирует main на его время.
    private val unload = Runnable {
        // этот сервис уже закрыт, а новый читает - модель его
        Thread { if (synchronized(models) { births.get() == born && models.releaseIfIdle() }) { english.release(); EnglishProxy.releaseForeign(false); note("модели выгружены по простою") } }.start()
    }
    private val english: EnglishProxy by lazy { EnglishProxy.shared(this) }

    /** Пока идёт чтение, сервис — foreground. Без этого при погасшем экране процесс
     * уезжает в sched group Restricted (cpuset может не включать быстрые ядра), forward замедляется в разы
     * и паузы между предложениями растут. Снимается вместе с выгрузкой моделей по простою. */
    private fun screenOff() = !getSystemService(PowerManager::class.java).isInteractive

    private fun enterForeground() {
        if (foreground) return
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_MIN))
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(if (srHold()) R.string.fg_screen_reader else R.string.fg_reading))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .build()
        // Android 12+ запрещает старт foreground-сервиса из фона: если читалка сама не на виду, ловим
        // исключение и читаем как раньше.
        foreground = runCatching {
            ServiceCompat.startForeground(this, FG_ID, n,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            true
        }.onFailure { note("startForeground не дали: ${it.javaClass.simpleName}") }.getOrDefault(false)
        note(if (foreground) "foreground включён" else "foreground не включён")
    }

    private fun leaveForeground() {
        if (!foreground) return
        foreground = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
    }

    /** Экранный чтец включён и правило sr_keep_loaded: движок держим наготове — модель в памяти целиком
     * (SileroModels.resident), сервис на переднем плане, чтобы One UI и другие оболочки не выгружали процесс:
     * после выгрузки каждая фраза ждала бы запуска и загрузки модели. */
    private fun srHold() = prefs.rules().on("sr_keep_loaded") && ScreenReaders.anyActive(this)

    override fun onCreate() {
        super.onCreate()
        note("сервис запущен")
        phrases.dir = java.io.File(cacheDir, "phrases")
        // процесс перезапущен при работающем чтеце — сразу на передний план (из фона система может не дать)
        if (srHold()) handler.post { enterForeground() }
        born = births.incrementAndGet()
        // Режим бэкбона — до загрузки в прогреве, иначе бэкбон грузился бы дважды. Не на главном потоке: монитор модели бывает
        // занят загрузкой прошлого экземпляра сервиса
        Thread { runCatching { models.resident = srHold(); warmUp() }.onFailure { Log.e(SileroModels.TAG, "прогрев", it) } }.start()
        // английский для чтеца: подключаемся к движку сейчас, а не на первой фразе с латиницей
        Thread { runCatching { if (prefs.rules().on("en_proxy_sr")) EnglishProxy.chosen(this, prefs.enEngine)?.let {
            english.warm(it.pkg, prefs.enVoice) } } }.start()
        Thread { runCatching { EnglishProxy.reader(this, prefs)?.let { warmForeign(it.pkg) } } }.start()
        // 0.14.18 по ошибке ушёл с отладочной записью всего звука в files/tee/*.pcm — вычищаем
        Thread { runCatching { getExternalFilesDir(null)?.let { java.io.File(it, "tee").deleteRecursively() } } }.start()
    }

    /** Книги читает другой движок: модель голоса понадобится, только если он не ответит. Чтец же, пока он на голосе RuVoice, ждать ее не должен. */
    private fun voiceIdle() = (prefs.fgSr || !ScreenReaders.anyActive(this)) && EnglishProxy.reader(this, prefs) != null
    /** Модель голоса [pack], а если читает другой движок - только ударения. */
    private fun load(pack: Pack?) = if (voiceIdle()) models.ensureStress(pack) else models.ensureLoaded(pack)
    private fun warmForeign(pkg: String) {
        val lang = Layers.of(Speaker.lang(Voices.currentName(this) ?: return, Voices.packs(this))).locale
        EnglishProxy.foreign(this, lang, false).warm(pkg, prefs.fgVoice, prefs.fgWarm)
    }

    private fun warmUp() {
        // Первая фраза после запуска процесса ждёт данные с Normalizer (~0,75 с на A32), модель с акцентором (~1,6 с) и
        // словари замен (~0,7 с). Модель — здесь сразу (нативная загрузка, GC не мешает), словари — вторым потоком,
        // данные готовит поток самой фразы. Больше потоков на Java-разборе на A32 выходило медленнее: упирается в GC.
        val dicts = Thread { runCatching {
            val cur = Voices.currentName(this)
            val lang = cur?.let { Speaker.lang(it, Voices.packs(this)) } ?: "ru"
            // поправки пака не на русском — в userDict его языка (список «Системный <lang>»)
            prefs.userDict(lang)
            if (voiceIdle()) { prefs.ownReplacements(lang); prefs.systemReplacements(lang) } else prefs.replacements(lang)
        }.onFailure { Log.e(SileroModels.TAG, "прогрев", it) } }.apply { start() }
        // греем тройку голоса из настроек, а не штатную: иначе первый запрос перегружает 90 МБ; пак — по имени, без data
        val name = Voices.currentName(this) ?: return   // lite без пака: голосов нет
        load(Voices.packOf(this, name))
        dicts.join()
        // фраза уже пришла — она сама и прогреет, а прогревочный forward держал бы модель, пока она ждёт
        if (requests.get() == 0 && models.loaded) currentSpeaker()?.let { v -> synchronized(models) {
            val seq = v.sym.sequence("прив+ет.")
            models.synthesize(seq, v.id, prefs.sampleRate, FloatArray(seq.size) { 1f }, FloatArray(seq.size) { 1f }, LongArray(seq.size), LongArray(seq.size), emptyMap(), v.types)
        } }
        scheduleUnload()
    }

    /** Снятие foreground после простоя — отдельно от выгрузки моделей: та может быть выключена
     * в настройках, а уведомление «идёт чтение» висеть вечно не должно. */
    private val fgOff: Runnable = Runnable {
        // При погасшем экране снимать нельзя: поднять обратно система уже не даст, а после паузы
        // чтение продолжат в том же фоне. Ждём, пока на телефон посмотрят.
        // При работающем экранном чтеце не снимаем вовсе (srHold): выгруженный процесс — секунды тишины на каждой фразе.
        if (!gone && (screenOff() || srHold())) handler.postDelayed(fgOff, FG_IDLE_MS) else leaveForeground()
    }

    private fun scheduleUnload() {
        handler.removeCallbacks(unload)
        handler.removeCallbacks(fgOff)
        if (!gone) handler.postDelayed(fgOff, FG_IDLE_MS)
        // «Не выгружать, пока работает экранный чтец» важнее общей выгрузки по простою: первая фраза
        // TalkBack после паузы иначе ждёт загрузки модели
        if (srHold()) { models.resident = true; return }
        models.resident = false
        if (prefs.idleOn) handler.postDelayed(unload, prefs.idleMinutes.coerceAtLeast(1) * 60_000L)
    }

    /** Который по счету экземпляр сервиса в процессе. */
    private var born = 0
    /** Сервис закрыли: начатая фраза еще договаривает и ставит таймеры ([scheduleUnload]). */
    @Volatile private var gone = false
    /** Выгрузка в фоне: монитор модели занят всю ее загрузку, замок клиентов других движков - прогревом до ответа на главном потоке.
     * Сервис за это время могли поднять снова - тогда модель и клиенты уже его. */
    override fun onDestroy() { gone = true; handler.removeCallbacks(unload); handler.removeCallbacks(fgOff); leaveForeground(); current?.cancel(); SynthJob.shutdown(synthPool)
        Thread { if (synchronized(models) { births.get() == born && models.releaseIfIdle() } && births.get() == born) { english.release(); EnglishProxy.releaseForeign(false) } }.start(); super.onDestroy() }

    // Binder-loadLanguage у TextToSpeechService отдаёт клиенту именно этот ответ (onLoadLanguage
    // в очереди, его результат выбрасывается), поэтому «голосов нет» (lite без пака) — здесь.
    // Английский — если включён хоть один тумблер «Английский другим движком» и выбранный движок стоит:
    // читалка или TalkBack (LocaleSpan) может прямо попросить английский. Русский текст такого запроса
    // всё равно читает Silero (English.split), другому движку уходит только латиница.
    // Русский — при любом голосе (читает выбранный, см. Speaker.defaultFor), остальные языки (Layers) — когда стоит
    // пак этого языка.
    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        if (lang == "eng") return if (englishReady()) TextToSpeech.LANG_AVAILABLE else TextToSpeech.LANG_NOT_SUPPORTED
        val layer = Layers.ofIso3(lang) ?: return TextToSpeech.LANG_NOT_SUPPORTED
        if (layer === Layers.RU) return if (!Speaker.hasVoices(Voices.packs(this))) TextToSpeech.LANG_MISSING_DATA else TextToSpeech.LANG_COUNTRY_AVAILABLE
        return if (Voices.packs(this).any { it.lang == layer.code }) TextToSpeech.LANG_COUNTRY_AVAILABLE else TextToSpeech.LANG_NOT_SUPPORTED
    }

    private fun englishReady(): Boolean = prefs.rules().let { it.on("en_proxy_books") || it.on("en_proxy_sr") } &&
        EnglishProxy.chosen(this, prefs.enEngine) != null

    /** Язык текущего голоса: по нему система и читалки понимают, на каком языке движок говорит сейчас. */
    override fun onGetLanguage(): Array<String> =
        Layers.of(Speaker.lang(Voices.currentName(this) ?: Speaker.DEFAULT, Voices.packs(this))).locale.let { arrayOf(it.isO3Language, it.isO3Country, "") }
    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        val r = onIsLanguageAvailable(lang, country, variant)
        // TextToSpeechService.onCreate() зовёт этот метод синхронно на главном потоке — грузить
        // модели прямо тут нельзя, это надолго заблокирует главный поток. Прогрев (onCreate выше)
        // и так грузит их отдельным потоком, поэтому с главного потока просто отвечаем по языку.
        // Загружен любой голос — не трогаем: запрос сам загрузит свой (request.voiceName), а голос из настроек здесь
        // выгнал бы голос чтеца, и следующая фраза снова грузила бы модель — секунды тишины на каждой.
        if (r == TextToSpeech.LANG_COUNTRY_AVAILABLE && Looper.myLooper() != Looper.getMainLooper() && !models.loaded) {
            // голос этого языка (тот же, что onGetDefaultVoiceNameFor) и его пак, а не голос из настроек: при белорусском
            // голосе и системе не ru русский — xenia, а не cis_be. COUNTRY_AVAILABLE — язык из Layers и голоса есть
            val pack = Voices.packOf(this, voiceFor(Layers.ofIso3(lang)?.code ?: return r))
            runCatching { load(pack) }.onFailure {
                Log.e(SileroModels.TAG, "загрузка моделей", it); return TextToSpeech.LANG_NOT_SUPPORTED
            }
            scheduleUnload()
        }
        return r
    }

    /** Голос из настроек; голос удалённого пака — штатный по умолчанию; null — голосов нет (lite без пака). */
    private fun currentSpeaker(): Speaker? = Speaker.resolve(prefs.voice, models.data, Voices.packs(this)) ?: Speaker.default(models.data, Voices.packs(this))

    // Голоса — каждый со своей локалью по языку пака: по ней TalkBack и читалки находят белорусский голос
    // и могут сами попросить белорусский язык (LocaleSpan). Имена те же, что раньше: язык в имени голоса уже есть.
    override fun onGetVoices(): List<Voice> {
        val ps = Voices.packs(this)
        return Voices.voiceNames(this).map {
            Voice(Speaker.ttsName(it, ps), Layers.of(Speaker.lang(it, ps)).locale, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        } + (if (englishReady()) listOf(Voice(EN_VOICE, Locale.US, Voice.QUALITY_NORMAL, Voice.LATENCY_HIGH, false, emptySet())) else emptyList())
    }
    override fun onIsValidVoiceName(name: String?): Int =
        if (name == EN_VOICE) (if (englishReady()) TextToSpeech.SUCCESS else TextToSpeech.ERROR)
        else if (Voices.known(this, Speaker.fromTtsName(name, Voices.voiceNames(this), Voices.packs(this)))) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    override fun onLoadVoice(name: String?): Int = onIsValidVoiceName(name)
    /** Голос по умолчанию для языка: английский — прослойка, остальные — Speaker.defaultFor. Ответ система кладёт
     * в каждый запрос клиента, поэтому для языка выбранного голоса и языка системы это сам выбранный голос. */
    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String {
        if (lang == "eng" && englishReady()) return EN_VOICE
        val ps = Voices.packs(this)
        val code = Layers.ofIso3(lang)?.code ?: return Speaker.ttsName(Voices.currentName(this) ?: Speaker.DEFAULT, ps)
        return Speaker.ttsName(voiceFor(code), ps)
    }

    /** Голос для языка [code] (ru, be) — Speaker.defaultFor от выбранного голоса и языка системы. */
    private fun voiceFor(code: String): String =
        Speaker.defaultFor(code, Voices.currentName(this) ?: Speaker.DEFAULT, systemLang(), Voices.voiceNames(this), Voices.packs(this))

    /** Язык системы, а не Locale.getDefault(): у приложения свой язык интерфейса, а на API 33+ и Resources.getSystem()
     * может отдать его — там спрашиваем LocaleManager. null — список пуст, правило «язык системы» не действует. */
    private fun systemLang(): String? =
        if (Build.VERSION.SDK_INT >= 33) Api33.systemLang(this)
        else ConfigurationCompat.getLocales(Resources.getSystem().configuration)[0]?.language

    /** LocaleManager (API 33) — в отдельном классе: ссылка на него в самом сервисе мешала проверке байткода на API 26–32. */
    @RequiresApi(33)
    private object Api33 {
        fun systemLang(c: Context): String? = c.getSystemService(LocaleManager::class.java)?.systemLocales?.get(0)?.language
    }

    override fun onStop() { current?.cancel(); synchronized(queue.queued) { queue.forgetApp(currentUid) } }

    // Очередь фреймворка отдаёт следующий кусок только после возврата текущего запроса — за ~0,5 с до конца его звука.
    // Читалка (AlReaderX и др.) ставит следующий кусок через QUEUE_ADD раньше, и через binder мы видим его сразу:
    // запоминаем, чтобы запрос, досчитавший свои сегменты, заранее посчитал начало следующего (правило prefetch).
    // speak — первый метод скрытого ITextToSpeechService; не разобрали — работаем как без заготовки.
    override fun onBind(intent: Intent?): IBinder? {
        val inner = super.onBind(intent) ?: return null
        return object : Binder() {
            // свой процесс (проба голоса) берёт настоящий stub; у пустого Binder дескриптор null,
            // и queryLocalInterface на Android 6 падает в mDescriptor.equals
            override fun queryLocalInterface(descriptor: String): IInterface? = inner.queryLocalInterface(descriptor)
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                val text = if (code == FIRST_CALL_TRANSACTION) speakText(data) else null
                val mode = if (text != null) data.readInt() else 0
                data.setDataPosition(0)
                if (text == null) return inner.transact(code, data, reply, flags)
                // до transact: на простаивающем движке onSynthesizeText этого куска начинается раньше, чем speak вернулся
                val item = queue.enqueue(getCallingUid(), text, mode == TextToSpeech.QUEUE_FLUSH)
                var ok = false
                try { return inner.transact(code, data, reply, flags).also { ok = it && speakAccepted(reply) } } finally { queue.settled(item, ok) }
            }
        }
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val job = SynthJob(this, queue, synthPool, clock)
        current?.cancel(); current = job
        requests.incrementAndGet()
        currentUid = request.callerUid
        if (queue.prefetcher?.first == request.callerUid) queue.prefetcher = null
        val rawText = request.charSequenceText?.toString().orEmpty()
        queue.take(request.callerUid, rawText)
        handler.removeCallbacks(unload)
        handler.removeCallbacks(fgOff)
        // Поднимаем сразу: при погасшем экране система запрещает старт foreground-сервиса из фона
        // (Background started FGS: Disallowed), а нужен он именно тогда — там процесс уводят
        // в Restricted и синтез перестаёт успевать за воспроизведением.
        handler.post { enterForeground() }
        keepCpu(this, CPU_REQUEST_MS)
        val t0 = System.currentTimeMillis()
        firstAudioAt = 0L
        try {
            // голос и вызывающий — один раз на запрос, их же получит SynthJob.run: обход каталога паков на каждый жест чтеца
            val asked = Voices.asked(this, request.voiceName)
            val caller = ScreenReaders.caller(this, request.callerUid)
            if (request.callerUid != android.os.Process.myUid() && (caller == null || !ScreenReaders.isScreenReader(prefs, caller))) {
                otherSpokeAt = Long.MAX_VALUE
                if (onOtherReads != null) handler.post { onOtherReads?.invoke() }
            }
            // читалка сменила голос на привязанный к профилю — профиль включается до чтения настроек в SynthJob.run.
            // «Прослушать» в самом приложении не в счёт: голос там меняют на вкладке «Голос» (VoiceFragment).
            // Пакеты обычных читалок с Android 11 нам не видны (caller null) — тогда читалка по uid, иначе все они
            // делили бы один «прошлый голос» и две читалки с разными голосами дёргали бы профиль на каждой фразе
            // Голос другого языка (TalkBack на LocaleSpan be) профиль не переключает — Speaker.followsProfile
            if (asked != null && request.callerUid != android.os.Process.myUid() && Speaker.followsProfile(asked, Voices.currentName(this), Voices.packs(this))) {
                val who = caller?.pkg ?: "uid ${request.callerUid}"
                Profiles(this).followVoice(who, asked)?.let { note("профиль «${it.name}»: $who выбрала голос $asked") }
            }
            val s = job.run(SynthRequest(request.charSequenceText, request.voiceName, request.language, request.speechRate, request.pitch,
                request.callerUid, request.params), CallbackSink(callback, job), t0, asked to caller) ?: return
            val ms = System.currentTimeMillis() - t0
            note("запрос ${s.chars} симв., ${s.segments} сегм., $ms мс" +
                (if (firstAudioAt > 0) ", первый звук через ${firstAudioAt - t0} мс" else "") + ", звук ${s.audioMs} мс, синтез ${s.synthMs} мс" +
                (if (s.audioMs > 0) ", RTF %.2f".format(s.synthMs.toDouble() / s.audioMs) else "") +
                // синтез не успевает — чем занят телефон (Perf); с «Подробным журналом» — всегда
                (s.perf?.let { Perf.describe(this, it) } ?: "") +
                (if (s.fromPrefetch >= 0) ", из заготовки ${s.fromPrefetch} сегм." else "") +
                (if (!foreground) ", без foreground" else "") +
                (s.other?.let { ", читал $it" } ?: "") +
                (if (s.enCount > 0) ", по-английски ${s.enCount} через ${s.enPkg}" else "") +
                (s.callerPkg?.let { ", от $it" + if (s.screenReader) " (экранный чтец)" else "" } ?: ""))
        } catch (e: Throwable) {   // и нехватка памяти (огромный словарь): без фразы, но процесс жив
            Log.e(SileroModels.TAG, "onSynthesizeText", e)
            fail(callback, TextToSpeech.ERROR_SYNTHESIS)
        } finally {
            if (otherSpokeAt == Long.MAX_VALUE) otherSpokeAt = SystemClock.elapsedRealtime()
            scheduleUnload()
            keepCpu(this, CPU_TAIL_MS) // до следующего куска читалки; не пришёл — замок снимется сам
        }
    }

    /** Звук запроса читалке через SynthesisCallback фреймворка. */
    internal inner class CallbackSink(private val callback: SynthesisCallback, private val job: SynthJob) : Sink {
        override fun start(sampleRate: Int) = callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1) == TextToSpeech.SUCCESS

        /** false — клиент ушёл (framework вернул не SUCCESS), дальше синтезировать незачем. */
        override fun audio(pcm: ShortArray): Boolean {
            // до первой порции: audioAvailable блокирует, пока в плеере больше 500 мс, и после цикла был бы почти конец фразы
            if (firstAudioAt == 0L) firstAudioAt = System.currentTimeMillis()
            val bytes = Pcm.toBytes(pcm)
            val max = callback.maxBufferSize
            var off = 0
            while (off < bytes.size && !job.gone()) {
                val n = minOf(max, bytes.size - off)
                if (callback.audioAvailable(bytes, off, n) != TextToSpeech.SUCCESS) { job.cancel(); return false }
                off += n
            }
            clock.lastAudioAt = System.currentTimeMillis()
            return true
        }

        override fun silence(samples: Int) = audio(ShortArray(samples))

        override fun range(sample: Long, start: Int, end: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) callback.rangeStart(sample.toInt(), start, end)
        }

        override fun done() { callback.done() }
        override fun error(code: Int) = fail(callback, code)
        /** Тишина lead_in не первый звук: «первый звук через» в журнале — от речи. */
        override fun leadInDone() { firstAudioAt = 0L }
    }

    companion object {
        private val births = AtomicInteger()
        /** Ошибка читалке. До первого звука error только запоминает код, и без done читалка ждала бы ответа; а начатому запросу
         * done до конца обработки сказал бы, что фраза дочитана. */
        private fun fail(callback: SynthesisCallback, code: Int) { callback.error(code); if (!callback.hasStarted()) callback.done() }
        /** Когда договорила чужая программа, не экранный чтец (elapsedRealtime): MAX_VALUE - говорит сейчас, 0 - не говорила. */
        @Volatile internal var otherSpokeAt = 0L
        /** Читалка говорит через нас или говорила [ms] назад, хоть нашим голосом, хоть чужим движком. */
        internal fun otherSpoke(ms: Long) = otherSpokeAt != 0L && SystemClock.elapsedRealtime() - otherSpokeAt < ms
        /** Чужая программа, не экранный чтец, начала говорить; зовется на главном потоке. Ставит плеер, пока жив: его класс
         * с media3 поток синтеза не грузит. */
        @Volatile internal var onOtherReads: (() -> Unit)? = null

        /** Одно и то же в журнал — не чаще раза в минуту: TalkBack шлёт запрос на каждый жест. */
        private var lastOnce = ""; private var lastOnceAt = 0L
        internal fun noteOnce(line: String) {
            val now = System.currentTimeMillis()
            if (line == lastOnce && now - lastOnceAt < 60_000L) return
            lastOnce = line; lastOnceAt = now; note(line)
        }

        /** Текст из speak скрытого ITextToSpeechService, со спанами; null — не разобрали. */
        internal fun speakText(data: Parcel): CharSequence? = runCatching {
            data.enforceInterface("android.speech.tts.ITextToSpeechService")
            data.readStrongBinder()
            if (data.readInt() != 0) TextUtils.CHAR_SEQUENCE_CREATOR.createFromParcel(data) else null
        }.getOrNull()

        /** Ответ speak: без исключения и SUCCESS. Не разобрали — считаем принятым: лишний кусок снимет следующий запрос. */
        private fun speakAccepted(reply: Parcel?): Boolean {
            val pos = reply?.dataPosition() ?: return true
            return runCatching { reply.setDataPosition(0); ReaderQueue.accepted(reply.readInt()) { reply.readInt() } }.getOrDefault(true)
                .also { reply.setDataPosition(pos) }
        }

        const val LEAD_GAP_MS = 2500L
        const val LEAD_IN_MS = 300
        /** Потолок темпа для экранного чтеца: TalkBack шлёт до ×6. Книгам — ×3, как раньше. */
        const val SR_MAX_RATE = 6f
        /** Голос «английский» для читалок, которые выбирают голос по языку: русский текст такого запроса
         * всё равно читает Silero, латиницу — движок для английского. */
        const val EN_VOICE = "english-en"
        /** Текст для журнала: не длиннее JOURNAL_TEXT, знаки вне букв, цифр и обычной пунктуации — кодом («\\u00AD»),
         * иначе мягкий перенос или комбинируемое ударение в отчёте не разглядеть. */
        fun visible(t: String): String {
            val s = if (t.length > JOURNAL_TEXT) t.take(JOURNAL_TEXT) + "…" else t
            return buildString { for (c in s) if (c.isLetterOrDigit() || c == ' ' || c in ".,!?;:()«»\"'-–—…+*{}") append(c) else append("\\u%04X".format(c.code)) }
        }
        private const val JOURNAL_TEXT = 300
        /** Громкость речи Silero (Pcm.voicedRms, скользящее среднее) — к ней подтягиваем английский. */
        @Volatile var sileroLevel = 0f
        /** То же для книги плеера: плеер не сдвигает уровень сервиса. */
        @Volatile var playerLevel = 0f
        /** Кэш коротких фраз — на процесс, переживает пересоздание сервиса. */
        val phrases = PhraseCache()
        /** Процессор не засыпает, пока читаем. При погасшем экране его держит только замок системного микшера (AudioMix), а тот
         * живёт, пока идёт звук: кончился звук раньше, чем посчитан следующий кусок (пауза между фразами, загрузка модели,
         * медленный телефон), — телефон засыпал посреди счёта (A32 на батарее: первый звук через 26,6 с, из них 13,2 с сон; 17.12.2026).
         * Один на процесс, без счётчика: каждый вызов заново отмеряет срок, забытым остаться не может. */
        private var cpuLock: PowerManager.WakeLock? = null
        private fun keepCpu(c: Context, ms: Long) = synchronized(cpuGuard) {
            val l = cpuLock ?: c.applicationContext.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:synth").apply { setReferenceCounted(false) }.also { cpuLock = it }
            l.acquire(ms)
        }
        private val cpuGuard = Any()
        /** Предел на один запрос: 4000 символов (getMaxSpeechInputLength) на темпе ×0,5 — около десяти минут. */
        private const val CPU_REQUEST_MS = 15 * 60_000L
        private const val CPU_TAIL_MS = 5_000L
        private const val CHANNEL = "synth"
        /** Простой, после которого снимаем foreground: больше паузы между главами, меньше времени
         * висения уведомления после того, как читалку закрыли. */
        private const val FG_IDLE_MS = 60_000L
        private const val FG_ID = 1
        /** Последние запросы — в «Решение проблем» кнопкой «Скопировать отчёт». Сервис и настройки
         * в одном процессе, файл не нужен. */
        private val journal = ArrayDeque<String>()
        private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)
        /** Сколько строк записано за жизнь процесса: журнал держит 200, по его размеру новое не отличить от старого. */
        private var journalSeq = 0L
        fun note(line: String) = synchronized(journal) {
            Log.i(SileroModels.TAG, line)
            journal.addLast("${stamp.format(System.currentTimeMillis())} $line")
            journalSeq++
            while (journal.size > 200) journal.removeFirst()
        }
        fun journal(): List<String> = synchronized(journal) { journal.toList() }
        fun journalSeq(): Long = synchronized(journal) { journalSeq }
        /** Строки, записанные после [journalSeq] == [seq] (не больше тех 200, что журнал держит). */
        fun journalSince(seq: Long): List<String> = synchronized(journal) { journal.toList().takeLast(minOf(journal.size.toLong(), journalSeq - seq).toInt()) }
    }
}
