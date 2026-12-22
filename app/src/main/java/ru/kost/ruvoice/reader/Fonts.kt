package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UserError
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/** Свои шрифты: копии .ttf и .otf в filesDir/fonts. */
object Fonts {
    const val MAX = 10 shl 20

    fun dir(ctx: Context) = File(ctx.filesDir, "fonts")

    fun list(dir: File): List<File> = dir.listFiles().orEmpty().filter { it.extension == "ttf" || it.extension == "otf" }.sortedBy { it.name }

    /** [path] - шрифт прямо в [dir]. Настройку приносит и чужой файл мест, а "Удалить шрифт" стирает файл по ней. */
    fun own(dir: File, path: String): Boolean = try {
        File(path).canonicalFile.let { it.parentFile == dir.canonicalFile && (it.extension == "ttf" || it.extension == "otf") }
    } catch (e: IOException) { false }

    /** Встроенный или свой, другого в ReadingPrefs.typeface быть не должно. */
    fun known(dir: File?, v: String): Boolean = v == "serif" || v == "sans" || v == "mono" || dir != null && own(dir, v)

    /** Имя шрифта для человека по пути из ReadingPrefs.typeface. */
    fun name(path: String): String = File(path).nameWithoutExtension

    /** Скопировать шрифт под именем [name]; тот же самый второй раз не копируется. Не шрифт или слишком большой -
     * [UserError], [dir] остается как был. [ok] - берет ли файл система. */
    fun add(dir: File, name: String, input: InputStream, ok: (File) -> Boolean = ::loads): File {
        val bytes = input.readUpTo(MAX + 1)
        if (bytes.size > MAX) throw UserError("шрифт больше 10 МБ", R.string.ps_font_big)
        val ext = kind(bytes) ?: throw bad()
        val base = name.substringAfterLast('/').substringBeforeLast('.').trim('.', ' ').take(60).ifEmpty { "font" }
        return publish(dir, base, ext, bytes, ok)
    }

    /** По одному: два разных файла с одним именем сразу взяли бы одно место, и проверенный шрифт подменился бы другим. */
    @Synchronized private fun publish(dir: File, base: String, ext: String, bytes: ByteArray, ok: (File) -> Boolean): File {
        dir.mkdirs()
        val to = generateSequence(1) { it + 1 }.map { File(dir, if (it == 1) "$base.$ext" else "$base ($it).$ext") }
            .first { !it.exists() || it.length() == bytes.size.toLong() && it.readBytes().contentEquals(bytes) }
        if (to.exists()) return to
        val tmp = File.createTempFile("font", ".tmp", dir)
        try {
            tmp.writeBytes(bytes)
            if (!ok(tmp) || !tmp.renameTo(to)) throw bad()
        } finally { tmp.delete() }
        return to
    }

    private fun bad() = UserError("не шрифт или файл поврежден", R.string.ps_font_bad)

    private fun InputStream.readUpTo(n: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 shl 10)
        while (out.size() < n) { val k = read(buf, 0, minOf(buf.size, n - out.size())); if (k < 0) break; out.write(buf, 0, k) }
        return out.toByteArray()
    }

    /** "ttf" или "otf" по содержимому; null - не шрифт, оборван или без букв. Остальные таблицы не проверяются: у многих
     * живых шрифтов в них мелкие огрехи. */
    private fun kind(b: ByteArray): String? {
        if (b.size < 12) return null
        val h = ByteBuffer.wrap(b)
        val ext = when (h.getInt(0)) { 0x00010000, 0x74727565 -> "ttf"; 0x4F54544F -> "otf"; else -> return null }
        val n = h.getShort(4).toInt() and 0xFFFF
        if (12 + 16 * n > b.size) return null
        val whole = (0 until n).map { 12 + 16 * it }.filter { at -> (h.getInt(at + 8).toLong() and 0xFFFFFFFFL) + (h.getInt(at + 12).toLong() and 0xFFFFFFFFL) <= b.size }
            .map { String(b, it, 4, Charsets.ISO_8859_1) }
        return ext.takeIf { "cmap" in whole && whole.any { it == "glyf" || it == "CFF " || it == "CFF2" } }
    }

    private fun loads(f: File) = if (Build.VERSION.SDK_INT >= 26) Typeface.Builder(f).build() != null else runCatching { Typeface.createFromFile(f) }.isSuccess
}
