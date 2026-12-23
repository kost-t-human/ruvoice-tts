package ru.kost.ruvoice.player

import android.content.Context
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.Tone
import ru.kost.ruvoice.audio.BookSound
import ru.kost.ruvoice.audio.Pcm

/** Настройки плеера, prefs "player". Голос "" = голос из prefs "ruvoice". */
class PlayerPrefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    private val engine = Prefs(ctx)

    var voice: String
        get() = p.getString("voice", "") ?: ""
        set(v) { p.edit().putString("voice", v).apply() }
    var tempo: Float
        get() = p.getFloat("tempo", 1f)
        set(v) { p.edit().putFloat("tempo", v.coerceIn(0.5f, 3f)).apply() }
    /** Темп, с которым книга звучит: [tempo] вместе с темпом из настроек RuVoice. */
    val pace: Float get() = PlayerRules.pace(tempo, engine.rate)
    /** Паузы и высота голоса книг - из настроек RuVoice; выключено - свои ниже. Выключили впервые - начинают с тех, что звучат. */
    var engineTone: Boolean
        get() = p.getBoolean("engineTone", true)
        set(v) {
            if (!v && !p.contains("pitch")) engine.tone.let { pauseSentence = it.sentenceMs; pauseParagraph = it.paragraphMs; pauseComma = it.commaMs; pauseDash = it.dashMs; pitch = it.pitch }
            p.edit().putBoolean("engineTone", v).apply()
        }
    var pauseSentence: Int
        get() = p.getInt("pauseSentence", 0)
        set(v) { p.edit().putInt("pauseSentence", v.coerceIn(0, MAX_PAUSE)).apply() }
    var pauseParagraph: Int
        get() = p.getInt("pauseParagraph", 300)
        set(v) { p.edit().putInt("pauseParagraph", v.coerceIn(0, MAX_PAUSE)).apply() }
    var pauseComma: Int
        get() = p.getInt("pauseComma", 100)
        set(v) { p.edit().putInt("pauseComma", v.coerceIn(0, MAX_PAUSE)).apply() }
    var pauseDash: Int
        get() = p.getInt("pauseDash", 150)
        set(v) { p.edit().putInt("pauseDash", v.coerceIn(0, MAX_PAUSE)).apply() }
    var pitch: Float
        get() = p.getFloat("pitch", 1f)
        set(v) { p.edit().putFloat("pitch", v.coerceIn(0.5f, 2f)).apply() }
    /** С какими паузами и высотой звучит книга. */
    val tone: Tone get() = if (engineTone) engine.tone else Tone(pauseSentence, pauseParagraph, pauseComma, pauseDash, pitch)
    /** Громкость книг поверх громкости RuVoice, 1-3. */
    var loudness: Float
        get() = p.getFloat("loudness", 1f)
        set(v) { p.edit().putFloat("loudness", v.coerceIn(1f, Pcm.MAX_GAIN)).apply() }
    /** "Разборчивее в шуме": меньше гула, больше согласных ([BookSound.clear]). */
    var clearVoice: Boolean
        get() = p.getBoolean("clearVoice", false)
        set(v) { p.edit().putBoolean("clearVoice", v).apply() }
    /** Чужая музыка играет дальше вместе с книгой: фокуса плеер не просит. */
    var withMusic: Boolean
        get() = p.getBoolean("withMusic", false)
        set(v) { p.edit().putBoolean("withMusic", v).apply() }
    /** На подсказках навигатора: true - пауза, false - книга тише. */
    var navigatorPause: Boolean
        get() = p.getBoolean("navigatorPause", false)
        set(v) { p.edit().putBoolean("navigatorPause", v).apply() }
    /** Что делает каждая кнопка наушников. */
    var headset: Map<HeadsetKey, HeadsetAct>
        get() = HeadsetKey.acts(p.getString("headset", "")!!, whereAloud)
        set(v) { p.edit().putString("headset", HeadsetKey.save(v)).apply() }
    /** "Где я" голосом книги: пункт в меню книги и действие кнопки наушников ([HeadsetAct.WHERE]). */
    var whereAloud: Boolean
        get() = p.getBoolean("whereAloud", false)
        set(v) { p.edit().putBoolean("whereAloud", v).apply() }
    /** Закладку с наушников подтверждает и звук. */
    var headsetMarkSound: Boolean
        get() = p.getBoolean("headsetMarkSound", true)
        set(v) { p.edit().putBoolean("headsetMarkSound", v).apply() }
    /** Как звучит готовый звук книги. */
    val sound: BookSound get() = BookSound(PlayerRules.gain(loudness, engine.volume), clearVoice)
    var skipShort: Int
        get() = p.getInt("skipShort", 1)
        set(v) { p.edit().putInt("skipShort", v).apply() }
    var skipLong: Int
        get() = p.getInt("skipLong", 10)
        set(v) { p.edit().putInt("skipLong", v).apply() }
    var footnotes: Boolean
        get() = p.getBoolean("footnotes", true)
        set(v) { p.edit().putBoolean("footnotes", v).apply() }
    var highlightWord: Boolean
        get() = p.getBoolean("highlightWord", false)
        set(v) { p.edit().putBoolean("highlightWord", v).apply() }
    /** 0 выкл, -1 до конца главы. */
    var timerMinutes: Int
        get() = p.getInt("timerMinutes", 30)
        set(v) { p.edit().putInt("timerMinutes", v).apply() }
    /** Сроки, из которых выбирают [timerMinutes], по возрастанию. Срок, которого в новом списке нет, меняется на ближайший. */
    var timerTerms: List<Int>
        get() = p.getString("timerTerms", null)?.let(PlayerRules::timerTerms) ?: PlayerRules.TIMER_TERMS
        set(v) { p.edit().putString("timerTerms", v.joinToString(",")).apply(); timerMinutes = PlayerRules.nearestTerm(timerMinutes, v) }
    var timerEveryStart: Boolean
        get() = p.getBoolean("timerEveryStart", false)
        set(v) { p.edit().putBoolean("timerEveryStart", v).apply() }
    /** То же, но только если чтение включили с [timerNightFrom] до [timerNightTo] часов ([PlayerRules.nightHour]). */
    var timerNight: Boolean
        get() = p.getBoolean("timerNight", false)
        set(v) { p.edit().putBoolean("timerNight", v).apply() }
    var timerNightFrom: Int
        get() = p.getInt("timerNightFrom", 22)
        set(v) { p.edit().putInt("timerNightFrom", v).apply() }
    var timerNightTo: Int
        get() = p.getInt("timerNightTo", 6)
        set(v) { p.edit().putInt("timerNightTo", v).apply() }
    /** Остаток таймера на экране с секундами; выключено - минуты. */
    var timerSeconds: Boolean
        get() = p.getBoolean("timerSeconds", true)
        set(v) { p.edit().putBoolean("timerSeconds", v).apply() }
    /** 0 нет, 1 голос, 2 затихание. */
    var timerWarning: Int
        get() = p.getInt("timerWarning", 2)
        set(v) { p.edit().putInt("timerWarning", v).apply() }
    /** Пауза на наушниках, пока книга затихает, заводит таймер заново ([PlayerRules.pressExtends]). */
    var pressExtends: Boolean
        get() = p.getBoolean("pressExtends", true)
        set(v) { p.edit().putBoolean("pressExtends", v).apply() }
    /** Таймер в минутах дочитывает главу, если от нее осталось не больше стольких минут ([PlayerRules.finishChapter]); 0 - нет. */
    var timerChapterMin: Int
        get() = p.getInt("timerChapterMin", 0)
        set(v) { p.edit().putInt("timerChapterMin", v).apply() }
    /** false = стоп. */
    var timerPause: Boolean
        get() = p.getBoolean("timerPause", false)
        set(v) { p.edit().putBoolean("timerPause", v).apply() }
    var motion: Boolean
        get() = p.getBoolean("motion", true)
        set(v) { p.edit().putBoolean("motion", v).apply() }
    var motionThreshold: Float
        get() = p.getFloat("motionThreshold", 2.5f)
        set(v) { p.edit().putFloat("motionThreshold", v).apply() }
    /** Слабое движение: человек ворочается. Таймер не продлевает, но место запоминается; 0 - не замечать. Действует не больше
     * [motionThreshold]. */
    var stirThreshold: Float
        get() = p.getFloat("stirThreshold", STIR)
        set(v) { p.edit().putFloat("stirThreshold", v).apply() }
    /** 0 = одно событие выше порога (как AlReaderX), 1 = окно 500 мс (как Voice, датчик после предупреждения). */
    var motionMode: Int
        get() = p.getInt("motionMode", 0)
        set(v) { p.edit().putInt("motionMode", v).apply() }
    var motionVibrate: Boolean
        get() = p.getBoolean("motionVibrate", true)
        set(v) { p.edit().putBoolean("motionVibrate", v).apply() }
    /** Телефон положили экраном вниз - пауза ([FaceDown]). */
    var faceDownPause: Boolean
        get() = p.getBoolean("faceDownPause", false)
        set(v) { p.edit().putBoolean("faceDownPause", v).apply() }
    var resumeFromAsleep: Boolean
        get() = p.getBoolean("resumeFromAsleep", true)
        set(v) { p.edit().putBoolean("resumeFromAsleep", v).apply() }
    /** Картинка в шторке и на экране блокировки: иллюстрация, которую прошло чтение; выключено - всегда обложка. */
    var illustrationArtwork: Boolean
        get() = p.getBoolean("illustrationArtwork", true)
        set(v) { p.edit().putBoolean("illustrationArtwork", v).apply() }
    /** Полоса в шторке - нынешняя глава; выключено - вся книга. */
    var barChapter: Boolean
        get() = p.getBoolean("barChapter", false)
        set(v) { p.edit().putBoolean("barChapter", v).apply() }
    /** Сколько секунд стоять на прочитанной картинке, 0 - нет, -1 - ждать человека ([PlayerRules.imageStop]). */
    var imageStop: Int
        get() = p.getInt("imageStop", 0)
        set(v) { p.edit().putInt("imageStop", v).apply() }
    /** [BookStore]: разобранный список книг остается в памяти. */
    var keepBooks: Boolean
        get() = p.getBoolean("keepBooks", false)
        set(v) { p.edit().putBoolean("keepBooks", v).apply() }
    /** На сколько минут вперед готовить звук книги, пока телефон на зарядке ([AheadMaker]); 0 - не готовить. */
    var aheadMinutes: Int
        get() = p.getInt("aheadMinutes", 0)
        set(v) { p.edit().putInt("aheadMinutes", v).apply() }
    /** Первые [secondPressSec] секунд после подключения наушников или машины книгу запускает только второе нажатие. Выключено - никакое, 10 с. */
    var secondPress: Boolean
        get() = p.getBoolean("secondPress", false)
        set(v) { p.edit().putBoolean("secondPress", v).apply() }
    var secondPressSec: Int
        get() = p.getInt("secondPressSec", 10)
        set(v) { p.edit().putInt("secondPressSec", v).apply() }
    /** На сколько предложений раньше места, где уснули, продолжать; [asleepBackMin] - минуты вместо них, 0 - нет. */
    var asleepBack: Int
        get() = p.getInt("asleepBack", 2)
        set(v) { p.edit().putInt("asleepBack", v).apply() }
    var asleepBackMin: Int
        get() = p.getInt("asleepBackMin", 0)
        set(v) { p.edit().putInt("asleepBackMin", v).apply() }
    /** С какой скоростью звучала последняя книга, знаков в минуту на темпе 1 ([ReadSpeed.base]): остаток времени в списке книг. */
    var charsPerMin: Int
        get() = p.getInt("charsPerMin", ReadSpeed.GUESS)
        set(v) { p.edit().putInt("charsPerMin", v.coerceIn(100, 5000)).apply() }
    /** То же при нынешнем темпе RuVoice: на него множится темп книги ([pace]). */
    val bookPerMin: Int get() = (charsPerMin * engine.rate).toInt()
    /** Как разложена библиотека и порядок книг в ней. */
    var libraryBy: LibBy
        get() = LibBy.entries.getOrElse(p.getInt("libraryBy", 0)) { LibBy.FOLDERS }
        set(v) { p.edit().putInt("libraryBy", v.ordinal).apply() }
    var librarySort: LibSort
        get() = LibSort.entries.getOrElse(p.getInt("librarySort", 0)) { LibSort.NAME }
        set(v) { p.edit().putInt("librarySort", v.ordinal).apply() }

    companion object { const val STIR = 0.4f; const val MAX_PAUSE = 3000 }
}
