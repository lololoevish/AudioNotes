package com.audionotes.app.asr

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Декодирует запись (AAC/M4A) в «сырой» PCM 16 кГц моно 16 бит.
 *
 * Зачем это нужно: распознаватель, читающий файл через
 * `EXTRA_AUDIO_SOURCE`, понимает только линейный PCM. Если подать ему
 * контейнер M4A, он получит мусор вместо речи — поэтому запись сначала
 * декодируется, а уже потом распознаётся.
 *
 * Файл получается **без заголовка**. Формат потока распознавателю и так
 * сообщается отдельными параметрами (`EXTRA_AUDIO_SOURCE_ENCODING`,
 * `EXTRA_AUDIO_SOURCE_SAMPLING_RATE`, `EXTRA_AUDIO_SOURCE_CHANNEL_COUNT`),
 * поэтому контейнер WAV тут только мешает: его 44 байта ушли бы в
 * распознаватель как «звук».
 *
 * Важно: поток обрабатывается **по частям**, без буферизации целиком.
 * Час лекции в 44,1 кГц — это 317 МБ PCM; при буферизации всего файла
 * телефон уходил бы в OutOfMemoryError. Поэтому декодер отдаёт данные
 * порциями, а [StreamingResampler] сразу пересчитывает их в 16 кГц
 * и пишет в файл через [PcmWriter].
 *
 * Логика пересчёта (resample) и записи байтов вынесены в отдельные чистые
 * функции — их можно проверить юнит-тестами без телефона.
 */
object PcmExtractor {

    /** Частота, которую ожидает распознаватель. */
    const val TARGET_SAMPLE_RATE = 16_000

    /**
     * Конвертирует [source] в PCM 16 кГц моно 16 бит и кладёт результат в [out].
     * Возвращает false, если декодирование не удалось.
     */
    fun extractToPcm(source: File, out: File): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var output: OutputStream? = null
        try {
            extractor.setDataSource(source.absolutePath)

            var trackIndex = -1
            var format: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(index)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = index
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) return false

            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            val sourceRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            output = BufferedOutputStream(FileOutputStream(out))
            val writer = PcmWriter(output)

            val resampler = StreamingResampler(sourceRate, channels)
            val chunk = ByteArray(64 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        if (inputBuffer == null) {
                            // Буфера нет — сигналим конец потока, чтобы не зациклиться.
                            codec.queueInputBuffer(
                                inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val size = extractor.readSampleData(inputBuffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(
                                    inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outputIndex >= 0) {
                    val outputBuffer = codec.getOutputBuffer(outputIndex)
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        outputBuffer.position(bufferInfo.offset)
                        val read = minOf(bufferInfo.size, chunk.size)
                        outputBuffer.get(chunk, 0, read)
                        resampler.accept(chunk, read) { sample -> writer.write(sample) }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }
                }
            }

            // Последние сэмплы, для которых не хватило «будущего» кадра.
            resampler.flush { sample -> writer.write(sample) }

            return writer.bytesWritten > 0
        } catch (e: Exception) {
            return false
        } finally {
            runCatching { output?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * Переводит PCM в моно 16 кГц (16 бит, little endian).
     *
     * Каналы усредняются, частота пересчитывается линейной интерполяцией —
     * для речи этого достаточно. Метод удобен для тестов и коротких файлов;
     * для длинных записей используется потоковый вариант.
     */
    fun resampleToMono16k(pcm: ByteArray, sourceRate: Int, channels: Int): ByteArray {
        if (sourceRate <= 0 || channels <= 0) return ByteArray(0)
        val frameCount = pcm.size / 2 / channels
        if (frameCount <= 0) return ByteArray(0)

        val targetCount = (frameCount.toLong() * TARGET_SAMPLE_RATE / sourceRate).toInt()
        if (targetCount <= 0) return ByteArray(0)

        val out = ByteArray(targetCount * 2)
        val resampler = StreamingResampler(sourceRate, channels)
        var offset = 0
        resampler.accept(pcm, pcm.size) { sample ->
            if (offset + 1 < out.size) {
                out[offset] = (sample.toInt() and 0xFF).toByte()
                out[offset + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
            }
            offset += 2
        }
        resampler.flush { sample ->
            if (offset + 1 < out.size) {
                out[offset] = (sample.toInt() and 0xFF).toByte()
                out[offset + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
            }
            offset += 2
        }
        return out
    }
}

/**
 * Пишет 16-битные сэмплы в поток в little-endian — ровно два байта на сэмпл.
 *
 * Вынесено отдельно, чтобы запись байтов можно было проверить юнит-тестом.
 * Именно здесь раньше терялся старший байт сэмпла: `RandomAccessFile.write(int)`
 * по контракту пишет **один** байт, а не четыре, поэтому поток уезжал на байт
 * и распознаватель получал шум вместо речи.
 */
internal class PcmWriter(private val out: OutputStream) {

    /** Сколько байт записано. */
    var bytesWritten: Long = 0
        private set

    fun write(sample: Short) {
        val value = sample.toInt()
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        bytesWritten += 2
    }
}

/**
 * Потоковый пересчёт PCM в 16 кГц моно.
 *
 * Принимает исходные байты частями и выдаёт готовые сэмплы через [sink].
 * Внутренний буфер хранит лишь несколько кадров, поэтому память не растёт
 * вместе с длиной записи.
 */
internal class StreamingResampler(
    private val sourceRate: Int,
    private val channels: Int
) {
    private val pending = ArrayDeque<Float>()
    private var baseFrame = 0L
    private var nextOutput = 0L
    private var totalFrames = 0L
    /** Остаток неполного кадра между вызовами [accept]. */
    private var leftover = ByteArray(0)

    /**
     * Принимает [length] байт исходного PCM и возвращает число выданных
     * выходных сэмплов (не байт).
     */
    fun accept(pcm: ByteArray, length: Int, sink: (Short) -> Unit): Int {
        if (sourceRate <= 0 || channels <= 0) return 0

        var data = pcm
        var dataLength = length
        if (leftover.isNotEmpty()) {
            data = leftover + pcm.copyOfRange(0, length)
            dataLength = leftover.size + length
            leftover = ByteArray(0)
        }

        val frameBytes = channels * 2
        var offset = 0
        var produced = 0
        while (offset + frameBytes <= dataLength) {
            var sum = 0L
            for (channel in 0 until channels) {
                val position = offset + channel * 2
                val low = data[position].toInt() and 0xFF
                val high = data[position + 1].toInt()
                sum += (high shl 8) or low
            }
            pending.addLast(sum.toFloat() / channels)
            totalFrames++
            offset += frameBytes
            produced += drain(sink)
        }

        // Хвост неполного кадра сохраняем на следующий вызов.
        if (offset < dataLength) {
            leftover = data.copyOfRange(offset, dataLength)
        }
        return produced
    }

    /**
     * Досылает последние сэмплы: для них не хватает «будущего» кадра,
     * поэтому берётся последний известный. Без этого терялся бы
     * один сэмпл на каждом файле.
     */
    fun flush(sink: (Short) -> Unit): Int {
        if (sourceRate <= 0 || channels <= 0 || totalFrames == 0L) return 0
        val targetCount = totalFrames * PcmExtractor.TARGET_SAMPLE_RATE / sourceRate
        var produced = 0
        while (nextOutput < targetCount) {
            val position = nextOutput * sourceRate.toDouble() / PcmExtractor.TARGET_SAMPLE_RATE
            val firstFrame = position.toLong()
            val lastFrame = baseFrame + pending.size - 1

            val index0 = (firstFrame - baseFrame).toInt().coerceIn(0, pending.size - 1)
            val index1 = (index0 + 1).coerceAtMost(pending.size - 1)
            val value0 = pending[index0]
            val value1 = pending[index1]
            val fraction = (position - firstFrame).toFloat().coerceIn(0f, 1f)
            val value = (value0 + (value1 - value0) * fraction)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            sink(value.toShort())
            nextOutput++
            produced++

            if (lastFrame < 0) break
        }
        return produced
    }

    private fun drain(sink: (Short) -> Unit): Int {
        var produced = 0
        while (true) {
            val position = nextOutput * sourceRate.toDouble() / PcmExtractor.TARGET_SAMPLE_RATE
            val firstFrame = position.toLong()
            val needed = firstFrame + 1
            if (needed - baseFrame >= pending.size) break

            val index0 = (firstFrame - baseFrame).toInt()
            val index1 = index0 + 1
            val value0 = pending[index0]
            val value1 = pending[index1]
            val fraction = (position - firstFrame).toFloat()
            val value = (value0 + (value1 - value0) * fraction)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            sink(value.toShort())
            nextOutput++
            produced++
        }

        // Убираем кадры, которые больше не понадобятся.
        while (pending.size > 2) {
            val nextFirst = (nextOutput * sourceRate.toDouble() / PcmExtractor.TARGET_SAMPLE_RATE).toLong()
            if (baseFrame < nextFirst) {
                pending.removeFirst()
                baseFrame++
            } else {
                break
            }
        }
        return produced
    }
}
