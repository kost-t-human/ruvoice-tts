package ru.kost.ruvoice.text

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.Pipeline
import ru.kost.ruvoice.TestData

class KaomojiTest {
    private fun found(s: String) = Kaomoji.find(s).map { s.substring(it) }

    @Test fun facesAreWhole() {
        for (f in listOf("(ಥ﹏ಥ)", "(^_^)", "(>_<)", "(T_T)", "(-_-;)", "(o_O)", "(´・ω・`)", "(￣▽￣)", "(≧▽≦)", "(；ω；)", "(ಠ_ಠ)", "( ͡° ͜ʖ ͡°)", "¯\\_(ツ)_/¯", "ヽ(´▽`)ノ", "(╯°□°)╯︵", "ʕ•ᴥ•ʔ", "(づ｡◕‿◕｡)づ", "(｀Д´)"))
            assertEquals(f, listOf(f), found("Он вздохнул $f и ушел."))
    }

    @Test fun plainBracketsAreNot() {
        for (t in listOf("(...)", "(см. ниже)", "(1–2)", "(a > b > c)", "(тот)", "(ОДО)", "(°C)", "(*)", "(!)", "(—)", "(a + b)", "(x > 0)", "(文字)", "(カタカナ)", "()", "(?!)", "(«Да»)", "(- и -)", "([12])"))
            assertEquals(t, emptyList<String>(), found("Он $t ушел."))
    }

    @Test fun spokenOnlyWhenAsked() {
        val d = TestData.data(); fun say(t: String, r: Rules, layer: TextLayer = Layers.RU) = Pipeline.plan(t, d, 0, 0, rules = r, layer = layer).joinToString(" ") { it.text }
        val on = Rules().with("kaomoji", true); assertFalse(Rules().on("kaomoji"))
        for ((f, w) in listOf("(ಥ﹏ಥ)" to "плачет", "(T_T)" to "плачет", "(^_^)" to "улыбается", "(ಠ_ಠ)" to "недоволен", "(⊙_⊙)" to "удивляется", "¯\\_(ツ)_/¯" to "пожимает плечами", "(╯°□°)╯︵ ┻━┻" to "переворачивает стол")) {
            assertEquals("Он ушел, $w.", say("Он ушел $f.", on)); assertFalse(w in say("Он ушел $f.", Rules())); assertFalse(w in say("Он ушел $f.", on.with("emoji_off", true)))
        }
        assertEquals("Ушел! улыбается, и пришел.", say("Ушел! (^_^) и пришел.", on)); assertEquals("улыбается", say("(^_^)", on))
        assertFalse("плачет" in say("Ён пайшоў (ಥ﹏ಥ).", on, Layers.of("be")))
    }
}
