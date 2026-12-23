package ru.kost.ruvoice.text

/**
 * Как читать числа и знаки, которые понимают по разному: "10:10" ([pair]), математику ([math]) и ходы партий ([chess]). 0 - решает тот,
 * кто выше: у книги - настройка плеера, у плеера - правила движка. Номера уходят в файл книг и в выгрузку: новые только в конец.
 */
data class Signs(val pair: Int = 0, val math: Int = 0, val chess: Int = 0) {
    /** Свой выбор, а где его нет - [common]. */
    fun or(common: Signs) = Signs(if (pair > 0) pair else common.pair, if (math > 0) math else common.math, if (chess > 0) chess else common.chess)

    fun rules(r: Rules): Rules {
        var out = r
        if (pair > 0) { out = Rules.PAIRS.foldIndexed(out) { i, o, k -> o.with(k, i == pair - TIME) }; if (pair <= TIME) out = out.with("times", true) }
        if (math > 0) out = out.with("arith", math != MATH_OFF).with("arith_always", math == MATH_ALWAYS)
        return if (chess > 0) out.with("chess", chess == CHESS_ON) else out
    }

    companion object {
        /** "10:10": по смыслу, всегда время, счет, отношение. */
        const val SENSE = 1; const val TIME = 2; const val SCORE = 3; const val RATIO = 4
        const val MATH_SENSE = 1; const val MATH_ALWAYS = 2; const val MATH_OFF = 3
        const val CHESS_ON = 1; const val CHESS_OFF = 2
        /** Что выходит по правилам движка, без нулей. */
        fun of(r: Rules) = Signs(Rules.PAIRS.indexOfFirst(r::on) + TIME, if (!r.on("arith")) MATH_OFF else if (r.on("arith_always")) MATH_ALWAYS else MATH_SENSE, if (r.on("chess")) CHESS_ON else CHESS_OFF)
        /** Из файла: чего эта версия не знает, того не выбирали. */
        fun of(pair: Int, math: Int, chess: Int) = Signs(pair.takeIf { it in 0..RATIO } ?: 0, math.takeIf { it in 0..MATH_OFF } ?: 0, chess.takeIf { it in 0..CHESS_OFF } ?: 0)
    }
}
