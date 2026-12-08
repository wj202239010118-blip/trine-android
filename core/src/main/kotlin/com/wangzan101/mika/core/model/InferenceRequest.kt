package com.wangzan101.mika.core.model

import com.wangzan101.mika.core.run.trace.TraceCall
import com.wangzan101.mika.core.model.usage.ModelHttpAttempts
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.*
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

internal enum class InferenceProtocol(val provider: String, val instruction: String?, val messages: String) {
    Chat("openai_compatible", null, "messages"),
    Responses("openai_compatible", "instructions", "input"),
    Anthropic("anthropic", "system", "messages"),
    Gemini("gcp.gemini", "systemInstruction", "contents");

    fun usageIn(packet: JsonObject): ReportedTokens? {
        val envelope = when (this) {
            Responses -> (packet["response"] as? JsonObject)?.get("usage") ?: packet["usage"]
            Anthropic -> (packet["message"] as? JsonObject)?.get("usage") ?: packet["usage"]
            Gemini -> packet["usageMetadata"]
            Chat -> packet["usage"]
        }
        val u = envelope as? JsonObject ?: return null
        fun n(k: String) = (u[k] as? JsonPrimitive)?.intOrNull
        fun detail(key: String, field: String) = ((u[key] as? JsonObject)?.get(field) as? JsonPrimitive)?.intOrNull
        return when (this) {
            Chat -> {
                val hit = n("prompt_cache_hit_tokens")
                val miss = n("prompt_cache_miss_tokens")
                val input = n("prompt_tokens") ?: if (hit != null && miss != null) hit + miss else null
                val cache = listOfNotNull(hit, detail("prompt_tokens_details", "cached_tokens")).maxOrNull()
                ReportedTokens(input, n("completion_tokens"), cache)
            }
            Responses -> ReportedTokens(n("input_tokens"), n("output_tokens"), detail("input_tokens_details", "cached_tokens"))
            Anthropic -> {
                val cache = n("cache_read_input_tokens")
                ReportedTokens(n("input_tokens")?.plus((cache ?: 0) + (n("cache_creation_input_tokens") ?: 0)), n("output_tokens"), cache)
            }
            Gemini -> {
                val text = n("candidatesTokenCount")
                val thoughts = n("thoughtsTokenCount")
                ReportedTokens(n("promptTokenCount"), if (text == null && thoughts == null) null else (text ?: 0) + (thoughts ?: 0),
                    n("cachedContentTokenCount"))
            }
        }
    }
}

// A failed stream may have reported only some counters. Normal model replies use each adapter's own Usage parser.
internal data class ReportedTokens(val input: Int?, val output: Int?, val cached: Int?)

/** Only inference requests carry this tag. Token refresh and catalog HTTP calls can run in the same coroutine. */
internal data class InferenceRequest(val protocol: InferenceProtocol, val payload: JsonObject, val provider: String)

internal suspend inline fun Request.Builder.postInference(
    protocol: InferenceProtocol, payload: JsonObject, provider: () -> String = { protocol.provider },
): Request.Builder {
    val context = currentCoroutineContext()
    // 追踪和请求计数都靠这个标记辨认推理流量；同协程里的令牌刷新、目录请求不能算成模型调用。
    if (context[TraceCall] != null || context[ModelHttpAttempts] != null) {
        tag(InferenceRequest::class.java, InferenceRequest(protocol, payload, provider()))
    }
    return post(jsonRequestBody(payload))
}

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Serializes an inference payload directly into OkHttp's request sink. Building the complete
 * JSON string first doubles peak memory, which is enough to kill the phone on long chats or
 * image-heavy turns even though the payload itself already fits in memory.
 */
internal fun jsonRequestBody(payload: JsonObject): RequestBody = object : RequestBody() {
    override fun contentType(): MediaType = JSON_MEDIA_TYPE

    // Unknown length makes OkHttp stream the body instead of requiring its full byte representation.
    override fun contentLength(): Long = -1L

    override fun writeTo(sink: BufferedSink) {
        sink.writeJsonValue(payload)
    }
}

private fun BufferedSink.writeJsonValue(value: JsonElement) {
    when (value) {
        is JsonObject -> {
            writeByte('{'.code)
            var first = true
            for ((key, child) in value) {
                if (!first) writeByte(','.code)
                first = false
                writeJsonString(key)
                writeByte(':'.code)
                writeJsonValue(child)
            }
            writeByte('}'.code)
        }
        is JsonArray -> {
            writeByte('['.code)
            value.forEachIndexed { index, child ->
                if (index != 0) writeByte(','.code)
                writeJsonValue(child)
            }
            writeByte(']'.code)
        }
        JsonNull -> writeUtf8("null")
        is JsonPrimitive -> if (value.isString) writeJsonString(value.content) else writeUtf8(value.content)
    }
}

private fun BufferedSink.writeJsonString(value: String) {
    writeByte('"'.code)
    var plainFrom = 0
    for (index in value.indices) {
        val replacement = when (val char = value[index]) {
            '"' -> "\\\""
            '\\' -> "\\\\"
            '\b' -> "\\b"
            '\u000C' -> "\\f"
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            else -> if (char < ' ') "\\u${char.code.toString(16).padStart(4, '0')}" else null
        }
        if (replacement != null) {
            if (plainFrom < index) writeUtf8(value, plainFrom, index)
            writeUtf8(replacement)
            plainFrom = index + 1
        }
    }
    if (plainFrom < value.length) writeUtf8(value, plainFrom, value.length)
    writeByte('"'.code)
}
