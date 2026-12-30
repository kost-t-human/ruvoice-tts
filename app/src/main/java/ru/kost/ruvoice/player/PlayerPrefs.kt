package ru.kost.ruvoice.player

import android.content.Context
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibFilter
import ru.kost.ruvoice.library.LibOrder
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.Tone
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.audio.BookSound
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.text.Signs

/** Настройки плеера, prefs "player". Умолчания - в [BooksFile.PLAYER_DEFAULTS]. Голос "" = голос из prefs "ruvoice". */
class PlayerPrefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    private val engine by lazy { Prefs(ctx) }

    private fun bool(k: String) = p.getBoolean(k, BooksFile.PLAYER_DEFAULTS.getValue(k) as Boolean)
    private fun int(k: String) = p.getInt(k, BooksFile.PLAYER_DEFAULTS.getValue(k) as Int)
    private fun float(k: String) = p.getFloat(k, BooksFile.PLAYER_DEFAULTS.getValue(k) as Float)
    private fun string(k: String): String = (BooksFile.PLAYER_DEFAULTS.getValue(k) as String).let { p.getString(k, it) ?: it }

    var voice: String
        get() = string("voice")
        set(v) { p.edit().putString("voice", v).apply() }
    var tempo: Float
        get() = float("tempo")
        set(v) { p.edit().putFloat("tempo", v.coerceIn(0.5f, PlayerRules.MAX_TEMPO)).apply() }
    /** Темпы на кнопках листа и настроек, по возрастанию. */
    var tempos: List<Float>
        get() = PlayerRules.tempos(string("tempos")) ?: PlayerRules.TEMPOS
        set(v) { p.edit().putString("tempos", v.joinToString(";")).apply() }
    /** На сколько меняют темп кнопки по бокам ползунка на листе. */
    var tempoStep: Float
        get() = float("tempoStep")
        set(v) { p.edit().putFloat("tempoStep", v).apply() }
    /** Темп один на все книги, свой у книги не действует. */
    var tempoShared: Boolean
        get() = bool("tempoShared")
        set(v) { p.edit().putBoolean("tempoShared", v).apply() }
    /** Темп всех книг; null - у каждой свой. */
    val sharedTempo: Float? get() = if (tempoShared) tempo else null
    /** Темп, с которым книга звучит: [tempo] вместе с темпом из настроек RuVoice. */
    val pace: Float get() = PlayerRules.pace(tempo, engine.rate)
    /** Паузы и высота голоса книг - из настроек RuVoice; выключено - свои ниже. Выключили впервые - начинают с тех, что звучат. */
    var engineTone: Boolean
        get() = bool("engineTone")
        set(v) {
            if (!v) engine.tone.let {
                if (!p.contains("pauseSentence")) pauseSentence = it.sentenceMs
                if (!p.contains("pauseParagraph")) pauseParagraph = it.paragraphMs
                if (!p.contains("pauseComma")) pauseComma = it.commaMs
                if (!p.contains("pauseDash")) pauseDash = it.dashMs
                if (!p.contains("pitch")) pitch = it.pitch
            }
            p.edit().putBoolean("engineTone", v).apply()
        }
    var pauseSentence: Int
        get() = int("pauseSentence")
        set(v) { p.edit().putInt("pauseSentence", v.coerceIn(0, LONG_PAUSE)).apply() }
    var pauseParagraph: Int
        get() = int("pauseParagraph")
        set(v) { p.edit().putInt("pauseParagraph", v.coerceIn(0, LONG_PAUSE)).apply() }
    var pauseComma: Int
        get() = int("pauseComma")
        set(v) { p.edit().putInt("pauseComma", v.coerceIn(0, MAX_PAUSE)).apply() }
    var pauseDash: Int
        get() = int("pauseDash")
        set(v) { p.edit().putInt("pauseDash", v.coerceIn(0, MAX_PAUSE)).apply() }
    /** Паузы у заголовков, сцен и глав: 0 как между абзацами, 1 обычные, 2 вдвое длиннее ([PlayerRules.pauseFactor]). */
    var breakPauses: Int
        get() = int("breakPauses")
        set(v) { p.edit().putInt("breakPauses", v).apply() }
    /** Файл своего звука перед новой главой ([ru.kost.ruvoice.audio.ChapterSound]), его ALL - все по очереди, "" - нет. */
    var chapterSound: String
        get() = string("chapterSound")
        set(v) { p.edit().putString("chapterSound", v).apply() }
    /** Тишина перед первым звуком после паузы, мс; -1 - сама ([PlayerRules.leadIn]). */
    var leadIn: Int
        get() = int("leadIn")
        set(v) { p.edit().putInt("leadIn", v).apply() }
    var pitch: Float
        get() = float("pitch")
        set(v) { p.edit().putFloat("pitch", v.coerceIn(0.5f, 2f)).apply() }
    /** С какими паузами и высотой звучит книга. */
    val tone: Tone get() = if (engineTone) engine.tone else Tone(pauseSentence, pauseParagraph, pauseComma, pauseDash, pitch)
    /** Громкость книг поверх громкости RuVoice, 1-3. */
    var loudness: Float
        get() = float("loudness")
        set(v) { p.edit().putFloat("loudness", v.coerceIn(LOUD_MIN, Pcm.MAX_GAIN)).apply() }
    /** "Разборчивее в шуме": меньше гула, больше согласных ([BookSound.clear]). */
    var clearVoice: Boolean
        get() = bool("clearVoice")
        set(v) { p.edit().putBoolean("clearVoice", v).apply() }
    /** Отзвук комнаты, процентов от громкости голоса, 0 - нет ([BookSound.room]). */
    var room: Int
        get() = int("room")
        set(v) { p.edit().putInt("room", v).apply() }
    /** На сколько дБ тише верх голоса, 0 - как есть ([BookSound.soft]). */
    var softVoice: Int
        get() = int("softVoice")
        set(v) { p.edit().putInt("softVoice", v).apply() }
    /** Чужая музыка играет дальше вместе с книгой: фокуса плеер не просит. */
    var withMusic: Boolean
        get() = bool("withMusic")
        set(v) { p.edit().putBoolean("withMusic", v).apply() }
    /** На подсказках навигатора: true - пауза, false - книга тише. */
    var navigatorPause: Boolean
        get() = bool("navigatorPause")
        set(v) { p.edit().putBoolean("navigatorPause", v).apply() }
    /** Сколько процентов громкости остается у книги на подсказках навигатора. */
    var duckPercent: Int
        get() = int("duckPercent")
        set(v) { p.edit().putInt("duckPercent", v).apply() }
    /** После звонка и другого звука, на котором книга замолчала, она читает дальше сама; выключено - ждет человека. */
    var callResume: Boolean
        get() = bool("callResume")
        set(v) { p.edit().putBoolean("callResume", v).apply() }
    /** На сколько предложений раньше продолжать после паузы ([PlayerRules.rewind]). */
    var pauseBack: Int
        get() = int("pauseBack")
        set(v) { p.edit().putInt("pauseBack", v).apply() }
    /** "Назад" с экрана книги или списка на паузе закрывает плеер, и карточки в шторке не остается. */
    var backCloses: Boolean
        get() = bool("backCloses")
        set(v) { p.edit().putBoolean("backCloses", v).apply() }
    /** Заиграла другая программа - плеер закрывается, и карточки в шторке не остается: рядом с карточкой того плеера с паузы
     * легко снять не ту (жалоба с 4pda, 24.12.2026). С чужой музыкой вместе ([withMusic]) не действует. */
    var otherCloses: Boolean
        get() = bool("otherCloses")
        set(v) { p.edit().putBoolean("otherCloses", v).apply() }
    /** Сколько минут на паузе сервис остается на переднем плане, а цикл чтения - готовым продолжить ([PlayerService], [SpeechLoop]). */
    var holdMinutes: Int
        get() = int("holdMinutes")
        set(v) { p.edit().putInt("holdMinutes", v).apply() }
    /** Сколько секунд после прыжка на экране книги стоит кнопка возврата; -1 - пока ее не уберут. */
    var backSeconds: Int
        get() = int("backSeconds")
        set(v) { p.edit().putInt("backSeconds", v).apply() }
    /** Сколько минут после прыжка "Назад" возвращает на прежнее место, а не закрывает книгу; 0 - никогда, -1 - без срока. */
    var returnMin: Int
        get() = int("returnMin")
        set(v) { p.edit().putInt("returnMin", v).apply() }
    /** Кнопка возврата поверх текста: 0 всегда, 1 только пока книга читает, 2 никогда (ReaderRules.pops). */
    var backOver: Int
        get() = int("backOver")
        set(v) { p.edit().putInt("backOver", v).apply() }
    /** Сколько секунд после листания во время чтения видна кнопка "К чтению"; -1 - пока не вернутся. */
    var readingSeconds: Int
        get() = int("readingSeconds")
        set(v) { p.edit().putInt("readingSeconds", v).apply() }
    /** Что делает каждая кнопка наушников. */
    var headset: Map<HeadsetKey, HeadsetAct>
        get() = HeadsetKey.acts(string("headset"), whereAloud)
        set(v) { p.edit().putString("headset", HeadsetKey.save(v)).apply() }
    /** "Где я" голосом книги: пункт в меню книги и действие кнопки наушников ([HeadsetAct.WHERE]). */
    var whereAloud: Boolean
        get() = bool("whereAloud")
        set(v) { p.edit().putBoolean("whereAloud", v).apply() }
    /** Закладку с наушников подтверждает и звук. */
    var headsetMarkSound: Boolean
        get() = bool("headsetMarkSound")
        set(v) { p.edit().putBoolean("headsetMarkSound", v).apply() }
    /** Закладка без места (наушники, шторка, часы) - на столько предложений раньше звучащего. */
    var markBack: Int
        get() = int("markBack")
        set(v) { p.edit().putInt("markBack", v).apply() }
    /** Закладку подтверждает вибрация; двойная, когда закладка не записалась, есть всегда. */
    var markVibrate: Boolean
        get() = bool("markVibrate")
        set(v) { p.edit().putBoolean("markVibrate", v).apply() }
    /** Кнопки по бокам от "Читать" на экране книги: касание и удержание ([HeadsetAct.SIDES]). */
    var sideShort: HeadsetAct
        get() = HeadsetAct.of(string("sideShort"), HeadsetAct.SIDES, HeadsetAct.FORWARD)
        set(v) { p.edit().putString("sideShort", v.name).apply() }
    var sideLong: HeadsetAct
        get() = HeadsetAct.of(string("sideLong"), HeadsetAct.SIDES, HeadsetAct.LONG_FORWARD)
        set(v) { p.edit().putString("sideLong", v.name).apply() }
    /** Кнопка таймера внизу, под "Читать", а не в шапке. */
    var panelTimer: Boolean
        get() = bool("panelTimer")
        set(v) { p.edit().putBoolean("panelTimer", v).apply() }
    /** Что открывает касание уведомления: 0 книгу, 1 библиотеку, 2 настройки движка. */
    var noteOpens: Int
        get() = int("noteOpens")
        set(v) { p.edit().putInt("noteOpens", v).apply() }
    /** Две кнопки шторки, часов и экрана блокировки, рядом с паузой и шагами ([HeadsetAct.SHADE]). */
    var shadeFirst: HeadsetAct
        get() = HeadsetAct.of(string("shadeFirst"), HeadsetAct.SHADE, HeadsetAct.MARK)
        set(v) { p.edit().putString("shadeFirst", v.name).apply() }
    var shadeSecond: HeadsetAct
        get() = HeadsetAct.of(string("shadeSecond"), HeadsetAct.SHADE, HeadsetAct.TIMER)
        set(v) { p.edit().putString("shadeSecond", v.name).apply() }
    /** Что во второй строке шторки. */
    var shadeLine: Set<ShadePart>
        get() = ShadePart.of(string("shadeLine"))
        set(v) { p.edit().putString("shadeLine", ShadePart.save(v)).apply() }
    /** Как звучит готовый звук книги. */
    val sound: BookSound get() = BookSound(PlayerRules.gain(loudness, engine.volume), clearVoice, softVoice, room)
    var skipShort: Int
        get() = int("skipShort")
        set(v) { p.edit().putInt("skipShort", v).apply() }
    var skipLong: Int
        get() = int("skipLong")
        set(v) { p.edit().putInt("skipLong", v).apply() }
    var footnotes: Boolean
        get() = bool("footnotes")
        set(v) { p.edit().putBoolean("footnotes", v).apply() }
    /** Слова вокруг прочитанной сноски: 0 в начале и в конце, 1 только в начале, 2 без слов. */
    var noteWords: Int
        get() = int("noteWords")
        set(v) { p.edit().putInt("noteWords", v).apply() }
    /** Голос сносок; пустой - голос книги. Другой только из того же пака: вторую модель на каждую сноску не загрузить. */
    var noteVoice: String
        get() = string("noteVoice")
        set(v) { p.edit().putString("noteVoice", v).apply() }
    /** Во сколько раз сноски быстрее и выше книги. */
    var noteTempo: Float
        get() = float("noteTempo")
        set(v) { p.edit().putFloat("noteTempo", v).apply() }
    var notePitch: Float
        get() = float("notePitch")
        set(v) { p.edit().putFloat("notePitch", v).apply() }
    /** Голос, темп и высота сносок; null - во всем как книга. */
    val noteSound: List<Any>? get() = listOf(noteVoice, noteTempo, notePitch).takeIf { it != listOf("", 1f, 1f) }
    /** От чего зависит еще не посчитанный звук, кроме голоса и темпа: сменилось - считать заново. */
    val heard: Any get() = tone to noteSound
    /** Картинка вслух: 0 слово и подпись, 1 только слово, 2 молчит, 3 слово, номер и подпись. */
    var imageWords: Int
        get() = int("imageWords")
        set(v) { p.edit().putInt("imageWords", v).apply() }
    /** На картинке ни слова, ни остановки. */
    val imagesSilent: Boolean get() = imageWords == 2 && imageStop == 0
    /** Что в скобках не читать ни в одной книге: 0 читать все, 1 круглые, 2 квадратные, 3 и те и другие. */
    var skipBrackets: Int
        get() = int("skipBrackets")
        set(v) { p.edit().putInt("skipBrackets", v).apply() }
    /** То же правилами, к своим у книги. */
    val brackets: List<SkipRule> get() = skipBrackets.let { b -> listOf(false, true).filterIndexed { i, _ -> b shr i and 1 == 1 }.map(SkipRule::Brackets) }
    /** "10:10", математика и ходы партий во всех книгах, номера вариантов - в [Signs]; 0 - решают правила движка. */
    var signPairs: Int
        get() = int("signPairs")
        set(v) { p.edit().putInt("signPairs", v).apply() }
    var signMath: Int
        get() = int("signMath")
        set(v) { p.edit().putInt("signMath", v).apply() }
    var signChess: Int
        get() = int("signChess")
        set(v) { p.edit().putInt("signChess", v).apply() }
    val signs: Signs get() = Signs(signPairs, signMath, signChess)
    var highlightWord: Boolean
        get() = bool("highlightWord")
        set(v) { p.edit().putBoolean("highlightWord", v).apply() }
    /** 0 выкл, -1 до конца главы. */
    var timerMinutes: Int
        get() = int("timerMinutes")
        set(v) { p.edit().putInt("timerMinutes", v).apply() }
    /** Сроки, из которых выбирают [timerMinutes], по возрастанию. Срок, которого в новом списке нет, меняется на ближайший. */
    var timerTerms: List<Int>
        get() = PlayerRules.timerTerms(string("timerTerms")) ?: PlayerRules.TIMER_TERMS
        set(v) { p.edit().putString("timerTerms", v.joinToString(",")).apply(); timerMinutes = PlayerRules.nearestTerm(timerMinutes, v) }
    var timerEveryStart: Boolean
        get() = bool("timerEveryStart")
        set(v) { p.edit().putBoolean("timerEveryStart", v).apply() }
    /** То же, но только если чтение включили с [timerNightFrom] до [timerNightTo] часов ([PlayerRules.nightHour]). */
    var timerNight: Boolean
        get() = bool("timerNight")
        set(v) { p.edit().putBoolean("timerNight", v).apply() }
    var timerNightFrom: Int
        get() = int("timerNightFrom")
        set(v) { p.edit().putInt("timerNightFrom", v).apply() }
    var timerNightTo: Int
        get() = int("timerNightTo")
        set(v) { p.edit().putInt("timerNightTo", v).apply() }
    /** Остаток таймера на экране с секундами; выключено - минуты. */
    var timerSeconds: Boolean
        get() = bool("timerSeconds")
        set(v) { p.edit().putBoolean("timerSeconds", v).apply() }
    /** 0 нет, 1 голос, 2 затихание. */
    var timerWarning: Int
        get() = int("timerWarning")
        set(v) { p.edit().putInt("timerWarning", v).apply() }
    /** За сколько секунд до остановки: из [PlayerRules.WARN_SECS]. Короткому таймеру - меньше ([SleepTimer.warnMs]). */
    var timerWarnSec: Int
        get() = int("timerWarnSec")
        set(v) { p.edit().putInt("timerWarnSec", v).apply() }
    /** Сколько минут добавляет к таймеру "+": из [PlayerRules.MORE_MINS]. */
    var timerMoreMin: Int
        get() = int("timerMoreMin")
        set(v) { p.edit().putInt("timerMoreMin", v).apply() }
    /** Касание страницы заводит таймер заново: 0 всегда, 1 только перед остановкой, 2 нет ([PlayerRules.touchExtends]). */
    var timerTouch: Int
        get() = int("timerTouch")
        set(v) { p.edit().putInt("timerTouch", v).apply() }
    /** И клавиша громкости. */
    var timerVolume: Boolean
        get() = bool("timerVolume")
        set(v) { p.edit().putBoolean("timerVolume", v).apply() }
    /** Сколько секунд после остановки таймером ждать встряхивания: из [PlayerRules.SHAKE_SECS]. */
    var shakeSec: Int
        get() = int("shakeSec")
        set(v) { p.edit().putInt("shakeSec", v).apply() }
    /** "Играть" после остановки таймером заводит его снова на тот же срок, сколько бы ни прошло. */
    var timerAgain: Boolean
        get() = bool("timerAgain")
        set(v) { p.edit().putBoolean("timerAgain", v).apply() }
    /** Пауза на наушниках, пока книга затихает, заводит таймер заново ([PlayerRules.pressExtends]). */
    var pressExtends: Boolean
        get() = bool("pressExtends")
        set(v) { p.edit().putBoolean("pressExtends", v).apply() }
    /** Таймер в минутах дочитывает главу, если от нее осталось не больше стольких минут ([PlayerRules.finishChapter]); 0 - нет. */
    var timerChapterMin: Int
        get() = int("timerChapterMin")
        set(v) { p.edit().putInt("timerChapterMin", v).apply() }
    /** false = стоп. */
    var timerPause: Boolean
        get() = bool("timerPause")
        set(v) { p.edit().putBoolean("timerPause", v).apply() }
    var motion: Boolean
        get() = bool("motion")
        set(v) { p.edit().putBoolean("motion", v).apply() }
    var motionThreshold: Float
        get() = float("motionThreshold")
        set(v) { p.edit().putFloat("motionThreshold", v).apply() }
    /** Слабое движение: человек ворочается. Таймер не продлевает, но место запоминается; 0 - не замечать. Действует не больше
     * [motionThreshold]. */
    var stirThreshold: Float
        get() = float("stirThreshold")
        set(v) { p.edit().putFloat("stirThreshold", v).apply() }
    /** 0 = одно событие выше порога (как AlReaderX), 1 = окно 500 мс (как Voice, датчик после предупреждения). */
    var motionMode: Int
        get() = int("motionMode")
        set(v) { p.edit().putInt("motionMode", v).apply() }
    var motionVibrate: Boolean
        get() = bool("motionVibrate")
        set(v) { p.edit().putBoolean("motionVibrate", v).apply() }
    /** Телефон положили экраном вниз - пауза ([FaceDown]). */
    var faceDownPause: Boolean
        get() = bool("faceDownPause")
        set(v) { p.edit().putBoolean("faceDownPause", v).apply() }
    var resumeFromAsleep: Boolean
        get() = bool("resumeFromAsleep")
        set(v) { p.edit().putBoolean("resumeFromAsleep", v).apply() }
    /** Картинка в шторке и на экране блокировки: иллюстрация, которую прошло чтение; выключено - всегда обложка. */
    var illustrationArtwork: Boolean
        get() = bool("illustrationArtwork")
        set(v) { p.edit().putBoolean("illustrationArtwork", v).apply() }
    /** Отдельное уведомление с читаемым текстом: прочитать глазами, что не расслышал. */
    var sayNote: Boolean
        get() = bool("sayNote")
        set(v) { p.edit().putBoolean("sayNote", v).apply() }
    /** Полоса в шторке - нынешняя глава; выключено - вся книга. */
    var barChapter: Boolean
        get() = bool("barChapter")
        set(v) { p.edit().putBoolean("barChapter", v).apply() }
    /** Сколько секунд стоять на прочитанной картинке, 0 - нет, -1 - ждать человека ([PlayerRules.imageStop]). */
    var imageStop: Int
        get() = int("imageStop")
        set(v) { p.edit().putInt("imageStop", v).apply() }
    /** [BookStore]: разобранный список книг остается в памяти. */
    var keepBooks: Boolean
        get() = bool("keepBooks")
        set(v) { p.edit().putBoolean("keepBooks", v).apply() }
    /** Обложки в списке книг вместо буквы. */
    var covers: Boolean
        get() = bool("covers")
        set(v) { p.edit().putBoolean("covers", v).apply() }
    /** Обложки в списках, % от обычных ([Covers.SIZES]). */
    var coverSize: Int
        get() = int("coverSize")
        set(v) { p.edit().putInt("coverSize", v).apply() }
    /** Названия в списках целиком, сколько бы строк ни вышло. */
    var aboutLines: Int
        get() = int("aboutLines")
        set(v) { p.edit().putInt("aboutLines", v).apply() }
    var fullTitles: Boolean
        get() = bool("fullTitles")
        set(v) { p.edit().putBoolean("fullTitles", v).apply() }
    /** На сколько минут вперед готовить звук книги, пока телефон на зарядке ([AheadMaker]); 0 - не готовить. */
    var aheadMinutes: Int
        get() = int("aheadMinutes")
        set(v) { p.edit().putInt("aheadMinutes", v).apply() }
    /** Сколько мегабайт занимать готовому звуку, 0 - без предела. */
    var aheadMb: Int
        get() = int("aheadMb")
        set(v) { p.edit().putInt("aheadMb", v).apply() }
    val aheadLimit: Long get() = if (aheadMb == 0) Long.MAX_VALUE else aheadMb * 1_000_000L
    /** Через сколько дней без чтения готовый звук удалить, 0 - не удалять. */
    var aheadDays: Int
        get() = int("aheadDays")
        set(v) { p.edit().putInt("aheadDays", v).apply() }
    /** Первые [secondPressSec] секунд после подключения наушников или машины книгу запускает только второе нажатие. Выключено - никакое, 10 с. */
    var secondPress: Boolean
        get() = bool("secondPress")
        set(v) { p.edit().putBoolean("secondPress", v).apply() }
    var secondPressSec: Int
        get() = int("secondPressSec")
        set(v) { p.edit().putInt("secondPressSec", v).apply() }
    /** На сколько предложений раньше места, где уснули, продолжать; [asleepBackMin] - минуты вместо них, 0 - нет. */
    var asleepBack: Int
        get() = int("asleepBack")
        set(v) { p.edit().putInt("asleepBack", v).apply() }
    var asleepBackMin: Int
        get() = int("asleepBackMin")
        set(v) { p.edit().putInt("asleepBackMin", v).apply() }
    /** С какой скоростью звучала последняя книга, знаков в минуту на темпе 1 ([ReadSpeed.base]): остаток времени в списке книг. */
    var charsPerMin: Int
        get() = int("charsPerMin")
        set(v) { p.edit().putInt("charsPerMin", v.coerceIn(ReadSpeed.MIN, 5000)).apply() }
    /** То же при нынешнем темпе RuVoice: на него множится темп книги ([pace]). */
    val bookPerMin: Int get() = (charsPerMin * engine.rate).toInt()
    /** Как разложена библиотека, порядок книг в ней и в последних. */
    var libraryBy: LibBy
        get() = LibBy.entries.getOrElse(int("libraryBy")) { LibBy.FOLDERS }
        set(v) { p.edit().putInt("libraryBy", v.ordinal).apply() }
    var librarySort: LibOrder
        get() = LibOrder.of(int("librarySort"), LibSort.NAME)
        set(v) { p.edit().putInt("librarySort", v.code).apply() }
    var recentSort: LibOrder
        get() = LibOrder.of(int("recentSort"), LibSort.OPENED)
        set(v) { p.edit().putInt("recentSort", v.code).apply() }
    /** Запись в аудиофайл: качество из [AacFile.KBPS]; деление на главы и темп книги - как в прошлый раз. */
    var recordKbps: Int
        get() = int("recordKbps").takeIf { it in AacFile.KBPS } ?: AacFile.USUAL
        set(v) { p.edit().putInt("recordKbps", v).apply() }
    var recordByChapter: Boolean
        get() = bool("recordByChapter")
        set(v) { p.edit().putBoolean("recordByChapter", v).apply() }
    var recordTempo: Boolean
        get() = bool("recordTempo")
        set(v) { p.edit().putBoolean("recordTempo", v).apply() }
    /** Значок "Книги" открывает список, а не последнюю книгу. */
    var openList: Boolean
        get() = bool("openList")
        set(v) { p.edit().putBoolean("openList", v).apply() }
    /** Присланное через "Поделиться" читается сразу; выключено - только открывается. */
    var readShared: Boolean
        get() = bool("readShared")
        set(v) { p.edit().putBoolean("readShared", v).apply() }
    /** Следующий файл пачки начинается сам; выключено - его называют, а включает play. */
    var nextFile: Boolean
        get() = bool("nextFile")
        set(v) { p.edit().putBoolean("nextFile", v).apply() }
    /** Следующая книга серии: [PlayerRules.SERIES_OFFER] и соседи. */
    var nextSeries: Int
        get() = int("nextSeries")
        set(v) { p.edit().putInt("nextSeries", v).apply() }
    /** Фильтр обеих вкладок списка живет дольше экрана; выключено - при новом запуске снова все книги. */
    var keepFilter: Boolean
        get() = bool("keepFilter")
        set(v) { p.edit().putBoolean("keepFilter", v).apply() }
    var libraryFilter: LibFilter
        get() = LibFilter.parse(string("libraryFilter"))
        set(v) { p.edit().putString("libraryFilter", v.text()).apply() }
    var recentFilter: LibFilter
        get() = LibFilter.parse(string("recentFilter"))
        set(v) { p.edit().putString("recentFilter", v.text()).apply() }

    /** [MAX_PAUSE] - запятая и тире, [LONG_PAUSE] - предложение и абзац, мс. */
    companion object { const val STIR = 0.4f; const val MAX_PAUSE = 3000; const val LOUD_MIN = 0.1f; const val LONG_PAUSE = 20_000 }
}
