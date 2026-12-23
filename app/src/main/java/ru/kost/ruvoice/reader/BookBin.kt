package ru.kost.ruvoice.reader

/** Книги, убранные из списка (uri), пока это еще можно отменить: не видно их только на экране, а записи, копии файлов и права целы.
 * Поэтому отмена ничего не восстанавливает, а умри процесс до срока - книги просто останутся в списке. */
class BookBin {
    /** Можно вернуть. */
    var waiting = emptySet<String>(); private set
    /** Вернуть уже нельзя, но из файла списка они еще не ушли. */
    private var going = emptySet<String>()
    /** Чего в списке не показывать. */
    val hidden get() = waiting + going

    /** Прежние к этому времени забраны ([take]). */
    fun put(uris: Set<String>) { waiting = uris }
    fun undo() { waiting = emptySet() }
    /** Срок вышел: убирать насовсем то, что вернулось; об итоге сказать [done]. */
    fun take(): Set<String> = waiting.also { going = going + it; waiting = emptySet() }
    fun done(uris: Set<String>) { going = going - uris }
}
