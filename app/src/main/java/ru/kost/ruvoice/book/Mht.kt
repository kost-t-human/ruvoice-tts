package ru.kost.ruvoice.book

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Веб-страница, которую браузер сохранил одним файлом (mht, mhtml): письмо из частей, первая text/html - сама страница.
 * ponytail: картинки лежат в соседних частях и не показываются; понадобятся - отдавать их по Content-Location. */
internal object Mht {
    /** Страница из [input] - в [to], дальше ее разбирает [HtmlFile]. true - файл обрезан. */
    fun html(input: InputStream, to: OutputStream): Boolean {
        val r = input.bufferedReader(Charsets.ISO_8859_1); val bounds = HashSet<String>()
        while (true) {
            val head = head(r); val type = head["content-type"].orEmpty().trimStart()
            boundRe.find(type)?.let { bounds += "--" + it.groupValues[1].ifEmpty { it.groupValues[2] }.trimEnd() }
            val page = type.startsWith("text/html", true); val body = StringBuilder()
            var l = r.readLine()
            while (l != null && l.trimEnd().let { it !in bounds && it.removeSuffix("--") !in bounds }) { checkStop(); if (page) body.append(l).append('\n'); l = r.readLine() }
            if (page) {
                val b = bytes(body, head["content-transfer-encoding"].orEmpty().lowercase())
                // кодировка из заголовка части главнее той, что в самой странице; UTF-16 узнается и так
                charsetRe.find(type)?.let { if (b.take(64).none { x -> x.toInt() == 0 }) to.write("<meta charset=\"${it.groupValues[1]}\">".toByteArray()) }
                to.write(b); return l == null
            }
            if (l == null) throw BookError(BookError.Reason.EMPTY, "mht")
        }
    }

    /** Заголовки до пустой строки. Продолжение длинного начинается с пробела. */
    private fun head(r: BufferedReader): Map<String, String> {
        val out = HashMap<String, String>(); var name = ""
        while (true) {
            checkStop(); val l = r.readLine() ?: break; if (l.isBlank()) break
            if (l[0] == ' ' || l[0] == '\t') out[name] = out[name].orEmpty() + l
            else { name = l.substringBefore(':').trim().lowercase(); out[name] = l.substringAfter(':', "").trim() }
        }
        return out
    }

    private fun bytes(s: CharSequence, how: String): ByteArray = when {
        "base64" in how -> s.toString().toByteArray(Charsets.ISO_8859_1).let { BookParser.base64(it, 0, it.size) } ?: ByteArray(0)
        "quoted-printable" in how -> {
            val out = ByteArrayOutputStream(s.length); var i = 0
            while (i < s.length) {
                val c = s[i++]; if (c != '=') { out.write(c.code); continue }
                val a = Character.digit(s.getOrElse(i) { ' ' }, 16); val b = Character.digit(s.getOrElse(i + 1) { ' ' }, 16)
                if (a >= 0 && b >= 0) { out.write(a * 16 + b); i += 2; continue }
                var e = i; while (e < s.length && (s[e] == ' ' || s[e] == '\t')) e++
                if (e < s.length && s[e] == '\n') i = e + 1 else out.write('='.code)   // "=" в конце строки - мягкий перенос
            }
            out.toByteArray()
        }
        else -> s.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private val boundRe = Regex("""\bboundary\s*=\s*(?:"([^"]+)"|([^";]+))""", RegexOption.IGNORE_CASE)
    private val charsetRe = Regex("""\bcharset\s*=\s*"?([\w.:-]+)""", RegexOption.IGNORE_CASE)
}
