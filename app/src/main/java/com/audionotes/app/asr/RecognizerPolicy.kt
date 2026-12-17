package com.audionotes.app.asr

import android.speech.SpeechRecognizer

/**
 * Правила поведения распознавателя — вынесены отдельно от Android-кода,
 * чтобы их можно было проверить обычными юнит-тестами.
 *
 * Задача правил: лекция идёт часами, и одна-единственная мимолётная ошибка
 * (микрофон занят, движок сбросил сессию) не должна убивать расшифровку.
 */
object RecognizerPolicy {

    /** Сколько жёстких сбоев подряд терпим, прежде чем сдаться. */
    const val MAX_CONSECUTIVE_HARD_FAILURES = 8

    /** Базовый интервал между попытками, растёт при повторных сбоях. */
    const val BASE_BACKOFF_MS = 400L

    /** Верхняя граница паузы между попытками. */
    const val MAX_BACKOFF_MS = 5_000L

    /** Сколько жёстких сбоев on-device движка означает «перейти на системный». */
    const val ON_DEVICE_FAILURES_BEFORE_FALLBACK = 3

    /** Ошибки, после которых распознаватель нужно пересоздать, а не просто перезапустить. */
    fun requiresRecreate(error: Int): Boolean = when (error) {
        SpeechRecognizer.ERROR_CLIENT,
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> true

        else -> false
    }

    /**
     * Ошибки, после которых on-device движок считается непригодным
     * и мы переходим на системный (тот же, что у Gboard и Яндекс.Клавиатуры).
     */
    fun requiresEngineFallback(error: Int): Boolean = when (error) {
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT,
        SpeechRecognizer.ERROR_SERVER -> true

        else -> false
    }

    /**
     * Мягкие ошибки: движок жив, это не поломка.
     *
     * `ERROR_AUDIO` («микрофон занят») здесь принципиален: приложение держит
     * микрофон через `MediaRecorder` всё время лекции, поэтому конфликт может
     * длиться всю запись. Раньше он считался жёстким сбоем, и после девяти
     * таких ошибок подряд живая расшифровка умирала на весь остаток пары.
     */
    fun isSoftFailure(error: Int): Boolean = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
        SpeechRecognizer.ERROR_AUDIO -> true

        else -> false
    }

    /**
     * Показывать ли ошибку пользователю.
     *
     * «Речь не распознана» и «речь не обнаружена» — это не сбой, о них молчим.
     * А вот «микрофон занят» показать надо: это единственная подсказка, что
     * распознавание не идёт.
     */
    fun isUserVisible(error: Int): Boolean = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> false

        else -> true
    }

    /**
     * Пауза перед следующей попыткой, когда микрофон занят.
     *
     * Отдельная шкала: конфликт микрофона длится долго, и долбить движок
     * каждые 400 мс бессмысленно — пауза растёт так же, как при жёстких
     * сбоях, но счётчик не общий с ним.
     */
    fun busyBackoffMs(busyFailures: Int): Long = backoffMs(busyFailures.coerceIn(0, 4))

    /**
     * Ошибки, которые говорят о поломке движка.
     *
     * «Речь не распознана» и «речь не обнаружена» — это обычная тишина в
     * лекции, а не поломка. По ним движок не меняется: иначе после трёх
     * пауз приложение переключалось бы с движка на движок без причины.
     */
    fun indicatesBrokenEngine(error: Int): Boolean = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> false

        else -> true
    }

    /** Единственная ошибка, из которой нельзя выйти: нет доступа к микрофону. */
    fun isFatal(error: Int): Boolean = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS

    /** Пауза перед следующей попыткой: растёт с числом неудач подряд. */
    fun backoffMs(consecutiveFailures: Int): Long {
        val shift = consecutiveFailures.coerceIn(0, 4)
        return (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
    }

    /** Пауза после успешной сессии — короткая, чтобы не терять темп. */
    const val SUCCESS_BACKOFF_MS = 250L
}
