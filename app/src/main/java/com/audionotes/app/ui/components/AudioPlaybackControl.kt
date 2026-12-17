package com.audionotes.app.ui.components

import android.media.MediaPlayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.io.File

/**
 * Проигрывание аудиофайла записи.
 *
 * Ошибки обрабатываются явно: битый или удалённый файл не должен ронять
 * приложение, а сломанный плеер — освобождаться. Подготовка асинхронная
 * (`prepareAsync`), чтобы длинная запись не блокировала интерфейс.
 */
@Stable
class AudioPlayerController internal constructor(
    private val onError: (String) -> Unit
) {
    var isPlaying by mutableStateOf(false)
        private set

    var isPreparing by mutableStateOf(false)
        private set

    var positionMs by mutableLongStateOf(0L)
        private set

    var durationMs by mutableLongStateOf(0L)
        private set

    private var player: MediaPlayer? = null

    /** Текущая позиция воспроизведения в миллисекундах. */
    fun currentPosition(): Long =
        runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)

    /** Обновляет индикатор позиции (вызывается из таймера в интерфейсе). */
    fun refreshPosition() {
        if (isPlaying) positionMs = currentPosition()
    }

    /** Переключает воспроизведение: начать, пауза или продолжить. */
    fun toggle(audioPath: String) {
        val current = player
        if (current == null) {
            start(audioPath)
            return
        }
        if (isPlaying) {
            runCatching { current.pause() }
                .onFailure { fail("Не удалось поставить воспроизведение на паузу") }
            isPlaying = false
        } else {
            runCatching { current.start() }
                .onSuccess { isPlaying = true }
                .onFailure { fail("Не удалось продолжить воспроизведение") }
        }
    }

    private fun start(audioPath: String) {
        if (audioPath.isBlank() || !File(audioPath).exists()) {
            fail("Аудиофайл не найден")
            return
        }

        val created = MediaPlayer()
        try {
            created.setDataSource(audioPath)
            created.setOnPreparedListener { prepared ->
                isPreparing = false
                durationMs = prepared.duration.toLong().coerceAtLeast(0L)
                runCatching { prepared.start() }
                    .onFailure { fail("Не удалось начать воспроизведение") }
                isPlaying = true
            }
            created.setOnCompletionListener { finished ->
                isPlaying = false
                positionMs = 0L
                runCatching { finished.seekTo(0) }
            }
            created.setOnErrorListener { failed, _, _ ->
                isPreparing = false
                isPlaying = false
                runCatching { failed.release() }
                player = null
                fail("Не удалось воспроизвести запись")
                true
            }
            isPreparing = true
            created.prepareAsync()
            player = created
        } catch (e: Exception) {
            isPreparing = false
            runCatching { created.release() }
            player = null
            fail("Не удалось открыть аудиофайл: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun fail(message: String) {
        isPlaying = false
        isPreparing = false
        onError(message)
    }

    fun release() {
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
        isPlaying = false
        isPreparing = false
    }
}

/** Создаёт контроллер проигрывания и освобождает его при уходе с экрана. */
@Composable
fun rememberAudioPlayer(onError: (String) -> Unit = {}): AudioPlayerController {
    val controller = remember { AudioPlayerController(onError) }
    DisposableEffect(controller) {
        onDispose { controller.release() }
    }
    LaunchedEffect(controller) {
        while (true) {
            controller.refreshPosition()
            delay(300)
        }
    }
    return controller
}

/**
 * Кнопка прослушивания аудиофайла записи с индикатором позиции.
 */
@Composable
fun AudioPlaybackControl(
    audioPath: String,
    label: String,
    modifier: Modifier = Modifier,
    onError: (String) -> Unit = {}
) {
    val controller = rememberAudioPlayer(onError)

    OutlinedButton(
        onClick = { controller.toggle(audioPath) },
        enabled = !controller.isPreparing,
        modifier = modifier
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (controller.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Text(text = label)
            if (controller.isPlaying || controller.isPreparing) {
                Text(
                    text = " · ${formatPlaybackTime(controller.positionMs, controller.durationMs)}",
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}

private fun formatPlaybackTime(positionMs: Long, durationMs: Long): String {
    val totalSec = durationMs / 1000
    val curSec = positionMs / 1000
    fun fmt(value: Long): String {
        val m = value / 60
        val s = value % 60
        return String.format("%02d:%02d", m, s)
    }
    return if (totalSec > 0) "${fmt(curSec)} / ${fmt(totalSec)}" else fmt(curSec)
}
