package ru.kost.ruvoice.book

import android.annotation.SuppressLint
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.pdf.PdfRendererPreV
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.ext.SdkExtensions
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import ru.kost.ruvoice.SileroModels
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException

/**
 * Текст страниц PDF, разбирает система ([PdfRendererPreV]). Чужой файл читает ее нативный код, поэтому в отдельном процессе
 * без прав и без доступа к данным приложения (isolatedProcess): упадет он, а голос и книги живы. На вход открытый файл и труба, в трубу
 * идут страницы, потом [END]; оборвалась без него - процесс умер.
 */
@SuppressLint("NewApi")   // спрашивают только при [supported]
class PdfService : Service() {
    override fun onBind(intent: Intent): IBinder = object : Binder() {
        // вызов без ответа (oneway), держать этот поток можно
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != READ) return super.onTransact(code, data, reply, flags)
            val file = data.readFileDescriptor(); val out = data.readFileDescriptor()
            try { DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(out), 1 shl 16)).use { pages(file, it) } }
            catch (e: IOException) { Log.i(SileroModels.TAG, "pdf: читать перестали") }
            return true
        }
    }

    private fun pages(file: ParcelFileDescriptor, out: DataOutputStream) {
        val pdf = try { PdfRendererPreV(file) } catch (e: SecurityException) { return out.writeInt(LOCKED) } catch (e: Exception) { Log.w(SileroModels.TAG, "pdf: не открылся", e); return out.writeInt(BROKEN) }
        for (i in 0 until pdf.pageCount) {
            val b = try { pdf.openPage(i).use { p -> p.textContents.joinToString("\n") { it.text } }.toByteArray() } catch (e: Exception) { Log.w(SileroModels.TAG, "pdf: страница $i", e); null }
            if (b == null) out.writeInt(LOST) else { out.writeInt(b.size); out.write(b) }
            out.flush()   // по молчанию между страницами узнают, что разбор завис
        }
        out.writeInt(END)
    }

    companion object {
        private const val READ = IBinder.FIRST_CALL_TRANSACTION
        private const val END = -1; private const val LOST = -2; private const val LOCKED = -3; private const val BROKEN = -4
        /** Текста на странице столько не бывает. */
        private const val MAX_PAGE = 16 shl 20
        /** Дольше страницу не ждем. */
        private const val WAIT = 60_000L

        /** Умеет ли система: Android 15, а Android 12-14 после обновления через Google Play. */
        val supported: Boolean get() = Build.VERSION.SDK_INT >= 35 || Build.VERSION.SDK_INT >= 31 && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

        /** Текст страниц файла по порядку, null - страница не прочлась. Прерывается через Thread.interrupt. */
        fun read(ctx: Context, file: File): Pages = once(ctx, file).let { if (it.cut) try { better(it, once(ctx, file)) } catch (e: BookError) { it } else it }   // умереть процесс мог и случайно, от нехватки памяти

        /** Из двух чтений одного файла: целое, а из обрезков - который длиннее. */
        internal fun better(a: Pages, b: Pages) = if (!b.cut || a.cut && b.size > a.size) b else a

        /** [cut] - процесс умер или завис, не дойдя до конца: то, что до этого, прочлось. */
        class Pages(list: List<String?>, val cut: Boolean) : List<String?> by list

        private fun once(ctx: Context, file: File): Pages {
            val (from, to) = ParcelFileDescriptor.createPipe()
            val c = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, b: IBinder) {
                    val p = Parcel.obtain()
                    try { to.use { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { f -> p.writeFileDescriptor(f.fileDescriptor); p.writeFileDescriptor(it.fileDescriptor); b.transact(READ, p, null, IBinder.FLAG_ONEWAY) } } }
                    catch (e: Exception) { Log.w(SileroModels.TAG, "pdf: служба", e) }   // труба закрыта, об этом узнает читающий
                    finally { p.recycle() }
                }
                override fun onServiceDisconnected(name: ComponentName) {}
            }
            try {
                val app = ctx.applicationContext
                // свой процесс на каждую книгу: плеер и запись не роняют друг друга
                if (!app.bindIsolatedService(Intent(app, PdfService::class.java), Context.BIND_AUTO_CREATE, "pdf${SystemClock.elapsedRealtimeNanos()}", { it.run() }, c)) throw BookError(BookError.Reason.DAMAGED, "pdf: bind")
                return Live(ParcelFileDescriptor.AutoCloseInputStream(from)).let { DataInputStream(BufferedInputStream(it, 1 shl 16)) }.use(::pages)
            } finally { runCatching { ctx.applicationContext.unbindService(c) }; from.close(); to.close() }
        }

        /** Длинам из трубы не верим: пишет их процесс, где разбирался чужой файл. */
        internal fun pages(i: DataInputStream): Pages {
            val out = ArrayList<String?>()
            try {
                while (true) when (val n = i.readInt()) {
                    END -> return Pages(out, false)
                    LOST -> out += null
                    LOCKED -> throw BookError(BookError.Reason.PASSWORD, "pdf")
                    BROKEN -> throw BookError(BookError.Reason.DAMAGED, "pdf")
                    else -> { if (n !in 0..MAX_PAGE) throw BookError(BookError.Reason.DAMAGED, "pdf: длина $n"); out += String(ByteArray(n).also(i::readFully)) }
                }
            } catch (e: IOException) {
                // система упала на одной странице или зависла на ней ([WAIT]): то, что до нее, прочлось
                if (out.any { !it.isNullOrBlank() }) return Pages(out + null, true)
                throw BookError(BookError.Reason.DAMAGED, "pdf: процесс умер или завис", e)
            }
        }

        /** Труба, которая помнит об отмене и о [WAIT]. */
        private class Live(val pipe: ParcelFileDescriptor.AutoCloseInputStream) : FilterInputStream(pipe) {
            private val poll = arrayOf(StructPollfd().apply { fd = pipe.fd; events = OsConstants.POLLIN.toShort() })
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val until = SystemClock.elapsedRealtime() + WAIT
                try { while (Os.poll(poll, 100) == 0) { checkStop(); if (SystemClock.elapsedRealtime() > until) throw IOException("pdf: нет ответа") } }
                catch (e: ErrnoException) { throw IOException(e) }
                checkStop(); return pipe.read(b, off, len)
            }
        }
    }
}
