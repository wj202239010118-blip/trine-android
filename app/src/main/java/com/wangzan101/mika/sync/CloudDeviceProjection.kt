package com.wangzan101.mika.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun parseCloudDevices(elements: JsonArray?): List<CloudDeviceSummary> = elements.orEmpty().mapNotNull { element ->
    val row = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
    val id = row.string("id") ?: return@mapNotNull null
    CloudDeviceSummary(
        id = id,
        accountId = row.string("accountId").orEmpty(),
        name = row.string("name").orEmpty(),
        kind = row.string("kind").orEmpty(),
        capabilities = (row["capabilities"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
        allowControl = row["allowControl"]?.jsonPrimitive?.booleanOrNull == true,
        online = row["online"]?.jsonPrimitive?.booleanOrNull == true,
        lastSeenAt = row.string("lastSeenAt")?.let {
            runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
        },
    )
}

private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
