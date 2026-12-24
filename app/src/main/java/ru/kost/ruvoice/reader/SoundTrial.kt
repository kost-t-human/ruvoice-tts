package ru.kost.ruvoice.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.Lists
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.player.SpeechListener
import ru.kost.ruvoice.player.SpeechLoop
import ru.kost.ruvoice.text.Signs

/** Звук из окна поверх книги, моделью плеера: на первый звук книга встает, окно закрыли - читает дальше. [pause] - остановить
 * книгу, true - она читала; [resume] - продолжить; [stopped] - звук кончился или его оборвали. Главный поток. */
class SoundTrial(private val ctx: Context, private val pause: () -> Boolean, private val resume: () -> Unit, private val stopped: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    /** Что звучит. */
    var loop: SpeechLoop? = null; private set
    /** Книга стоит из-за нас. */
    private var held = false
    /** Ушли с экрана. */
    private var gone = false
    /** [taken] в ту минуту, когда книга встала. */
    private var since = 0
    /** Продолжать ее нельзя: ушли с экрана или звук забрали (звонок), хотя бы и у пробы в окне поверх этого. */
    private val lost get() = gone || since != taken

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val focusListener = AudioManager.OnAudioFocusChangeListener { if (it < 0) { if (it != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) taken++; stop() } }
    /** Фокус у нас: от касания к касанию, а если книга ждет - пока окно открыто, иначе ее место займет чужая музыка. */
    private var focused = false
    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener(focusListener, main).build()
    }
    private val old = Build.VERSION.SDK_INT < 26 || testOldFocus
    /** Тест без звука обходится без фокуса, кроме проверки старой ветки. */
    private val needsFocus = !PlayerService.testMute || testOldFocus

    @Suppress("DEPRECATION")
    private fun requestFocus() = !needsFocus || AudioManager.AUDIOFOCUS_REQUEST_GRANTED ==
        if (old) audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) else audio.requestAudioFocus(focusRequest)
    @Suppress("DEPRECATION")
    private fun abandonFocus() { focused = false; if (needsFocus) { if (old) audio.abandonAudioFocus(focusListener) else audio.abandonAudioFocusRequest(focusRequest) } }

    /** Остановить книгу и взять звук; false - он занят. */
    fun take(): Boolean {
        if (pause()) { held = true; gone = false; since = taken }   // после звонка или ухода ее запустили снова
        if (!focused) focused = requestFocus()
        return focused
    }

    /** Чтец для [play]; [leadIn] - тишина перед первым звуком вместо той, что в настройках; [lists] - читать по этим спискам;
     * [skips] - что не читать, [signs] - выбор книги для "10:10", математики и ходов;
     * [ours] - голосом RuVoice и при включенном другом движке; [failed] - не смог. */
    fun reader(book: BookDoc, edits: List<ParaEdit> = emptyList(), voice: () -> String = { PlayerService.ownVoice }, leadIn: Int? = null, lists: Lists? = null, skips: List<SkipRule> = emptyList(), signs: () -> Signs = { PlayerService.signs }, ours: Boolean = false, failed: (Throwable) -> Unit = {}): SpeechLoop {
        lateinit var l: SpeechLoop; val prefs = PlayerPrefs(ctx)
        fun over(e: Throwable?) { main.post { if (loop === l) { stop(); if (e != null) failed(e) } } }
        l = SpeechLoop(ctx, book, prefs, { edits }, object : SpeechListener {
            override fun onWord(bookStart: Int, bookEnd: Int) {}
            override fun onSentence(bookStart: Int, bookEnd: Int) {}
            override fun onProgress(chars: Int, audioMs: Long) {}
            override fun onEnd() = over(null)
            override fun onError(e: Throwable) = over(e)
        }, capacityMs = 10_000, ownVoice = voice, signs = signs, skips = { skips }, leadIn = { leadIn ?: prefs.leadIn }, lists = lists, ours = ours)
        return l
    }

    /** Читать с [at]; перед этим [take]. */
    fun play(l: SpeechLoop, at: Int = 0) {
        silence()
        if (PlayerService.testMute) l.volume = PlayerService.TEST_GAIN
        loop = l; loud = this
        l.play(at)
    }

    /** Позвать [then], когда телефон промолчит [ms] подряд: чтец договорил, выход уснул. Не дождались за [most] - false. [silence] отменяет. */
    fun quiet(ms: Long, most: Long, then: (Boolean) -> Unit) {
        main.removeCallbacksAndMessages(waiting)
        val from = SystemClock.uptimeMillis(); var since = from
        fun look() {
            val now = SystemClock.uptimeMillis()
            if (if (Build.VERSION.SDK_INT >= 26) audio.activePlaybackConfigurations.isNotEmpty() else audio.isMusicActive) since = now
            if (now - since >= ms) then(true) else if (now - from >= most) then(false) else main.postAtTime(::look, waiting, now + 100)
        }
        look()
    }
    private val waiting = Any()

    /** Звук оборвать, фокус оставить: следующий начнется сразу. */
    fun silence() { main.removeCallbacksAndMessages(waiting); loop?.stop(); loop = null; if (loud === this) loud = null }
    fun free() { if (focused && (!held || lost)) abandonFocus() }
    fun stop() { silence(); free(); stopped() }

    /** С экрана ушли: ни окно, ни книга сами больше не зазвучат. */
    fun leave() { left = true; gone = true; stop() }
    /** Уходили хоть раз: то, что готовилось до этого, само не звучит, только по касанию. */
    var left = false; private set
    /** Окно закрыли. Книгу продолжит [goOn]. */
    fun close() { silence(); if (focused) abandonFocus() }
    /** Книга ждала закрытия окна: читать дальше. */
    fun goOn() { if (held && !lost) { held = false; resume() } }
    /** Окно с пробой [old] закрыли, а книга продолжит, только когда закроют это. */
    fun after(old: SoundTrial) {
        if (!old.held) return
        old.held = false; held = true; gone = gone || old.gone; since = old.since
        if (!focused && !lost) focused = requestFocus()
    }

    companion object {
        /** Чья проба звучит: плеер не должен принять ее за чужую музыку. */
        @Volatile internal var loud: SoundTrial? = null; private set
        /** Сколько раз звук забирали у проб; главный поток. Окно под тем, где звучало, узнает об этом только отсюда. */
        private var taken = 0

        /** Чем звучат образцы в настройках. Громкость та же, что у музыки, а плеер, который ждет на паузе, не примет их за чужую музыку и не
         * закроется. До Android 8 такого вида звука нет, но и о чужой музыке система там не говорит. */
        val SAMPLE: AudioAttributes = AudioAttributes.Builder().setUsage(if (Build.VERSION.SDK_INT < 26) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

        /** Книга из одного абзаца [text]. */
        fun one(text: String, lang: String) = BookDoc("", "", lang, listOf(Chapter("", listOf(Para(ParaKind.TEXT, text, emptyList(), emptyList(), 0)))), emptyMap(), null)

        /** Проверка ветки Android 6-7: фокус просится по-старому и по-настоящему, звук при этом выключен. */
        @VisibleForTesting internal var testOldFocus = false
    }
}
