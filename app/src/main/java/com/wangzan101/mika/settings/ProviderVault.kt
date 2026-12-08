package com.wangzan101.mika.settings

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

data class MirrorShareInfo(val baseUrl: String, val token: String)

internal data class ProviderVaultSnapshot(
    val config: String?,
    val keys: Map<String, String>,
    val mirror: MirrorShareInfo? = null,
) {
    fun encode(): String = buildJsonObject {
        put("schema", 1)
        config?.let { put("providerConfig", it) }
        putJsonObject("providerKeys") { keys.toSortedMap().forEach { (id, key) -> put(id, key) } }
        mirror?.let {
            put("mirrorBaseUrl", it.baseUrl)
            put("mirrorToken", it.token)
        }
    }.toString()

    fun hash(): String = MessageDigest.getInstance("SHA-256").digest(encode().toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        fun decode(text: String, json: Json = Json { ignoreUnknownKeys = true }): ProviderVaultSnapshot {
            val root = json.parseToJsonElement(text).jsonObject
            require((root["schema"]?.jsonPrimitive?.contentOrNull ?: "1").toIntOrNull() == 1) { "不支持的密钥库版本" }
            val config = root["providerConfig"]?.jsonPrimitive?.contentOrNull
            val keys = (root["providerKeys"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.content }
            val mirrorBase = root["mirrorBaseUrl"]?.jsonPrimitive?.contentOrNull
            val mirrorToken = root["mirrorToken"]?.jsonPrimitive?.contentOrNull
            return ProviderVaultSnapshot(config, keys, if (mirrorBase.isNullOrBlank() || mirrorToken.isNullOrBlank()) null else MirrorShareInfo(mirrorBase, mirrorToken))
        }
    }
}

internal fun ProviderStore.exportProviderVault(): ProviderVaultSnapshot = synchronized(this) {
    val raw = keys.keys.associateWith { providerKey(it) }
    ProviderVaultSnapshot(
        config = configJson().takeIf { _providers.value.isNotEmpty() },
        keys = raw.mapNotNull { (id, key) -> key?.takeIf(String::isNotBlank)?.let { id to it } }.toMap(),
    )
}

/**
 * Hydrates a new device from the vault. On existing devices, missing remote keys are merged and local
 * choices win unless [preferRemote] says the local store was clean and the cloud revision is newer.
 */
internal fun ProviderStore.importProviderVault(remote: ProviderVaultSnapshot, preferRemote: Boolean) = synchronized(this) {
    if (remote.config != null) {
        val mergedConfig = if (_providers.value.isEmpty()) remote.config
        else mergeProviderConfig(configJson(), remote.config, preferRemote)
        writeAtomically(configFile, mergedConfig)
    }
    val current = keys.keys.associateWith { providerKey(it) }
    val merged = current.toMutableMap()
    remote.keys.forEach { (id, key) ->
        if (key.isNotBlank() && (preferRemote || current[id].isNullOrBlank())) merged[id] = key
    }
    keys = merged.mapNotNull { (id, raw) ->
        raw?.takeIf(String::isNotBlank)?.let { id to encode(cipher.encrypt(it.toByteArray(Charsets.UTF_8))) }
    }.toMap()
    writeAtomically(keyFile, keysJson())
    load()
}

/**
 * Provider configuration is one JSON document. Merge its id-keyed collections so logging in on a
 * device that already has another provider does not make the second provider and its key disappear.
 */
internal fun mergeProviderConfig(local: String, remote: String, preferRemote: Boolean): String {
    val parser = Json { ignoreUnknownKeys = true }
    val localRoot = parser.parseToJsonElement(local).jsonObject
    val remoteRoot = parser.parseToJsonElement(remote).jsonObject
    val primary = if (preferRemote) remoteRoot else localRoot
    val secondary = if (preferRemote) localRoot else remoteRoot
    val merged = LinkedHashMap<String, JsonElement>(primary)
    for (key in listOf("services", "providers", "groups")) {
        val first = primary[key]?.let { runCatching { it.jsonArray }.getOrNull() }.orEmpty()
        val second = secondary[key]?.let { runCatching { it.jsonArray }.getOrNull() }.orEmpty()
        val seen = first.mapNotNull { item -> runCatching { item.jsonObject["id"]?.jsonPrimitive?.content }.getOrNull() }.toMutableSet()
        val rows = first.toMutableList()
        second.forEach { item ->
            val id = runCatching { item.jsonObject["id"]?.jsonPrimitive?.content }.getOrNull()
            if (id == null || seen.add(id)) rows += item
        }
        if (rows.isNotEmpty()) merged[key] = JsonArray(rows)
    }
    return JsonObject(merged).toString()
}
