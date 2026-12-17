package com.audionotes.app.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Разбор тела ответа с ошибкой.
 *
 * Пока приложение показывало только код ответа, пользователь не мог понять,
 * что именно не так: у Cloudflare 404 означает неверный Account ID, 429 —
 * исчерпанный бесплатный лимит, 410 — снятую модель.
 */
class ApiErrorParserTest {

    @Test
    fun `cloudflare error body is parsed`() {
        val body = """
            {"result":null,"success":false,"errors":[
              {"code":7003,"message":"Could not route to /client/v4/accounts/xxx/ai/v1/chat/completions"}
            ],"messages":[]}
        """.trimIndent()

        val message = ApiErrorParser.extractMessage(body)

        assertTrue(
            "Ожидался текст ошибки Cloudflare, получено: $message",
            message != null && message.contains("Could not route to")
        )
    }

    @Test
    fun `openai style error body is parsed`() {
        val body = """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}"""

        val message = ApiErrorParser.extractMessage(body)

        assertEquals("Incorrect API key provided", message)
    }

    @Test
    fun `plain message body is parsed`() {
        val body = """{"message":"Модель недоступна"}"""

        assertEquals("Модель недоступна", ApiErrorParser.extractMessage(body))
    }

    @Test
    fun `non json body is returned as is`() {
        val body = "Service Unavailable"

        assertEquals("Service Unavailable", ApiErrorParser.extractMessage(body))
    }

    @Test
    fun `empty body gives no message`() {
        assertNull(ApiErrorParser.extractMessage(null))
        assertNull(ApiErrorParser.extractMessage("   "))
    }

    @Test
    fun `retired cloudflare models are detected`() {
        // Модель по умолчанию в прошлой версии была снята Cloudflare —
        // с ней конспект не генерировался вообще.
        assertTrue(LlmProvider.isRetired("@cf/meta/llama-3.1-8b-instruct-fast"))
        assertTrue(LlmProvider.isRetired("@cf/meta/llama-3.1-8b-instruct-fp8"))
    }

    @Test
    fun `current default model is alive`() {
        val defaultModel = LlmProvider.CLOUDFLARE.defaultModel

        assertTrue(
            "Модель по умолчанию не должна быть снятой: $defaultModel",
            !LlmProvider.isRetired(defaultModel)
        )
        assertTrue(
            "Модель по умолчанию должна быть в списке бесплатных: $defaultModel",
            LlmProvider.CLOUDFLARE.freeModels.contains(defaultModel)
        )
    }
}
