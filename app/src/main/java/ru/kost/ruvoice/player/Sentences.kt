package ru.kost.ruvoice.player

import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.Splitter
import ru.kost.ruvoice.text.TextLayer

object Sentences {
    /** Начала предложений абзаца, первое 0. Предложение ищется в тексте последовательно по первым 20 символам. */
    fun starts(paraText: String, rules: Rules, layer: TextLayer): IntArray {
        val out = ArrayList<Int>()
        var from = 0
        for (s in Splitter.sentences(paraText, rules, null, layer)) {
            val key = s.trim().take(20).trim()
            // ponytail: нормализация знаков в Splitter могла изменить начало, тогда предложение прикрепляется к концу прошлого
            val at = if (key.isEmpty()) -1 else paraText.indexOf(key, from)
            if (at < 0) continue
            out += at; from = at + s.trim().length.coerceAtLeast(1)
        }
        if (out.isEmpty() || out[0] != 0) out.add(0, 0)
        return out.toIntArray()
    }
}
