package ru.kost.ruvoice.reader

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.widget.PopupMenu
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import ru.kost.ruvoice.CursorEditText
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UiLook
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.dictLabel
import ru.kost.ruvoice.focusFirst
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.say
import ru.kost.ruvoice.showStress
import ru.kost.ruvoice.showWord
import ru.kost.ruvoice.text.Normalizer
import ru.kost.ruvoice.text.WordForms
import ru.kost.ruvoice.text.verbLike
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Как читать слово или фразу: ударение, замена или не читать; где это действует. Касание гласной и кнопка в поле замены
 * произносят только выбранное, "Прослушать в предложении" читает предложение и дальше до конца абзаца. Все тем же путем, что
 * книгу, ничего не записывая. [edits] - правки этой книги, [whole] - можно ли править всю ее. [pause] - остановить книгу перед
 * первым звуком, true - она читала; закроют окно - [resume]. [save] - записать фразу: как читать (null - убрать прежнюю правку)
 * и где, вместе с другими падежами слова; продолжить книгу после записи - дело того, кто пишет ([goOn]). [skips] - что в этой книге не читать.
 * [replace] - открыть сразу на замене, если место еще не правили; [draft] - открыть с тем, что выбрали до поворота; [keep] - выбор сменился, null - окно закрыл человек. */
class PronounceDialog(private val ctx: Activity, private val doc: BookDoc, private val place: Pronounce, private val edits: List<ParaEdit>, whole: Boolean, private val skips: List<SkipRule>,
                      pause: () -> Boolean, resume: () -> Unit, draft: Draft? = null, replace: Boolean = false, private val keep: (Draft?) -> Unit = {}, private val save: (Pronounce, Pronounce.Scope, String?, List<OtherForm>) -> Unit) {
    /** Выбор человека: слово, с которого открыли окно, фраза, гласные, поле замены, раздел и область. */
    class Draft(val place: Pronounce, val edits: List<ParaEdit>, val phrase: Pronounce, val chosen: Map<Int, Int>, val text: String, val cursor: Int, val mode: Int, val scope: Int, val touched: Boolean)
    /** Что действует в этом абзаце, правки всей книги уже на своих местах. */
    private val known = Pronounce.at(place.para, edits)
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_pronounce, null) as ScrollView
    private val phrase: ChipGroup = view.findViewById(R.id.phrase)
    private val mode: MaterialButtonToggleGroup = view.findViewById(R.id.mode)
    private val stresses: LinearLayout = view.findViewById(R.id.stresses)
    private val readAs: CursorEditText = view.findViewById(R.id.readAs)
    private val scopes: RadioGroup = view.findViewById(R.id.scopes)
    private val warn: TextView = view.findViewById(R.id.warn)
    private val listen: Button = view.findViewById(R.id.listen)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(ctx)
    private val look = ReadingPrefs(ctx)
    private val work = Executors.newSingleThreadExecutor()
    /** Слово или фраза; внутри прежней фразы открывается вся она. */
    private var p = draft?.phrase ?: place.over(known).let { it.ofBook(edits)?.first ?: it }
    /** Выбранные гласные: место слова в абзаце - место в слове. Слово ушло из фразы и вернулось - выбор тот же. */
    private val chosen = HashMap<Int, Int>()
    /** Слова из словаря омографов, что встретились в окне. */
    private val homographs = HashSet<String>()
    /** Включенные списки: чье правило здесь сильнее. null - еще читаются или не прочитались. */
    private var rules: ((Pronounce) -> PronounceCheck)? = null
    /** Списки, куда пойдет строка для всех книг. */
    private var into = Dicts.Kind.values().associateWith(prefs::fixDict)
    /** Виды, чей список выключен. */
    private var intoOff = emptySet<Dicts.Kind>()
    private val own by lazy { Dicts.Kind.values().associateWith(prefs::ownLists) }
    private var choosing: AlertDialog? = null
    /** Человек уже выбрал сам: подсказка словаря его выбор не трогает. */
    private var touched = false
    /** Номер последнего изменения: ответ проверки на прежнее опоздал. */
    private var turn = 0
    /** Номер последней просьбы о звуке: предложение, которое еще сверяется со списками, более новую не перебивает. */
    private var asks = 0
    private val trial = SoundTrial(ctx, pause, resume) { asks++; if (dialog.isShowing) buttons() }
    @VisibleForTesting internal val preview get() = trial.loop
    /** [preview] читает предложение, а не само слово. */
    private var sentence = false
    /** Нажали "Сохранить": книга продолжит после записи. */
    private var saving = false
    /** Цепочка чтения с нынешними списками; только поток [work], null - собрать заново. */
    private var chain: BookWhy? = null
    /** Счет других падежей: книга бывает длинной, остальные ответы его не ждут. */
    private val counting = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "word-forms") }
    /** То же, что [chain], для потока [counting]. */
    @Volatile private var alone: BookWhy? = null
    /** Слова книги, похожие на это; только поток [counting]. */
    private var seen: Pair<String, Map<String, OtherForms.Seen>>? = null
    /** Другие падежи слова, которые стоит поправить вместе с ним. */
    private var others = emptyList<OtherForm>()
    /** Для чего они посчитаны или считаются: слово, как читать и на одну ли книгу. Спросили другое - прежний счет бросается. */
    @Volatile private var othersOf: Triple<String, String, Boolean>? = null
    @VisibleForTesting internal var forms: FormsDialog? = null; private set
    /** Отмеченные в [forms]. */
    private var picked = emptyList<OtherForm>()
    /** Номер вопроса "почему так": ответ на прежний не показывается. */
    @Volatile private var whys = 0
    /** Строки, выключенные в этом окне: видны, пока оно открыто, и включаются обратно. */
    private val off = LinkedHashSet<DictRow>()
    /** Раскрыто "Еще в списках". */
    private var expanded = false
    val dialog: AlertDialog

    init {
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.pron_title).setView(view)
            .setPositiveButton(R.string.save) { _, _ -> say()?.let { saving = true; if (p.stars.isEmpty()) look.fixLast = scope(); save(p, scope(), it, picked) } }.setNegativeButton(R.string.cancel) { _, _ -> keep(null) }.setOnCancelListener { keep(null) }
            .setOnDismissListener { asks++; othersOf = null; popup?.dismiss(); choosing?.dismiss(); changes?.dialog?.dismiss(); forms?.dialog?.dismiss(); trial.close(); work.shutdown(); counting.shutdown(); if (!saving) goOn() }
            .setBackgroundInsetTop(dp(16)).setBackgroundInsetBottom(dp(16)).show()
        dialog.window!!.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        for (after in listOf(false, true)) add(after).setOnClickListener { grow(after) }
        val modes = mode.children.map { it as Button }.toList()
        mode.doOnLayout { if (modes.any { b -> b.paint.measureText(b.text.toString()) + b.paddingLeft + b.paddingRight > mode.width / modes.size }) mode.post { inColumn(modes) } }
        readAs.setText(p.word)
        draft?.let { chosen.putAll(it.chosen) }
        remember(p); rebuild()
        val old = place.over(known); val before = old.ofBook(edits)?.second ?: old.here(known).firstOrNull()?.replacement
        if (draft != null) { readAs.setText(draft.text); readAs.setSelection(draft.cursor.coerceIn(0, readAs.length())); check(draft.mode); touched = draft.touched }
        else show(before ?: p.word, before == null || '+' in before && p.read(known).withIndex().all { (i, r) -> r != null && (r.equals(p.parts[i], true) || Pronounce.vowel(r, p.parts[i]) != null) })
        if (replace && draft == null && before == null) check(R.id.modeReplace)
        mode.addOnButtonCheckedListener { _, id, on -> if (on) {
            // поля больше нет, а клавиатура закрывала бы раздел
            if (id != R.id.modeReplace) ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
            picked()
        } }
        readAs.doAfterTextChanged { picked(); marks() }   // удаление вперед курсора не двигает
        readAs.onCursorMoved = { marks(); if (dialog.isShowing) keep() }; marks()
        view.findViewById<TextInputLayout>(R.id.readAsBox).setEndIconOnClickListener { written()?.let(::hear) }
        view.findViewById<View>(R.id.scopeBook).visibility = if (whole) View.VISIBLE else View.GONE
        if (draft != null) scopes.check(draft.scope) else if (before != null) { if (p.here(edits).isEmpty()) scopes.check(R.id.scopeBook) }   // открыли правку всей книги
        else when (look.scope()) { Pronounce.Scope.ALL -> scopes.check(R.id.scopeAll); Pronounce.Scope.BOOK -> if (whole) scopes.check(R.id.scopeBook); Pronounce.Scope.PARA -> {} }
        view.findViewById<View>(R.id.remove).run {
            visibility = if (before == null) View.GONE else View.VISIBLE
            setOnClickListener { saving = true; save(old, scope(), null, emptyList()); dialog.dismiss() }
        }
        starScope(whole)
        scopes.setOnCheckedChangeListener { _, _ ->
            pin(); unasked(); changed(); keep()
            // на низком экране совет появился бы за краем
            view.findViewById<View>(R.id.twoWays).run { if (visibility == View.VISIBLE) post { requestRectangleOnScreen(Rect(0, 0, width, height)) } }
        }
        view.findViewById<View>(R.id.changes).setOnClickListener { changes() }
        view.findViewById<View>(R.id.list).run { clickLabel(ctx.getString(R.string.audit_target)); setOnClickListener { list() } }
        view.findViewById<View>(R.id.forms).setOnClickListener { forms() }
        // фраза здесь только та, что в книге: маска, regex и проверка на тексте - в окне словаря
        view.findViewById<View>(R.id.inList).setOnClickListener {
            val key = p.key; val say = say() ?: key
            keep(null); dialog.dismiss()
            ctx.startActivity(SettingsActivity.add(ctx, into.getValue(Dicts.Kind.REPLACE), DictLines.formatReplace(key, Pronounce.value(key, say), false)))
        }
        listen.setOnClickListener { if (preview != null && sentence) trial.stop() else playSentence() }
        changed()
        lists()
        look(p, first = before == null && p.parts.size == 1)
        now()
        // первое касание должно звучать сразу: списки могли измениться, а модель - выгрузиться по простою
        trial.reader(one(p.word)).preload()
        phrase.focusFirst()
        keep()
    }

    private fun inColumn(modes: List<Button>) {
        mode.orientation = LinearLayout.VERTICAL
        for (b in modes) { b.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); (b as MaterialButton).run { insetTop = 0; insetBottom = 0 }; b.minimumHeight = dp(48) }
    }
    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    // --- фраза ---

    private fun add(after: Boolean): MaterialButton = view.findViewById(if (after) R.id.addAfter else R.id.addBefore)

    private fun grow(after: Boolean) {
        val n = p.next(after, known) ?: return
        val text = p.grow(readAs.text.toString(), n, n.said(known), after)
        p += n
        remember(n); look(n)
        moved(text) { edge(after) }
    }
    private fun shrink(after: Boolean) {
        val q = p.without(after) ?: return
        val text = p.shrink(readAs.text.toString(), after, known)
        p = q
        moved(text) { edge(after) }
    }
    /** Звездочка вместо слова [i] или слово вместо звездочки. */
    private fun star(i: Int) {
        val text = p.swapped(readAs.text.toString(), i)
        p = p.star(i)
        moved(text) { phrase.getChildAt(i + 1) }
    }
    /** Сосед с этой стороны, а если его больше нет - крайнее слово. */
    private fun edge(after: Boolean): View = add(after).takeIf { it.visibility == View.VISIBLE } ?: phrase.getChildAt(if (after) phrase.childCount - 2 else 1)
    /** Со звездочкой "Только здесь" ничего не значит: слово на этом месте одно. */
    private fun starScope(whole: Boolean = view.findViewById<View>(R.id.scopeBook).visibility == View.VISIBLE) {
        val on = p.stars.isNotEmpty()
        view.findViewById<View>(R.id.scopePara).isEnabled = !on
        if (on && scope() == Pronounce.Scope.PARA) scopes.check(if (whole) R.id.scopeBook else R.id.scopeAll)
    }
    /** Фраза сменилась: фокус остается, где был, - на виде [to]. */
    private fun moved(text: String, to: () -> View) {
        val old = phrase.focusedChild; val spoken = phrase.children.any { it.isAccessibilityFocused }
        readAs.setText(text)
        rebuild(); starScope(); picked(); now()
        phrase.announceForAccessibility(p.parts.indices.joinToString(" ") { if (p.starred(it)) ctx.getString(R.string.pron_star) else p.parts[it] })
        val v = to()
        if (old != null) v.requestFocus()
        if (spoken) v.post { v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    }

    /** Слова фразы, соседи и ряды гласных. */
    private fun rebuild() {
        phrase.removeViews(1, phrase.childCount - 2)
        neighbours()
        for ((i, w) in p.parts.withIndex()) {
            val v = if (p.parts.size > 1) (LayoutInflater.from(ctx).inflate(R.layout.item_phrase_word, phrase, false) as Button).apply {
                contentDescription = if (p.starred(i)) ctx.getString(R.string.pron_starred, w) else w; clickLabel(ctx.getString(R.string.pron_word_menu)); setOnClickListener { wordMenu(this, i) }
                isEnabled = p.canStar(i) || i == 0 || i == p.parts.lastIndex   // слово между звездочками - опора фразы
            } else TextView(ctx).apply { TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleLarge); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL }
            v.text = if (p.starred(i)) "*" else w
            phrase.addView(v, i + 1)
        }
        stresses.removeAllViews()
        for (i in rows()) {
            val at = p.starts[i]; val w = p.parts[i]
            val row = ChipGroup(ctx).apply { isSingleSelection = true; isSelectionRequired = true; tag = at }
            for (pos in DictLines.vowelPositions(w)) (LayoutInflater.from(ctx).inflate(R.layout.item_chip, row, false) as Chip).let { c ->
                c.id = View.generateViewId(); c.showStress(w, pos); c.tag = pos
                row.addView(c)
                if (pos == vowel(i)) c.isChecked = true
                c.setOnClickListener { chosen[at] = pos; picked(); say()?.let(::hear) }
            }
            stresses.addView(row)
        }
        val vowels = stresses.childCount > 0
        view.findViewById<View>(R.id.modeStress).isEnabled = vowels
        if (!vowels && mode.checkedButtonId == R.id.modeStress) check(R.id.modeReplace)
    }
    /** Слово фразы: любое слово вместо него, оно само обратно, а крайнее можно и убрать. */
    private fun wordMenu(at: View, i: Int) = PopupMenu(UiLook.menu(ctx), at).run {
        if (p.canStar(i)) menu.add(if (p.starred(i)) ctx.getString(R.string.pron_unstar, p.parts[i]) else ctx.getString(R.string.pron_star) + " (*)").setOnMenuItemClickListener { star(i); true }
        if (i == 0 || i == p.parts.lastIndex) menu.add(R.string.pron_drop).setOnMenuItemClickListener { shrink(after = i > 0); true }
        if (menu.size() > 0) { popup = this; show(); dimPopup(look) }
    }
    private var popup: PopupMenu? = null
    private fun neighbours() {
        for (after in listOf(false, true)) add(after).run {
            val n = p.next(after, known)
            visibility = if (n == null) View.GONE else View.VISIBLE
            text = n?.word; contentDescription = n?.let { ctx.getString(R.string.pron_add, it.word) }
        }
    }
    /** Слова, у которых есть что выбирать; одни односложные - все, где есть гласная. */
    private fun rows(): List<Int> {
        val n = p.parts.mapIndexed { i, w -> if (p.starred(i)) 0 else DictLines.vowelPositions(w).size }
        return n.indices.filter { n[it] > 1 }.ifEmpty { n.indices.filter { n[it] == 1 } }
    }
    /** Ударение слова [i]: выбранное, а без выбора и прежней правки "ё" (если слово не составное) или единственная гласная. */
    private fun vowel(i: Int): Int? = chosen[p.starts[i]] ?: p.parts[i].takeIf { p.read(known)[i] == null }?.let { w -> w.lowercase().indexOf('ё').takeIf { it >= 0 && '-' !in w } ?: DictLines.vowelPositions(w).singleOrNull() }

    private fun check(id: Int) { mode.check(if (id == R.id.modeStress && stresses.childCount == 0) R.id.modeReplace else id) }

    // --- как читается сейчас и почему ---

    /** Спросить цепочку чтения о нынешней фразе. Окно молчит: ответ прочтут, когда дойдут до него. */
    private fun now() {
        val me = ++whys; val q = p
        work.execute {
            if (me != whys) return@execute
            val r = try { (chain ?: BookWhy(ctx, doc, known, skips).also { chain = it }).word(q) }
                catch (e: Throwable) { Log.w("RuVoice", "почему так читается: ${e.javaClass.simpleName}"); Reason(null, emptyList()) }   // в сообщении бывает текст книги
            main.post { if (dialog.isShowing && me == whys) because(r) }
        }
    }

    private fun because(r: Reason) {
        val said = if (r.said == null) ctx.getString(R.string.why_unknown) else if (r.said.isEmpty()) ctx.getString(R.string.why_silent) else ctx.getString(R.string.why_now, accents(r.said))
        val (own, other) = r.from.partition { it.row?.own == true }
        view.findViewById<TextView>(R.id.why).text = (listOf(said) + other.map(ctx::sourceText).distinct()).joinToString("\n")
        // кнопка, которую нажали, остается на месте вместе с фокусом
        val lines = view.findViewById<LinearLayout>(R.id.whyLines); val rows = (off + own.map { it.row!! }).toList()
        lines.children.filter { it.tag !in rows }.toList().forEach(lines::removeView)
        for (row in rows) {
            val on = row !in off; val text = ctx.rowText(row.kind, row.line)
            val v = lines.children.firstOrNull { it.tag == row } ?: LayoutInflater.from(ctx).inflate(R.layout.item_why, lines, false).also { it.tag = row; lines.addView(it) }
            v.findViewById<TextView>(R.id.whyLine).text = if (on) ctx.sourceText(Source(Source.Who.ROW, row = row)) else ctx.getString(R.string.why_is_off, text)
            v.findViewById<Button>(R.id.whyOpen).run { visibility = if (on) View.VISIBLE else View.GONE; opens(row) }
            v.findViewById<Button>(R.id.whySwitch).run {
                isEnabled = true; setText(if (on) R.string.why_off else R.string.why_on)
                contentDescription = ctx.getString(if (on) R.string.why_off_line else R.string.why_on_line, text)
                setOnClickListener { pin(); isEnabled = false; switch(row, !on) }
            }
        }
        rivals(r.lists, r.from.mapNotNullTo(HashSet()) { it.row })
    }

    private fun Button.opens(row: DictRow) {
        contentDescription = ctx.getString(R.string.why_open_line, ctx.rowText(row.kind, row.line))
        setOnClickListener { keep(null); dialog.dismiss(); ctx.startActivity(SettingsActivity.line(ctx, row.kind, row.list, row.line)) }
    }

    /** Все строки [all] об этом месте, действующие [acting] помечены: почему своя правка не победила. Раскрывается кнопкой. */
    private fun rivals(all: List<DictRow>, acting: Set<DictRow>) {
        val more = view.findViewById<Button>(R.id.whyMore); val box = view.findViewById<LinearLayout>(R.id.whyRivals)
        val n = all.count { it !in acting }
        box.removeViews(1, box.childCount - 1)   // первая - о порядке
        for (row in all) LayoutInflater.from(ctx).inflate(R.layout.item_why, box, false).let { v ->
            // вкладка названа: "Основной" есть и у замен, и у ударений
            val text = ctx.getString(if (row.kind == Dicts.Kind.REPLACE) R.string.tab_replace else R.string.tab_stress) + ". " + ctx.sourceText(Source(Source.Who.ROW, row = row))
            v.findViewById<TextView>(R.id.whyLine).text = if (row in acting) ctx.getString(R.string.why_acting, text) else text
            v.findViewById<Button>(R.id.whyOpen).opens(row)
            v.findViewById<View>(R.id.whySwitch).visibility = View.GONE
            box.addView(v)
        }
        fun show() {
            more.visibility = if (n > 0) View.VISIBLE else View.GONE
            box.visibility = if (n > 0 && expanded) View.VISIBLE else View.GONE
            val title = ctx.getString(R.string.why_more, n)
            more.text = "$title ${if (expanded) '▴' else '▾'}"; more.contentDescription = title   // треугольник чтецу - состояние словами
            more.say(ctx.getString(if (expanded) R.string.state_expanded else R.string.state_collapsed))
        }
        more.setOnClickListener { pin(); expanded = !expanded; show() }
        show()
    }

    /** Выключить строку или включить снова: книга сразу читает по-новому. */
    private fun switch(row: DictRow, on: Boolean) = work.execute {
        val done = try { Dicts.switchLine(ctx.filesDir, row.kind, row.list, row.line, on) } catch (e: IOException) { Log.w("RuVoice", "строка списка", e); false }
        chain = null; alone = null
        main.post {
            if (done) PlayerService.refresh()
            if (!dialog.isShowing) return@post
            if (done) { if (on) off -= row else off += row } else Toast.makeText(ctx, R.string.why_failed, Toast.LENGTH_LONG).show()
            othersOf = null; now(); lists()
        }
    }

    // --- что уже действует ---

    /** Прочитать списки для [rules]. Список могли удалить прямо сейчас: без подсказки, но выбрать и записать можно. */
    private fun lists() { val to = into; work.execute { hint { load(to) }?.let { r -> main.post { if (dialog.isShowing && to === into) { rules = r.first; intoOff = r.second; changed() } } } } }

    /** Список, куда ляжет строка для всех книг; один на все книги. */
    private fun list() {
        val kind = p.line(say() ?: return).first
        pin()
        choosing = pickList(ctx, prefs, kind, R.string.audit_target) { into = into + (kind to it); unasked(); rules = null; lists(); changed() }
    }

    /** Прежние ударения слов [q] отметить чипами. */
    private fun remember(q: Pronounce) {
        val read = q.read(known)
        for (i in q.parts.indices) read[i]?.let { Pronounce.vowel(it, q.parts[i]) }?.let { if (q.starts[i] !in chosen) chosen[q.starts[i]] = it }
    }

    /** Открыть на чтении [said]: ударением, заменой или "не читать". */
    private fun show(said: String, stress: Boolean) {
        if (said.isNotEmpty() && !stress) readAs.setText(said)
        check(if (said.isEmpty()) R.id.modeSkip else if (stress) R.id.modeStress else R.id.modeReplace)
        touched = false
    }

    /** Что о словах [q] знают словари: ударение отмечается, если его не выбирали. У добавленного слова - только единственное
     * известное: за человека омограф не решать. [first] - слово, с которым открыли окно: действует первое чтение, оно может
     * быть и заменой. */
    private fun look(q: Pronounce, first: Boolean = false) = work.execute {
        val found = hint { q.parts.map(::variants) } ?: return@execute
        main.post {
            if (!dialog.isShowing) return@post
            for ((i, w) in q.parts.withIndex()) {
                val (v, homo) = found[i]
                if (homo) homographs += w.lowercase()
                val one = if (first) v.firstOrNull() else v.singleOrNull()
                val pos = one?.let { Pronounce.vowel(it, w) }
                if (pos != null && q.starts[i] !in chosen && q.read(known)[i] == null) chosen[q.starts[i]] = pos
                if (first && one != null && pos == null && !touched) show(one, false)
            }
            // чтения, которых чипами не показать: "все" и "всё"
            val other = found.singleOrNull()?.first.orEmpty().filter { Pronounce.vowel(it, q.word) == null }
            view.findViewById<TextView>(R.id.inDict).run { if (tag == null && other.isNotEmpty()) { tag = q.word; text = ctx.getString(R.string.pron_in_dict, other.joinToString(", ", transform = DictLines::accentDisplay)) } }
            mark(); changed()
        }
    }
    /** Отметить в готовых рядах то, что узнали: сами ряды прежние, фокус чтеца на месте. */
    private fun mark() {
        for (i in rows()) stresses.children.firstOrNull { it.tag == p.starts[i] }?.let { row -> (row as ChipGroup).children.firstOrNull { it.tag == vowel(i) }?.let { (it as Chip).isChecked = true } }
    }

    private fun <T> hint(f: () -> T): T? = try { f() } catch (e: Throwable) { Log.w("RuVoice", "подсказка произношения: ${e.javaClass.simpleName}"); null }   // без нее окно работает, а вместе с процессом замолчала бы книга

    private fun lang() = bookLang(ctx)

    /** Списки голоса книги по порядку чтения, строка ляжет в [to]. "Основного" еще нет - его место все равно известно, строка его заведет. */
    private fun load(to: Map<Dicts.Kind, String>): Pair<(Pronounce) -> PronounceCheck, Set<Dicts.Kind>> {
        val lang = lang()
        val off = Dicts.Kind.values().filterTo(HashSet()) { to.getValue(it) in prefs.off(it) }
        fun files(k: Dicts.Kind) = (prefs.langDictFiles(k, lang) + Dicts.file(ctx.filesDir, k, to.getValue(k))).distinct()
            .sortedWith(Dicts.ORDER)
        fun read(l: List<File>) = l.map { Dicts.name(it) to if (it.exists()) it.readLines() else emptyList() }
        val replace = prefs.langDictFiles(Dicts.Kind.REPLACE, lang); val stress = prefs.langDictFiles(Dicts.Kind.STRESS, lang)
        val words = DictCache.userWords(replace, stress); val r = read(files(Dicts.Kind.REPLACE))
        val st = read(files(Dicts.Kind.STRESS).dropWhile { Dicts.name(it) != to[Dicts.Kind.STRESS] }.drop(1))
        var last: Pair<Pronounce, PronounceCheck>? = null   // зовут только с потока work
        return { q: Pronounce -> last?.takeIf { it.first === q }?.second ?: PronounceCheck(q, doc, known, words, r, st, to.getValue(Dicts.Kind.REPLACE)).also { last = q to it } } to off
    }

    private fun scope() = when (scopes.checkedRadioButtonId) { R.id.scopeAll -> Pronounce.Scope.ALL; R.id.scopeBook -> Pronounce.Scope.BOOK; else -> Pronounce.Scope.PARA }

    /** Поле замены без того, что сломало бы строку списка; null - пусто. */
    private fun written() = readAs.text.toString().trim().filter { it != '=' && it != '\n' }.ifBlank { null }

    /** Ряд ударений под полем замены: слово под курсором. */
    private var putting = false
    private fun marks() {
        if (putting) return
        val t = readAs.text.toString()
        view.findViewById<ChipGroup>(R.id.readAsStress).showWord(t, DictLines.wordRangeAt(t, readAs.selectionStart)) { s, at ->
            putting = true; readAs.setText(s); readAs.setSelection(at); putting = false
            marks(); written()?.let(::hear)
        }
    }

    /** Как читать: "" - не читать, null - еще ничего не выбрано. Слово фразы без выбранного ударения - как читалось. */
    private fun say(): String? = when (mode.checkedButtonId) {
        R.id.modeSkip -> ""
        R.id.modeReplace -> written()
        else -> if (rows().none { vowel(it) != null }) null
            else p.read(known).let { r -> p.say(p.parts.indices.map { i -> if (p.starred(i)) "*" else vowel(i)?.let { p.stressed(it, i) } ?: r[i] ?: p.parts[i] }) }
    }

    /** Чтения слова, которые уже известны: свои и системный списки, омографы и словарь ударений. Второе - омограф ли. */
    private fun variants(word: String): Pair<List<String>, Boolean> {
        val key = word.lowercase(); val lang = lang()
        val d = if (lang == "ru") SileroModels.shared(ctx).data else null
        val homo = d?.homodict?.get(key).orEmpty()
        return (listOfNotNull(prefs.userDict(lang)[key]) + homo +
            listOfNotNull(d?.exceptions?.get(key)?.let { x -> val w = if (x[1] < 0) key else key.replaceRange(x[1], x[1] + 1, "ё"); w.substring(0, x[0]) + "+" + w.substring(x[0]) }))
            .filter { it.isNotEmpty() }.distinct() to homo.isNotEmpty()
    }

    /** Предложение, которое еще сверяется со списками, с прежним выбором уже не начнется. */
    private fun unasked() { if (preview == null) asks++ }
    /** Человек выбрал сам. */
    private fun picked() { touched = true; pin(); unasked(); changed(); keep() }
    private fun keep() = keep(Draft(place, edits, p, HashMap(chosen), readAs.text.toString(), readAs.selectionStart, mode.checkedButtonId, scopes.checkedRadioButtonId, touched))

    /** Окном занялись: верх остается там, где оно встало по центру, а совет, предупреждение и новые слова двигают только низ.
     * Не влезает или открыта клавиатура - выше его поднимает система, потом возвращает. */
    private fun pin() {
        val w = dialog.window!!; val a = w.attributes
        if (a.gravity == Gravity.TOP || ViewCompat.getRootWindowInsets(w.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true) return
        val free = Rect().also(w.decorView::getWindowVisibleDisplayFrame)
        a.gravity = Gravity.TOP; a.y = (minOf(free.height(), ctx.window.decorView.height) - w.decorView.height) / 2   // в половине экрана - ее высота
        w.attributes = a
    }

    private fun changed() {
        val s = say(); val at = ++turn
        // место занято и под скрытые: высота окна от раздела не зависит
        for ((box, m) in listOf(R.id.stressBox to R.id.modeStress, R.id.replaceBox to R.id.modeReplace, R.id.skipBox to R.id.modeSkip))
            view.findViewById<View>(box).visibility = if (mode.checkedButtonId == m) View.VISIBLE else View.INVISIBLE
        view.findViewById<View>(R.id.inDict).run { visibility = if (tag == p.word) View.VISIBLE else View.GONE }
        val advice = if (p.stars.isNotEmpty()) R.string.pron_star_hint else if (scope() != Pronounce.Scope.PARA && p.parts.size == 1 && p.word.lowercase() in homographs) R.string.pron_two_ways else 0
        view.findViewById<TextView>(R.id.twoWays).run { visibility = if (advice == 0) View.GONE else View.VISIBLE; if (advice != 0 && tag != advice) { tag = advice; setText(advice) } }
        buttons(); others(s)
        if (s == null || scope() != Pronounce.Scope.ALL) { tell(null); return }
        blocked(s) { if (at == turn) tell(it) }
    }
    private fun buttons() {
        val on = preview != null && sentence
        val kind = say()?.takeIf { scope() == Pronounce.Scope.ALL }?.let { p.line(it).first }
        view.findViewById<View>(R.id.changes).visibility = if (kind != null) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.inList).visibility = if (scope() == Pronounce.Scope.ALL) View.VISIBLE else View.GONE
        view.findViewById<TextView>(R.id.list).run {
            visibility = if (kind != null && own.getValue(kind).size > 1) View.VISIBLE else View.GONE
            if (kind != null) text = ctx.getString(R.string.pron_list, ctx.dictLabel(into.getValue(kind)))
        }
        listen.setText(if (on) R.string.pron_stop else R.string.pron_listen)
        listen.isEnabled = on || say() != null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = say() != null
    }

    /** Что строка для всех книг изменит в этой главе. Звук отдать: окно слушает само, а книгу продолжит это. */
    private fun changes() {
        val say = say() ?: return; val q = p; val (kind, line) = q.line(say)
        pin(); trial.stop(); trial.close()
        changes = ChangesDialog(ctx, kind, into.getValue(kind), R.string.save, { t -> t + (if (t.isEmpty() || t.endsWith("\n")) "" else "\n") + line + "\n" }, q.para.start + q.range.first,
            { q.save(it, say, Pronounce.Scope.ALL) }) { dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
    }
    @VisibleForTesting internal var changes: ChangesDialog? = null; private set

    // --- остальные падежи ---

    /** Посчитать, какие еще падежи поправить вместе со словом, если правка не на одно место. */
    private fun others(s: String?) {
        val b = view.findViewById<TextView>(R.id.forms); val q = p; val where = scope()
        val key = if (s.isNullOrEmpty() || where == Pronounce.Scope.PARA || q.parts.size != 1) null else Triple(q.word, s, where == Pronounce.Scope.BOOK)
        if (key != null && key == othersOf) return
        fun show(l: List<OtherForm>) { others = l; b.visibility = if (l.isEmpty()) View.GONE else View.VISIBLE; b.text = ctx.getString(R.string.pron_forms, l.size); b.isEnabled = true }
        othersOf = key
        if (key == null) { show(emptyList()); return }
        b.isEnabled = false   // прежний счет не годится, но прятать кнопку на каждую букву замены - дергать окно
        counting.execute {
            val stop = { othersOf !== key }
            val r = if (stop()) null else try { count(q, key.second, key.third, stop) } catch (e: Throwable) { Log.w("RuVoice", "падежи: ${e.javaClass.simpleName}"); null }   // в сообщении бывает текст книги
            main.post { if (dialog.isShowing && !stop()) show(r.orEmpty()) }
        }
    }
    private fun count(q: Pronounce, say: String, book: Boolean, stop: () -> Boolean): List<OtherForm>? {
        val start = WordForms.prefix(q.word.lowercase()); if (start.length < 2 || lang() != "ru") return emptyList()
        val words = seen?.takeIf { it.first == start }?.second ?: (OtherForms.seen(doc.chapters.asSequence().flatMap { it.paras }, start, stop) ?: return null).also { seen = start to it }
        val m = SileroModels.shared(ctx).data.let { Normalizer.morph }   // таблицу ставят модели
        return OtherForms.find(q, say, book, edits, words, { (m?.tags(it) ?: 0) != 0 }, { verbLike(it, m) }) { (alone ?: BookWhy(ctx, doc, emptyList(), skips).also { alone = it }).alone(it, stop) }
    }

    private fun forms() {
        pin(); trial.stop()
        forms = FormsDialog(ctx, others, ::sound) { picked = it; dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
    }

    /** [why] - почему правка не прозвучит; перед ним - что с записью пропадет. */
    private fun tell(why: String?) {
        val lost = p.lost(known)?.let { ctx.getString(R.string.pron_lost, Pronounce(p.para, it.from until it.to).word, DictLines.accentDisplay(it.replacement)) }
        val text = listOfNotNull(lost, why).joinToString("\n").ifEmpty { null }
        warn.visibility = if (text == null) View.GONE else View.VISIBLE
        if (warn.text.toString() != text.orEmpty()) warn.text = text
    }

    /** Почему запись здесь не прозвучит, словами; null - прозвучит или неизвестно. Правил сотни, поэтому не на главном потоке. */
    private fun blocked(say: String, then: (String?) -> Unit) {
        val r = rules; val q = p
        if (r == null || scope() != Pronounce.Scope.ALL) { then(null); return }
        val (kind, line) = q.line(say)
        if (kind in intoOff) { then(ctx.getString(R.string.pron_main_off, ctx.dictLabel(into.getValue(kind)))); return }
        work.execute {
            val by = hint { r(q).blocker(kind, line, say) }
            main.post { if (dialog.isShowing) then(by?.let { if (it.isEmpty()) ctx.getString(R.string.pron_book_stress) else ctx.getString(R.string.pron_blocked, it) }) }
        }
    }

    // --- прослушать ---

    /** Читает то же, что прочтет книга после записи: правку, а если здесь сильнее другое правило - без нее, и говорит, какое.
     * ponytail: правка списка звучит подстановкой в этом месте, а не через временный список. */
    private fun playSentence() {
        val say = say() ?: return; silence(); val at = asks; val q = p
        listen.isEnabled = false   // пока сверяется со списками
        blocked(say) { by ->
            if (at != asks) return@blocked   // выбрали другое или просили другой звук: кнопку включили там
            tell(by)
            start(doc, q.para, q.para.start + q.range.first, q.put(known, listOfNotNull(q.edit(say).takeIf { by == null })), true)
        }
    }

    /** Чтение [say] словами этого места. */
    private fun hear(say: String) = sound(p.fill(say))
    /** Только [text]: книга из одного абзаца. */
    private fun sound(text: String) { silence(); one(text).let { start(it, it.chapters[0].paras[0], 0, emptyList(), false) } }
    private fun one(text: String) = SoundTrial.one(text, doc.lang)

    private fun start(book: BookDoc, para: Para, at: Int, all: List<ParaEdit>, whole: Boolean) {
        if (!trial.take()) { buttons(); tell(ctx.getString(R.string.reader_trouble_focus)); return }
        val mute = if (book === doc) skips + PlayerPrefs(ctx).brackets else emptyList()   // книга это пропустит, и проба тоже
        val l = trial.reader(book, all, skips = mute) { turn++; tell(ctx.getString(R.string.reader_trouble_failed)) }
        // читать нечего - чтение ушло бы в следующий абзац
        if (TtsTexts.build(para, l.sentenceStart(at) - para.start, book, false, all, "", "", "", skips = mute).text.none { it.isLetterOrDigit() }) {
            l.stop(); trial.free(); buttons(); if (whole) tell(ctx.getString(R.string.pron_silent)); return
        }
        l.stopAt = book.chapters.flatMap { it.paras }.firstOrNull { it.start > para.start }?.start ?: -1
        sentence = whole
        trial.play(l, at)
        buttons()
    }

    private fun silence() { asks++; trial.silence() }

    /** С экрана ушли: ни окно, ни книга сами больше не зазвучат. */
    fun leave() = trial.leave()

    /** Книга ждала закрытия окна: читать дальше. */
    fun goOn() = trial.goOn()
    /** Окно открыто вместо [old]: книга ждет теперь его. */
    fun after(old: PronounceDialog) = trial.after(old.trial)
}

/** В какой свой список вида [kind] писать исправления из книги; выбор запоминается. */
internal fun pickList(ctx: Context, prefs: Prefs, kind: Dicts.Kind, title: Int, then: (String) -> Unit): AlertDialog {
    val names = prefs.ownLists(kind); val off = prefs.off(kind)
    val shown = names.map { n -> ctx.dictLabel(n).let { if (n in off) ctx.getString(R.string.pron_list_off, it) else it } }
    return MaterialAlertDialogBuilder(ctx).setTitle(title).setNegativeButton(R.string.cancel, null)
        .setSingleChoiceItems(shown.toTypedArray(), names.indexOf(prefs.fixDict(kind))) { d, i -> prefs.setFixDict(kind, names[i]); d.dismiss(); then(names[i]) }.show()
}
