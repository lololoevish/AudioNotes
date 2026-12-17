package com.audionotes.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.sin

/**
 * Проверка пересчёта PCM.
 *
 * Распознаватель принимает только моно 16 кГц 16 бит, поэтому запись
 * (44,1 кГц) нужно пересчитать. Если пересчёт сломан — на вход распознавателя
 * уйдёт шум вместо речи.
 */
class PcmExtractorTest {

    @Test
    fun `resampling changes the sample count to 16 kHz`() {
        val pcm = pcmOf(samples = 44_100, frequency = 440.0, rate = 44_100)
        val result = PcmExtractor.resampleToMono16k(pcm, sourceRate = 44_100, channels = 1)

        assertEquals(16_000, result.size / 2)
    }

    @Test
    fun `stereo is mixed down to mono`() {
        // Левый канал — плюс, правый — минус: в моно должно усредниться в ноль.
        val frames = 1_000
        val pcm = ByteArray(frames * 2 * 2)
        for (frame in 0 until frames) {
            writeSample(pcm, frame * 2 + 0, 10_000)
            writeSample(pcm, frame * 2 + 1, -10_000)
        }

        val result = PcmExtractor.resampleToMono16k(pcm, sourceRate = 16_000, channels = 2)

        assertEquals(frames, result.size / 2)
        val maxAbs = result.toShortArray().maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Каналы должны усредниться, амплитуда: $maxAbs", maxAbs <= 1)
    }

    @Test
    fun `constant signal keeps its level`() {
        val frames = 8_000
        val pcm = ByteArray(frames * 2)
        for (frame in 0 until frames) {
            writeSample(pcm, frame, 8_000)
        }

        val result = PcmExtractor.resampleToMono16k(pcm, sourceRate = 16_000, channels = 1)
        val samples = result.toShortArray()

        assertEquals(frames, samples.size)
        samples.forEachIndexed { index, value ->
            assertTrue(
                "Сэмпл $index искажён: $value",
                kotlin.math.abs(value - 8_000) <= 2
            )
        }
    }

    @Test
    fun `empty input gives empty output`() {
        assertEquals(0, PcmExtractor.resampleToMono16k(ByteArray(0), 44_100, 1).size)
        assertEquals(0, PcmExtractor.resampleToMono16k(ByteArray(4), 0, 1).size)
    }

    @Test
    fun `streaming resampling matches whole file resampling`() {
        // Ключевое свойство потоковой обработки: результат не должен зависеть
        // от того, как исходный файл нарезан на куски. Иначе длинная лекция
        // (которая всегда режется по буферам декодера) распознавалась бы иначе,
        // чем короткая.
        val pcm = pcmOf(samples = 44_100, frequency = 440.0, rate = 44_100)
        val expected = PcmExtractor.resampleToMono16k(pcm, sourceRate = 44_100, channels = 1)
            .toShortArray()

        listOf(1, 7, 64, 1000, 8192).forEach { chunkSize ->
            val resampler = StreamingResampler(44_100, 1)
            val collected = ArrayList<Short>(expected.size)
            var offset = 0
            while (offset < pcm.size) {
                val length = minOf(chunkSize, pcm.size - offset)
                resampler.accept(pcm.copyOfRange(offset, offset + length), length) { sample ->
                    collected.add(sample)
                }
                offset += length
            }
            resampler.flush { sample -> collected.add(sample) }

            assertEquals("Размер не совпал при чанке $chunkSize", expected.size, collected.size)
            expected.indices.forEach { index ->
                assertEquals(
                    "Сэмпл $index отличается при чанке $chunkSize",
                    expected[index],
                    collected[index]
                )
            }
        }
    }

    @Test
    fun `streaming resampler processes long input without growing`() {
        // 1500 порций по 4 КБ — около 68 секунд исходника.
        // Сэмплов должно быть много, а память внутри ресемплера — постоянной.
        val resampler = StreamingResampler(44_100, 1)
        val chunk = ByteArray(4 * 1024)
        var produced = 0L
        repeat(1_500) {
            produced += resampler.accept(chunk, chunk.size) { }
        }
        assertTrue("Сэмплов должно быть около миллиона, получено $produced", produced > 1_000_000)
    }

    @Test
    fun `pcm writer writes exactly two bytes per sample`() {
        // Регрессия: сэмпл раньше писался одним байтом (write(int) пишет
        // один байт, а не четыре), и распознаватель получал шум вместо речи.
        val out = ByteArrayOutputStream()
        val writer = PcmWriter(out)

        writer.write(1000)
        writer.write(-1)
        writer.write(32767)

        val bytes = out.toByteArray()
        assertEquals("Два байта на сэмпл", 6, bytes.size)
        assertEquals("Счётчик байтов должен совпадать с размером файла", 6L, writer.bytesWritten)

        assertEquals(0xE8.toByte(), bytes[0])
        assertEquals(0x03.toByte(), bytes[1])
        assertEquals(0xFF.toByte(), bytes[2])
        assertEquals(0xFF.toByte(), bytes[3])
        assertEquals(0xFF.toByte(), bytes[4])
        assertEquals(0x7F.toByte(), bytes[5])
    }

    @Test
    fun `written pcm matches the resampled samples byte for byte`() {
        val pcm = pcmOf(samples = 4_410, frequency = 440.0, rate = 44_100)
        val resampled = PcmExtractor.resampleToMono16k(pcm, sourceRate = 44_100, channels = 1)

        val out = ByteArrayOutputStream()
        val writer = PcmWriter(out)
        resampled.toShortArray().forEach { writer.write(it) }

        assertTrue(
            "Записанные байты должны совпадать с пересчитанными сэмплами",
            out.toByteArray().contentEquals(resampled)
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun pcmOf(samples: Int, frequency: Double, rate: Int): ByteArray {
        val pcm = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val value = (sin(2 * Math.PI * frequency * i / rate) * 10_000).toInt()
            writeSample(pcm, i, value)
        }
        return pcm
    }

    private fun writeSample(pcm: ByteArray, index: Int, value: Int) {
        pcm[index * 2] = (value and 0xFF).toByte()
        pcm[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun ByteArray.toShortArray(): ShortArray {
        val result = ShortArray(size / 2)
        for (i in result.indices) {
            val low = this[i * 2].toInt() and 0xFF
            val high = this[i * 2 + 1].toInt()
            result[i] = ((high shl 8) or low).toShort()
        }
        return result
    }
}
