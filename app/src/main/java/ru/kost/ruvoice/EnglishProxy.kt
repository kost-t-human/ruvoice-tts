package ru.kost.ruvoice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import ru.kost.ruvoice.audio.Wav
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Английские куски (правила en_proxy_books/en_proxy_sr, English.split) читает другой движок синтеза,
 * установленный на телефоне, — Google, Samsung, RHVoice. Мы для него обычный клиент TextToSpeech:
 * synthesizeToFile в cacheDir, WAV читаем и отдаём дальше своим путём (частота, громкость, подсветка слов).
 *
 * Текст этих кусков уходит тому движку — только тому, который пользователь выбрал или подтвердил в
 * диалоге при включении ([chosen]); удалили его — читаем по-русски, на другой молча не переходим.
 * Голос по умолчанию — офлайн, если у движка такой есть ([pickOffline]): иначе Google без скачанного
 * голоса отправил бы текст в сеть. Сам RuVoice в сеть не ходит.
 *
 * Клиент сервиса один на процесс ([shared]) и живёт до выгрузки моделей по простою (release). Настройки
 * спрашивают голоса своим клиентом ([create]), чтобы не ждать, пока сервис дочитает. Запросы по одному:
 * чужой движок всё равно читает очередью.
 *
 * Тем же клиентом, но своим ([foreign]), чужой движок читает и весь текст (Prefs.fgOn): язык тогда [locales] голоса RuVoice.
 */
class EnglishProxy private constructor(private val context: Context, private val locales: List<Locale> = ENGLISH) {
    /** Как назвать себя в журнале и кто читает вместо упавшего движка. */
    private val tag = if (locales === ENGLISH) "английский" else "другой движок"
    private val instead = if (locales === ENGLISH) "читаю по-русски" else "читает голос RuVoice"
    data class Engine(val pkg: String, val label: String)
    /** Английский голос движка; network — движку нужен интернет, installed — голос скачан. */
    data class VoiceInfo(val name: String, val locale: Locale, val network: Boolean, val installed: Boolean) {
        val offline get() = !network && installed
        /** Движок своих голосов не перечислил, и система назвала "голосом" сам язык ("ru", "ru-RU"): на любой из них отвечает тот,
         * что выбран в настройках движка. */
        val made get() = name == locale.toLanguageTag() && locale in Locale.getAvailableLocales()
    }

    /** Сколько ждать движок: [init] — подключения клиента, [base] + [perChar] × длина — звука. [total] — звук
     * ждём с начала запроса, подключение входит в тот же срок (экранный чтец: иначе 2,5 + 2,5 = 5 с тишины). */
    class Timeouts(val init: Long, val base: Long, val perChar: Long, val total: Boolean = false)

    /** Клиент один, запросы по одному. Не монитор: чтец перебил - ждать своей очереди за другим запросом больше незачем. */
    private val lock = ReentrantLock()
    /** Сколько запросов ждет [lock]: прогрев его тогда отдает ([warm]). */
    private val waiting = AtomicInteger()
    @Volatile private var tts: TextToSpeech? = null
    /** Клиент чужого движка держится. */
    @get:androidx.annotation.VisibleForTesting val connected: Boolean get() = tts != null
    /** Подключение, которого не дождались: перебили чтеца или прогрев уступил. Следующий запрос ждет его же, а не начинает заново. */
    private class Joining(val pkg: String) { @Volatile var status = TextToSpeech.ERROR; val init = CountDownLatch(1); lateinit var tts: TextToSpeech }
    private var joining: Joining? = null
    private var ttsPkg: String? = null
    private var ttsLang: Locale? = null
    /** Голос, выставленный клиенту; "" — по умолчанию (офлайн, если есть). */
    private var appliedVoice: String? = null
    /** Запрос со всем, что на него ответили: опоздавший ответ на прежний запрос пишет в прежний же. [heard] - звук и места слов
     * по мере счета ([Live]); null - только файл. */
    private class Ask(val id: String, val heard: LinkedBlockingQueue<Any>?) { @Volatile var ok = false; @Volatile var begun = false; val done = CountDownLatch(1) }
    @Volatile private var pending: Ask? = null
    /** Запрос, на который ждем ответа. */
    @get:androidx.annotation.VisibleForTesting internal val asking: String? get() = pending?.id
    private var counter = 0
    /** Свои имена файлов у каждого экземпляра: книга и чтец синтезируют разом. */
    private val id = ids.getAndIncrement()
    /** Движок не поднялся или не ответил — до этого времени (elapsedRealtime) его не ждём, читаем по-русски.
     * Без паузы каждый запрос чтеца с латиницей («Wi-Fi», «Settings») снова стоял бы в тишине весь срок. */
    @Volatile private var failedPkg: String? = null
    @Volatile private var failedUntil = 0L
    /** То же для чтеца: его срок короткий, и движок, который в него не уложился, книгу читать может. */
    @Volatile private var failedSrUntil = 0L
    /** Сколько прождали запросы, которые перебили раньше срока, пока движок не дал звука, мс: листают быстро, а он завис. */
    @Volatile private var unanswered = 0L
    /** Когда связь с движком оборвалась и с тех пор он ничего не прочел; 0 - не обрывалась. */
    private var brokenAt = 0L
    /** О каком движке [unanswered] и [brokenAt]. */
    private var countedPkg = ""

    @androidx.annotation.VisibleForTesting internal val listener: UtteranceProgressListener = object : UtteranceProgressListener() {
        private fun of(id: String?) = pending?.takeIf { it.id == id }
        // начал - еще не ответил: бывает, что на этом и завис. До Android 7 о звуке не говорят, и верить больше нечему
        override fun onStart(id: String?) { of(id)?.begun = true; if (Build.VERSION.SDK_INT < 24) unanswered = 0 }
        override fun onDone(id: String?) { unanswered = 0; of(id)?.run { ok = true; done.countDown() } }
        @Deprecated("Deprecated in Java")
        override fun onError(id: String?) { of(id)?.done?.countDown() }
        override fun onError(id: String?, code: Int) { of(id)?.done?.countDown() }
        override fun onStop(id: String?, interrupted: Boolean) { of(id)?.done?.countDown() }
        // с Android 7 (места слов - с 8) система отдает звук клиенту и при записи в файл
        override fun onBeginSynthesis(id: String?, rate: Int, format: Int, channels: Int) { of(id)?.heard?.offer(Format(rate, format, channels)) }
        override fun onAudioAvailable(id: String?, audio: ByteArray?) { unanswered = 0; if (audio != null) of(id)?.heard?.offer(audio) }
        override fun onRangeStart(id: String?, start: Int, end: Int, frame: Int) { of(id)?.heard?.offer(Range(start, end, frame)) }
    }

    private class Format(val rate: Int, val format: Int, val channels: Int)
    /** Место слова: символы от a до b, сэмпл c. При записи в файл Android (13, снято на A32) путает порядок и шлет сэмпл, начало, конец. */
    private class Range(val a: Int, val b: Int, val c: Int)
    /** Звук по мере счета, на потоке [synth]: [part] - кусок и его частота, [word] - слово с символа start звучит с сэмпла frame. */
    class Live(val part: (ShortArray, Int) -> Unit, val word: (start: Int, frame: Int) -> Unit)

    /** Запрос перебили через [ms] ожидания без ответа. Накопилось два срока [limit] - движок завис: листающий быстрее срока чтец иначе
     * молчал бы, пока не остановится. Движок хотя бы начал этот запрос ([begun]) - скорее жив, но медленный: ждем четыре. */
    private fun cut(pkg: String, ms: Long, limit: Long, sr: Boolean, begun: Boolean = false) {
        unanswered += ms
        if (unanswered <= limit * if (begun) 4 else 2) return
        SileroTtsService.note("$tag: движок $pkg не отвечает, $instead ${FAIL_PAUSE_MS / 1000} с"); fail(pkg, sr); shutdown()
    }

    /** Связь оборвалась. Один раз - движок убила система, второй подряд - он падает сам: ждать его перед каждой фразой незачем. */
    private fun broke(pkg: String, sr: Boolean, penalize: Boolean) {
        SileroTtsService.note("$tag: связь с движком $pkg оборвалась"); shutdown()
        val now = SystemClock.elapsedRealtime()
        if (!penalize) return
        if (brokenAt == 0L || now - brokenAt > FAIL_PAUSE_MS) { brokenAt = now; return }
        SileroTtsService.note("$tag: движок $pkg обрывается раз за разом, $instead ${FAIL_PAUSE_MS / 1000} с"); fail(pkg, sr)
    }

    /** Клиент к движку [pkg] с языком [locales]; null — движок не поднялся за [initMs], языка у него
     * нет или [stopped] оборвал ожидание. [penalize] = false — не подключился за срок, но паузы после сбоя не ставим. [sr] - запрос чтеца. */
    private fun client(pkg: String, initMs: Long, stopped: () -> Boolean = { false }, penalize: Boolean = true, sr: Boolean = false): TextToSpeech? {
        if (pkg != countedPkg) { countedPkg = pkg; unanswered = 0; brokenAt = 0 }
        tts?.let { if (ttsPkg == pkg) return it }
        if (joining?.pkg != pkg) shutdown()
        // нет движка [pkg] (обновляется, удалили) - система молча подключила бы к движку по умолчанию, а это обычно мы сами
        if (context.packageManager.resolveService(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(pkg), 0) == null) {
            SileroTtsService.note("$tag: движка $pkg нет, $instead"); forget(); if (penalize) fail(pkg, sr); shutdown(); return null
        }
        // onInit приходит на главном потоке; мы на потоке синтеза, его не держим
        val j = joining ?: Joining(pkg).also { n -> n.tts = TextToSpeech(context, { n.status = it; n.init.countDown() }, pkg); joining = n }
        val t = j.tts; val from = SystemClock.elapsedRealtime()
        while (!j.init.await(20, TimeUnit.MILLISECONDS)) {
            // чтец перебил — не держим поток синтеза: следующая фраза ждала бы за нами
            if (stopped()) { if (penalize) cut(pkg, SystemClock.elapsedRealtime() - from, initMs, sr); return null }
            if (SystemClock.elapsedRealtime() > from + initMs) break
        }
        joining = null
        if (j.init.count > 0 || j.status != TextToSpeech.SUCCESS) {
            SileroTtsService.note("$tag: движок $pkg не запустился за $initMs мс")
            if (penalize) fail(pkg, sr); runCatching { t.shutdown() }; return null
        }
        val lang = locales.firstOrNull { runCatching { t.setLanguage(it) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE }
        if (lang == null) {
            SileroTtsService.note(if (locales === ENGLISH) "английский: у движка $pkg нет английского голоса" else "другой движок: у $pkg нет языка ${locales[0]}")
            if (penalize) fail(pkg, sr); runCatching { t.shutdown() }; return null
        }
        t.setOnUtteranceProgressListener(listener)
        tts = t; ttsPkg = pkg; ttsLang = lang; appliedVoice = null
        return t
    }

    /** Язык "ru" движок может назвать и тремя буквами. */
    private fun ours(l: Locale) = l.language == locales[0].language || l.language == locales[0].isO3Language

    private fun langVoices(t: TextToSpeech): List<Pair<Voice, VoiceInfo>> =
        runCatching { t.voices }.getOrNull().orEmpty()
            .filter { ours(it.locale) }
            .map { it to VoiceInfo(it.name, it.locale, it.isNetworkConnectionRequired,
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()) }

    /** Голос из настроек; не нашёлся (удалили, сменили движок) — как «по умолчанию»: голос движка, если
     * он офлайн, иначе офлайн-голос того же языка ([pickOffline]); офлайн нет — голос движка и запись в журнал. */
    private fun applyVoice(t: TextToSpeech, voice: String) {
        if (voice == appliedVoice) return
        val all = langVoices(t)
        val chosen = if (voice.isEmpty()) null else all.firstOrNull { it.first.name == voice }?.first
        if (chosen != null) t.setVoice(chosen) else {
            ttsLang?.let { t.setLanguage(it) }
            val cur = runCatching { t.voice }.getOrNull()
            val curInfo = all.firstOrNull { it.first.name == cur?.name }?.second
            if (curInfo == null || !curInfo.offline) {
                val off = pickOffline(all.map { it.second }, ttsLang)
                val v = off?.let { o -> all.first { it.second == o }.first }
                if (v != null) t.setVoice(v)
                // движок с одним голосом о нем может и не сказать
                else if (locales === ENGLISH || all.isNotEmpty()) SileroTtsService.note("$tag: у движка $ttsPkg нет скачанного офлайн-голоса — текст может уходить в интернет")
            }
        }
        appliedVoice = voice
    }

    /** Голоса движка [pkg] на нашем языке для выбора в настройках; null — движок не поднялся. Не с главного
     * потока: клиент подключается до пяти секунд. */
    fun voices(pkg: String): List<VoiceInfo>? = held {
        val t = client(pkg, BOOKS.init) ?: return null
        langVoices(t).map { it.second }
            .sortedWith(compareBy({ !it.offline }, { it.network }, { it.locale.toString() }, { it.name }))
    }

    /** Звук [text] движком [pkg] голосом [voice] ("" — по умолчанию); темп и высота — как у
     * TextToSpeech.setSpeechRate/setPitch (1 — обычные). null — не вышло (движок пропал, ошибка, не
     * уложился в [limits]) или [stopped] оборвал ожидание. С [live] звук уходит туда по мере счета, если система его отдает (Android 7),
     * иначе одним куском в конце; ответ тогда - весь ли он. */
    fun synth(text: String, pkg: String, voice: String, rate: Float, pitch: Float, limits: Timeouts, live: Live? = null, stopped: () -> Boolean): Wav.Audio? {
        val start = SystemClock.elapsedRealtime()
        waiting.incrementAndGet()
        try {
            while (!lock.tryLock(20, TimeUnit.MILLISECONDS)) if (stopped() || limits.total && SystemClock.elapsedRealtime() - start > limits.base) return null
        } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return null } finally { waiting.decrementAndGet() }
        try {
            lost = false
            return once(text, pkg, voice, rate, pitch, limits, live, true, stopped, start)
                ?: if (lost && !limits.total && !stopped()) once(text, pkg, voice, rate, pitch, limits, live, true, stopped) else null
        } finally { lock.unlock() }
    }

    /** [f] одна с клиентом; прогрев уступает сразу. */
    private inline fun <T> held(f: () -> T): T {
        waiting.incrementAndGet()
        try { lock.lock() } finally { waiting.decrementAndGet() }
        try { return f() } finally { lock.unlock() }
    }

    /** Связь с движком оборвалась (его убила система, он обновился), а звука еще не было: с новым подключением он прочтет. */
    private var lost = false
    /** Клиент хоть раз ответил, что движок говорит: значит, и обратному ответу верим. */
    private var honest = false

    private fun once(text: String, pkg: String, voice: String, rate: Float, pitch: Float, limits: Timeouts, live: Live?, penalize: Boolean, stopped: () -> Boolean,
                     start: Long = SystemClock.elapsedRealtime()): Wav.Audio? {
        val sr = limits.total; lost = false
        if (down(pkg, sr)) return null
        val limit = limits.base + text.length * limits.perChar
        val t = try { client(pkg, if (sr) minOf(limits.init, limit) else limits.init, stopped, penalize, sr) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); null } ?: return null
        runCatching { applyVoice(t, voice) }
        val f = File(dir(context), "u$id-${counter++ % 4}.wav")
        try {
            f.delete()
            t.setSpeechRate(rate)
            t.setPitch(pitch)
            val req = Ask("ruvoice-${SystemClock.elapsedRealtimeNanos()}", if (live == null) null else LinkedBlockingQueue())
            val q = req.heard; val done = req.done; pending = req
            var format: Format? = null; var given = false
            /** Все, что уже пришло; true - был звук. */
            fun take(): Boolean {
                var some = false
                while (true) when (val x = q?.poll() ?: return some) {
                    is Format -> format = x
                    is Range -> if (x.b < x.c && x.c <= text.length) live!!.word(x.b, x.a) else live!!.word(x.a, x.c)
                    is ByteArray -> format?.let { f -> Wav.pcm(x, f.format, f.channels)?.let { pcm -> live!!.part(pcm, f.rate); some = true; given = true } }
                }
            }
            if (t.synthesizeToFile(text, Bundle().apply { putString(MARK, "1") }, f, req.id) != TextToSpeech.SUCCESS) { broke(pkg, sr, penalize); lost = true; return null }
            var ask = 0L; var idle = 0; val asked = SystemClock.elapsedRealtime()
            var deadline = (if (sr) start else asked) + limit
            while (!done.await(20, TimeUnit.MILLISECONDS)) {
                if (take()) deadline = SystemClock.elapsedRealtime() + limit   // считает долго, но считает
                if (stopped()) { runCatching { t.stop() }; if (penalize && !given) cut(pkg, SystemClock.elapsedRealtime() - asked, limit, sr, req.begun); return null }
                val now = SystemClock.elapsedRealtime()
                // о том, что движок умер, система слушателю не говорит: молчит, а сам движок уже ничего не читает
                if (now > ask) {
                    ask = now + 1000
                    if (t.isSpeaking) { honest = true; idle = 0 }
                    else if (honest && ++idle > 1 && done.count > 0) { take(); broke(pkg, sr, penalize); lost = !given; return null }
                }
                if (now > deadline) {
                    if (penalize) { SileroTtsService.note("$tag: движок $pkg не ответил за $limit мс, $instead ${FAIL_PAUSE_MS / 1000} с"); fail(pkg, sr) }
                    shutdown(); return null
                }
            }
            take()
            // движок, от которого звука еще не было, может говорить сам, мимо нас: пусть замолчит
            if (!req.ok) { SileroTtsService.note("$tag: движок $pkg вернул ошибку"); if (penalize) fail(pkg, sr); if (!given && pkg !in heard) shutdown(); return null }
            brokenAt = 0
            if (given) { heard += pkg; return Wav.Audio(ShortArray(0), format!!.rate) }
            val a = Wav.parse(f.readBytes())
            if (a == null || a.pcm.isEmpty() && text.any { it.isLetterOrDigit() }) { SileroTtsService.note("$tag: движок $pkg ${if (a == null) "дал звук, который не разобрать" else "не дал звука"}"); if (pkg !in heard) mute(pkg, text); return null }
            heard += pkg
            live?.part?.invoke(a.pcm, a.sampleRate)
            return a
        } catch (e: InterruptedException) { runCatching { t.stop() }; Thread.currentThread().interrupt(); return null
        } catch (e: Exception) {
            Log.e(SileroModels.TAG, "$tag: сбой", e); shutdown(); return null
        } finally {
            pending = null
            f.delete()
        }
    }

    /** Подключиться заранее, ничего не говоря. */
    fun join(pkg: String, ms: Long) { held { client(pkg, ms, penalize = false) } }

    /** Не раньше этого времени (elapsedRealtime) говорить снова: DmitryTTS доводит остановку до своего звука через четверть секунды, и она
     * оборвала бы уже следующую фразу. */
    private var hushedUntil = 0L

    /** Движок [pkg] говорит [text] в динамик сам ([Prefs.fgAloud]); возвращаемся, когда договорил. [begun] - начал. false - прервал [stopped] или не
     * вышло: тогда минуту его не просим ([failed]). */
    fun aloud(text: String, pkg: String, voice: String, rate: Float, pitch: Float, limits: Timeouts, begun: () -> Unit, stopped: () -> Boolean): Boolean {
        waiting.incrementAndGet()
        try { while (!lock.tryLock(20, TimeUnit.MILLISECONDS)) if (stopped()) return false } finally { waiting.decrementAndGet() }
        try {
            val parts = Aloud.parts(text, rate); var i = 0
            var told = false; val tell = { if (!told) { told = true; begun() } }
            repeat(2) {   // связь оборвалась - с той же части еще раз
                val t = client(pkg, limits.init, stopped) ?: return false
                runCatching { applyVoice(t, voice) }; t.setSpeechRate(rate); t.setPitch(pitch)
                while (i < parts.size) { if (tell(t, parts[i], rate, limits, tell, stopped) ?: break) i++ else return false }
                if (i == parts.size) { brokenAt = 0; return true }
                broke(pkg, false, true)
            }
            fail(pkg); return false
        } catch (e: InterruptedException) { runCatching { tts?.stop() }; Thread.currentThread().interrupt(); return false
        } catch (e: Exception) { Log.e(SileroModels.TAG, "$tag: сбой", e); shutdown(); fail(pkg); return false
        } finally { pending = null; lock.unlock() }
    }

    /** Одна часть; null - связь оборвалась. */
    private fun tell(t: TextToSpeech, text: String, rate: Float, limits: Timeouts, begun: () -> Unit, stopped: () -> Boolean): Boolean? {
        fun now() = SystemClock.elapsedRealtime()
        fun hush(): Boolean { runCatching { t.stop() }; hushedUntil = now() + HUSH_MS; return false }
        while (now() < hushedUntil) { if (stopped()) return false; Thread.sleep(20) }
        val req = Ask("ruvoice-${SystemClock.elapsedRealtimeNanos()}", null); pending = req
        val from = now(); val limit = limits.base + (text.length * Aloud.SLOW_MS / rate).toLong()
        // не FLUSH: свое прежнее уже договорил, а лишняя остановка дошла бы до него посреди этой фразы
        if (t.speak(text, TextToSpeech.QUEUE_ADD, Bundle().apply { putString(MARK, "1") }, req.id) != TextToSpeech.SUCCESS) return null
        var ask = from + 1000; var idle = 0
        while (!req.done.await(20, TimeUnit.MILLISECONDS)) {
            if (req.begun) begun()
            if (stopped()) return hush()
            if (now() > ask) {
                ask = now() + 1000
                if (t.isSpeaking) { honest = true; idle = 0 } else if (honest && ++idle > 1 && req.done.count > 0) return null
            }
            if (now() - from > limit) { SileroTtsService.note("$tag: движок $ttsPkg не договорил за $limit мс, $instead ${FAIL_PAUSE_MS / 1000} с"); fail(ttsPkg); shutdown(); return false }
        }
        if (!req.ok) { SileroTtsService.note("$tag: движок $ttsPkg вернул ошибку"); fail(ttsPkg); shutdown(); return false }
        begun()
        // ответил быстрее, чем такое можно сказать: конца фразы он не ждет, и следующая легла бы поверх. Ждем сами
        if (now() - from < text.length * Aloud.FAST_MS / rate) { val until = from + (text.length * Aloud.CHAR_MS / rate).toLong(); while (now() < until) { if (stopped()) { shutdown(); return false }; Thread.sleep(20) } }
        return true
    }

    /** Прогрев при запуске сервиса, в фоне: холодный движок (Google TTS после перезапуска) подключается и грузит голос
     * секунды — срок чтеца на первой английской фразе он не проходил, и минуту английский читался по-русски.
     * Пришел запрос — прогрев ему уступает, подключение остается; не ответил — паузы после сбоя не ставим, фраза попробует сама. */
    fun warm(pkg: String, voice: String, limits: Timeouts = WARM) {
        if (waiting.get() > 0) return
        lock.lock()
        try { once(if (locales === ENGLISH) "a" else "а", pkg, voice, 1f, 1f, limits, null, false, { waiting.get() > 0 }) } finally { lock.unlock() }
    }

    /** Ответил "готово", а звука нет и не было: он играет его сам, и голос RuVoice звучал бы поверх него ("запели оба", 26.12.2026). Замолчит он
     * только без клиента: свой звук остановка чужого запроса не трогает. Больше не просим, пока его не выберут заново. */
    private fun mute(pkg: String, text: String) {
        shutdown()
        if (text.count { it.isLetter() } < 3) return   // прогрев одной буквой: может, ее он и не читает
        SileroTtsService.note("$tag: движок $pkg играет звук сам и не отдает его, $instead"); mutes += pkg
    }

    /** Движок недавно не ответил, и его пока не ждем. Без замка: спрашивают, пока он читает. [sr] - спрашивает чтец. */
    fun down(pkg: String, sr: Boolean) = pkg in mutes || failed(pkg, sr)
    /** То же без оглядки на то, отдает ли он звук. */
    fun failed(pkg: String, sr: Boolean = false) = pkg == failedPkg && SystemClock.elapsedRealtime() < if (sr) failedSrUntil else failedUntil

    /** null — забыть о сбое, для тестов. */
    @androidx.annotation.VisibleForTesting internal fun fail(pkg: String?, sr: Boolean = false) {
        if (pkg != failedPkg) failedUntil = 0
        failedPkg = pkg; unanswered = 0; brokenAt = 0; failedSrUntil = SystemClock.elapsedRealtime() + FAIL_PAUSE_MS; if (!sr) failedUntil = failedSrUntil
    }

    fun release() = held { shutdown() }

    private fun shutdown() {
        runCatching { tts?.shutdown() }
        joining?.let { joining = null; runCatching { it.tts.shutdown() } }
        tts = null; ttsPkg = null; ttsLang = null; appliedVoice = null; honest = false
    }

    companion object {
        private val ENGLISH = listOf(Locale.US, Locale.UK, Locale.ENGLISH)
        /** Книги ждут движок подольше: лучше английский с задержкой, чем транслитерация. */
        val BOOKS = Timeouts(init = 5_000, base = 10_000, perChar = 100)
        val WARM = Timeouts(init = 5_000, base = 5_000, perChar = 0)
        /** Экранный чтец ждать не может: не успел движок за [ms] + 20 мс на знак (настройка «Сколько ждать движок»,
         * Prefs.enSrTimeoutMs) с начала запроса, подключение клиента входит в этот срок, — фраза по-русски. */
        fun screenReader(ms: Int) = Timeouts(init = ms.toLong(), base = ms.toLong(), perChar = 20, total = true)
        /** После сбоя движка (не подключился, не ответил, ошибка) столько не ждём его вовсе. */
        const val FAIL_PAUSE_MS = 60_000L
        private const val HUSH_MS = 400L
        /** Движки, которые звука не отдают ([mute]): одни на все клиенты процесса. */
        private val mutes: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
        /** А эти хоть раз отдали: пустой ответ у них случайный. */
        private val heard: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
        fun silent(pkg: String) = pkg in mutes
        /** Его выбрали или проверяют заново: и минуту после сбоя не ждем. */
        fun unmute(pkg: String) { mutes -= pkg; heard -= pkg; synchronized(whole) { whole.values.toList() }.forEach { if (it.failedPkg == pkg) it.fail(null) } }
        /** Пометка запроса к другому движку. Пришла к нам самим - круг, читать не надо. */
        const val MARK = "ruvoice.other"
        const val SR_TIMEOUT_DEFAULT = 2_500
        const val SR_TIMEOUT_MIN = 500
        const val SR_TIMEOUT_MAX = 10_000

        // голоса Google и многих других: en-us-x-iol-local, en-gb-x-rjs-network
        private val voiceNameRe = Regex("([a-z]{2,3})-([a-z]{2,3})-x-([a-z0-9]+)(?:-(?:local|network))?")

        /** Имя голоса для человека и TalkBack: «Английский (США), голос iol». Язык — из [locale], иначе из
         * имени; имя не по шаблону остаётся как есть («Английский (США), голос Alex»). */
        fun voiceTitle(name: String, locale: Locale?, display: Locale, word: String): String {
            val m = voiceNameRe.matchEntire(name.lowercase())
            val loc = locale ?: m?.let { Locale(it.groupValues[1], it.groupValues[2].uppercase()) }
            val id = m?.groupValues?.get(3) ?: name
            val lang = loc?.getDisplayName(display)?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
            return if (lang == null) id else "$lang, $word $id"
        }

        /** Офлайн-голос вместо сетевого по умолчанию: того же языка и страны, что выставлен клиенту, иначе
         * американский, иначе любой английский; null — офлайн-голосов нет. */
        fun pickOffline(voices: List<VoiceInfo>, lang: Locale?): VoiceInfo? {
            val off = voices.filter { it.offline }.sortedBy { it.name }
            return off.firstOrNull { lang != null && it.locale.language == lang.language && it.locale.country == lang.country }
                ?: off.firstOrNull { it.locale.country == "US" } ?: off.firstOrNull()
        }

        /** Движок, который предлагаем в диалоге включения, пока пользователь ничего не выбрал. */
        const val GOOGLE = "com.google.android.tts"
        private const val ENGINES_TTL_MS = 30_000L

        @Volatile private var instance: EnglishProxy? = null
        /** Клиент сервиса синтеза. */
        fun shared(context: Context): EnglishProxy =
            instance ?: synchronized(this) { instance ?: EnglishProxy(context.applicationContext).also { instance = it } }
        private val ids = java.util.concurrent.atomic.AtomicInteger()
        /** Папка WAV; при первом обращении за процесс пустая: файлы, брошенные убитым процессом, удаляем, пока своих нет. */
        private fun dir(context: Context): File = synchronized(this) {
            File(context.cacheDir, "en").apply { mkdirs(); if (!cleaned) { cleaned = true; listFiles()?.forEach { it.delete() } } }
        }
        @androidx.annotation.VisibleForTesting internal var cleaned = false
        @Volatile private var playerInstance: EnglishProxy? = null
        /** Прокси книги плеера: synth под замком экземпляра, и фраза экранного чтеца не ждет английский кусок книги. */
        fun player(context: Context): EnglishProxy =
            playerInstance ?: synchronized(this) { playerInstance ?: EnglishProxy(context.applicationContext).also { playerInstance = it } }
        /** Отдельный клиент (настройки): после дела — release(). */
        fun create(context: Context): EnglishProxy = EnglishProxy(context.applicationContext)
        /** То же для всего текста на языке [lang]. */
        fun create(context: Context, lang: Locale): EnglishProxy = EnglishProxy(context.applicationContext, listOf(lang, Locale(lang.language)))

        private val whole = HashMap<String, EnglishProxy>()
        /** Клиент, которым чужой движок читает весь текст на языке [lang]: у книги плеера ([player]) свой, как и у английского. */
        fun foreign(context: Context, lang: Locale, player: Boolean): EnglishProxy =
            synchronized(whole) { whole.getOrPut("${lang.language} $player") { create(context, lang) } }
        /** Книгу закрыли: клиенты плеера больше не нужны. */
        fun releasePlayer(context: Context) { player(context).release(); releaseForeign(true) }
        /** Движок, который читает весь текст вместо голоса RuVoice; null - переключатель выключен или движка нет. Тот, что играет звук сам
         * ([Prefs.fgAloud]), читает только книгу плеера в динамик: о нем спрашивают с [aloud]. */
        fun reader(context: Context, prefs: Prefs, aloud: Boolean = false): Engine? = if (prefs.fgOn && (aloud || !prefs.fgAloud)) chosen(context, prefs.fgEngine) else null
        /** Закрыть клиентов чужого движка: книги плеера или сервиса. */
        fun releaseForeign(player: Boolean) = synchronized(whole) { whole.filterKeys { it.endsWith(" $player") }.values.toList() }.forEach { it.release() }

        /** То же обоим, в фоне: замок держит тот, кто сейчас читает. */
        fun releaseLater() = Thread { releaseForeign(true); releaseForeign(false) }.start()

        private var enginesAt = 0L
        private var enginesCache: List<Engine> = emptyList()

        /** Установленные движки синтеза, кроме нас самих (иначе запрос ушёл бы по кругу). Android 11+
         * видит их через <queries> в манифесте. Кэш на 30 с: TalkBack шлёт запрос на каждый жест. */
        fun engines(context: Context): List<Engine> = synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            if (enginesAt != 0L && now - enginesAt < ENGINES_TTL_MS) return enginesCache
            val pm = context.packageManager
            enginesCache = runCatching {
                pm.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
                    .mapNotNull { it.serviceInfo }
                    .filter { it.packageName != context.packageName }
                    .map { Engine(it.packageName, it.loadLabel(pm).toString()) }
                    .distinctBy { it.pkg }
            }.getOrDefault(emptyList())
            enginesAt = now
            enginesCache
        }

        /** Сбросить кэш списка — после выбора движка в настройках. */
        fun forget() = synchronized(this) { enginesAt = 0L }

        /** Движок, которому пользователь разрешил отдавать текст, если он всё ещё установлен; иначе null —
         * английский читается по-русски. На другой движок молча не переходим: текст ушёл бы без согласия. */
        fun chosen(context: Context, pkg: String): Engine? =
            if (pkg.isEmpty()) null else engines(context).firstOrNull { it.pkg == pkg }

        /** Что предложить в диалоге включения: выбранный, иначе Google, иначе первый установленный. */
        fun suggest(context: Context, pkg: String): Engine? {
            val all = engines(context)
            return all.firstOrNull { it.pkg == pkg } ?: all.firstOrNull { it.pkg == GOOGLE } ?: all.firstOrNull()
        }
    }
}
