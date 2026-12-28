package ru.kost.ruvoice

import ru.kost.ruvoice.player.BooksFile
import ru.kost.ruvoice.player.OwnLines
import ru.kost.ruvoice.player.PlayerService
import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import ru.kost.ruvoice.text.English
import ru.kost.ruvoice.text.Replacements
import ru.kost.ruvoice.text.Rules

/** Паузы (мс) и высота голоса: общие ([Prefs.tone]) или свои у книг (PlayerPrefs.tone). */
data class Tone(val sentenceMs: Int, val paragraphMs: Int, val commaMs: Int, val dashMs: Int, val pitch: Float)

class Prefs(private val context: Context) {
    private val p = context.getSharedPreferences("ruvoice", Context.MODE_PRIVATE)
    var voice: String get() = p.getString("voice", "xenia")!!; set(v) = p.edit().putString("voice", v).apply()
    var sampleRate: Int get() = p.getInt("sr", 48000); set(v) = p.edit().putInt("sr", v).apply()
    /** Лишний ноль в поле паузы (или в файле настроек) оставил бы читалку молчать минутами. */
    private fun pause(key: String, usual: Int) = p.getInt(key, usual).coerceIn(0, MAX_PAUSE_MS)
    var sentencePauseMs: Int get() = pause("pause_sentence", 0); set(v) = p.edit().putInt("pause_sentence", v).apply()
    var paragraphPauseMs: Int get() = pause("pause_paragraph", 300); set(v) = p.edit().putInt("pause_paragraph", v).apply()
    var commaPauseMs: Int get() = pause("pause_comma", 100); set(v) = p.edit().putInt("pause_comma", v).apply()
    var dashPauseMs: Int get() = pause("pause_dash", 150); set(v) = p.edit().putInt("pause_dash", v).apply()
    var idleMinutes: Int get() = p.getInt("idle_min", 5); set(v) = p.edit().putInt("idle_min", v).apply()
    /** Выгружать модели по простою; выключено — держать в памяти, пока жив сервис. */
    var idleOn: Boolean get() = p.getBoolean("idle_on", true); set(v) = p.edit().putBoolean("idle_on", v).apply()
    /** Движок для английских кусков (правила en_proxy_*): тот, что пользователь выбрал или подтвердил в диалоге
     * включения; пустая строка — не выбран, английский читается по-русски (EnglishProxy.chosen). В "prefs" экспорта
     * не идёт, но свой у каждого профиля и с ним — в файле: на телефоне без этого движка английский читается
     * по-русски, на другой движок молча не переходим. */
    var enEngine: String get() = p.getString("en_engine", "")!!; set(v) = p.edit().putString("en_engine", v).apply()
    /** Голос движка для английского (Voice.getName()); пустая строка — голос движка по умолчанию. */
    var enVoice: String get() = p.getString("en_voice", "")!!; set(v) = p.edit().putString("en_voice", v).apply()
    /** С какого числа английских слов подряд внутри русского текста отдавать их другому движку (1–10):
     * книги и приложения — [enMinWords], экранный чтец — [enMinWordsSr]. */
    var enMinWords: Int get() = p.getInt("en_min_words", English.MIN_WORDS); set(v) = p.edit().putInt("en_min_words", v).apply()
    var enMinWordsSr: Int get() = p.getInt("en_min_words_sr", English.MIN_WORDS); set(v) = p.edit().putInt("en_min_words_sr", v).apply()
    /** Поправка темпа и громкости английского поверх общих (0,5–2): «×1» у двух движков звучит по-разному.
     * Громкость ещё и выравнивается к Silero сама (Pcm.matchGain), это — сверху. */
    /** Сколько экранный чтец ждёт звук от движка для английского, мс; не дождался — фраза по-русски. */
    /** Фразы, по которым запрос чтеца узнаётся как поле ввода (правило sr_edit_field), по строке. */
    var srEditMarkers: String get() = p.getString("sr_edit_markers", Rules.EDIT_FIELD_MARKERS)!!; set(v) = p.edit().putString("sr_edit_markers", v).apply()
    /** Что говорить после слов заглавными (правило caps_note). */
    var capsNote: String get() = p.getString("caps_note", Rules.CAPS_NOTE_DEFAULT)!!
        set(v) = p.edit().putString("caps_note", phrase(v).ifBlank { Rules.CAPS_NOTE_DEFAULT }).apply()
    /** Что говорить после слова с заглавными внутри (правило caps_part); `*` - сами буквы. */
    var capsPart: String get() = p.getString("caps_part", Rules.CAPS_PART_DEFAULT)!!
        set(v) = p.edit().putString("caps_part", phrase(v).ifBlank { Rules.CAPS_PART_DEFAULT }).apply()
    /** Что говорить вместо кавычек (правило quote_note); пусто - об этой кавычке молчать. */
    var quoteOpen: String get() = p.getString("quote_open", Rules.QUOTE_OPEN_DEFAULT)!!; set(v) = p.edit().putString("quote_open", phrase(v)).apply()
    var quoteClose: String get() = p.getString("quote_close", Rules.QUOTE_CLOSE_DEFAULT)!!; set(v) = p.edit().putString("quote_close", phrase(v)).apply()
    /** То же о скобках (правило bracket_note). */
    var bracketOpen: String get() = p.getString("bracket_open", Rules.BRACKET_OPEN_DEFAULT)!!; set(v) = p.edit().putString("bracket_open", phrase(v)).apply()
    var bracketClose: String get() = p.getString("bracket_close", Rules.BRACKET_CLOSE_DEFAULT)!!; set(v) = p.edit().putString("bracket_close", phrase(v)).apply()
    private fun phrase(v: String) = v.replace(Regex("\\s+"), " ").trim().trim(',', '.', ' ').take(60)
    var enSrTimeoutMs: Int get() = p.getInt("en_sr_timeout", EnglishProxy.SR_TIMEOUT_DEFAULT); set(v) = p.edit().putInt("en_sr_timeout", v).apply()
    var enRate: Float get() = p.getFloat("en_rate", 1f); set(v) = p.edit().putFloat("en_rate", v).apply()
    /** Высота английского поверх высоты приложения (0,5–2); общий ползунок высоты на английский не действует. */
    var enPitch: Float get() = p.getFloat("en_pitch", 1f); set(v) = p.edit().putFloat("en_pitch", v).apply()
    var enVolume: Float get() = p.getFloat("en_volume", 1f); set(v) = p.edit().putFloat("en_volume", v).apply()
    /** Весь текст читает другой движок [fgEngine] голосом [fgVoice] ("" - голос движка), прямую речь - [fgQuoteVoice] ("" - им же); голос RuVoice
     * остается на случай, если движок не ответил. Как и [enEngine], в "prefs" экспорта не идут, а с профилем идут. */
    var fgOn: Boolean get() = p.getBoolean("fg_on", false); set(v) = p.edit().putBoolean("fg_on", v).apply()
    var fgEngine: String get() = p.getString("fg_engine", "")!!; set(v) = p.edit().putString("fg_engine", v).apply()
    /** [fgEngine] звука не отдает, а играет его сам (DmitryTTS): книга дает ему по предложению и ждет, пока договорит. Всем остальным читает RuVoice. */
    var fgAloud: Boolean get() = p.getBoolean("fg_aloud", false); set(v) = p.edit().putBoolean("fg_aloud", v).apply()
    var fgVoice: String get() = p.getString("fg_voice", "")!!; set(v) = p.edit().putString("fg_voice", v).apply()
    var fgQuoteVoice: String get() = p.getString("fg_quote_voice", "")!!; set(v) = p.edit().putString("fg_quote_voice", v).apply()
    /** Как показать ударение другому движку: [FG_PLUS], [FG_ACUTE], [FG_OWN] - свой знак [fgOwnSign], за гласной при [fgOwnAfter], или [FG_OFF]. */
    var fgStress: String get() = p.getString("fg_stress", FG_ACUTE)!!; set(v) = p.edit().putString("fg_stress", v).apply()
    var fgOwnSign: String get() = p.getString("fg_own_sign", "'")!!; set(v) = p.edit().putString("fg_own_sign", v.trim().take(8)).apply()
    var fgOwnAfter: Boolean get() = p.getBoolean("fg_own_after", true); set(v) = p.edit().putBoolean("fg_own_after", v).apply()
    /** Знаки только в омографах: остальные слова движок знает сам. */
    var fgHomo: Boolean get() = p.getBoolean("fg_homo", false); set(v) = p.edit().putBoolean("fg_homo", v).apply()
    /** Латиницу и заглавные сокращения оставить движку как написано, "э" вместо "е", где так читают. */
    var fgLatin: Boolean get() = p.getBoolean("fg_latin", false); set(v) = p.edit().putBoolean("fg_latin", v).apply()
    var fgAbbr: Boolean get() = p.getBoolean("fg_abbr", false); set(v) = p.edit().putBoolean("fg_abbr", v).apply()
    var fgHardE: Boolean get() = p.getBoolean("fg_hard_e", false); set(v) = p.edit().putBoolean("fg_hard_e", v).apply()
    /** Читать другим движком и экранному чтецу. */
    var fgSr: Boolean get() = p.getBoolean("fg_sr", false); set(v) = p.edit().putBoolean("fg_sr", v).apply()
    var fgRate: Float get() = p.getFloat("fg_rate", 1f); set(v) = p.edit().putFloat("fg_rate", v).apply()
    var fgPitch: Float get() = p.getFloat("fg_pitch", 1f); set(v) = p.edit().putFloat("fg_pitch", v).apply()
    var fgVolume: Float get() = p.getFloat("fg_volume", 1f); set(v) = p.edit().putFloat("fg_volume", v).apply()
    /** Сколько ждать звука от движка, секунд, и еще по 0,1 с на знак. */
    var fgWaitS: Int get() = p.getInt("fg_wait", FG_WAIT_DEFAULT); set(v) = p.edit().putInt("fg_wait", v).apply()
    /** Растет, когда заглянули в настройки самого движка: голос могли сменить там, и готовый звук уже не тот. */
    var fgEpoch: Int get() = p.getInt("fg_epoch", 0); set(v) = p.edit().putInt("fg_epoch", v).apply()
    /** Ушли в настройки движка. Записано, потому что нас за это время могут и выгрузить. */
    var fgAway: Boolean get() = p.getBoolean("fg_away", false); set(v) = p.edit().putBoolean("fg_away", v).apply()
    /** Вернулись из настроек движка: голос могли сменить там. */
    fun fgBack() { if (fgAway) { fgAway = false; fgEpoch++; EnglishProxy.releaseLater() } }
    /** Сколько будить другой движок заранее. Чтец ждать не может, а его фраза встала бы за нами. */
    val fgWarm get() = if (fgSr) EnglishProxy.WARM else EnglishProxy.Timeouts(init = fgWaitS * 1000L, base = fgWaitS * 1000L, perChar = 0)
    val fgSign: ForeignText.Sign get() = when (fgStress) {
        FG_ACUTE -> ForeignText.Sign.ACUTE; FG_OWN -> ForeignText.Sign(fgOwnSign, fgOwnAfter); FG_OFF -> ForeignText.Sign.NONE; else -> ForeignText.Sign.PLUS
    }

    /** Пакеты, которые пользователь сам отметил экранным чтецом / не чтецом (ScreenReaders). В экспорт
     * настроек не идут — это про приложения конкретного телефона. */
    var srForce: Set<String> get() = p.getStringSet("sr_force", emptySet())!!.toSet(); set(v) = p.edit().putStringSet("sr_force", v).apply()
    var srNever: Set<String> get() = p.getStringSet("sr_never", emptySet())!!.toSet(); set(v) = p.edit().putStringSet("sr_never", v).apply()

    /** Последние отправители запросов (до 8): пакет, подпись, решение автоматики, время — видно на
     * вкладке правил, чтобы на телефоне проверить, кто читает через движок и кем он признан. */
    fun recentCallers(): List<Pair<ScreenReaders.Caller, Long>> =
        p.getString("recent_callers", "")!!.split('\n').mapNotNull { l ->
            val f = l.split('\t'); if (f.size < 4) null else ScreenReaders.Caller(f[0], f[1], f[2] == "1") to (f[3].toLongOrNull() ?: 0L)
        }

    /** Запомнить отправителя; пишем, только если он новый, автоматика передумала или прошёл час —
     * TalkBack шлёт запрос на каждый свайп, писать prefs каждый раз незачем. */
    fun rememberCaller(c: ScreenReaders.Caller) {
        val now = System.currentTimeMillis()
        val list = recentCallers()
        val old = list.firstOrNull { it.first.pkg == c.pkg }
        if (old != null && old.first == c && now - old.second < 3_600_000L) return
        val next = (listOf(c to now) + list.filter { it.first.pkg != c.pkg }).take(8)
        p.edit().putString("recent_callers", next.joinToString("\n") { (k, t) ->
            listOf(k.pkg, k.label.replace('\t', ' ').replace('\n', ' '), if (k.auto) "1" else "0", t.toString()).joinToString("\t") }).apply()
    }

    /** Включить/выключить одно правило, не трогая остальные (тумблер вне вкладки правил). */
    fun setRule(key: String, on: Boolean) { rulesOff = Rules(rulesOff).with(key, on).off }

    /** Отпечаток всех настроек для кэша фраз (PhraseCache): любая правка на вкладках меняет его.
     * Журнал отправителей не в счёт — он пишется сам по себе раз в час. */
    fun stamp(): Int = p.all.filterKeys { it != "recent_callers" }.hashCode()

    /** Отпечаток включённых словарей (путь, время правки, размер) — одинаковый в разных процессах, для кэша фраз на диске. */
    fun dictStamp(): String = Dicts.Kind.values().flatMap { enabledDictFiles(it) }
        .joinToString("|") { "${it.path}:${it.lastModified()}:${it.length()}" }

    /** От чего зависит звук книги в плеере (SynthJob при req.player). Не [stamp]: там и тексты проб, и открытые списки, и
     * записанные впервые умолчания. Общего темпа и правил экранного чтеца нет: на книгу они не действуют. Паки есть: удалили
     * голос книги - ей пора на запасной. [tone] - с какими паузами и высотой она звучит. */
    fun bookStamp(tone: Tone = this.tone): List<Any> = listOf(voice, sampleRate, tone.sentenceMs, tone.paragraphMs, tone.commaMs, tone.dashMs, tone.pitch, volume,
        rules().let { r -> listOf(r.off.filterNot { it.startsWith("sr_") || it == "en_proxy_sr" }.toSet(), r.maxLen, r.focus) + (if (r.on("caps_note")) listOf(r.caps) else emptyList()) + (if (r.on("caps_part")) listOf(r.capsPart) else emptyList()) + (if (r.on("quote_note")) listOf(r.quoteOpen, r.quoteClose) else emptyList()) + if (r.on("bracket_note")) listOf("()", r.bracketOpen, r.bracketClose) else emptyList() }, quoteVoice, quoteRate, quotePitch,
        enEngine, enVoice, enRate, enPitch, enVolume, enMinWords, dictStamp(),
        if (!fgOn) "" else listOf(fgEngine, fgVoice, fgQuoteVoice, fgSign, fgHomo, fgLatin, fgAbbr, fgHardE, fgRate, fgPitch, fgVolume, fgEpoch) + (if (fgAloud) listOf(true) else emptyList()),
        Packs.installed(context.filesDir).map { "${it.id}:${File(it.dir, "pack.json").lastModified()}" })

    /** Справка «Как включить» показана при первом запуске. */
    /** О том, что русских голосов нет, сказано ([Speaker.lacksRussian]); появятся - забываем. */
    var noRussianTold: Boolean get() = p.getBoolean("no_russian_told", false); set(v) = p.edit().putBoolean("no_russian_told", v).apply()
    var setupShown: Boolean get() = p.getBoolean("setup_shown", false); set(v) = p.edit().putBoolean("setup_shown", v).apply()
    /** Множители темпа/высоты поверх того, что просит читалка; 1 — без изменений. */
    var rate: Float get() = p.getFloat("rate", 1f); set(v) = p.edit().putFloat("rate", v).apply()
    var pitch: Float get() = p.getFloat("pitch", 1f); set(v) = p.edit().putFloat("pitch", v).apply()
    val tone get() = Tone(sentencePauseMs, paragraphPauseMs, commaPauseMs, dashPauseMs, pitch)
    /** Голос прямой речи; пустая строка — как основной. */
    var quoteVoice: String get() = p.getString("quote_voice", "")!!; set(v) = p.edit().putString("quote_voice", v).apply()
    var quoteRate: Float get() = p.getFloat("quote_rate", 1f); set(v) = p.edit().putFloat("quote_rate", v).apply()
    var quotePitch: Float get() = p.getFloat("quote_pitch", 1f); set(v) = p.edit().putFloat("quote_pitch", v).apply()
    /** Темп и высота для экранного чтеца (секция «Чтение с экрана»): множители поверх темпа самого TalkBack
     * вместо rate/pitch — книги и TalkBack настраиваются отдельно. */
    /** Громкость голоса — множитель звука модели (0,5–2), свой для экранного чтеца. */
    var volume: Float get() = p.getFloat("volume", 1f); set(v) = p.edit().putFloat("volume", v).apply()
    var srVolume: Float get() = p.getFloat("sr_volume", 1f); set(v) = p.edit().putFloat("sr_volume", v).apply()
    var srRate: Float get() = p.getFloat("sr_rate", 1f); set(v) = p.edit().putFloat("sr_rate", v).apply()
    /** Предел темпа чтеца после умножения на [srRate] (SrSpeed). Нет предела - нет и ключа: отпечаток [stamp], а с ним и готовые фразы прежние. */
    var srMaxRate: Float get() = p.getFloat("sr_max_rate", SrSpeed.NO_LIMIT); set(v) = p.edit().run { if (v < SrSpeed.NO_LIMIT - 0.01f) putFloat("sr_max_rate", v) else remove("sr_max_rate") }.apply()
    var srPitch: Float get() = p.getFloat("sr_pitch", 1f); set(v) = p.edit().putFloat("sr_pitch", v).apply()
    /** Распознавать прямую речь (отдельный голос/темп/высота); по умолчанию выключено. */
    var quoteOn: Boolean get() = p.getBoolean("quote_on", false); set(v) = p.edit().putBoolean("quote_on", v).apply()
    /** Текст поля «Проверка» на вкладке «Голос»; пустая строка — показывать пример. */
    var previewText: String get() = p.getString("preview_text", "")!!; set(v) = p.edit().putString("preview_text", v).apply()
    /** Переключённые относительно умолчания правила вкладки «Правила» — ключи Rules.KEYS через запятую. */
    var rulesOff: Set<String>
        get() = p.getString("rules_off", "")!!.split(',').filter { it in Rules.KEYS }.toSet()
        set(v) = p.edit().putString("rules_off", v.filter { it in Rules.KEYS }.joinToString(",")).apply()
    var maxLen: Int get() = p.getInt("max_len", Rules.MAX_LEN_DEFAULT); set(v) = p.edit().putInt("max_len", v).apply()
    var srMaxLen: Int get() = p.getInt("sr_max_len", Rules.SR_MAX_LEN_DEFAULT); set(v) = p.edit().putInt("sr_max_len", v).apply()
    /** Вкладка «Проверка»: копить имена; список, куда добавлять. */
    var auditNames: Boolean get() = p.getBoolean("audit_names", false); set(v) = p.edit().putBoolean("audit_names", v).apply()
    /** Список, куда в прошлый раз добавляли слово с вкладки «Проверка». */
    fun auditDict(kind: Audit.Kind): String = p.getString("audit_dict_${kind.name}", if (kind == Audit.Kind.NAMES) Dicts.NAMES else Dicts.MAIN)!!
    fun setAuditDict(kind: Audit.Kind, name: String) = p.edit().putString("audit_dict_${kind.name}", name).apply()
    /** Диалог «Проверки»: слово в замены, а не в ударения (ёфикация имён), и список замен, куда. */
    var auditSortAlpha: Boolean get() = p.getBoolean("audit_sort_alpha", false); set(v) = p.edit().putBoolean("audit_sort_alpha", v).apply()
    var accentBookPlus: Boolean get() = p.getBoolean("accent_book_plus", false); set(v) = p.edit().putBoolean("accent_book_plus", v).apply()
    var accentBookHardE: Boolean get() = p.getBoolean("accent_book_hard_e", false); set(v) = p.edit().putBoolean("accent_book_hard_e", v).apply()
    var accentBookAbbr: Boolean get() = p.getBoolean("accent_book_abbr", true); set(v) = p.edit().putBoolean("accent_book_abbr", v).apply()
    var accentBookTxt: Boolean get() = p.getBoolean("accent_book_txt", false); set(v) = p.edit().putBoolean("accent_book_txt", v).apply()
    var accentBookHomoOnly: Boolean get() = p.getBoolean("accent_book_homo_only", false); set(v) = p.edit().putBoolean("accent_book_homo_only", v).apply()
    var auditReplace: Boolean
        get() = p.getBoolean("audit_replace", false)
        set(v) = p.edit().putBoolean("audit_replace", v).apply()
    /** Свои списки, куда можно дописать строку; "Основной" среди них всегда: строка его заведет. */
    fun ownLists(kind: Dicts.Kind): List<String> = dictFiles(kind).map { Dicts.name(it) }.filter { !Dicts.isSystem(it) }.let { if (Dicts.MAIN in it) it else listOf(Dicts.MAIN) + it }
    /** Список, куда идут исправления из книги; выбранного уже нет - "Основной". */
    fun fixDict(kind: Dicts.Kind): String = p.getString("fix_dict_${kind.dir}", Dicts.MAIN)!!.takeIf { it in ownLists(kind) } ?: Dicts.MAIN
    fun setFixDict(kind: Dicts.Kind, name: String) = p.edit().putString("fix_dict_${kind.dir}", name).apply()
    var auditReplaceDict: String
        get() = p.getString("audit_dict_replace", Dicts.MAIN)!!
        set(v) = p.edit().putString("audit_dict_replace", v).apply()
    val audit: Audit get() = AUDIT ?: synchronized(Audit::class.java) { AUDIT ?: Audit(context.filesDir).also { AUDIT = it } }
    /** Диалог замен: спойлер «Ударение» с чипами раскрыт; по умолчанию свёрнут. */
    var replaceStressOpen: Boolean get() = p.getBoolean("replace_stress_open", false); set(v) = p.edit().putBoolean("replace_stress_open", v).apply()
    var replaceSampleOpen: Boolean get() = p.getBoolean("replace_sample_open", false); set(v) = p.edit().putBoolean("replace_sample_open", v).apply()
    var focusLevel: Int get() = p.getInt("focus_level", Rules.FOCUS_DEFAULT); set(v) = p.edit().putInt("focus_level", v).apply()

    /** Правила для пайплайна: выключенные тумблеры плюс «прямая речь» (секция внизу «Настроек»). */
    fun rules() = Rules(rulesOff + (if (quoteOn) emptySet() else setOf("speech")), maxLen.coerceIn(Rules.MAX_LEN_MIN, Rules.MAX_LEN_MAX),
        focusLevel.coerceIn(Rules.FOCUS_MIN, Rules.FOCUS_MAX), srMaxLen.coerceIn(Rules.MAX_LEN_MIN, Rules.MAX_LEN_MAX), capsNote, quoteOpen, quoteClose, capsPart, bracketOpen, bracketClose)

    /** Выключенные списки вида — имена через \n (в имени может быть запятая). */
    fun off(kind: Dicts.Kind): Set<String> = ProfileData.names(p.getString("${kind.dir}_off", ""))
    fun setOff(kind: Dicts.Kind, names: Set<String>) = p.edit().putString("${kind.dir}_off", names.joinToString("\n")).apply()

    /** Список, открытый на вкладке; если такого файла уже нет — первый не системный. */
    fun current(kind: Dicts.Kind): File {
        val files = dictFiles(kind)
        val name = p.getString("dict_cur_${kind.dir}", Dicts.MAIN)!!
        return files.firstOrNull { Dicts.name(it) == name } ?: files.firstOrNull { !Dicts.isSystem(Dicts.name(it)) }
            ?: Dicts.file(context.filesDir, kind, Dicts.MAIN).also { it.parentFile!!.mkdirs(); it.writeText("") }
    }
    fun setCurrent(kind: Dicts.Kind, name: String) = p.edit().putString("dict_cur_${kind.dir}", name).apply()
    /** Область поиска на вкладке; по умолчанию все списки — иначе слово из разбора приходится искать по каждому. */
    fun searchScope(kind: Dicts.Kind): Dicts.Scope = Dicts.Scope.values().firstOrNull { it.name == p.getString("dict_scope_${kind.dir}", "") } ?: Dicts.Scope.ALL
    fun setSearchScope(kind: Dicts.Kind, s: Dicts.Scope) = p.edit().putString("dict_scope_${kind.dir}", s.name).apply()
    /** Текст окна «Проверить» на вкладках ударений и замен — свой, не с «Голоса»: тот фрагмент пишет своё поле в onPause и затёр бы. */
    var dictPreviewText: String get() = p.getString("dict_preview_text", "")!!; set(v) = p.edit().putString("dict_preview_text", v).apply()

    fun dictFiles(kind: Dicts.Kind): List<File> = Dicts.files(context.filesDir, kind)
    /** Списки для чтения: без выключенных и без «Системный удалённые» — его строки уже вычтены из системного. */
    fun enabledDictFiles(kind: Dicts.Kind): List<File> = off(kind).let { off -> dictFiles(kind).filter { Dicts.name(it).let { n -> n !in off && n != Dicts.REMOVED } } }

    init {
        Dicts.migrate(context.filesDir, DEFAULT_REPLACE)
        // Системный список кладём раз на установку/обновление APK, а не на каждый Prefs():
        // у каждой страницы настроек свой Prefs, а чтение 4 МБ из assets в init давало
        // 300–600 мс фриза на каждую вкладку и проскок ViewPager2 мимо нужной страницы.
        val installedAt = installTime(context)
        if (p.getLong("system_dicts_at", -1) != installedAt && !laidFailed) {
            // места нет - читаем по прежним спискам, а эти положим в следующий запуск
            val laid = try { Dicts.installSystem(context.filesDir) { path -> runCatching { context.assets.open(path).bufferedReader().readText() }.getOrNull() }; true }
                catch (e: IOException) { Log.e(SileroModels.TAG, "системные списки не обновлены", e); false }
            // пак не на русском, поставленный до появления системных списков паков
            Dicts.syncPacks(context.filesDir, Packs.installed(context.filesDir))
            if (laid) p.edit().putLong("system_dicts_at", installedAt).apply() else laidFailed = true
        }
        // пустой список «Имена» один раз: удалённый пользователем не воскрешаем
        if (!p.getBoolean("names_dict_made", false)) {
            Dicts.file(context.filesDir, Dicts.Kind.STRESS, Dicts.NAMES).takeIf { !it.exists() }?.let { it.parentFile!!.mkdirs(); it.writeText("") }
            p.edit().putBoolean("names_dict_made", true).apply()
        }
    }

    /** Списки для голоса на языке [lang] (Dicts.forLang); их же греет вкладка словарей. */
    fun langDictFiles(kind: Dicts.Kind, lang: String) = Dicts.forLang(enabledDictFiles(kind), lang)

    /** Слитые включённые списки ударений, из кэша процесса; кэш на диске у каждого языка свой. */
    fun userDict(lang: String = "ru"): Map<String, String> = DictCache.stress(langDictFiles(Dicts.Kind.STRESS, lang),
        disk = File(context.cacheDir, DictCache.diskName(lang)), lang = lang, later = true)

    fun replacements(lang: String = "ru"): Replacements =
        DictCache.replacements(langDictFiles(Dicts.Kind.REPLACE, lang), stress = langDictFiles(Dicts.Kind.STRESS, lang), lang = lang,
            disk = File(context.cacheDir, DictCache.replaceName(lang)), build = build, later = true)
    /** Замены порознь для другого движка: свои меняют сам текст, а системные только подсказывают прочтение (ForeignText). */
    fun ownReplacements(lang: String): Replacements = part(lang, "own") { !Dicts.isSystem(it) }
    fun systemReplacements(lang: String): Replacements = part(lang, "sys") { Dicts.isSystem(it) }
    private fun part(lang: String, tag: String, take: (String) -> Boolean) = DictCache.replacements(langDictFiles(Dicts.Kind.REPLACE, lang).filter { take(Dicts.name(it)) },
        stress = langDictFiles(Dicts.Kind.STRESS, lang), lang = "$lang-$tag", disk = File(context.cacheDir, DictCache.replaceName("$lang-$tag")), build = build, later = true)
    /** Когда поставлена эта сборка. */
    val build: Long get() = p.getLong("system_dicts_at", -1)

    /** Списки для чтения, если бы в списке [name] стоял текст, который [change] сделает из нынешнего: на диске и в чтении ничего не меняется.
     * null - список выключен, и правка в нем ничего не даст. Списка еще нет - он встанет на свое место. */
    fun tried(kind: Dicts.Kind, name: String, lang: String, split: Boolean = false, change: (String) -> String): Lists? {
        if (name in off(kind)) return null
        val f = Dicts.file(context.filesDir, kind, name)
        fun files(k: Dicts.Kind) = langDictFiles(k, lang).let { if (k == kind && f !in it) (it + f).sortedWith(Dicts.ORDER) else it }
        return DictCache.tried(files(Dicts.Kind.STRESS), files(Dicts.Kind.REPLACE), f, change(if (f.exists()) f.readText() else ""), userDict(lang), File(context.cacheDir, "tried"), lang, split)
    }

    /** Значения настроек для экспорта. Значение не того типа (из чужого файла) - ClassCastException, см. Profiles.load. */
    fun values(): Map<String, Any> = mapOf(
            "voice" to voice,
            "sr" to sampleRate,
            "pause_sentence" to sentencePauseMs,
            "pause_paragraph" to paragraphPauseMs,
            "pause_comma" to commaPauseMs,
            "pause_dash" to dashPauseMs,
            "idle_min" to idleMinutes,
            "idle_on" to idleOn,
            "rate" to rate.toDouble(),
            "pitch" to pitch.toDouble(),
            "quote_voice" to quoteVoice,
            "quote_rate" to quoteRate.toDouble(),
            "quote_pitch" to quotePitch.toDouble(),
            "volume" to volume.toDouble(),
            "sr_volume" to srVolume.toDouble(),
            "sr_rate" to srRate.toDouble(),
            "sr_max_rate" to srMaxRate.toDouble(),
            "sr_pitch" to srPitch.toDouble(),
            "quote_on" to quoteOn,
            "rules_off" to rulesOff.joinToString(","),
            "max_len" to maxLen,
            "sr_max_len" to srMaxLen,
            "focus_level" to focusLevel,
            "en_min_words" to enMinWords,
            "en_min_words_sr" to enMinWordsSr,
            "en_rate" to enRate.toDouble(),
            "en_pitch" to enPitch.toDouble(),
            "en_sr_timeout" to enSrTimeoutMs,
            "fg_stress" to fgStress,
            "fg_own_sign" to fgOwnSign,
            "fg_own_after" to fgOwnAfter,
            "fg_homo" to fgHomo,
            "fg_latin" to fgLatin,
            "fg_abbr" to fgAbbr,
            "fg_hard_e" to fgHardE,
            "fg_sr" to fgSr,
            "fg_rate" to fgRate.toDouble(),
            "fg_pitch" to fgPitch.toDouble(),
            "fg_volume" to fgVolume.toDouble(),
            "fg_wait" to fgWaitS,
            "sr_edit_markers" to srEditMarkers,
            "caps_note" to capsNote,
            "caps_part" to capsPart,
            "quote_open" to quoteOpen,
            "bracket_open" to bracketOpen,
            "bracket_close" to bracketClose,
            "quote_close" to quoteClose,
            "en_volume" to enVolume.toDouble(),
            "audit_names" to auditNames,
            "audit_dict_names" to auditDict(Audit.Kind.NAMES),
            "audit_dict_replace" to auditReplaceDict,
            "fix_dict_stress" to fixDict(Dicts.Kind.STRESS),
            "fix_dict_replace" to fixDict(Dicts.Kind.REPLACE),
        )

    /** Собирает JSON-файл экспорта настроек (текущие Prefs + все списки ударений и замен, кроме системных паков
     * (Dicts.portable), + профили). */
    fun exportJson(): String {
        val prefsMap = values()
        fun all(kind: Dicts.Kind) = dictFiles(kind).filter { Dicts.portable(Dicts.name(it)) }.associate { Dicts.name(it) to it.readText() }
        val auditLists = Audit.Kind.values().associate { it.name.lowercase() to audit.text(it) }.filterValues { it.isNotEmpty() }
        val profiles = Profiles(context)
        val binds = profiles.binds().entries.associate { (v, id) -> id to v }
        val entries = profiles.snapshot().map { SettingsJson.ProfileEntry(it.name, it.main, it.data, binds[it.id]) }
        return SettingsJson.build(prefsMap, all(Dicts.Kind.STRESS), all(Dicts.Kind.REPLACE), off(Dicts.Kind.STRESS), off(Dicts.Kind.REPLACE), auditLists,
            entries, profiles.active().name, BooksFile.settings(context))
    }

    /**
     * Разбирает JSON-файл экспорта и применяет его: отсутствующие в файле ключи не трогает,
     * неизвестные игнорирует, числа приводит к тем же границам, что и UI (см. SettingsPages).
     * Списки из файла перезаписывают одноимённые, остальные остаются. Профили так же: одноимённые
     * перезаписываются, прочие остаются, кроме [exact] (отмена импорта) — там список профилей как в файле.
     * Файл без профилей (старая версия) ложится в активный профиль.
     */
    fun importJson(text: String, exact: Boolean = false) {
        val parsed = SettingsJson.parse(text)
        // сначала профили: они заполняют prefs снимком активного, ниже поверх — проверенные "prefs" файла (они же)
        parsed.profiles?.let { Profiles(context).import(it, parsed.activeProfile, exact, mapOf(Dicts.Kind.STRESS to parsed.stress?.keys.orEmpty(), Dicts.Kind.REPLACE to parsed.replace?.keys.orEmpty())) }
        val prefsMap = parsed.prefs
        (prefsMap["voice"] as? String)?.let { voice = it }
        // Только 24000/48000 — реальные частоты модели (review final-fix п.10), другое значение
        // из повреждённого/чужого файла не трогает текущую настройку.
        (prefsMap["sr"] as? Number)?.let { it.toInt() }?.takeIf { it == 24000 || it == 48000 }?.let { sampleRate = it }
        (prefsMap["pause_sentence"] as? Number)?.let { sentencePauseMs = it.toInt().coerceAtLeast(0) }
        (prefsMap["pause_paragraph"] as? Number)?.let { paragraphPauseMs = it.toInt().coerceAtLeast(0) }
        (prefsMap["pause_comma"] as? Number)?.let { commaPauseMs = it.toInt().coerceAtLeast(0) }
        (prefsMap["pause_dash"] as? Number)?.let { dashPauseMs = it.toInt().coerceAtLeast(0) }
        (prefsMap["idle_min"] as? Number)?.let { idleMinutes = it.toInt().coerceAtLeast(1) }
        (prefsMap["idle_on"] as? Boolean)?.let { idleOn = it }
        (prefsMap["rate"] as? Number)?.let { rate = it.toFloat().coerceIn(0.5f, SileroTtsService.SR_MAX_RATE) }
        (prefsMap["pitch"] as? Number)?.let { pitch = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["quote_voice"] as? String)?.let { quoteVoice = it }
        (prefsMap["quote_rate"] as? Number)?.let { quoteRate = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["quote_pitch"] as? Number)?.let { quotePitch = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["volume"] as? Number)?.let { volume = it.toFloat().coerceIn(0.5f, 3f) }
        (prefsMap["sr_volume"] as? Number)?.let { srVolume = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["sr_rate"] as? Number)?.let { srRate = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["sr_max_rate"] as? Number)?.let { srMaxRate = it.toFloat().coerceIn(1f, SrSpeed.NO_LIMIT) }
        (prefsMap["sr_pitch"] as? Number)?.let { srPitch = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["quote_on"] as? Boolean)?.let { quoteOn = it }
        (prefsMap["rules_off"] as? String)?.let { rulesOff = it.split(',').toSet() }
        (prefsMap["max_len"] as? Number)?.let { maxLen = it.toInt().coerceIn(Rules.MAX_LEN_MIN, Rules.MAX_LEN_MAX) }
        (prefsMap["sr_max_len"] as? Number)?.let { srMaxLen = it.toInt().coerceIn(Rules.MAX_LEN_MIN, Rules.MAX_LEN_MAX) }
        (prefsMap["en_min_words"] as? Number)?.let { enMinWords = it.toInt().coerceIn(English.MIN_WORDS, English.MAX_WORDS) }
        (prefsMap["en_min_words_sr"] as? Number)?.let { enMinWordsSr = it.toInt().coerceIn(English.MIN_WORDS, English.MAX_WORDS) }
        (prefsMap["fg_stress"] as? String)?.takeIf { it in FG_SIGNS }?.let { fgStress = it }
        (prefsMap["fg_own_sign"] as? String)?.let { fgOwnSign = it }
        (prefsMap["fg_own_after"] as? Boolean)?.let { fgOwnAfter = it }
        (prefsMap["fg_homo"] as? Boolean)?.let { fgHomo = it }
        (prefsMap["fg_latin"] as? Boolean)?.let { fgLatin = it }
        (prefsMap["fg_abbr"] as? Boolean)?.let { fgAbbr = it }
        (prefsMap["fg_hard_e"] as? Boolean)?.let { fgHardE = it }
        (prefsMap["fg_sr"] as? Boolean)?.let { fgSr = it }
        (prefsMap["fg_rate"] as? Number)?.let { fgRate = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["fg_pitch"] as? Number)?.let { fgPitch = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["fg_volume"] as? Number)?.let { fgVolume = it.toFloat().coerceIn(0.5f, 3f) }
        (prefsMap["fg_wait"] as? Number)?.let { fgWaitS = it.toInt().coerceIn(FG_WAIT_MIN, FG_WAIT_MAX) }
        (prefsMap["sr_edit_markers"] as? String)?.let { srEditMarkers = it }
        (prefsMap["caps_note"] as? String)?.let { capsNote = it }
        (prefsMap["caps_part"] as? String)?.let { capsPart = it }
        (prefsMap["quote_open"] as? String)?.let { quoteOpen = it }
        (prefsMap["quote_close"] as? String)?.let { quoteClose = it }
        (prefsMap["bracket_open"] as? String)?.let { bracketOpen = it }
        (prefsMap["bracket_close"] as? String)?.let { bracketClose = it }
        (prefsMap["en_sr_timeout"] as? Number)?.let { enSrTimeoutMs = it.toInt().coerceIn(EnglishProxy.SR_TIMEOUT_MIN, EnglishProxy.SR_TIMEOUT_MAX) }
        (prefsMap["en_rate"] as? Number)?.let { enRate = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["en_pitch"] as? Number)?.let { enPitch = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["en_volume"] as? Number)?.let { enVolume = it.toFloat().coerceIn(0.5f, 2f) }
        (prefsMap["focus_level"] as? Number)?.let { focusLevel = it.toInt().coerceIn(Rules.FOCUS_MIN, Rules.FOCUS_MAX) }
        (prefsMap["audit_names"] as? Boolean)?.let { auditNames = it }
        (prefsMap["audit_dict_names"] as? String)?.let { setAuditDict(Audit.Kind.NAMES, it) }
        (prefsMap["audit_dict_replace"] as? String)?.let { auditReplaceDict = it }
        (prefsMap["fix_dict_stress"] as? String)?.let { setFixDict(Dicts.Kind.STRESS, it) }
        (prefsMap["fix_dict_replace"] as? String)?.let { setFixDict(Dicts.Kind.REPLACE, it) }
        if (exact || parsed.audit != null) for (k in Audit.Kind.values()) (parsed.audit?.entries?.firstOrNull { it.key.equals(k.name, ignoreCase = true) }?.value ?: if (exact) "" else null)?.let { audit.load(k, it) }
        // «Системный be» в файле — свой список из версии, где имя было свободно (наш экспорт списков паков не пишет): под свободным именем
        fun write(kind: Dicts.Kind, dicts: Map<String, String>?) = dicts?.forEach { (name, body) ->
            if (Dicts.validName(name)) synchronized(Dicts.writing) {
                Dicts.writeIfChanged(Dicts.file(context.filesDir, kind, name.trim().let { if (Dicts.portable(it)) it else Dicts.freeName(context.filesDir, kind, it) }), body)
            }
        }
        // разом: обмен посреди замены принял бы то, чего нет в файле, за удаленное
        synchronized(Dicts.writing) { write(Dicts.Kind.STRESS, parsed.stress); write(Dicts.Kind.REPLACE, parsed.replace); OwnLines.forget(context.filesDir) }
        // системный из файла — чужой версии и со своими удалёнными: пересобрать по нашей полной копии
        for (kind in Dicts.Kind.values()) Dicts.rebuildSystem(context.filesDir, kind)
        // свой список, которого в файле нет, остается, и выключенным тоже; из профилей файла он в off(kind) уже попал ([ProfileData.kept])
        fun off(kind: Dicts.Kind, names: Set<String>?, dicts: Map<String, String>?) = names?.let {
            setOff(kind, it + if (exact) emptySet() else off(kind).filter { n -> Dicts.portable(n) && n !in dicts.orEmpty() })
        }
        off(Dicts.Kind.STRESS, parsed.stressOff, parsed.stress); off(Dicts.Kind.REPLACE, parsed.replaceOff, parsed.replace)
        parsed.books?.let { PlayerService.restore(context, it) }
    }

    companion object {
        const val MAX_PAUSE_MS = 20_000
        const val FG_PLUS = "plus"; const val FG_ACUTE = "acute"; const val FG_OWN = "own"; const val FG_OFF = "off"
        val FG_SIGNS = listOf(FG_ACUTE, FG_PLUS, FG_OWN, FG_OFF)
        const val FG_WAIT_DEFAULT = 10; const val FG_WAIT_MIN = 2; const val FG_WAIT_MAX = 60
        @Volatile private var installed = 0L
        @Volatile private var laidFailed = false
        /** Когда поставлена эта сборка: пока процесс жив, не меняется, а Prefs заводят на каждую фразу. */
        fun installTime(ctx: Context): Long = installed.takeIf { it != 0L } ?: ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime.also { installed = it }
        /** Один на процесс: сервис пишет, настройки читают. */
        @Volatile private var AUDIT: Audit? = null
        /** Пример для вкладки «Замены»: «ё» там, где в тексте её не пишут, а модель без неё читает не то. */
        const val DEFAULT_REPLACE = "малек = малёк\n"
    }
}
