package com.audionotes.app.asr

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Проверка правил перезапуска распознавателя.
 *
 * Главная беда, которую эти правила закрывают: одна мимолётная ошибка
 * (микрофон занят, движок сбросил сессию) не должна убивать расшифровку
 * на весь остаток лекции.
 */
class RecognizerPolicyTest {

    @Test
    fun `soft failures do not count as broken engine`() {
        assertTrue(RecognizerPolicy.isSoftFailure(SpeechRecognizer.ERROR_NO_MATCH))
        assertTrue(RecognizerPolicy.isSoftFailure(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertFalse(RecognizerPolicy.isSoftFailure(SpeechRecognizer.ERROR_CLIENT))
        assertFalse(RecognizerPolicy.isSoftFailure(SpeechRecognizer.ERROR_SERVER))
    }

    @Test
    fun `no match is not shown to the user`() {
        assertFalse(RecognizerPolicy.isUserVisible(SpeechRecognizer.ERROR_NO_MATCH))
        assertFalse(RecognizerPolicy.isUserVisible(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertTrue(RecognizerPolicy.isUserVisible(SpeechRecognizer.ERROR_AUDIO))
        assertTrue(RecognizerPolicy.isUserVisible(SpeechRecognizer.ERROR_RECOGNIZER_BUSY))
    }

    @Test
    fun `broken engine is recreated instead of restarted`() {
        assertTrue(RecognizerPolicy.requiresRecreate(SpeechRecognizer.ERROR_CLIENT))
        assertTrue(RecognizerPolicy.requiresRecreate(SpeechRecognizer.ERROR_SERVER))
        assertTrue(RecognizerPolicy.requiresRecreate(SpeechRecognizer.ERROR_RECOGNIZER_BUSY))
        assertFalse(RecognizerPolicy.requiresRecreate(SpeechRecognizer.ERROR_NO_MATCH))
        assertFalse(RecognizerPolicy.requiresRecreate(SpeechRecognizer.ERROR_AUDIO))
    }

    @Test
    fun `missing language model switches to system engine`() {
        assertTrue(RecognizerPolicy.requiresEngineFallback(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
        assertTrue(RecognizerPolicy.requiresEngineFallback(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
        assertTrue(RecognizerPolicy.requiresEngineFallback(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT))
        assertFalse(RecognizerPolicy.requiresEngineFallback(SpeechRecognizer.ERROR_NO_MATCH))
    }

    @Test
    fun `only missing permission is fatal`() {
        assertTrue(RecognizerPolicy.isFatal(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
        assertFalse(RecognizerPolicy.isFatal(SpeechRecognizer.ERROR_CLIENT))
        assertFalse(RecognizerPolicy.isFatal(SpeechRecognizer.ERROR_NO_MATCH))
    }

    @Test
    fun `busy microphone does not break the engine`() {
        // Микрофон занят всё время лекции: запись идёт параллельно с
        // распознаванием. Это не поломка движка, и лимит жёстких сбоев
        // он не тратит — иначе расшифровка умирала бы через несколько
        // секунд после начала записи.
        assertTrue(RecognizerPolicy.isSoftFailure(SpeechRecognizer.ERROR_AUDIO))
        assertTrue(RecognizerPolicy.isUserVisible(SpeechRecognizer.ERROR_AUDIO))
        assertTrue(RecognizerPolicy.indicatesBrokenEngine(SpeechRecognizer.ERROR_AUDIO))
    }

    @Test
    fun `silence in the lecture is not a broken engine`() {
        // Паузы в речи — норма для лекции: движок из-за них не меняется.
        assertFalse(RecognizerPolicy.indicatesBrokenEngine(SpeechRecognizer.ERROR_NO_MATCH))
        assertFalse(RecognizerPolicy.indicatesBrokenEngine(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertTrue(RecognizerPolicy.indicatesBrokenEngine(SpeechRecognizer.ERROR_CLIENT))
        assertTrue(RecognizerPolicy.indicatesBrokenEngine(SpeechRecognizer.ERROR_SERVER))
    }

    @Test
    fun `busy backoff grows but stays bounded`() {
        val first = RecognizerPolicy.busyBackoffMs(0)
        val second = RecognizerPolicy.busyBackoffMs(1)
        val third = RecognizerPolicy.busyBackoffMs(2)

        assertTrue("Пауза должна расти", second > first)
        assertTrue("Пауза должна расти", third > second)
        assertTrue(
            "Пауза не должна быть безграничной",
            RecognizerPolicy.busyBackoffMs(50) <= RecognizerPolicy.MAX_BACKOFF_MS
        )
    }

    @Test
    fun `backoff grows but stays bounded`() {
        val first = RecognizerPolicy.backoffMs(0)
        val second = RecognizerPolicy.backoffMs(1)
        val third = RecognizerPolicy.backoffMs(2)

        assertTrue("Пауза должна расти", second > first)
        assertTrue("Пауза должна расти", third > second)
        assertTrue(
            "Пауза не должна быть безграничной",
            RecognizerPolicy.backoffMs(50) <= RecognizerPolicy.MAX_BACKOFF_MS
        )
        assertEquals(RecognizerPolicy.BASE_BACKOFF_MS, first)
    }

    @Test
    fun `engine fallback happens before the engine is declared dead`() {
        // Три неудачи подряд — и мы переключаемся на системный движок,
        // не дожидаясь полного отказа.
        assertTrue(
            "Переключение должно произойти раньше критического лимита",
            RecognizerPolicy.ON_DEVICE_FAILURES_BEFORE_FALLBACK <
                RecognizerPolicy.MAX_CONSECUTIVE_HARD_FAILURES
        )
    }
}
