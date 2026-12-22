package ru.kost.ruvoice.player

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Лицо плеера для media3: состояние берет у [service], команды отдает ему. Книга - один элемент, длительность
 * и место в нем ([PlayerService.bar]) только показывают: перемотки по ним нет, случайное касание ночью унесло бы место. Темп принимает, а сам показывает 1: время
 * на полосе уже с ним, система умножила бы ход второй раз. Главный поток. */
@OptIn(UnstableApi::class)
class BookPlayer(looper: Looper, private val service: PlayerService) : SimpleBasePlayer(looper) {
    /** Состояние [service] сменилось. */
    fun refresh() = invalidateState()

    override fun getState(): State {
        val s = service
        val b = State.Builder().setAvailableCommands(COMMANDS)
            .setAudioAttributes(SPEECH)
            .setPlayWhenReady(s.wantsPlay, if (s.focusPaused) PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS else PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(s.playbackState)
            .setPlayerError(s.error)
        s.bookUri?.let { uri ->
            val item = MediaItem.Builder().setMediaId(uri.toString()).setMediaMetadata(s.metadata).build()
            // dynamic: без него уведомление на Android до 13 показывает бегущее время
            val bar = s.bar()
            b.setPlaylist(listOf(MediaItemData.Builder(uri).setMediaItem(item).setMediaMetadata(s.metadata).setIsDynamic(true)
                .setDurationUs(bar?.let { it.first * 1000 } ?: C.TIME_UNSET).build())).setContentPositionMs(bar?.second ?: 0)
        }
        return b.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = done { if (playWhenReady) service.userPlay() else service.userPause() }
    override fun handleStop() = done { service.userStop() }
    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters) = done { service.userTempo(playbackParameters.speed) }
    override fun handleRelease() = done {}

    fun skip(sentences: Int, long: Boolean = false) { service.userSkip(sentences, long) }

    private inline fun done(f: () -> Unit): ListenableFuture<*> { f(); return Futures.immediateVoidFuture() }

    private companion object {
        val COMMANDS: Player.Commands = Player.Commands.Builder().addAll(COMMAND_PLAY_PAUSE, COMMAND_STOP, COMMAND_SEEK_TO_NEXT,
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_FORWARD, COMMAND_SEEK_BACK, COMMAND_SET_SPEED_AND_PITCH, COMMAND_GET_CURRENT_MEDIA_ITEM,
            COMMAND_GET_TIMELINE, COMMAND_GET_METADATA, COMMAND_GET_AUDIO_ATTRIBUTES, COMMAND_RELEASE).build()
        val SPEECH: AudioAttributes = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
    }
}

/** Плеер для MediaSession: перемотка по предложениям. Не через handleSeek: у SimpleBasePlayer с одним элементом
 * seekToNext не делает ничего, а seekToPrevious уходит в начало. */
@OptIn(UnstableApi::class)
class BookControls(private val p: BookPlayer, private val prefs: PlayerPrefs) : ForwardingPlayer(p) {
    override fun seekToNext() = p.skip(prefs.skipShort)
    override fun seekToPrevious() = p.skip(-prefs.skipShort)
    override fun seekForward() = p.skip(prefs.skipLong, long = true)
    override fun seekBack() = p.skip(-prefs.skipLong, long = true)
}
