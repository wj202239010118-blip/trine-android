package com.wangzan101.mika.sync

import com.wangzan101.mika.core.agent.Turn
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Maps the Worker's shared Turn projection into the richer local Turn used by the agent. */
internal object SharedTurnProjection {
    fun fromWorker(elements: JsonArray?): List<Turn> = elements.orEmpty().mapNotNull { element ->
        val turn = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
        val turnId = turn.string("id") ?: return@mapNotNull null
        val status = turn.string("status").orEmpty()
        Turn(
            userText = turn.string("input") ?: turn.string("body").orEmpty(),
            outcome = turn.string("result").orEmpty().ifBlank {
                turn.string("question").orEmpty().ifBlank {
                    turn.string("error").orEmpty().ifBlank { "等待设备执行。" }
                }
            },
            status = localStatus(status),
            note = turn.string("error")?.takeIf { it.isNotBlank() },
            remoteTaskId = turnId,
            atMs = parseTime(turn.string("createdAt")),
            originDeviceId = turn.string("originDeviceId")?.takeIf { it.isNotBlank() },
            executorDeviceId = turn.string("executorDeviceId")?.takeIf { it.isNotBlank() },
        )
    }

    private fun localStatus(status: String): String = when (status) {
        "done" -> "succeeded"
        "failed" -> "failed"
        "cancelled" -> "cancelled"
        else -> "running"
    }

    private fun parseTime(value: String?): Long? = value?.let {
        runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
}
