package ru.kost.ruvoice.text

/**
 * Переключатели правил обработки текста (вкладка «Правила»). Всё включено по умолчанию, кроме
 * DEFAULT_OFF; off — ключи, переключённые относительно умолчания (для DEFAULT_OFF — включённые);
 * maxLen — предел длины куска для синтеза (Splitter.sentences), у книг; srMaxLen — у экранного чтеца (screenReader()).
 * caps — что говорить после слов заглавными (правило caps_note, [CapsNote]), capsPart — после слова с заглавными внутри (caps_part); quoteOpen и quoteClose — о кавычках (quote_note, [QuoteNote]), bracketOpen и bracketClose — о скобках (bracket_note, [BracketNote]).
 * Ключи и их порядок в UI — KEYS; подписи к ним лежат в strings.xml как rule_<key> / rule_<key>_hint.
 */
class Rules(val off: Set<String> = emptySet(), val maxLen: Int = MAX_LEN_DEFAULT, val focus: Int = FOCUS_DEFAULT,
            val srMaxLen: Int = SR_MAX_LEN_DEFAULT, val caps: String = CAPS_NOTE_DEFAULT,
            val quoteOpen: String = QUOTE_OPEN_DEFAULT, val quoteClose: String = QUOTE_CLOSE_DEFAULT,
            val capsPart: String = CAPS_PART_DEFAULT, val bracketOpen: String = BRACKET_OPEN_DEFAULT, val bracketClose: String = BRACKET_CLOSE_DEFAULT) {
    fun on(key: String) = (key in off) == (key in DEFAULT_OFF)
    /** Сила логического ударения `*слово*` для focus_mask модели; 0 — правило выключено. */
    val focusLevel get() = if (on("focus")) focus.coerceIn(FOCUS_MIN, FOCUS_MAX) else 0

    /** О каких скобках говорить (bracket_note): их открывающие знаки. */
    val brackets: String get() = (if (on("bracket_round")) "(" else "") + (if (on("bracket_square")) "[" else "") + (if (on("bracket_curly")) "{" else "") + (if (on("bracket_angle")) "<⟨〈" else "")

    /** Где в запросе [text] знаки, о которых по этим правилам скажут словами, и сами слова: для подсветки. Абзацы порознь, как их читает конвейер. */
    fun spokenSigns(text: String): List<Marks.Sign> {
        val quotes = on("quote_note"); val kinds = if (on("bracket_note")) brackets else ""
        if (!quotes && kinds.isEmpty()) return emptyList()
        val out = ArrayList<Marks.Sign>(); var from = 0
        for (line in (if (on("soft_break")) Splitter.softLineBreakRe.replace(text, " ") else text).split('\n')) {
            fun add(sides: Map<Int, Pair<QuoteNote.Side, Int>>, open: String, close: String) { for ((i, s) in sides) Marks.sign(from + i, if (s.first == QuoteNote.Side.OPEN) open else close)?.let { out += it } }
            if (quotes && line.any { it.isLetterOrDigit() }) add(QuoteNote.sides(line), quoteOpen, quoteClose)
            if (kinds.isNotEmpty()) add(BracketNote.sides(line, kinds), bracketOpen, bracketClose)
            from += line.length + 1
        }
        return out.sortedBy { it.at }
    }

    /** Те же правила с [key] во включённом или выключенном состоянии. */
    fun with(key: String, on: Boolean): Rules =
        if (on(key) == on) this else Rules(if (key in off) off - key else off + key, maxLen, focus, srMaxLen, caps, quoteOpen, quoteClose, capsPart, bracketOpen, bracketClose)

    /** Правила для запроса экранного чтеца (TalkBack и др.) — секция «Чтение с экрана» поверх общих:
     * быстрый старт, служебные символы словами, без голоса прямой речи и без тишины перед фразой. Паузы между
     * предложениями (sr_pauses_off), выгрузку модели (sr_keep_loaded), темп и высоту чтеца решает сервис. */
    fun screenReader(): Rules {
        // быстрый старт чтеца — своим правилом, независимо от книжного fast_start
        var r = with("fast_start", on("sr_fast_start"))
        if (on("sr_symbols")) r = r.with("symbol_names", true)
        // ссылки у чтеца решает sr_link_word; книжный link_domain («только сайт») сюда не переходит
        r = r.with("link_domain", false)
        if (on("sr_link_word")) r = r.with(LINK_WORD, true)
        if (on("sr_quote_off")) r = r.with("speech", false)
        if (on("sr_lead_in_off")) r = r.with("lead_in", false)
        // эхо ввода и удаления (LetterEcho) — у чтеца всегда, у книг — по тумблеру letter_echo_all
        r = r.with(LETTER_ECHO, true).with(SCREEN_READER, true)
        // свой предел куска: хвост длинного сообщения считается кусками покороче, и фраза, которой чтец перебил
        // чтение, не ждёт досчёта длинного куска (forward не прерывается; 400 символов — ~4 с на A32)
        return Rules(r.off, srMaxLen, r.focus, srMaxLen, caps, quoteOpen, quoteClose, capsPart, bracketOpen, bracketClose)
    }

    /** Запрос чтеца о поле ввода — текст как написан (жалоба 21.12.2026): ссылка целиком, не «ссылка, сайт» и не пропуск,
     * почта тоже, служебные символы по имени, что бы ни стояло в sr_link_word, sr_symbols, «Пропускать ссылки». */
    fun editField(): Rules = with(LINK_WORD, false).with("link_domain", false).with("drop_links", false).with("drop_emails", false)
        .with("symbol_names", true).with("sr_time", false)

    companion object {
        /** Служебный ключ, не тумблер: запрос от экранного чтеца (screenReader()). Эхо ввода и удаления
         * работает при нём или при включённом letter_echo_all. */
        const val LETTER_ECHO = "letter_echo"
        /** Служебный ключ, не тумблер: запрос экранного чтеца — предел куска меряется текстом для модели (Pipeline.plan). */
        const val SCREEN_READER = "screen_reader"
        /** Служебный ключ, не тумблер: ссылка — словом «ссылка» (sr_link_word, только чтецу), важнее drop_links. */
        const val LINK_WORD = "link_word"
        /** Слова роли поля ввода по умолчанию (Prefs.srEditMarkers, правило sr_edit_field), сняты с A32 21.12.2026:
         * TalkBack Samsung — «<текст>, Окно редактирования, <подсказка>», Jieshuo — «<текст> редактор Коснитесь дважды…».
         * Другие чтецы пользователь дописывает сам, по строке на фразу. */
        const val EDIT_FIELD_MARKERS = "Окно редактирования\nредактор"
        /** Запрос чтеца о поле ввода: в нём есть одна из фраз [markers] (по строке), целыми словами, регистр не важен. */
        fun isEditField(request: String, markers: String): Boolean =
            (editMarkers.takeIf { it.first == markers } ?: (markers to markers.lines().map { it.trim() }.filter { it.isNotEmpty() }
                .map { m -> Regex("(?<![\\p{L}\\d])" + m.split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) } + "(?![\\p{L}\\d])", RegexOption.IGNORE_CASE) })
                .also { editMarkers = it }).second.any { it.containsMatchIn(request) }
        /** Собранные [EDIT_FIELD_MARKERS] или слова пользователя: проверка идет на каждый запрос чтеца. */
        @Volatile private var editMarkers: Pair<String, List<Regex>> = "" to emptyList()
        const val MAX_LEN_DEFAULT = 400
        const val SR_MAX_LEN_DEFAULT = 200
        const val MAX_LEN_MIN = 100
        const val MAX_LEN_MAX = 900
        /** Длина первого куска запроса при fast_start, ~5 с звука. */
        const val FAST_START_LEN = 100
        // focus_embedding модели — 4 строки (0..3), как intensity в apply_tts
        const val FOCUS_DEFAULT = 3
        const val FOCUS_MIN = 1
        const val FOCUS_MAX = 3
        const val CAPS_NOTE_DEFAULT = "написано заглавными буквами"
        const val QUOTE_OPEN_DEFAULT = "кавычки открываются"
        const val CAPS_PART_DEFAULT = "написано * заглавными буквами"
        const val QUOTE_CLOSE_DEFAULT = "кавычки закрываются"
        const val BRACKET_OPEN_DEFAULT = "скобка открывается"
        const val BRACKET_CLOSE_DEFAULT = "скобка закрывается"

        /** Правила, выключенные по умолчанию. */
        val DEFAULT_OFF = setOf("symbol_names", "fast_start", "drop_links", "drop_emails", "drop_images", "en_proxy_books", "en_proxy_sr", "letter_echo_all", LETTER_ECHO, "verbose_log", "sr_link_word", LINK_WORD, SCREEN_READER, "yo_text", "emoji_off", "slash_of", "chess", "arith_always", "caps_note", "caps_part", "quote_note", "bracket_note", "bracket_curly", "bracket_angle", "kaomoji",
            "pair_time", "pair_score", "pair_ratio")

        /** Как читать "10:10", если не по смыслу: включено одно из трех или ни одного. */
        val PAIRS = listOf("pair_time", "pair_score", "pair_ratio")

        /** Порядок списка = порядок на экране. Вверху «Чтение с экрана» (только запросы экранного чтеца),
         * за ней «Разное» — для настроек без своего раздела. */
        val KEYS = listOf(
            "sr_fast_start", "sr_symbols", "sr_time", "sr_link_word", "sr_edit_field", "sr_quote_off", "sr_lead_in_off", "sr_pauses_off", "sr_keep_loaded", "sr_phrase_disk",
            "symbol_names", "emoji", "kaomoji", "emoji_off", "letter_name", "letter_echo_all", "caps_note", "caps_part", "quote_note", "bracket_note", "bracket_round", "bracket_square", "bracket_curly", "bracket_angle", "lead_in", "fast_start", "prefetch", "drop_links", "link_domain", "drop_emails", "drop_images", "read_links",
            "phones", "codes", "numbers", "arith", "arith_always", "cases", "roman", "roman_name", "dates", "day_month", "years", "times", "pair_time", "pair_score", "pair_ratio", "units",
            "degrees", "currency", "fractions", "slash_of", "chess", "spoons", "gen_suffix", "sections", "thousands", "footnotes",
            "abbrev", "spell_cyr", "class_letter", "spell_lat", "letter_digit", "latin", "homoglyphs",
            "en_proxy_books", "en_proxy_sr",
            "dehyphen", "soft_break", "punct", "stretch", "ssml",
            "gram", "first_pl", "homo", "accentor", "yo", "yo_text", "hard_e", "prefix_space", "double_k", "end_dot", "end_oxy", "short_word", "intonation", "focus", "exclaim", "question",
            "pause_semicolon", "pause_parens", "pause_min", "fast_cores",
            "verbose_log",
        )
        /** Ключ, с которого начинается новая секция → её заголовок (rules_section_<имя> в strings.xml). */
        val SECTIONS = mapOf("sr_fast_start" to "talkback", "symbol_names" to "misc", "phones" to "numbers", "abbrev" to "abbrev", "en_proxy_books" to "english", "dehyphen" to "split",
            "gram" to "stress", "pause_semicolon" to "audio", "verbose_log" to "debug")

        /** Строки экрана правил на вкладке языка [layer]: ключ и раздел, если ключ в нём первый видимый (заголовок —
         * над ним), иначе null. Ключей [TextLayer.unsupported] нет; [english] — страница «Английский» из меню ⋮, только
         * её раздел (в «Настройках» его нет). */
        fun rows(layer: TextLayer, english: Boolean = false): List<Pair<String, String?>> {
            var section = ""
            var shown = ""
            return KEYS.mapNotNull { key ->
                section = SECTIONS[key] ?: section
                if ((section == "english") != english || key in layer.unsupported) null
                else key to section.takeIf { it != shown }?.also { shown = it }
            }
        }
    }
}
