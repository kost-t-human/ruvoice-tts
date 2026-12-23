package ru.kost.ruvoice.reader

import android.app.Activity
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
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
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.dictLabel
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SpeechListener
import ru.kost.ruvoice.player.SpeechLoop
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.showStress
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Как читать слово или фразу: ударение, замена или не читать; где это действует. Касание гласной и кнопка в поле замены
 * произносят только выбранное, "Прослушать в предложении" читает предложение и дальше до конца абзаца. Все тем же путем, что
 * книгу, ничего не записывая. [edits] - правки этой книги, [whole] - можно ли править всю ее. [pause] - остановить книгу перед
 * первым звуком, true - она читала; закроют окно - [resume]. [save] - записать фразу: как читать (null - убрать прежнюю правку)
 * и где; продолжить книгу после записи - дело того, кто пишет ([goOn]). */
class PronounceDialog(private val ctx: Activity, private val doc: BookDoc, place: Pronounce, edits: List<ParaEdit>, whole: Boolean,
                      private val pause: () -> Boolean, private val resume: () -> Unit, private val save: (Pronounce, Pronounce.Scope, String?) -> Unit) {
    /** Что действует в этом абзаце, правки всей книги уже на своих местах. */
    private val known = Pronounce.at(place.para, edits)
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_pronounce, null) as ScrollView
    private val phrase: ChipGroup = view.findViewById(R.id.phrase)
    private val mode: MaterialButtonToggleGroup = view.findViewById(R.id.mode)
    private val stresses: LinearLayout = view.findViewById(R.id.stresses)
    private val readAs: TextView = view.findViewById(R.id.readAs)
    private val scopes: RadioGroup = view.findViewById(R.id.scopes)
    private val warn: TextView = view.findViewById(R.id.warn)
    private val listen: Button = view.findViewById(R.id.listen)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(ctx)
    private val work = Executors.newSingleThreadExecutor()
    /** Слово или фраза; внутри прежней фразы открывается вся она. */
    private var p = place.over(known)
    /** Выбранные гласные: место слова в абзаце - место в слове. Слово ушло из фразы и вернулось - выбор тот же. */
    private val chosen = HashMap<Int, Int>()
    /** Слова из словаря омографов, что встретились в окне. */
    private val homographs = HashSet<String>()
    /** Включенные списки: чье правило здесь сильнее. null - еще читаются или не прочитались. */
    private var rules: ((Pronounce) -> PronounceCheck)? = null
    /** Включен ли "Основной", куда пойдет строка. */
    private var mainOff = emptySet<Dicts.Kind>()
    /** Человек уже выбрал сам: подсказка словаря его выбор не трогает. */
    private var touched = false
    /** Номер последнего изменения: ответ проверки на прежнее опоздал. */
    private var turn = 0
    /** Номер последней просьбы о звуке: предложение, которое еще сверяется со списками, более новую не перебивает. */
    private var asks = 0
    @VisibleForTesting internal var preview: SpeechLoop? = null; private set
    /** [preview] читает предложение, а не само слово. */
    private var sentence = false
    /** Книга стоит из-за нас. */
    private var held = false
    /** Продолжать ее нельзя: звук забрали (звонок) или ушли с экрана. */
    private var gone = false
    /** Нажали "Сохранить": книга продолжит после записи. */
    private var saving = false
    val dialog: AlertDialog

    init {
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.pron_title).setView(view)
            .setPositiveButton(R.string.save) { _, _ -> say()?.let { saving = true; save(p, scope(), it) } }.setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { silence(); if (focused) abandonFocus(); work.shutdown(); if (!saving) goOn() }
            .setBackgroundInsetTop(dp(16)).setBackgroundInsetBottom(dp(16)).show()
        dialog.window!!.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        for (after in listOf(false, true)) add(after).setOnClickListener { grow(after) }
        val modes = mode.children.map { it as Button }.toList()
        mode.doOnLayout { if (modes.any { b -> b.paint.measureText(b.text.toString()) + b.paddingLeft + b.paddingRight > mode.width / modes.size }) mode.post { inColumn(modes) } }
        readAs.text = p.word
        remember(p); rebuild()
        val before = p.here(known).firstOrNull()?.replacement
        show(before ?: p.word, before == null || '+' in before && p.read(known).withIndex().all { (i, r) -> r != null && (r.equals(p.parts[i], true) || Pronounce.vowel(r, p.parts[i]) != null) })
        mode.addOnButtonCheckedListener { _, id, on -> if (on) {
            // поля больше нет, а клавиатура закрывала бы раздел
            if (id != R.id.modeReplace) ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
            picked()
        } }
        readAs.doAfterTextChanged { picked() }
        view.findViewById<TextInputLayout>(R.id.readAsBox).setEndIconOnClickListener { written()?.let(::sound) }
        view.findViewById<View>(R.id.scopeBook).visibility = if (whole) View.VISIBLE else View.GONE
        if (before != null && p.here(edits).isEmpty()) scopes.check(R.id.scopeBook)   // открыли правку всей книги
        view.findViewById<View>(R.id.remove).run {
            visibility = if (before == null) View.GONE else View.VISIBLE
            val old = p
            setOnClickListener { saving = true; save(old, scope(), null); dialog.dismiss() }
        }
        scopes.setOnCheckedChangeListener { _, _ ->
            pin(); unasked(); changed()
            // на низком экране совет появился бы за краем
            view.findViewById<View>(R.id.twoWays).run { if (visibility == View.VISIBLE) post { requestRectangleOnScreen(Rect(0, 0, width, height)) } }
        }
        listen.setOnClickListener { if (preview != null && sentence) stop() else playSentence() }
        changed()
        // список могли удалить прямо сейчас: без подсказки, но выбрать и записать можно
        work.execute { hint(::load)?.let { r -> main.post { if (dialog.isShowing) { rules = r.first; mainOff = r.second; changed() } } } }
        look(p, first = before == null && p.parts.size == 1)
        // первое касание должно звучать сразу: списки могли измениться, а модель - выгрузиться по простою
        loop(one(p.word), emptyList()) {}.preload()
        phrase.requestFocus()   // без касаний система отдала бы фокус "Прослушать", и низкое окно открылось бы с середины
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
        moved(text, after)
    }
    private fun shrink(after: Boolean) {
        val q = p.without(after) ?: return
        val text = p.shrink(readAs.text.toString(), after, known)
        p = q
        moved(text, after)
    }
    /** Фраза сменилась с этой стороны: фокус остается там же, на соседе, а если его больше нет - на крайнем слове. */
    private fun moved(text: String, after: Boolean) {
        val old = phrase.focusedChild; val spoken = phrase.children.any { it.isAccessibilityFocused }
        readAs.text = text
        rebuild(); picked()
        phrase.announceForAccessibility(p.word)
        val to = add(after).takeIf { it.visibility == View.VISIBLE } ?: phrase.getChildAt(if (after) phrase.childCount - 2 else 1)
        if (old != null) to.requestFocus()
        if (spoken) to.post { to.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    }

    /** Слова фразы, соседи и ряды гласных. */
    private fun rebuild() {
        phrase.removeViews(1, phrase.childCount - 2)
        neighbours()
        for ((i, w) in p.parts.withIndex()) {
            val edge = p.parts.size > 1 && (i == 0 || i == p.parts.lastIndex)
            val v = if (edge) (LayoutInflater.from(ctx).inflate(R.layout.item_phrase_word, phrase, false) as Button).apply {
                contentDescription = ctx.getString(R.string.pron_drop, w); setOnClickListener { shrink(after = i > 0) }
            } else TextView(ctx).apply { TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleLarge); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL }
            v.text = w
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
                c.setOnClickListener { chosen[at] = pos; picked(); say()?.let(::sound) }
            }
            stresses.addView(row)
        }
        val vowels = stresses.childCount > 0
        view.findViewById<View>(R.id.modeStress).isEnabled = vowels
        if (!vowels && mode.checkedButtonId == R.id.modeStress) check(R.id.modeReplace)
    }
    private fun neighbours() {
        for (after in listOf(false, true)) add(after).run {
            val n = p.next(after, known)
            visibility = if (n == null) View.GONE else View.VISIBLE
            text = n?.word; contentDescription = n?.let { ctx.getString(R.string.pron_add, it.word) }
        }
    }
    /** Слова, у которых есть что выбирать; одни односложные - все, где есть гласная. */
    private fun rows(): List<Int> {
        val n = p.parts.map { DictLines.vowelPositions(it).size }
        return n.indices.filter { n[it] > 1 }.ifEmpty { n.indices.filter { n[it] == 1 } }
    }
    /** Ударение слова [i]: выбранное, а без выбора и прежней правки "ё" (если слово не составное) или единственная гласная. */
    private fun vowel(i: Int): Int? = chosen[p.starts[i]] ?: p.parts[i].takeIf { p.read(known)[i] == null }?.let { w -> w.lowercase().indexOf('ё').takeIf { it >= 0 && '-' !in w } ?: DictLines.vowelPositions(w).singleOrNull() }

    private fun check(id: Int) { mode.check(if (id == R.id.modeStress && stresses.childCount == 0) R.id.modeReplace else id) }

    // --- что уже действует ---

    /** Прежние ударения слов [q] отметить чипами. */
    private fun remember(q: Pronounce) {
        val read = q.read(known)
        for (i in q.parts.indices) read[i]?.let { Pronounce.vowel(it, q.parts[i]) }?.let { if (q.starts[i] !in chosen) chosen[q.starts[i]] = it }
    }

    /** Открыть на чтении [said]: ударением, заменой или "не читать". */
    private fun show(said: String, stress: Boolean) {
        if (said.isNotEmpty() && !stress) readAs.text = said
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

    private fun <T> hint(f: () -> T): T? = try { f() } catch (e: IOException) { Log.w("RuVoice", "подсказка произношения", e); null }

    private fun lang() = Speaker.lang(PlayerService.bookVoice(ctx) ?: Voices.currentName(ctx).orEmpty(), Voices.packs(ctx))

    /** Списки голоса книги по порядку чтения. "Основного" еще нет - его место все равно известно, строка его заведет. */
    private fun load(): Pair<(Pronounce) -> PronounceCheck, Set<Dicts.Kind>> {
        val lang = lang()
        val off = Dicts.Kind.values().filterTo(HashSet()) { Dicts.MAIN in prefs.off(it) }
        fun files(k: Dicts.Kind) = (prefs.langDictFiles(k, lang) + Dicts.file(ctx.filesDir, k, Dicts.MAIN)).distinct()
            .sortedWith(compareBy<File> { !Dicts.isSystem(Dicts.name(it)) }.thenBy(Dicts.COLLATOR) { Dicts.name(it) })
        fun read(l: List<File>) = l.map { Dicts.name(it) to if (it.exists()) it.readLines() else emptyList() }
        val replace = prefs.langDictFiles(Dicts.Kind.REPLACE, lang); val stress = prefs.langDictFiles(Dicts.Kind.STRESS, lang)
        val words = DictCache.userWords(replace, stress); val r = read(files(Dicts.Kind.REPLACE))
        val st = read(files(Dicts.Kind.STRESS).dropWhile { Dicts.name(it) != Dicts.MAIN }.drop(1))
        var last: Pair<Pronounce, PronounceCheck>? = null   // зовут только с потока work
        return { q: Pronounce -> last?.takeIf { it.first === q }?.second ?: PronounceCheck(q, doc, known, words, r, st).also { last = q to it } } to off
    }

    private fun scope() = when (scopes.checkedRadioButtonId) { R.id.scopeAll -> Pronounce.Scope.ALL; R.id.scopeBook -> Pronounce.Scope.BOOK; else -> Pronounce.Scope.PARA }

    /** Поле замены без того, что сломало бы строку списка; null - пусто. */
    private fun written() = readAs.text.toString().trim().filter { it != '=' && it != '\n' }.ifBlank { null }

    /** Как читать: "" - не читать, null - еще ничего не выбрано. Слово фразы без выбранного ударения - как читалось. */
    private fun say(): String? = when (mode.checkedButtonId) {
        R.id.modeSkip -> ""
        R.id.modeReplace -> written()
        else -> if (rows().none { vowel(it) != null }) null
            else p.read(known).let { r -> p.say(p.parts.indices.map { i -> vowel(i)?.let { p.stressed(it, i) } ?: r[i] ?: p.parts[i] }) }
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
    private fun picked() { touched = true; pin(); unasked(); changed() }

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
        for ((box, m) in listOf(R.id.stressBox to R.id.modeStress, R.id.readAsBox to R.id.modeReplace, R.id.skipBox to R.id.modeSkip))
            view.findViewById<View>(box).visibility = if (mode.checkedButtonId == m) View.VISIBLE else View.INVISIBLE
        view.findViewById<View>(R.id.inDict).run { visibility = if (tag == p.word) View.VISIBLE else View.GONE }
        view.findViewById<View>(R.id.twoWays).visibility = if (scope() != Pronounce.Scope.PARA && p.parts.size == 1 && p.word.lowercase() in homographs) View.VISIBLE else View.GONE
        buttons()
        if (s == null || scope() != Pronounce.Scope.ALL) { tell(null); return }
        blocked(s) { if (at == turn) tell(it) }
    }
    private fun buttons() {
        val on = preview != null && sentence
        listen.setText(if (on) R.string.pron_stop else R.string.pron_listen)
        listen.isEnabled = on || say() != null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = say() != null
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
        if (kind in mainOff) { then(ctx.getString(R.string.pron_main_off, ctx.dictLabel(Dicts.MAIN))); return }
        work.execute {
            val by = r(q).blocker(kind, line, say)
            main.post { if (dialog.isShowing) then(by?.let { if (it.isEmpty()) ctx.getString(R.string.pron_book_stress) else ctx.getString(R.string.pron_blocked, it) }) }
        }
    }

    // --- прослушать ---

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val focusListener = AudioManager.OnAudioFocusChangeListener { if (it < 0) { if (it != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) gone = true; stop() } }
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

    /** Только [text]: книга из одного абзаца. */
    private fun sound(text: String) { silence(); one(text).let { start(it, it.chapters[0].paras[0], 0, emptyList(), false) } }
    private fun one(text: String) = BookDoc("", "", doc.lang, listOf(Chapter("", listOf(Para(ParaKind.TEXT, text, emptyList(), emptyList(), 0)))), emptyMap(), null)

    /** Чтец окна; [over] - дочитал или не смог, зовется не с главного потока. */
    private fun loop(book: BookDoc, edits: List<ParaEdit>, over: (Throwable?) -> Unit) = SpeechLoop(ctx, book, PlayerPrefs(ctx), { edits }, object : SpeechListener {
        override fun onWord(bookStart: Int, bookEnd: Int) {}
        override fun onSentence(bookStart: Int, bookEnd: Int) {}
        override fun onProgress(chars: Int, audioMs: Long) {}
        override fun onEnd() = over(null)
        override fun onError(e: Throwable) = over(e)
    }, capacityMs = 10_000, ownVoice = { PlayerService.ownVoice })

    private fun start(book: BookDoc, para: Para, at: Int, all: List<ParaEdit>, whole: Boolean) {
        if (pause()) { held = true; gone = false }   // после звонка или ухода ее запустили снова
        if (!focused && !requestFocus()) { buttons(); tell(ctx.getString(R.string.reader_trouble_focus)); return }
        focused = true
        lateinit var l: SpeechLoop
        l = loop(book, all) { e -> main.post { if (preview === l) { stop(); if (e != null) { turn++; tell(ctx.getString(R.string.reader_trouble_failed)) } } } }
        // читать нечего - чтение ушло бы в следующий абзац
        if (TtsTexts.build(para, l.sentenceStart(at) - para.start, book, false, all, "", "", "").text.none { it.isLetterOrDigit() }) {
            l.stop(); free(); buttons(); if (whole) tell(ctx.getString(R.string.pron_silent)); return
        }
        if (PlayerService.testMute) l.volume = PlayerService.TEST_GAIN
        l.stopAt = book.chapters.flatMap { it.paras }.firstOrNull { it.start > para.start }?.start ?: -1
        preview = l; sentence = whole
        l.play(at)
        buttons()
    }

    /** Звук оборвать, фокус оставить: следующий начнется сразу. */
    private fun silence() { asks++; preview?.stop(); preview = null }
    private fun free() { if (focused && (!held || gone)) abandonFocus() }
    private fun stop() { silence(); free(); if (dialog.isShowing) buttons() }

    /** С экрана ушли: ни окно, ни книга сами больше не зазвучат. */
    fun leave() { gone = true; stop() }

    /** Книга ждала закрытия окна: читать дальше. */
    fun goOn() { if (held && !gone) { held = false; resume() } }

    companion object {
        /** Проверка ветки Android 6-7: фокус просится по-старому и по-настоящему, звук при этом выключен. */
        @VisibleForTesting internal var testOldFocus = false
    }
}
