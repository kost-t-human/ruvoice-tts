package ru.kost.ruvoice.player

import android.media.AudioManager

/** Решения плеера без Android: сколько отмотать, можно ли запустить чтение кнопкой, что делать с фокусом. */
object PlayerRules {
    private const val MIN = 60_000L

    /** Сколько прошло с [pausedAt] (0 - паузы не было), по обычным часам: время переживает смерть процесса. */
    fun pausedFor(pausedAt: Long, now: Long): Long = if (pausedAt == 0L) 0 else (now - pausedAt).coerceAtLeast(0)

    /** На сколько предложений отмотать при продолжении после паузы. */
    fun rewind(pausedMs: Long): Int = when {
        pausedMs < MIN -> 0
        pausedMs < 10 * MIN -> 1
        pausedMs < 60 * MIN -> 2
        else -> 3
    }

    /** Машина и колонка жмут play сами, едва подключившись: после паузы дольше 30 минут play в первые 10 с после
     * подключения не от человека. Работает, пока сервис жив: поднятый самой кнопкой подключения не видел и играет. [connectedMs]: сколько прошло с подключения аудиоустройства, null - неизвестно. */
    fun buttonMayStart(pausedMs: Long, connectedMs: Long?): Boolean =
        pausedMs <= 30 * MIN || connectedMs == null || connectedMs > 10_000

    enum class Focus { NONE, DUCK, UNDUCK, PAUSE, RESUME, STOP, TIMER_STOP }

    /** [firing]: таймер сработал, дочитывается предложение; [focusPaused]: пауза от прошлой потери фокуса. */
    fun onFocus(change: Int, playing: Boolean, firing: Boolean, focusPaused: Boolean): Focus = when (change) {
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> Focus.DUCK
        AudioManager.AUDIOFOCUS_GAIN -> if (focusPaused) Focus.RESUME else Focus.UNDUCK
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS -> when {
            firing -> Focus.TIMER_STOP
            change == AudioManager.AUDIOFOCUS_LOSS && (playing || focusPaused) -> Focus.STOP
            playing -> Focus.PAUSE
            else -> Focus.NONE
        }
        else -> Focus.NONE
    }

    /** Громкость в последнюю минуту таймера: от 1.0 к 0.1. */
    fun fade(leftMs: Long): Float = (0.1f + 0.9f * leftMs / MIN).coerceIn(0.1f, 1f)

    /** Встряхивание продолжает чтение только минуту после остановки по таймеру. [timerStoppedAt] (elapsedRealtime) null:
     * чтение встало не от таймера (пауза, фокус, наушники, конец книги) или минуту отменила команда. */
    fun shakeResumes(timerStoppedAt: Long?, now: Long): Boolean = timerStoppedAt != null && now - timerStoppedAt in 0..SHAKE_MS
    const val SHAKE_MS = MIN

    /** Начало последнего IMAGE-абзаца не позже [offset]; [starts] по возрастанию. */
    fun lastImage(starts: IntArray, offset: Int): Int? = starts.lastOrNull { it <= offset }

    /** Запись о книге при открытии. [content] - хеш файла: другое содержимое по тому же uri - другая книга, место, метки
     * и правки прежней к ней не относятся; тот же файл, скачанный еще раз, сохраняет все. */
    fun entry(old: BookEntry?, uri: String, title: String, author: String, now: Long, content: String): BookEntry =
        if (old != null && old.content == content) old.copy(title = title, author = author, openedAt = now)
        else BookEntry(uri, title, author, 0, now, emptyList(), null, false, emptyList(), content = content)
}
