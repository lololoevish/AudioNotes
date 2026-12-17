package com.audionotes.app.asr

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Распознавание речи штатными средствами телефона — без единого API-ключа.
 *
 * Используется тот же системный движок, на котором работают голосовой ввод
 * Gboard и Яндекс.Клавиатуры, то есть отдельная подписка или ключ не нужны.
 *
 * Режимы:
 * * [Mode.ON_DEVICE] — офлайн-модель на устройстве (Android 12+), аудио никуда не уходит.
 * * [Mode.SYSTEM] — системный распознаватель (тот же, что у клавиатур), если
 *   офлайн-модель не установлена, не поднимается или отваливается на ходу.
 *
 * Логика перезапусков вынесена в [RecognizerPolicy] и покрыта тестами.
 */
class SpeechTranscriber(private val context: Context) {

    enum class Mode { ON_DEVICE, SYSTEM }

    /** Состояние распознавателя для диагностики и самопроверки. */
    data class Diagnostics(
        val mode: Mode,
        val sessions: Int = 0,
        val recognizedChars: Int = 0,
        val lastError: Int? = null,
        val lastErrorText: String? = null,
        val engineFallback: Boolean = false,
        /**
         * True, если распознавание идёт полностью на устройстве.
         *
         * On-device движок работает офлайн всегда. Системный движок тоже
         * умеет работать офлайн (если у клавиатуры скачан офлайн-пакет языка),
         * но при его отсутствии уходит в сеть — поэтому мы честно
         * показываем, что без интернета не обойтись.
         */
        val isLocal: Boolean = false
    )

    /** Отчёт самопроверки распознавания. */
    data class SelfTestReport(
        val engineAvailable: Boolean,
        val onDeviceAvailable: Boolean,
        val mode: Mode,
        val recognizedText: String,
        val errorText: String?,
        /** Распознавание прошло полностью на устройстве, без сети. */
        val isLocal: Boolean = false
    )

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recognizer: SpeechRecognizer? = null
    private var running = false

    /** Число неудач подряд — влияет на паузу и на решение переключить движок. */
    private var consecutiveFailures = 0
    private var sessionCount = 0
    private var recognizedChars = 0
    private var lastError: Int? = null
    private var forcedSystemEngine = false

    /** Текущий режим распознавания. */
    var mode: Mode = Mode.SYSTEM
        private set

    /** Финальный распознанный фрагмент. */
    var onText: ((String) -> Unit)? = null

    /** Текущий (частичный) фрагмент. */
    var onPartial: ((String) -> Unit)? = null

    /** Ошибка распознавания (текст для показа пользователю). */
    var onFailure: ((String) -> Unit)? = null

    /** Обновление диагностики: движок, число сессий, последняя ошибка. */
    var onDiagnostics: ((Diagnostics) -> Unit)? = null

    val isOnDeviceAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** Доступен ли хоть какой-то распознаватель (офлайн или системный). */
    val isAnyRecognizerAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    fun diagnostics(): Diagnostics = Diagnostics(
        mode = mode,
        sessions = sessionCount,
        recognizedChars = recognizedChars,
        lastError = lastError,
        lastErrorText = lastError?.let { describeError(it) },
        engineFallback = forcedSystemEngine,
        isLocal = mode == Mode.ON_DEVICE
    )

    // ------------------------------------------------------------------ live

    fun start() {
        if (running) return
        running = true
        consecutiveFailures = 0
        handler.post {
            val rec = ensureRecognizer()
            if (rec == null) {
                running = false
                return@post
            }
            runCatching { rec.startListening(buildIntent()) }
                .onFailure { handleError(SpeechRecognizer.ERROR_CLIENT) }
            sessionCount++
            publishDiagnostics()
        }
    }

    fun stop() {
        running = false
        handler.post {
            destroyRecognizer()
        }
        scope.cancel()
    }

    /**
     * Создаёт распознаватель: сначала пробуем офлайн-модель, при неудаче —
     * системный движок (он же голосовой ввод Gboard / Яндекс.Клавиатуры).
     * Ни один из вариантов не требует ключа.
     */
    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }

        if (!forcedSystemEngine && isOnDeviceAvailable) {
            val onDevice = try {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } catch (e: Exception) {
                null
            }
            if (onDevice != null) {
                onDevice.setRecognitionListener(listener)
                recognizer = onDevice
                mode = Mode.ON_DEVICE
                publishDiagnostics()
                return onDevice
            }
        }

        val system = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (e: Exception) {
            null
        }
        if (system != null) {
            system.setRecognitionListener(listener)
            recognizer = system
            mode = Mode.SYSTEM
            publishDiagnostics()
            return system
        }

        onFailure?.invoke(
            "На устройстве нет доступного распознавателя речи. " +
                "Установите Google Speech Services или включите голосовой ввод в клавиатуре."
        )
        return null
    }

    private fun destroyRecognizer() {
        recognizer?.let {
            runCatching { it.stopListening() }
            runCatching { it.destroy() }
        }
        recognizer = null
    }

    private fun buildIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        // Просим движок работать офлайн: если у клавиатуры есть офлайн-пакет
        // языка, аудио не уходит в сеть.
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        // Сессия не должна заканчиваться на каждой паузе: лекция состоит
        // из длинных фраз, а не из отдельных слов.
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2_500L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 15_000L)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            if (!running) return
            handleError(error)
        }

        override fun onResults(results: Bundle?) {
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                recognizedChars += text.length
                onText?.invoke(text)
            }
            // Движок отработал нормально — счётчик неудач обнуляем,
            // иначе за длинную лекцию наберётся сорок «пустых» сессий
            // и расшифровка выключится на середине.
            consecutiveFailures = 0
            publishDiagnostics()
            if (running) restart(RecognizerPolicy.SUCCESS_BACKOFF_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                consecutiveFailures = 0
                onPartial?.invoke(text)
                publishDiagnostics()
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /**
     * Единая точка реакции на ошибку.
     *
     * Раньше здесь была главная беда: на `ERROR_CLIENT`, `ERROR_SERVER`,
     * `ERROR_AUDIO` распознаватель просто умирал, и текст переставал
     * набираться на весь остаток лекции.
     */
    private fun handleError(error: Int) {
        lastError = error

        // Отказ в доступе к микрофону — восстановиться нельзя.
        if (RecognizerPolicy.isFatal(error)) {
            onFailure?.invoke(describeError(error))
            running = false
            publishDiagnostics()
            return
        }

        // On-device движок не тянет русский или отвалился — переходим
        // на системный (голосовой ввод клавиатуры), он работает шире.
        if (!forcedSystemEngine && mode == Mode.ON_DEVICE &&
            (RecognizerPolicy.requiresEngineFallback(error) ||
                consecutiveFailures + 1 >= RecognizerPolicy.ON_DEVICE_FAILURES_BEFORE_FALLBACK)
        ) {
            forcedSystemEngine = true
            destroyRecognizer()
            consecutiveFailures = 0
            publishDiagnostics()
            onFailure?.invoke("Офлайн-распознавание недоступно, переключаюсь на системный движок")
            restart(RecognizerPolicy.SUCCESS_BACKOFF_MS)
            return
        }

        // Движок мог остаться в битом состоянии — пересоздаём его.
        if (RecognizerPolicy.requiresRecreate(error)) {
            destroyRecognizer()
        }

        if (RecognizerPolicy.isSoftFailure(error)) {
            // «Речь не распознана» / «таймаут» — это не сбой движка.
            consecutiveFailures = 0
        } else {
            consecutiveFailures++
            if (consecutiveFailures > RecognizerPolicy.MAX_CONSECUTIVE_HARD_FAILURES) {
                onFailure?.invoke("Не удалось распознать речь во время записи")
                running = false
                publishDiagnostics()
                return
            }
        }

        if (RecognizerPolicy.isUserVisible(error)) {
            onFailure?.invoke(describeError(error))
        }
        publishDiagnostics()
        restart(RecognizerPolicy.backoffMs(consecutiveFailures))
    }

    private fun restart(delayMs: Long) {
        handler.postDelayed({
            if (!running) return@postDelayed
            val rec = ensureRecognizer() ?: return@postDelayed
            runCatching { rec.startListening(buildIntent()) }
                .onFailure { handleError(SpeechRecognizer.ERROR_CLIENT) }
            sessionCount++
            publishDiagnostics()
        }, delayMs)
    }

    private fun publishDiagnostics() {
        onDiagnostics?.invoke(diagnostics())
    }

    private fun describeError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Микрофон занят другим приложением (ошибка аудио)"
        SpeechRecognizer.ERROR_CLIENT -> "Ошибка клиента распознавания"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Нет доступа к микрофону"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Сетевая ошибка распознавания (доступен офлайн-режим on-device)"

        SpeechRecognizer.ERROR_NO_MATCH -> "Речь не распознана"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Распознаватель занят"
        SpeechRecognizer.ERROR_SERVER -> "Ошибка сервера распознавания"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Речь не обнаружена"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "Нет языковой модели на устройстве — переключаюсь на системный движок"

        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
            "Язык не поддерживается офлайн-движком — переключаюсь на системный"

        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT ->
            "Сервис распознавания недоступен — переключаюсь на системный движок"

        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Слишком много запросов к распознавателю"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Соединение с сервисом распознавания потеряно"
        else -> "Ошибка распознавания: $error"
    }

    // -------------------------------------------------------------- self test

    /**
     * Короткая самопроверка: запускает одну сессию распознавания и сообщает,
     * какой движок доступен и что он услышал.
     *
     * Нужна, чтобы проверить работу распознавания прямо на телефоне:
     * нажать кнопку и увидеть результат, без всякой отладки.
     */
    fun selfTest(timeoutMs: Long = 6_000L, onResult: (SelfTestReport) -> Unit) {
        val engineAvailable = isAnyRecognizerAvailable
        val onDeviceAvailable = isOnDeviceAvailable
        if (!engineAvailable) {
            onResult(
                SelfTestReport(
                    engineAvailable = false,
                    onDeviceAvailable = onDeviceAvailable,
                    mode = Mode.SYSTEM,
                    recognizedText = "",
                    errorText = "На устройстве нет доступного распознавателя речи. " +
                        "Установите Google Speech Services или включите голосовой ввод в клавиатуре."
                )
            )
            return
        }

        val collected = StringBuilder()
        var finished = false

        val testListener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                if (finished) return
                finished = true
                runCatching { recognizer?.destroy() }
                recognizer = null
                onResult(
                    SelfTestReport(
                        engineAvailable = true,
                        onDeviceAvailable = onDeviceAvailable,
                        mode = mode,
                        isLocal = mode == Mode.ON_DEVICE,
                        recognizedText = collected.toString(),
                        errorText = describeError(error)
                    )
                )
            }

            override fun onResults(results: Bundle?) {
                if (finished) return
                finished = true
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.joinToString(" ")
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) collected.append(text)
                runCatching { recognizer?.destroy() }
                recognizer = null
                onResult(
                    SelfTestReport(
                        engineAvailable = true,
                        onDeviceAvailable = onDeviceAvailable,
                        mode = mode,
                        isLocal = mode == Mode.ON_DEVICE,
                        recognizedText = collected.toString(),
                        errorText = if (collected.isBlank()) "Ничего не распознано" else null
                    )
                )
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) collected.append(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }

        val created = try {
            if (onDeviceAvailable) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (e: Exception) {
            onResult(
                SelfTestReport(
                    engineAvailable = engineAvailable,
                    onDeviceAvailable = onDeviceAvailable,
                    mode = if (onDeviceAvailable) Mode.ON_DEVICE else Mode.SYSTEM,
                    isLocal = onDeviceAvailable,
                    recognizedText = "",
                    errorText = "Не удалось создать распознаватель: ${e.message}"
                )
            )
            return
        }

        mode = if (onDeviceAvailable) Mode.ON_DEVICE else Mode.SYSTEM
        recognizer = created
        created.setRecognitionListener(testListener)

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            // Проверяем в том же режиме, что и запись: сначала офлайн.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            // Для проверки ждём недолго: пауза в 1 с завершает сессию быстро.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_000L)
        }

        handler.post {
            runCatching { created.startListening(intent) }
                .onFailure {
                    if (!finished) {
                        finished = true
                        runCatching { created.destroy() }
                        recognizer = null
                        onResult(
                            SelfTestReport(
                                engineAvailable = true,
                                onDeviceAvailable = onDeviceAvailable,
                                mode = mode,
                                isLocal = mode == Mode.ON_DEVICE,
                                recognizedText = "",
                                errorText = "Распознаватель не запустился: ${it.message}"
                            )
                        )
                    }
                }
        }

        // Страховка: если движок молчит, всё равно показываем отчёт.
        handler.postDelayed({
            if (!finished) {
                finished = true
                runCatching { created.destroy() }
                recognizer = null
                onResult(
                    SelfTestReport(
                        engineAvailable = true,
                        onDeviceAvailable = onDeviceAvailable,
                        mode = mode,
                        isLocal = mode == Mode.ON_DEVICE,
                        recognizedText = collected.toString(),
                        errorText = "Движок не ответил за ${timeoutMs / 1000} с. " +
                            "Скажите что-нибудь в микрофон и повторите проверку."
                    )
                )
            }
        }, timeoutMs)
    }

    // ------------------------------------------------------------------ file

    /**
     * Распознаёт уже записанный файл.
     *
     * Распознаватель умеет читать только «сырой» PCM 16 кГц моно из
     * файлового дескриптора, поэтому запись (AAC/M4A) сначала декодируется
     * в WAV — иначе на вход подаётся мусор.
     *
     * Декодирование идёт в фоновом потоке: для часовой записи это минуты
     * работы, на главном потоке получился бы ANR.
     */
    fun transcribeFile(file: File, onResult: (String) -> Unit, onError: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                onError("Разбор аудиофайла поддерживается начиная с Android 12")
                return@launch
            }
            if (!file.exists()) {
                onError("Аудиофайл не найден")
                return@launch
            }

            val pcmFile = File(context.cacheDir, "transcribe_${System.currentTimeMillis()}.wav")
            val extracted = PcmExtractor.extractToWav(file, pcmFile)
            if (!extracted) {
                runCatching { pcmFile.delete() }
                onError("Не удалось подготовить аудио для распознавания")
                return@launch
            }

            // Создание и запуск распознавателя — только на главном потоке.
            withContext(Dispatchers.Main) {
                startFileRecognition(pcmFile, onResult, onError)
            }
        }
    }

    /** Запуск распознавания по подготовленному PCM-файлу (главный поток). */
    private fun startFileRecognition(
        pcmFile: File,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val descriptor = try {
            ParcelFileDescriptor.open(pcmFile, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: Exception) {
            runCatching { pcmFile.delete() }
            onError("Не удалось открыть аудиофайл")
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, descriptor)
            // Явно сообщаем формат потока, иначе распознаватель угадывает его сам.
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, PcmExtractor.TARGET_SAMPLE_RATE)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        }

        val rec = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } catch (e: Exception) {
            runCatching { descriptor.close() }
            runCatching { pcmFile.delete() }
            onError("Офлайн-распознавание недоступно на этом устройстве")
            return
        }

        // Дескриптор и временный файл закрываем вместе с распознавателем,
        // иначе утекает файловый дескриптор.
        val release = {
            runCatching { rec.destroy() }
            runCatching { descriptor.close() }
            runCatching { pcmFile.delete() }
        }

        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                release()
                onError(describeError(error))
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.joinToString(" ")
                    ?.trim()
                    .orEmpty()
                release()
                if (text.isEmpty()) onError("Речь не распознана") else onResult(text)
            }

            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        runCatching { rec.startListening(intent) }
            .onFailure {
                release()
                onError("Устройство не поддерживает распознавание из файла")
            }
    }
}
