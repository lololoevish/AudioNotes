package com.audionotes.app.asr

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Декодирует запись (AAC/M4A) в «сырой» PCM 16 кГц моно 16 бит и упаковывает
 * его в WAV.
 *
 * Зачем это нужно: распознаватель, читающий файл через
 * `EXTRA_AUDIO_SOURCE`, понимает только линейный PCM. Если подать ему
 * контейнер M4A, он получит мусор вместо речи — поэтому запись сначала
 * декодируется, а уже потом распознаётся.
 *
 * Логика пересчёта (resample) вынесена в отдельные чистые функции —
 * их можно проверить юнит-тестами без телефона.
 */
object PcmExtractor {

    /** Частота, которую ожидает распознаватель. */
    const val TARGET_SAMPLE_RATE = 16_000

    /** Размер WAV-заголовка в байтах. */
    private const val WAV_HEADER_SIZE = 44

    /**
     * Конвертирует [source] в WAV 16 кГц моно и кладёт результат в [out].
     * Возвращает false, если декодирование не удалось.
     */
    fun extractToWav(source: File, out: File): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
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

            val decoded = decodeAll(codec, extractor)
            val pcm = resampleToMono16k(decoded, sourceRate, channels)
            if (pcm.isEmpty()) return false

            out.outputStream().use { stream ->
                stream.write(wavHeader(pcm.size))
                stream.write(pcm)
            }
            return true
        } catch (e: Exception) {
            return false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Прогоняет декодер до конца потока и собирает PCM. */
    private fun decodeAll(codec: MediaCodec, extractor: MediaExtractor): ByteArray {
        val output = ByteArrayOutputStream()
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false

        while (!outputDone) {
            if (!inputDone) {
                val inputIndex = codec.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                    val size = if (inputBuffer == null) -1 else extractor.readSampleData(inputBuffer, 0)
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

            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            if (outputIndex >= 0) {
                val outputBuffer = codec.getOutputBuffer(outputIndex)
                if (outputBuffer != null && bufferInfo.size > 0) {
                    outputBuffer.position(bufferInfo.offset)
                    val chunk = ByteArray(bufferInfo.size)
                    outputBuffer.get(chunk)
                    output.write(chunk)
                }
                codec.releaseOutputBuffer(outputIndex, false)
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    outputDone = true
                }
            }
        }
        return output.toByteArray()
    }

    /**
     * Переводит PCM в моно 16 кГц (16 бит, little endian).
     *
     * Каналы усредняются, частота пересчитывается линейной интерполяцией —
     * для речи этого достаточно.
     */
    fun resampleToMono16k(pcm: ByteArray, sourceRate: Int, channels: Int): ByteArray {
        if (sourceRate <= 0 || channels <= 0) return ByteArray(0)
        val frameCount = pcm.size / 2 / channels
        if (frameCount <= 0) return ByteArray(0)

        val targetCount = (frameCount.toLong() * TARGET_SAMPLE_RATE / sourceRate).toInt()
        if (targetCount <= 0) return ByteArray(0)

        val out = ByteArray(targetCount * 2)
        for (i in 0 until targetCount) {
            val position = i.toLong() * sourceRate / TARGET_SAMPLE_RATE
            val value = sampleAt(pcm, position, frameCount, channels)
            out[i * 2] = (value and 0xFF).toByte()
            out[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Значение одного выходного сэмпла: усреднение каналов + интерполяция. */
    private fun sampleAt(pcm: ByteArray, position: Long, frameCount: Int, channels: Int): Int {
        val index = position.toInt().coerceIn(0, frameCount - 1)
        val nextIndex = (index + 1).coerceAtMost(frameCount - 1)
        val fraction = (position - index).toFloat()

        val current = frameValue(pcm, index, channels)
        val next = frameValue(pcm, nextIndex, channels)
        return (current + (next - current) * fraction).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
    }

    /** Усреднённое значение сэмпла кадра по всем каналам. */
    private fun frameValue(pcm: ByteArray, frameIndex: Int, channels: Int): Float {
        var sum = 0L
        for (channel in 0 until channels) {
            val offset = (frameIndex * channels + channel) * 2
            if (offset + 1 >= pcm.size) break
            val low = pcm[offset].toInt() and 0xFF
            val high = pcm[offset + 1].toInt()
            sum += (high shl 8) or low
        }
        return sum.toFloat() / channels
    }

    /** Заголовок WAV (44 байта) для моно PCM 16 бит. */
    fun wavHeader(dataLength: Int): ByteArray {
        val byteRate = TARGET_SAMPLE_RATE * 2
        val header = ByteArray(WAV_HEADER_SIZE)
        var offset = 0

        fun putString(value: String) {
            value.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
            offset += value.length
        }

        fun putInt(value: Int) {
            header[offset++] = (value and 0xFF).toByte()
            header[offset++] = ((value shr 8) and 0xFF).toByte()
            header[offset++] = ((value shr 16) and 0xFF).toByte()
            header[offset++] = ((value shr 24) and 0xFF).toByte()
        }

        fun putShort(value: Int) {
            header[offset++] = (value and 0xFF).toByte()
            header[offset++] = ((value shr 8) and 0xFF).toByte()
        }

        putString("RIFF")
        putInt(36 + dataLength)
        putString("WAVE")
        putString("fmt ")
        putInt(16)
        putShort(1) // PCM
        putShort(1) // моно
        putInt(TARGET_SAMPLE_RATE)
        putInt(byteRate)
        putShort(2) // блок выравнивания
        putShort(16) // бит на сэмпл
        putString("data")
        putInt(dataLength)

        return header
    }
}
