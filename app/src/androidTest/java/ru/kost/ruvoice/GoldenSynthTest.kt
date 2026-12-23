package ru.kost.ruvoice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.TtsSpan
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Эталон звука и подсветки сервиса (план «Ядро синтеза»): набор фраз x настройки через synthesizeToFile, по строке
 * `case\tsha256 PCM\tбайт PCM\tframe:start-end,…\tcache=1|0` на фразу (cache — звук отдан из кэша фраз, по журналу сервиса). `-e golden record` пишет files/golden/golden.tsv,
 * `compare` требует совпадения байт в байт, `tolerant` — ranges start-end точно, длина звука и frame в пределах 1 %.
 * Без `-e golden` golden() пропускается (prefetchUsedForQueuedChunk идёт всегда и так же прячет prefs). Prefs «ruvoice» и «ruvoice_profiles» до теста лежат в files/golden/prefs-backup.json
 * и возвращаются в @After (или в начале следующего прогона, если этот убили).
 * Во время прогона движком RuVoice больше никто не должен пользоваться (читалки, экранный чтец, настройки): чужой запрос
 * сдвинет общий lastAudioAt, кэш фраз и журнал, и эталон разойдётся.
 */
@RunWith(AndroidJUnit4::class)
class GoldenSynthTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val live = ctx.getSharedPreferences("ruvoice", Context.MODE_PRIVATE)
    private val store = ctx.getSharedPreferences("ruvoice_profiles", Context.MODE_PRIVATE)
    private val dir = File(ctx.filesDir, "golden")
    private val backup = File(dir, "prefs-backup.json")
    private val goldenFile = File(dir, "golden.tsv")
    private val mode = InstrumentationRegistry.getArguments().getString("golden")
    /** `-e dicts other`: в словари нарочно добавили строки, которых в примерах нет, - звук обязан остаться прежним. */
    private val otherDicts = InstrumentationRegistry.getArguments().getString("dicts") == "other"

    /** Копия ServiceSmokeTest.text (там поле private). */
    private val TEXT = "Поздним вечером старый смотритель запер тяжёлые ворота. На двери висел замок, а на холме стоял замок! " +
        "В 1917 году было 3 события.\nТы придёшь завтра, правда? Пойдём в кино или останемся дома?"
    private val LONG_FIRST = "Поздним вечером, когда над рекой уже сгустился холодный туман, старый смотритель медленно запер " +
        "тяжёлые ворота и долго стоял у ограды. Потом он ушёл в дом."
    private val EDIT = "https://ya.ru, Окно редактирования, Поиск"
    private val SSML = "<speak>Раз <break time=\"500ms\"/> два <prosody rate=\"slow\">три</prosody>.</speak>"

    /** [caller] — кем сервис сочтёт запрос (ScreenReaders.selfAs); [rate] — темп клиента (setSpeechRate);
     * [voice] — голос запроса через setVoice (голос движка "<voice>-ru", голос модели, не пака), null — голос по умолчанию. */
    private class Case(val name: String, val texts: List<CharSequence>, val continuous: Boolean = false,
                       val caller: ScreenReaders.Caller? = null, val rate: Float = 1f, val voice: String? = null,
                       val setup: Prefs.() -> Unit = {})

    private val srCaller = ScreenReaders.Caller("ru.kost.golden.sr", "golden", true)
    /** Известный пакет, не экранный чтец: книжная ветка, но caller не null (rememberCaller). */
    private val readerCaller = ScreenReaders.Caller("ru.kost.golden.reader", "golden reader", false)
    /** Темп, высота и громкость книг и чтеца разные и не 1: перепутанные prefs.rate/srRate и т. п. меняют звук. */
    private val tempo: Prefs.() -> Unit = { rate = 1.4f; pitch = 1.15f; volume = 1.5f; srRate = 1.8f; srPitch = 0.9f; srVolume = 0.7f }

    private val cases = listOf(
        Case("book_plain", listOf(TEXT)),
        Case("book_pauses", listOf(TEXT)) { sentencePauseMs = 400; paragraphPauseMs = 800 },
        Case("book_pause_min", listOf(TEXT)) { sentencePauseMs = 400; setRule("pause_min", true) },
        // pause_min по умолчанию включён: пара к book_pause_min с ним выключенным
        Case("book_pause_min_off", listOf(TEXT)) { sentencePauseMs = 400; setRule("pause_min", false) },
        Case("book_lead_in_off", listOf("Короткая фраза.")) { setRule("lead_in", false) },
        // у TEXT первое предложение короче FAST_START_LEN — fast_start ничего не режет, звук как у book_plain
        Case("book_fast_start_on", listOf(TEXT)) { setRule("fast_start", true) },
        // первое предложение 134 символа, длиннее FAST_START_LEN: fast_start режет его по запятой после «туман»
        // (SileroTtsService.fastStart), без правила оно идёт одним сегментом
        Case("book_fast_start_cut", listOf(LONG_FIRST)) { setRule("fast_start", true) },
        Case("book_fast_start_cut_off", listOf(LONG_FIRST)),
        Case("book_ttsspan", listOf(SpannableString("Звоните 89161234567 сейчас.").apply {
            val s = toString().indexOf("89161234567")
            setSpan(TtsSpan.TelephoneBuilder().setNumberParts("8 916 123-45-67").build(), s, s + 11, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        })),
        // голос реплик действует только при включённой прямой речи (Prefs.rules: без quote_on правило speech выключено)
        Case("book_quote", listOf("— Привет, — сказал он. — Как дела?\nОна молчала.")) { quoteOn = true; quoteVoice = "aidar"; quoteRate = 1.3f; quotePitch = 0.9f },
        Case("book_ssml", listOf(SSML)) { setRule("ssml", true) },
        Case("book_ssml_off", listOf(SSML)) { setRule("ssml", false) },
        Case("book_pause_marker", listOf("Первое.{pause:700} Второе.")),
        Case("book_numbers", listOf("В 1917 г. т. е. 3,5 км/ч, ул. Ленина, д. 5.")),
        Case("book_cache", listOf("Да.", "Да.")),
        // второй из кэша сразу за первым: без lead_in, тишина в начале срезана (pause_min при continuous, playHit/leadCut)
        Case("book_cache_continuous", listOf("Да.", "Да."), continuous = true) { sentencePauseMs = 400 },
        // голос запроса (setVoice) главнее prefs.voice = xenia; пара — book_cache_1
        Case("book_voice_request", listOf("Да."), voice = "aidar"),
        // en_proxy_books при невыбранном движке: английский по-русски, звук как у book_plain
        Case("book_en_proxy_no_engine", listOf(TEXT)) { setRule("en_proxy_books", true) },
        // темп клиента 1,2 и свои темп, высота, громкость книг; пара — book_plain
        Case("book_tempo", listOf(TEXT), rate = 1.2f, setup = tempo),
        // известный пакет, не чтец: те же настройки, должен совпасть с book_tempo (книжные, не sr*)
        Case("book_known_caller", listOf(TEXT), caller = readerCaller, rate = 1.2f, setup = tempo),
        Case("book_continuous", listOf("Раз.", "Два."), continuous = true) { sentencePauseMs = 400; setRule("pause_min", true) },
        Case("sr_letter", listOf("Б"), caller = srCaller),
        Case("sr_phrase", listOf("Кнопка Назад", "Кнопка Назад"), caller = srCaller),
        Case("sr_pauses_off", listOf(TEXT), caller = srCaller) { setRule("sr_pauses_off", true) },
        // sr_pauses_off по умолчанию включён: пара с паузами предложения и абзаца у чтеца
        Case("sr_pauses_on", listOf(TEXT), caller = srCaller) { setRule("sr_pauses_off", false) },
        // темп, высота, громкость чтеца (sr*), книжные при этом другие; пара — sr_pauses_off
        Case("sr_tempo", listOf(TEXT), caller = srCaller, rate = 1.2f, setup = tempo),
        // поле ввода (sr_edit_field, Rules.editField): ссылка как написана. sr_link_word вкл, иначе ссылка у чтеца и так
        // читается как написана и правило звук не меняет. Пары — без слова роли и с выключенным правилом
        Case("sr_edit_field", listOf(EDIT), caller = srCaller) { setRule("sr_link_word", true) },
        Case("sr_edit_field_off", listOf(EDIT), caller = srCaller) { setRule("sr_link_word", true); setRule("sr_edit_field", false) },
        Case("sr_edit_field_nomarker", listOf("https://ya.ru, Поиск"), caller = srCaller) { setRule("sr_link_word", true) },
    )

    @Before fun save() {
        if (backup.exists()) restoreBackup() // прошлый прогон убили посреди
        dir.mkdirs()
        backup.writeText(JSONObject().put("ruvoice", dump(live)).put("ruvoice_profiles", dump(store)).toString())
    }

    @After fun restore() {
        ScreenReaders.selfAs = null
        if (backup.exists()) restoreBackup()
        backup.delete()
    }

    @Test fun golden() {
        assumeTrue("эталон только с -e golden record|compare|tolerant", mode != null)
        assertTrue("-e golden record|compare|tolerant, а не $mode", mode in setOf("record", "compare", "tolerant"))
        assertFalse("выключите экранный чтец на время эталона", ScreenReaders.anyActive(ctx))
        Prefs(ctx) // системные списки ставятся при первом Prefs после установки APK — до отпечатка
        val fp = dictsFingerprint()
        val expected = if (mode == "record") null else {
            assertTrue("нет эталона, сначала record", goldenFile.exists())
            val lines = goldenFile.readLines().filter { it.isNotBlank() }
            if (!otherDicts) assertEquals("словари менялись после записи эталона: перезаписать эталон на теге synth-core-base",
                lines.first(), "#dicts\t$fp")
            lines.drop(1).associate { l -> l.substringBefore('\t') to l }
        }
        prepare(cases.first())
        val ready = CountDownLatch(1); var status = -1
        val tts = TextToSpeech(ctx, { s -> status = s; ready.countDown() }, "ru.kost.ruvoice")
        val rows = ArrayList<String>()
        try {
            assertTrue("engine bind timeout", ready.await(60, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, status)
            assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, tts.setLanguage(Locale("ru", "RU")))
            tts.setSpeechRate(1f); tts.setPitch(1f)
            for (c in cases) {
                prepare(c)
                tts.setSpeechRate(c.rate)
                if (c.voice != null) tts.voice = tts.voices.firstOrNull { it.name == "${c.voice}-ru" }
                    ?: error("нет голоса ${c.voice}: ${tts.voices.map { it.name }}")
                c.texts.forEachIndexed { i, text ->
                    // тишина lead_in и срез pause_min зависят от того, шёл ли звук последние LEAD_GAP_MS
                    if (!c.continuous || i == 0) Thread.sleep(3000)
                    val name = if (c.texts.size > 1) "${c.name}_${i + 1}" else c.name
                    rows += "$name\t" + synth(tts, text, name)
                    Log.i("RuVoiceTest", "golden ${rows.last()}")
                }
                if (c.voice != null) tts.setLanguage(Locale("ru", "RU")) // обратно голос из настроек
                c.caller?.let { who -> assertTrue("${c.name}: ${who.pkg} не в recentCallers",
                    Prefs(ctx).recentCallers().any { it.first.pkg == who.pkg }) }
            }
        } finally { tts.shutdown() }
        val out = "#dicts\t$fp\n" + rows.joinToString("\n") + "\n"
        if (expected == null) { goldenFile.writeText(out); return }
        File(dir, "last.tsv").writeText(out)
        val diffs = ArrayList<String>()
        val got = rows.associateBy { it.substringBefore('\t') }
        for (k in expected.keys - got.keys) diffs += "$k: нет в прогоне"
        for ((k, row) in got) {
            val e = expected[k] ?: run { diffs += "$k: нет в эталоне"; null } ?: continue
            if (mode == "compare") { if (e != row) diffs += "$k: эталон [$e], сейчас [$row]" }
            else tolerantDiff(e, row)?.let { diffs += "$k: $it" }
        }
        assertTrue("расхождения с эталоном ($mode), прогон в files/golden/last.tsv:\n" + diffs.joinToString("\n"), diffs.isEmpty())
    }

    /** Те же книжные случаи через задачу плеера (своя тройка моделей): звук и подсветка байт в байт как в эталоне сервиса.
     * Случаи чтеца не берем: у плеера правил чтеца нет. Кэша фраз у плеера нет (звук тот же, колонка cache не сверяется),
     * fast_start он не применяет: book_fast_start_cut сверяем с book_fast_start_cut_off. */
    @Test fun goldenPlayer() {
        assumeTrue("звук плеера сверяем только с -e golden compare", mode == "compare")
        assertFalse("выключите экранный чтец на время эталона", ScreenReaders.anyActive(ctx))
        Prefs(ctx)
        assertTrue("нет эталона, сначала record", goldenFile.exists())
        val lines = goldenFile.readLines().filter { it.isNotBlank() }
        if (!otherDicts) assertEquals("словари менялись после записи эталона", lines.first(), "#dicts\t${dictsFingerprint()}")
        val expected = lines.drop(1).associate { l -> l.substringBefore('\t') to l.substringAfter('\t').substringBeforeLast('\t') }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val diffs = ArrayList<String>(); var n = 0
        try {
            for (c in cases) {
                if (c.caller?.auto == true) continue
                prepare(c)
                var clock = AudioClock()
                c.texts.forEachIndexed { i, text ->
                    if (!c.continuous) clock = AudioClock()
                    val name = (if (c.name == "book_fast_start_cut") "book_fast_start_cut_off" else c.name) + if (c.texts.size > 1) "_${i + 1}" else ""
                    val pcm = java.io.ByteArrayOutputStream(); val ranges = ArrayList<String>(); var done = 0
                    val sink = object : Sink {
                        override fun start(sampleRate: Int) = true
                        override fun audio(pcm: ShortArray): Boolean { out(ru.kost.ruvoice.audio.Pcm.toBytes(pcm)); return true }
                        private fun out(b: ByteArray) { pcm.write(b); clock.lastAudioAt = System.currentTimeMillis() }
                        override fun silence(samples: Int): Boolean { out(ByteArray(samples * 2)); return true }
                        override fun range(sample: Long, start: Int, end: Int) { ranges += "$sample:$start-$end" }
                        override fun done() { done++ }
                        override fun error(code: Int) { diffs += "$name: ошибка $code" }
                    }
                    SynthJob(ctx, null, pool, clock).run(SynthRequest(text, c.voice?.let { "$it-ru" }, null, Math.round(c.rate * 100), 100,
                        android.os.Process.myUid(), null, player = true), sink)
                    if (done != 1) diffs += "$name: done $done"
                    val got = "${hex(MessageDigest.getInstance("SHA-256").digest(pcm.toByteArray()))}\t${pcm.size()}\t${ranges.joinToString(",")}"
                    if (got != expected[name]) diffs += "$name: эталон [${expected[name]}], плеер [$got]"
                    n++
                }
            }
        } finally { pool.shutdownNow() }
        Log.i("RuVoiceTest", "golden плеер: $n фраз, расхождений ${diffs.size}")
        assertTrue("расхождения плеера с эталоном:\n" + diffs.joinToString("\n"), diffs.isEmpty())
    }

    /** Заготовка следующего куска: QUEUE_ADD идёт прямо в binder обёртки (in-process TextToSpeech получает локальный stub
     * и обёртку не видит, см. BinderWrapTest.inProcessGetsLocalStub). Второй кусок обязан взять заготовку. */
    @Test fun prefetchUsedForQueuedChunk() {
        assertFalse("выключите экранный чтец на время теста", ScreenReaders.anyActive(ctx))
        Prefs(ctx)
        prepare(Case("prefetch", emptyList()) { setRule("prefetch", true) })
        val got = CountDownLatch(1); var binder: IBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName?, b: IBinder?) { binder = b; got.countDown() }
            override fun onServiceDisconnected(n: ComponentName?) {}
        }
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(ctx.packageName)
        assertTrue(ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE))
        try {
            assertTrue("bind timeout", got.await(60, TimeUnit.SECONDS))
            Thread.sleep(3000)
            val seq = SileroTtsService.journalSeq()
            val callingApp = Binder()
            // новые на каждый прогон и длиннее PhraseCache.MAX_TEXT: готовая фраза из кэша подменила бы заготовку
            val n = System.currentTimeMillis() % 1_000_000
            val texts = listOf("Первый кусок книги под номером $n, довольно длинный, чтобы заготовка следующего за ним успела посчитаться.",
                "Второй кусок книги под номером $n идёт сразу следом, и начать его движок обязан с готовой заготовки.")
            for (t in texts) assertTrue(t, t.length > PhraseCache.MAX_TEXT)
            texts.forEachIndexed { i, t -> speak(binder!!, callingApp, t, "prefetch_$i") }
            var log = emptyList<String>()
            val end = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < end) {
                log = SileroTtsService.journalSince(seq)
                if (log.count { " запрос " in it } >= 2) break
                Thread.sleep(200)
            }
            val text = log.joinToString("\n")
            assertEquals("не дождались двух запросов:\n$text", 2, log.count { " запрос " in it })
            assertTrue("нет строки заготовки:\n$text", log.any { "заготовка ${texts[1].length} симв." in it })
            assertTrue("второй кусок не из заготовки:\n$text", log.any { " запрос ${texts[1].length} симв." in it && ", из заготовки " in it })
        } finally { ctx.unbindService(conn) }
    }

    /** Как ITextToSpeechService.Stub.Proxy.speak: (IBinder, CharSequence, int, Bundle, String). */
    private fun speak(b: IBinder, callingApp: IBinder, text: String, id: String) {
        val p = Parcel.obtain(); val r = Parcel.obtain()
        try {
            p.writeInterfaceToken("android.speech.tts.ITextToSpeechService"); p.writeStrongBinder(callingApp)
            p.writeInt(1); TextUtils.writeToParcel(text, p, 0)
            p.writeInt(TextToSpeech.QUEUE_ADD)
            p.writeInt(1); Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }.writeToParcel(p, 0)
            p.writeString(id)
            assertTrue(b.transact(IBinder.FIRST_CALL_TRANSACTION, p, r, 0))
            r.readException()
            assertEquals(TextToSpeech.SUCCESS, r.readInt())
        } finally { p.recycle(); r.recycle() }
    }

    /** Prefs «ruvoice» по умолчанию плюс настройки случая; метки установки системных списков остаются, иначе каждый
     * Prefs() переписывал бы списки заново (а «Имена» воскрешал). Кэш фраз пустой. */
    private fun prepare(c: Case) {
        restorePrefs(live, live.all.filterKeys { it == "system_dicts_at" || it == "names_dict_made" })
        Prefs(ctx).apply {
            voice = "xenia"; setRule("en_proxy_books", false); setRule("en_proxy_sr", false)
            c.setup(this)
        }
        ScreenReaders.selfAs = c.caller
        SileroTtsService.phrases.clear(); SileroTtsService.phrases.clearDisk()
    }

    /** sha256 PCM без 44 байт заголовка WAV, байт PCM, подсветка `frame:start-end` через запятую. */
    private fun synth(tts: TextToSpeech, text: CharSequence, id: String): String {
        val ranges = ArrayList<String>(); val done = CountDownLatch(1); var errors = 0
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.countDown() }
            @Deprecated("") override fun onError(id: String?) { errors++; done.countDown() }
            override fun onError(id: String?, code: Int) { errors++; done.countDown() }
            // при synthesizeToFile аргументы приходят как (frame, start, end), не в порядке документации (start, end, frame):
            // на A32 для «Поздним» первым шло 15600, потом 0 и 7
            override fun onRangeStart(id: String?, frame: Int, start: Int, end: Int) { synchronized(ranges) { ranges += "$frame:$start-$end" } }
        })
        val f = File(ctx.cacheDir, "golden_$id.wav")
        val seq = SileroTtsService.journalSeq()
        assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile(text, Bundle(), f, id))
        assertTrue("synth timeout $id", done.await(300, TimeUnit.SECONDS))
        assertEquals("ошибка синтеза $id", 0, errors)
        val bytes = f.readBytes(); f.delete()
        val pcm = bytes.copyOfRange(44, bytes.size)
        // итоговая строка «запрос …» пишется сразу после callback.done(), onDone может прийти раньше неё
        var end: String? = null
        for (k in 0 until 50) { end = SileroTtsService.journalSince(seq).lastOrNull { " запрос " in it }; if (end != null) break; Thread.sleep(100) }
        assertNotNull("нет строки «запрос» в журнале для $id", end)
        val cache = if ("из кэша" in end!!) 1 else 0
        return "${hex(MessageDigest.getInstance("SHA-256").digest(pcm))}\t${pcm.size}\t${synchronized(ranges) { ranges.joinToString(",") }}\tcache=$cache"
    }

    /** null — в допуске: ranges start-end и cache точно, длина PCM и frame в пределах 1 %. */
    private fun tolerantDiff(e: String, g: String): String? {
        if (e.substringAfterLast('\t') != g.substringAfterLast('\t')) return "эталон ${e.substringAfterLast('\t')}, сейчас ${g.substringAfterLast('\t')}"
        val (eb, er) = e.split('\t').let { it[2].toLong() to parseRanges(it.getOrElse(3) { "" }) }
        val (gb, gr) = g.split('\t').let { it[2].toLong() to parseRanges(it.getOrElse(3) { "" }) }
        fun near(a: Long, b: Long) = Math.abs(a - b) <= a / 100
        if (!near(eb, gb)) return "байт PCM $eb, сейчас $gb"
        if (er.map { it.second } != gr.map { it.second }) return "ranges эталон [${er.joinToString { it.second }}], сейчас [${gr.joinToString { it.second }}]"
        er.zip(gr).firstOrNull { (a, b) -> !near(a.first, b.first) }?.let { (a, b) -> return "frame у ${a.second}: ${a.first}, сейчас ${b.first}" }
        return null
    }

    private fun parseRanges(s: String) = s.split(',').filter { it.isNotEmpty() }.map { it.substringBefore(':').toLong() to it.substringAfter(':') }

    /** sha1 путей (от filesDir/dicts) и содержимого всех файлов под filesDir/dicts по порядку путей: время правки не в счёт. */
    private fun dictsFingerprint(): String {
        val md = MessageDigest.getInstance("SHA-1")
        val root = File(ctx.filesDir, "dicts")
        root.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { md.update(it.relativeTo(root).path.toByteArray()); md.update(it.readBytes()) }
        return hex(md.digest())
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Prefs как JSON с типами: ключ → [тип, значение строкой или массивом]. */
    private fun dump(p: SharedPreferences) = JSONObject().apply {
        for ((k, v) in p.all) put(k, when (v) {
            is String -> JSONArray().put("s").put(v); is Int -> JSONArray().put("i").put(v.toString())
            is Long -> JSONArray().put("l").put(v.toString()); is Float -> JSONArray().put("f").put(v.toString())
            is Boolean -> JSONArray().put("b").put(v.toString())
            is Set<*> -> JSONArray().put("set").put(JSONArray(v.map { it.toString() }))
            else -> continue
        })
    }

    private fun load(o: JSONObject): Map<String, Any> = o.keys().asSequence().associateWith { k ->
        val a = o.getJSONArray(k)
        when (a.getString(0)) {
            "i" -> a.getString(1).toInt(); "l" -> a.getString(1).toLong(); "f" -> a.getString(1).toFloat()
            "b" -> a.getString(1).toBoolean()
            "set" -> a.getJSONArray(1).let { s -> (0 until s.length()).map { s.getString(it) }.toSet() }
            else -> a.getString(1)
        }
    }

    private fun restoreBackup() {
        val o = JSONObject(backup.readText())
        restorePrefs(live, load(o.getJSONObject("ruvoice")))
        restorePrefs(store, load(o.getJSONObject("ruvoice_profiles")))
    }
}
