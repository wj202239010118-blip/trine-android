package com.wangzan101.mika.core.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class InferenceRequestBodyTest {
    @Test
    fun streamsTheSameCompactJsonWithoutMaterializingAStringBody() {
        val payload = JsonObject(mapOf(
            "model" to JsonPrimitive("m"),
            "messages" to JsonArray(listOf(
                JsonObject(mapOf(
                    "role" to JsonPrimitive("user"),
                    "content" to JsonPrimitive("quote \" slash \\ newline\n tab\t emoji \uD83D\uDE80"),
                    "optional" to JsonNull,
                )),
            )),
        ))

        val body = jsonRequestBody(payload)
        val buffer = Buffer()
        body.writeTo(buffer)

        assertEquals(payload.toString(), buffer.readUtf8())
        assertEquals(-1L, body.contentLength())
    }
}
