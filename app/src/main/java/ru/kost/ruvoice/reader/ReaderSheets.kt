package ru.kost.ruvoice.reader

import ru.kost.ruvoice.UiLook
import com.google.android.material.color.MaterialColors
import androidx.core.view.WindowCompat
import android.os.Build
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.text.method.DigitsKeyListener
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.FieldBox
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.asButton
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.uiLocale
import ru.kost.ruvoice.spoken

/** Листы экрана книги: темп и таймер сна. */
object ReaderSheets {
    /** Голос: темп и то, что меняют на ходу, а дальше - куда идти за остальным. Книга не останавливается. */
    fun voice(ctx: Context, tempo: Float, pick: VoicePick, set: (Float) -> Unit): Dialog {
        val d = tempo(ctx, tempo, { PlayerSettingsActivity.open(ctx, R.string.reader_tempo) }, set)
        val into = d.findViewById<LinearLayout>(R.id.voiceRows)!!; val engine = Prefs(ctx); val player = PlayerPrefs(ctx)
        fun slider(title: Int, from: Float, to: Float, step: Float, now: Float, send: (Float) -> Unit) {
            val v = d.layoutInflater.inflate(R.layout.item_slider, into, false); into.addView(v)
            v.findViewById<TextView>(R.id.title).setText(title)
            val s = v.findViewById<Slider>(R.id.slider); val value = v.findViewById<TextView>(R.id.value)
            fun words(x: Float) = "×" + ReaderRules.tempo(x, ctx.uiLocale)
            v.findViewById<TitleValue>(R.id.head).widest = value.paint.measureText(words(1.25f))
            s.valueFrom = from; s.valueTo = to; s.stepSize = step; s.value = snap(now, from, to, step)
            s.contentDescription = ctx.getString(title); s.spoken(::words); value.text = words(now)
            var sent = s.value
            val apply = Runnable { if (s.value != sent) { sent = s.value; send(Math.round(sent * 100) / 100f) } }
            s.addOnChangeListener { _, x, _ -> value.text = words(x); s.removeCallbacks(apply); s.postDelayed(apply, 300) }
            for ((id, name, by) in listOf(Triple(R.id.less, R.string.ps_less, -step), Triple(R.id.greater, R.string.ps_greater, step))) v.findViewById<View>(id).run {
                contentDescription = ctx.getString(name, ctx.getString(title))
                setOnClickListener { s.value = snap(s.value + by, from, to, step); announceForAccessibility(words(s.value)) }
            }
            // лист закрыли раньше, чем прошли 300 мс: выбранное не теряется
            s.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener { override fun onViewAttachedToWindow(v: View) {}; override fun onViewDetachedFromWindow(v: View) { s.removeCallbacks(apply); apply.run() } })
        }
        // высота - та, что сейчас действует: общая с RuVoice или своя у книг
        if (player.engineTone) slider(R.string.ps_pitch, 0.5f, 2f, 0.05f, engine.pitch) { engine.pitch = it; PlayerService.recheck() }
        else slider(R.string.ps_pitch, 0.5f, 2f, 0.05f, player.pitch) { player.pitch = it; PlayerService.prefsChanged() }
        slider(R.string.ps_loud, PlayerPrefs.LOUD_MIN, 3f, 0.1f, player.loudness) { player.loudness = it; PlayerService.prefsChanged() }
        fun row(title: Int, value: String, go: () -> Unit) = d.layoutInflater.inflate(R.layout.item_picker, into, false).let { v ->
            into.addView(v); v.findViewById<TextView>(R.id.title).setText(title); v.findViewById<TextView>(R.id.hint).text = value
            v.asButton(); v.setOnClickListener { d.dismiss(); go() }
        }
        row(R.string.ps_voice, (PlayerService.bookVoice(ctx) ?: Voices.currentName(ctx))?.let { Speaker.label(it) } ?: ctx.getString(R.string.reader_no_voice)) { pick.voice() }
        row(R.string.fe_engine, EnglishProxy.reader(ctx, engine, true)?.label ?: ctx.getString(R.string.app_name)) { pick.engine() }
        val on = Dicts.Kind.values().sumOf { k -> val off = engine.off(k); engine.dictFiles(k).count { Dicts.name(it) !in off } }
        row(R.string.act_dict, ctx.getString(R.string.voice_dicts_on, on)) { ctx.startActivity(SettingsActivity.dicts(ctx)) }
        return d
    }

    /** Скорость автолистания; книга под окном листается дальше. */
    fun auto(ctx: Context, prefs: ReadingPrefs): Dialog {
        val d = MaterialAlertDialogBuilder(ctx).setTitle(R.string.auto_title).setView(R.layout.item_slider).setPositiveButton(R.string.ps_done, null).show()
        fun words(x: Float) = ctx.getString(R.string.auto_wpm, x.toInt())
        val s = d.findViewById<Slider>(R.id.slider)!!; val value = d.findViewById<TextView>(R.id.value)!!; val pad = (24 * ctx.resources.displayMetrics.density).toInt()
        (d.findViewById<View>(R.id.head)!!.parent as View).run { setPadding(pad, paddingTop, pad, 0) }
        d.findViewById<TextView>(R.id.title)!!.setText(R.string.auto_speed); d.findViewById<TitleValue>(R.id.head)!!.widest = value.paint.measureText(words(800f))
        s.valueFrom = 60f; s.valueTo = 800f; s.stepSize = 10f; s.value = snap(prefs.autoSpeed.toFloat(), 60f, 800f, 10f)
        s.contentDescription = ctx.getString(R.string.auto_speed); s.spoken(::words); value.text = words(s.value)
        s.addOnChangeListener { _, x, _ -> value.text = words(x); prefs.autoSpeed = x.toInt() }
        for ((id, name, by) in listOf(Triple(R.id.less, R.string.ps_less, -10f), Triple(R.id.greater, R.string.ps_greater, 10f))) d.findViewById<View>(id)!!.run {
            contentDescription = ctx.getString(name, ctx.getString(R.string.auto_speed))
            setOnClickListener { s.value = snap(s.value + by, 60f, 800f, 10f); announceForAccessibility(words(s.value)) }
        }
        return d
    }

    /** Быстрое меню: значки [acts], касание закрывает лист и делает [run]. */
    fun quick(ctx: Context, acts: List<BookAct>, settings: () -> Unit, run: (BookAct) -> Unit): Dialog {
        val d = sheet(ctx, R.layout.sheet_quick); val grid = d.findViewById<LinearLayout>(R.id.quickGrid)!!
        d.findViewById<View>(R.id.quickSettings)!!.setOnClickListener { d.dismiss(); settings() }
        val all = acts.map { a -> (d.layoutInflater.inflate(R.layout.item_quick, grid, false) as TextView).apply { setText(a.label); setCompoundDrawablesRelativeWithIntrinsicBounds(0, a.icon, 0, 0); asButton(); setOnClickListener { d.dismiss(); run(a) } } }
        // в ряду столько, чтобы самое длинное слово подписи поместилось целиком
        val dp = ctx.resources.displayMetrics.density; val word = all.maxOfOrNull { b -> b.text.split(' ').maxOf(b.paint::measureText) } ?: 0f
        val n = ((minOf(ctx.resources.configuration.screenWidthDp, 640) - 16) / maxOf(80f, word / dp + 12)).toInt().coerceIn(1, 4)
        for (some in all.chunked(n)) grid.addView(LinearLayout(ctx).apply {
            for (b in some) addView(b)
            repeat(n - some.size) { addView(Space(ctx), LinearLayout.LayoutParams(some[0].layoutParams as LinearLayout.LayoutParams)) }
        })
        d.show()
        return d
    }

    /** Темп. Плееру [set] уходит через 300 мс после последнего движения: на каждое он готовил бы речь заново. [settings] - "Настроить". */
    fun tempo(ctx: Context, from: Float, settings: () -> Unit, set: (Float) -> Unit): Dialog {
        val d = sheet(ctx, R.layout.sheet_tempo)
        d.findViewById<View>(R.id.tempoSettings)!!.setOnClickListener { d.dismiss(); settings() }
        val slider = d.findViewById<Slider>(R.id.tempoSlider)!!
        val value = d.findViewById<TextView>(R.id.tempoValue)!!
        fun format(v: Float) = ReaderRules.tempo(v, ctx.uiLocale)
        slider.contentDescription = ctx.getString(R.string.reader_tempo)
        slider.spoken { format(it) }
        slider.value = ReaderRules.snapTempo(from)
        value.text = "×${format(from)}"   // введенный числом бывает и между делениями
        val total = d.findViewById<TextView>(R.id.tempoTotal)!!
        fun sum() { total.text = total(ctx, slider.value); total.visibility = if (total.text.isEmpty()) View.GONE else View.VISIBLE }
        sum()
        value.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO   // то же говорит ползунок
        var sent = slider.value
        val apply = Runnable { if (slider.value != sent) { sent = slider.value; set(sent) } }
        val ready = ArrayList<MaterialButton>(); val prefs = PlayerPrefs(ctx); val all = prefs.tempos
        fun mark() = ready.forEachIndexed { i, b -> b.isChecked = ReaderRules.snapTempo(slider.value) == all[i] }
        rows(d, d.findViewById(R.id.tempos)!!, all.map { "×${format(it)}" }, even = true) { b, i ->
            ready += b; b.isCheckable = true; b.contentDescription = ctx.getString(R.string.reader_tempo_desc, format(all[i]))
            b.setOnClickListener { slider.value = all[i]; mark() }   // лист открыт: послушать и подправить
        }
        mark()
        slider.addOnChangeListener { _, v, _ -> value.text = "×${format(v)}"; mark(); sum(); slider.removeCallbacks(apply); slider.postDelayed(apply, 300) }
        val step = prefs.tempoStep
        fun step(id: Int, name: Int, by: Float) = d.findViewById<View>(id)!!.run {
            contentDescription = ctx.getString(name, format(step))
            setOnClickListener { slider.value = ReaderRules.snapTempo(slider.value + by); announceForAccessibility(format(slider.value)) }
        }
        step(R.id.slower, R.string.reader_slower, -step); step(R.id.faster, R.string.reader_faster, step)
        // лист закрыли раньше, чем прошли 300 мс: выбранное не теряется
        d.setOnDismissListener { slider.removeCallbacks(apply); apply.run() }
        d.show()
        return d
    }

    /** Каким выйдет темп вместе с ползунком RuVoice; "" - там ×1. */
    fun total(ctx: Context, tempo: Float): String {
        val engine = Prefs(ctx).rate
        fun f(v: Float) = ReaderRules.tempo(v, ctx.uiLocale)
        return if (engine == 1f) "" else ctx.getString(R.string.reader_tempo_total, f(engine), f(PlayerRules.pace(tempo, engine)))
    }

    /** Таймер сна: одно касание заводит и закрывает лист. [left] - остаток из LiveState, [set] - минуты, 0, главы со знаком минус или
     * TO_MARK. [markAhead] - впереди есть закладка, [chaptersTime] - сколько мс читать столько глав (0 - неизвестно), [settings] - "Настроить". */
    fun timer(ctx: Context, left: Long, prefs: PlayerPrefs, set: (Int) -> Unit, more: () -> Unit, markAhead: Boolean = false, chaptersTime: (Int) -> Long = { 0 }, settings: () -> Unit = {}): Dialog {
        val d = sheet(ctx, R.layout.sheet_timer); val toMark = left == PlayerRules.TO_MARK.toLong()
        d.findViewById<View>(R.id.timerSettings)!!.setOnClickListener { d.dismiss(); settings() }
        timerTitle(d, left, prefs.timerSeconds)
        d.findViewById<TextView>(R.id.timerResets)!!.run {
            val by = listOfNotNull(when (prefs.timerTouch) { 0 -> R.string.reader_resets_touch; 1 -> R.string.reader_resets_touch_end; else -> null },
                R.string.reader_resets_volume.takeIf { prefs.timerVolume },
                R.string.reader_resets_shake.takeIf { prefs.motion && prefs.motionMode == 0 })   // в режиме 1 движение считается только перед остановкой
            visibility = if (by.isNotEmpty() && (left > 0 || left < -1 && !toMark)) View.VISIBLE else View.GONE
            text = ctx.getString(R.string.reader_timer_resets, by.joinToString(", ") { ctx.getString(it) })
        }
        fun choice(b: MaterialButton, minutes: Int) {
            b.isCheckable = true; b.isChecked = minutes == if (left <= 0) left.toInt() else prefs.timerMinutes
            b.setOnClickListener { set(minutes); d.dismiss() }
        }
        val grid = d.findViewById<ViewGroup>(R.id.minutes)!!
        fun fill() = prefs.timerTerms.let { all -> rows(d, grid, all.map { "$it" }) { b, i -> b.contentDescription = term(ctx, all[i]); choice(b, all[i]) } }
        fill()
        var edit: Dialog? = null
        d.findViewById<View>(R.id.editTerms)!!.setOnClickListener { edit = terms(ctx, prefs, ::fill) }
        d.setOnDismissListener { edit?.dismiss() }
        fun chaptersTerm(n: Int) = listOf(term(ctx, -n), ctx.hours(ReaderRules.leftMin(chaptersTime(n)))).filter { it.isNotEmpty() }.joinToString(", ")
        d.findViewById<MaterialButton>(R.id.toChapterEnd)!!.let { it.text = chaptersTerm(1); choice(it, -1) }
        d.findViewById<MaterialButton>(R.id.toMark)!!.let { choice(it, PlayerRules.TO_MARK); it.visibility = if (markAhead || toMark) View.VISIBLE else View.GONE }
        rows(d, d.findViewById(R.id.chapters)!!, (2..PlayerRules.MAX_CHAPTERS).map(::chaptersTerm), even = true) { b, i -> choice(b, -(i + 2)) }
        d.findViewById<MaterialButton>(R.id.timerMore)!!.apply {
            text = if (left < 0) ctx.getString(R.string.player_timer_chapter) else ctx.getString(R.string.player_timer_more, prefs.timerMoreMin)
            visibility = if (left != 0L && !toMark) View.VISIBLE else View.GONE
            setOnClickListener { more(); d.dismiss() }
        }
        d.findViewById<View>(R.id.timerOff)!!.apply { visibility = if (left != 0L) View.VISIBLE else View.GONE; setOnClickListener { set(0); d.dismiss() } }
        d.findViewById<MaterialSwitch>(R.id.everyStart)!!.apply { isChecked = prefs.timerEveryStart; setOnCheckedChangeListener { _, on -> prefs.timerEveryStart = on } }
        d.show()
        // на Samsung кнопки окна после show() однострочные, что бы ни стояло в разметке, и крупным шрифтом обрывались многоточием
        for (id in listOf(R.id.toChapterEnd, R.id.toMark, R.id.timerMore, R.id.timerOff, R.id.editTerms, R.id.timerSettings)) d.findViewById<MaterialButton>(id)!!.isSingleLine = false
        return d
    }

    /** Кнопки с подписями [names] рядами в [grid] листа [d]; [set] - остальное у кнопки. [even]: ряды поровну, если получится. */
    private fun rows(d: Dialog, grid: ViewGroup, names: List<String>, even: Boolean = false, set: (MaterialButton, Int) -> Unit) {
        val ctx = grid.context
        grid.removeAllViews()
        fun newRow() = LinearLayout(ctx).also(grid::addView)
        var row = newRow()
        val all = names.mapIndexed { i, s -> (d.layoutInflater.inflate(R.layout.item_minutes, row, false) as MaterialButton).also { it.text = s; set(it, i) } }
        // лист не шире 640 dp, поля по 16 dp; в ряду столько, сколько подписей помещается целиком и чтобы не промахнуться спросонья
        val dp = ctx.resources.displayMetrics.density
        val fits = ((minOf(ctx.resources.configuration.screenWidthDp, 640) - 32) / maxOf(72f, all.maxOf { it.paint.measureText(it.text.toString()) } / dp + 24)).toInt().coerceIn(1, all.size)
        val n = if (even) (fits downTo 1).first { all.size % it == 0 } else fits
        all.forEachIndexed { i, b -> if (i > 0 && i % n == 0) row = newRow(); row.addView(b) }
        repeat((n - all.size % n) % n) { row.addView(Space(ctx), LinearLayout.LayoutParams(all[0].layoutParams as LinearLayout.LayoutParams)) }   // короткий ряд той же сеткой
    }

    /** Заголовок листа таймера с живым остатком; чтецу - минутами, чтобы не говорил каждую секунду. */
    fun timerTitle(d: Dialog, left: Long, seconds: Boolean) = d.findViewById<TextView>(R.id.timerTitle)!!.run {
        val min = ReaderRules.minutes(left)
        val words = if (left < 0) chapters(context, left) else context.getString(if (min > 0) R.string.reader_timer_desc_left else R.string.reader_timer, min)
        text = if (left > 0) context.getString(R.string.reader_timer_left, timerLeft(context, left, seconds)) else words
        contentDescription = words
    }

    /** Остаток таймера цифрами: "19:42", без [seconds] "20 мин". */
    fun timerLeft(ctx: Context, left: Long, seconds: Boolean): String = if (seconds) ReaderRules.clock(left) else ctx.getString(R.string.reader_timer_min, ReaderRules.clockMin(left))

    /** Заведенный по главам или до закладки таймер словами; [left] - из LiveState, меньше нуля. */
    fun chapters(ctx: Context, left: Long): String =
        if (left == PlayerRules.TO_MARK.toLong()) ctx.getString(R.string.reader_timer_desc_mark) else if (left == -1L) ctx.getString(R.string.reader_timer_desc_chapter) else ctx.resources.getQuantityString(R.plurals.reader_timer_desc_chapters, -left.toInt(), -left.toInt())

    /** Срок таймера словами. */
    fun term(ctx: Context, minutes: Int): String =
        if (minutes < -1) ctx.resources.getQuantityString(R.plurals.reader_timer_chapters, -minutes, -minutes)
        else if (minutes <= 0) ctx.getString(if (minutes < 0) R.string.reader_timer_chapter else R.string.reader_timer_desc_off) else ctx.resources.getQuantityString(R.plurals.ps_minutes, minutes, minutes)

    /** Свой список сроков, один на лист и настройки; [done] - сохранили. */
    fun terms(ctx: Context, prefs: PlayerPrefs, done: () -> Unit): Dialog =
        list(ctx, R.string.ps_terms, ctx.getString(R.string.ps_terms_hint), ctx.getString(R.string.ps_terms_bad), prefs.timerTerms, PlayerRules.TIMER_TERMS, { it.joinToString(", ") }, PlayerRules::timerTerms) { prefs.timerTerms = it; done() }

    /** Свои темпы на кнопках, так же. */
    fun tempos(ctx: Context, prefs: PlayerPrefs, done: () -> Unit): Dialog =
        list(ctx, R.string.ps_tempos, ctx.getString(R.string.ps_tempos_hint), ctx.getString(R.string.ps_tempos_bad), prefs.tempos, PlayerRules.TEMPOS, { tempos(ctx, it) }, PlayerRules::tempos) { prefs.tempos = it; done() }
    /** Через точку с запятой: запятая в самих числах. */
    fun tempos(ctx: Context, all: List<Float>): String = all.joinToString("; ") { ReaderRules.tempo(it, ctx.uiLocale) }

    /** Порог датчика движения [title] числом не больше [max]. */
    fun force(ctx: Context, title: Int, now: Float, usual: Float, max: Float, save: (Float) -> Unit): Dialog {
        fun words(v: Float) = ReaderRules.tempo(v, ctx.uiLocale)
        return number(ctx, title, ctx.getString(R.string.ps_power_number, words(PlayerRules.NOISE), words(max)), ctx.getString(R.string.ps_power_less), PlayerRules.NOISE, max, false, now, usual, save)
    }

    /** Одно число от [lo] до [hi], целое, если [whole]; [unit] - в чем оно. */
    fun number(ctx: Context, title: Int, unit: Int, lo: Float, hi: Float, whole: Boolean, now: Float, usual: Float?, save: (Float) -> Unit): Dialog =
        number(ctx, title, ctx.getString(unit), ctx.getString(R.string.ps_num_range, ReaderRules.tempo(lo, ctx.uiLocale), ReaderRules.tempo(hi, ctx.uiLocale)), lo, hi, whole, now, usual, save)

    private fun number(ctx: Context, title: Int, about: String, help: String, lo: Float, hi: Float, whole: Boolean, now: Float, usual: Float?, save: (Float) -> Unit): Dialog {
        fun words(v: Float) = ReaderRules.tempo(v, ctx.uiLocale)
        return list(ctx, title, about, ctx.getString(R.string.ps_power_bad, words(lo), words(hi)), listOf(now), listOfNotNull(usual), { words(it[0]) },
            { t -> PlayerRules.typed(t, lo, hi, whole)?.let { listOf(it) } }, help, if (lo < 0) "-" else "") { save(it[0]) }
    }

    /** Окно со списком чисел в поле: сейчас [now], по кнопке [usual] (пусто - без нее). Ошибка у поля, окно с набранным остается. [help] - под полем, где
     * число одно. */
    private fun <T> list(ctx: Context, title: Int, about: String, bad: String, now: List<T>, usual: List<T>, words: (List<T>) -> String, parse: (String) -> List<T>?, help: String? = null, signs: String = "", save: (List<T>) -> Unit): Dialog {
        val box = FieldBox(ctx, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            hint = about; helperText = help
            val pad = (24 * resources.displayMetrics.density).toInt(); setPadding(pad, pad / 3, pad, 0)
        }
        val field = TextInputEditText(box.context).apply {
            // в несколько строк: длинный список крупным шрифтом виден целиком
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // точка и запятая: какую из них рисует клавиатура, зависит от нее
            if (help != null) { keyListener = DigitsKeyListener.getInstance("0123456789.,$signs"); setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or if (signs.isEmpty()) 0 else InputType.TYPE_NUMBER_FLAG_SIGNED) }
            doAfterTextChanged { box.error = null }
        }
        fun show(all: List<T>) { field.setText(words(all)); field.setSelection(field.length()) }
        box.addView(field); show(now)
        // под полем, а не третьей кнопкой окна: крупным шрифтом три встают столбиком и лежа не помещаются
        val reset = MaterialButton(ctx, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.ps_terms_default)
            setOnClickListener { show(usual); announceForAccessibility(field.text) }
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; addView(box)
            if (usual.isNotEmpty()) addView(reset, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = box.paddingLeft / 2 })
        }
        val d = MaterialAlertDialogBuilder(ctx).setTitle(title).setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.save, null).setNegativeButton(R.string.cancel, null).show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val all = parse(field.text.toString())
            if (all == null) { box.error = bad; field.requestFocus() } else { d.dismiss(); save(all) }
        }
        return d
    }

    /** Лист сразу раскрыт целиком: в альбомной ориентации наполовину открытый прятал бы кнопки. */
    private fun sheet(ctx: Context, layout: Int) = BottomSheetDialog(ctx).apply {
        setContentView(layout)
        // свои цвета бывают другой яркости, чем страница: под листом осталась бы чужая полоса с кнопками телефона
        if (Build.VERSION.SDK_INT >= 26 && UiLook.get(ctx).run { always || theme == ReaderTheme.OWN }) window?.let { w ->
            val bg = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceContainerLow, 0)
            w.navigationBarColor = bg; WindowCompat.getInsetsController(w, w.decorView).isAppearanceLightNavigationBars = !darkBg(bg)
        }
        behavior.skipCollapsed = true; behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }
}
