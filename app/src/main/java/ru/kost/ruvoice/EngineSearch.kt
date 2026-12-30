package ru.kost.ruvoice

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.isVisible
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputLayout
import ru.kost.ruvoice.reader.SettingsSearch
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Rules

/** Все настройки движка для поиска. Своего списка почти нет: вкладки и блоки - из разметки, правила - из [Rules.rows]; словами
 * названо только то, что экраны собирают в коде. [ctx] - с темой окна. */
internal class EngineSearch(private val ctx: Context) {
    /** Где настройка: вкладка [tab], пункт меню [menu] или экран правил, английского, другого движка; там - по [id] или названию. */
    class Where(val tab: Int = -1, val menu: Int = 0, val english: Boolean = false, val foreign: Boolean = false, val id: Int = 0, val title: String = "")
    private class Row(val title: String, val place: String, var words: String, val where: Where)

    private val prefs = Prefs(ctx)
    private val rows = ArrayList<Row>()
    private fun s(id: Int) = ctx.getString(id)
    private fun res(name: String) = ctx.resources.getIdentifier(name, "string", ctx.packageName)

    fun items(go: (Where) -> Unit): List<SettingsSearch.Item> {
        rows.clear()
        val packs = Packs.installed(ctx.filesDir)
        val lang = Speaker.currentName(prefs.voice, SileroModels.speakers(ctx), packs)?.let { Speaker.lang(it, packs) } ?: "ru"
        for ((i, p) in listOf(R.string.tab_voice to R.layout.fragment_voice, R.string.tab_pauses to R.layout.fragment_pauses, R.string.tab_stress to R.layout.fragment_dict_list,
            R.string.tab_replace to R.layout.fragment_dict_list, R.string.tab_audit to R.layout.fragment_audit, R.string.tab_profiles to R.layout.fragment_profiles).withIndex()) {
            harvest(p.second, s(p.first)) { id, t -> Where(tab = i, id = id, title = t) }
            if (i == SettingsActivity.TAB_VOICE) for (t in FOREIGN_BLOCK) named(t, s(p.first) + ", " + s(R.string.fe_title)) { Where(tab = i, title = it) }
        }
        rules(lang, english = false); harvest(R.layout.fragment_rules, s(R.string.rules_title)) { id, t -> Where(id = id, title = t) }
        named(R.string.callers_title, s(R.string.rules_title) + ", " + s(R.string.rules_section_talkback)) { Where(title = it) }
        rules(lang, english = true)
        for (t in listOf(R.string.en_engine, R.string.en_voice)) named(t, s(R.string.english_title)) { Where(english = true, title = it) }
        for ((head, all) in FOREIGN) for (t in all) named(t, s(R.string.fe_title) + ", " + s(head)) { Where(foreign = true, title = it) }
        harvest(R.layout.item_fg_sliders, s(R.string.fe_title) + ", " + s(R.string.fe_section_sound)) { id, t -> Where(foreign = true, id = id, title = t) }
        for ((id, t) in MENU) named(t, s(R.string.es_menu)) { Where(menu = id) }
        rows.last { it.where.menu == R.id.ui_settings }.words += listOf(R.string.ui_language, R.string.ui_theme, R.string.ui_theme_light, R.string.ui_theme_dark, R.string.ui_accent, R.string.ps_font, R.string.ui_size, R.string.ui_words).joinToString(" ", " ") { s(it) }
        return rows.map { r -> SettingsSearch.Item(r.title, r.place, r.words + " " + synonyms(r.where.id), null, false) { go(r.where) } }
    }

    private fun synonyms(id: Int) = when (id) {
        R.id.rate, R.id.quoteRate, R.id.srRate, R.id.srMaxRate, R.id.enRate, R.id.fgRate -> s(R.string.es_words_rate)
        R.id.volume, R.id.srVolume, R.id.enVolume, R.id.fgVolume -> s(R.string.es_words_volume)
        else -> ""
    }

    private fun named(title: Int, place: String, where: (String) -> Where) {
        val hint = res(ctx.resources.getResourceEntryName(title) + "_hint")
        rows += Row(s(title), place, if (hint != 0) s(hint) else "", where(s(title)))
    }

    private fun rules(lang: String, english: Boolean) {
        val top = s(if (english) R.string.english_title else R.string.rules_title); var head = top
        for ((key, section) in Rules.rows(Layers.of(lang), english)) {
            if (section != null && !english) head = top + ", " + s(res("rules_section_$section"))
            val name = s(res("rule_$key"))
            rows += Row(name, head, s(res("rule_${key}_hint_$lang").takeIf { it != 0 } ?: res("rule_${key}_hint")), Where(english = english, title = name))
            if (key == "en_proxy_sr") rows += Row(s(R.string.en_min_words_sr), "$top, $name", s(R.string.en_min_words_sr_hint), Where(english = true, id = R.id.enMinWordsSr, title = s(R.string.en_min_words_sr)))
            for (l in BLOCKS[key].orEmpty()) harvest(l, "$top, $name") { id, t -> Where(english = english, id = id, title = t) }
        }
    }

    /** Поля, выключатели, ползунки и кнопки разметки [layout]; пояснения под ними и под заголовком - тоже слова для поиска. */
    private fun harvest(layout: Int, place: String, where: (Int, String) -> Where) {
        var head = ""; var about = ""; var last: Row? = null
        fun add(title: CharSequence?, id: Int) {
            if (title.isNullOrBlank() || id in OWN_SEARCH) return
            last = Row(title.toString(), if (head.isEmpty() || head == place) place else "$place, $head", about, where(id, title.toString())).also(rows::add)
        }
        fun walk(v: View) {
            when {
                v is TextInputLayout -> add(v.hint, v.editText?.id ?: 0)
                v is Button -> add(v.text, v.id)
                v is ImageView -> add(v.contentDescription, v.id)
                v is EditText || v is RadioGroup -> {}
                v is TextView -> if (v.tag == "heading") { head = v.text.toString(); about = ""; last = null }
                    else last?.let { it.words += " " + v.text } ?: run { about += " " + v.text }
                v is ViewGroup -> v.children.toList().let { all ->
                    // над ползунком - строка с названием и числом
                    for ((i, c) in all.withIndex()) if (all.getOrNull(i + 1) is Slider && c is ViewGroup) add((c.getChildAt(0) as TextView).text, all[i + 1].id) else if (c !is Slider) walk(c)
                }
            }
        }
        walk(LayoutInflater.from(ctx).inflate(layout, null))
    }

    companion object {
        private val OWN_SEARCH = setOf(R.id.filter, R.id.rulesFilter)
        /** Что [RulesFragment] вставляет под правилом. */
        private val BLOCKS = mapOf("sr_keep_loaded" to listOf(R.layout.item_sr_sliders), "sr_edit_field" to listOf(R.layout.item_sr_edit_markers), "caps_note" to listOf(R.layout.item_caps_note),
            "caps_part" to listOf(R.layout.item_caps_part), "quote_note" to listOf(R.layout.item_quote_note), "bracket_note" to listOf(R.layout.item_bracket_note), "focus" to listOf(R.layout.item_focus_level),
            "en_proxy_books" to listOf(R.layout.item_en_words), "en_proxy_sr" to listOf(R.layout.item_en_timeout, R.layout.item_en_sliders))
        private val FOREIGN_BLOCK = listOf(R.string.fe_title, R.string.fe_engine, R.string.fe_aloud, R.string.fe_voice, R.string.fe_more)
        private val FOREIGN = listOf(R.string.fe_section_stress to listOf(R.string.fe_stress, R.string.fe_homo, R.string.fe_check), R.string.fe_section_text to listOf(R.string.fe_latin, R.string.fe_abbr, R.string.fe_hard_e),
            R.string.fe_section_sound to listOf(R.string.fe_quote_voice), R.string.fe_section_other to listOf(R.string.fe_sr, R.string.fe_wait, R.string.fe_own_settings))
        private val MENU = listOf(R.id.books to R.string.books_title, R.id.rules to R.string.rules_title, R.id.english to R.string.english_title, R.id.export_settings to R.string.export_settings, R.id.import_settings to R.string.import_settings,
            R.id.voice_packs to R.string.voice_packs, R.id.setup_help to R.string.setup_title, R.id.troubleshoot to R.string.troubleshoot_title, R.id.ui_settings to R.string.ui_title, R.id.about to R.string.about_title)

        /** Показать настройку глазам и чтецу. Ее сейчас не видно (выключено то, от чего она зависит) - ближайшее видимое над ней. false - такой здесь нет. */
        fun show(root: View, id: Int, title: String): Boolean {
            fun byTitle(v: View): View? = if (v is TextView && v !is EditText && v.text.toString() == title) v else (v as? ViewGroup)?.children?.firstNotNullOfOrNull(::byTitle)
            var v = (if (id != 0) root.findViewById(id) else null) ?: byTitle(root) ?: return false
            // название - внутри своей строки, поле - внутри рамки с подписью
            val own = v; val inside = generateSequence(own) { it.parent as? View }.takeWhile { it !== root }
            if (own is EditText || own.id == R.id.title) inside.firstOrNull { if (own is EditText) it is TextInputLayout else it.isClickable }?.let { v = it }
            while (!v.isShown && v !== root) {
                val up = v.parent as ViewGroup
                v = (up.indexOfChild(v) - 1 downTo 0).map(up::getChildAt).firstOrNull { it.isVisible } ?: up
            }
            val over = (56 * v.resources.displayMetrics.density).toInt()
            v.requestRectangleOnScreen(Rect(0, -over, v.width, v.height), true)
            ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.2f, 1f, 0.2f, 1f).setDuration(1200).start()
            v.postDelayed({ v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 500)
            return true
        }
    }
}
