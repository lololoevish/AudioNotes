package com.audionotes.app.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Достаёт человеческое сообщение об ошибке из тела ответа API.
 *
 * Формат ошибок у провайдеров разный:
 * * OpenAI-совместимый — `{"error": {"message": "..."}}`;
 * * Cloudflare — `{"success": false, "errors": [{"code": 7003, "message": "..."}]}`;
 * * прочие — просто `{"message": "..."}`.
 *
 * Без такого разбора приложение показывало «Cloudflare вернул ошибку 404»,
 * и понять настоящую причину (неверный Account ID, мёртвая модель,
 * исчерпанный бесплатный лимит) было невозможно.
 */
object ApiErrorParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** Сколько символов сырого ответа показывать, если разобрать не удалось. */
    private const val MAX_RAW_LENGTH = 400

    /**
     * Возвращает текст ошибки из тела ответа или null, если тела нет.
     */
    fun extractMessage(body: String?): String? {
        val text = body?.trim().orEmpty()
        if (text.isEmpty()) return null

        val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()
        if (parsed !is JsonObject) return text.take(MAX_RAW_LENGTH)

        // Cloudflare: {"errors": [{"code": 7003, "message": "..."}]}
        (parsed["errors"] as? JsonArray)?.let { errors ->
            val message = errors.firstNotNullOfOrNull { element ->
                (element as? JsonObject)?.get("message")?.stringOrNull()
            }
            if (!message.isNullOrBlank()) return message
        }

        // OpenAI-совместимый: {"error": {"message": "..."}}
        (parsed["error"] as? JsonObject)?.get("message")?.stringOrNull()?.let {
            if (it.isNotBlank()) return it
        }
        (parsed["error"] as? JsonPrimitive)?.stringOrNull()?.let {
            if (it.isNotBlank()) return it
        }

        // Прочие: {"message": "..."}
        parsed["message"]?.stringOrNull()?.let {
            if (it.isNotBlank()) return it
        }

        return text.take(MAX_RAW_LENGTH)
    }

    private fun JsonElement.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content
}
