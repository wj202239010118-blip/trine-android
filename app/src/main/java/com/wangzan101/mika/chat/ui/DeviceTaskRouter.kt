package com.wangzan101.mika.chat.ui

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.wangzan101.mika.settings.McpServerStore
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import kotlinx.coroutines.Dispatchers

@Serializable
data class DeviceTarget(
    val id: String,
    val name: String,
    val kind: String = "",
    val online: Boolean = true,
    val allowControl: Boolean = true,
    val transferUrl: String = "",
    val isLocal: Boolean = false,
    val accountId: String = "",
) {
    companion object {
        val Auto = DeviceTarget("auto", "自动选择", "auto")
        val Local = DeviceTarget("local", "本机", "local", isLocal = true)
    }
}

/** Reject malformed rows rather than silently showing a device with unknown ownership. */
internal fun parseDeviceTargets(root: JsonObject): List<DeviceTarget> {
    val devices = root["devices"] as? JsonArray ?: return emptyList()
    return devices.map { element ->
        val row = element.jsonObject
        val id = row.stringValue("id")?.takeIf { it.isNotBlank() }
            ?: error("设备库返回了没有设备 ID 的记录")
        val accountId = row.stringValue("accountId")?.takeIf { it.isNotBlank() }
            ?: error("设备库返回了没有账号归属的设备")
        DeviceTarget(
            id = id,
            accountId = accountId,
            name = row.stringValue("name")?.takeIf { it.isNotBlank() } ?: id,
            kind = row.stringValue("kind").orEmpty(),
            online = row["online"]?.jsonPrimitive?.booleanOrNull == true,
            allowControl = row["allowControl"]?.jsonPrimitive?.booleanOrNull != false,
            transferUrl = row.stringValue("transferUrl").orEmpty(),
        )
    }
}

/** Only the signed-in account may see or select a remote execution device. */
internal fun accountDeviceTargets(
    targets: List<DeviceTarget>,
    accountId: String,
    localDeviceId: String,
): List<DeviceTarget> {
    if (accountId.isBlank()) return emptyList()
    return targets.filter { it.allowControl && it.accountId == accountId }.map { target ->
        if (localDeviceId.isNotBlank() && target.id == localDeviceId) {
            target.copy(name = "本机 · ${target.name}", isLocal = true)
        } else {
            target.copy(isLocal = false)
        }
    }
}

private fun JsonObject.stringValue(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

data class DeviceDispatchResult(
    val status: String,
    val text: String,
    val taskId: String?,
)

/** Uses the configured Trine device-sync MCP server directly; no model turn decides the route. */
class DeviceTaskRouter(private val context: Context, private val mcp: McpServerStore) {
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient()
    private val appContext = context.applicationContext

    suspend fun devices(): Result<List<DeviceTarget>> = connection { endpoint ->
        val result = endpoint.call(toolName(endpoint, "list_devices"), JsonObject(emptyMap()))
        check(!result.isError) { result.text }
        parseDeviceTargets(parseObject(result.text))
    }

    suspend fun dispatch(
        goal: String,
        target: DeviceTarget,
        conversationId: String,
        attachments: List<PendingAttachment> = emptyList(),
        timeoutMs: Long = 15 * 60_000L,
    ): Result<DeviceDispatchResult> = connection { endpoint ->
        val batch = if (attachments.isEmpty()) null else uploadAttachments(target, conversationId, attachments)
        val body = if (batch == null) goal else {
            goal + "\n\n[TRINE_ATTACHMENTS]\n" + buildJsonObject {
                put("batch", batch.id)
                putJsonArray("files") {
                    batch.files.forEach { file ->
                        add(buildJsonObject {
                            put("name", file.name)
                            put("size", file.size)
                            put("sha256", file.sha256)
                        })
                    }
                }
            }
        }
        val started = endpoint.call(toolName(endpoint, "send_task"), buildJsonObject {
            put("goal", body)
            put("target", target.id)
            put("conversationId", conversationId)
        })
        check(!started.isError) { started.text }
        val task = taskObject(parseObject(started.text))
        val taskId = task.string("id") ?: task.string("taskId") ?: error("device-sync returned no task id")
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + timeoutMs
        var nextPollAt = startedAt + 2_000L
        var last = task
        while (System.currentTimeMillis() < deadline) {
            val status = last.string("status").orEmpty()
            if (status in setOf("done", "failed", "cancelled")) {
                val result = downloadArtifacts(last.string("result").orEmpty(), target)
                val error = last.string("error").orEmpty()
                return@connection DeviceDispatchResult(
                    status = status,
                    text = result.ifBlank { error }.ifBlank {
                        if (status == "done") "任务已完成。" else "任务已结束（$status）。"
                    },
                    taskId = taskId,
                )
            }
            val now = System.currentTimeMillis()
            if (nextPollAt > now) delay(nextPollAt - now)
            val polled = endpoint.call(toolName(endpoint, "task_status"), buildJsonObject { put("taskId", taskId) })
            check(!polled.isError) { polled.text }
            last = taskObject(parseObject(polled.text))
            nextPollAt = System.currentTimeMillis() + when {
                System.currentTimeMillis() - startedAt < 60_000L -> 3_000L
                System.currentTimeMillis() - startedAt < 5 * 60_000L -> 8_000L
                else -> 15_000L
            }
        }
        DeviceDispatchResult(
            status = last.string("status") ?: "running",
            text = "任务已提交，仍在 ${target.name} 上执行。任务编号：$taskId",
            taskId = taskId,
        )
    }

    private data class UploadedFile(val name: String, val size: Long, val sha256: String)
    private data class UploadBatch(val id: String, val files: List<UploadedFile>)
    private data class RemoteArtifact(val name: String, val url: String, val size: Long)

    private suspend fun uploadAttachments(
        target: DeviceTarget,
        conversationId: String,
        attachments: List<PendingAttachment>,
    ): UploadBatch = withContext(Dispatchers.IO) {
        require(target.transferUrl.startsWith("http://") || target.transferUrl.startsWith("https://")) {
            "${target.name} 没有可用的文件直传通道，请更新该设备的 Agent"
        }
        val batch = UUID.randomUUID().toString()
        val uploaded = attachments.map { attachment ->
            val url = "${target.transferUrl.trimEnd('/')}/upload".toHttpUrl().newBuilder()
                .addQueryParameter("batch", batch)
                .addQueryParameter("conversation", conversationId)
                .addQueryParameter("name", attachment.name)
                .build()
            val request = Request.Builder().url(url).post(attachmentBody(attachment)).build()
            http.newCall(request).execute().use { response ->
                check(response.isSuccessful) {
                    "上传 ${attachment.name} 失败：HTTP ${response.code}"
                }
                val row = parseObject(requireNotNull(response.body).string())
                val storedName = File(row.string("name").orEmpty()).name.takeIf { it.isNotBlank() }
                    ?: error("上传 ${attachment.name} 没有返回文件名")
                val storedSize = row.string("size")?.toLongOrNull() ?: attachment.size
                val sha256 = row.string("sha256").orEmpty().lowercase()
                check(sha256.matches(Regex("[a-f0-9]{64}"))) { "上传 ${attachment.name} 没有返回有效校验值" }
                return@map UploadedFile(storedName, storedSize, sha256)
            }
        }
        UploadBatch(batch, uploaded)
    }

    private fun attachmentBody(attachment: PendingAttachment): RequestBody = object : RequestBody() {
        override fun contentType() = mimeOf(attachment.name).toMediaTypeOrNull()
        override fun contentLength(): Long = attachment.size
        override fun writeTo(sink: BufferedSink) {
            open(attachment).use { input -> sink.writeAll(input.source()) }
        }
    }

    private fun open(attachment: PendingAttachment): InputStream {
        val uri = Uri.parse(attachment.uri)
        return if (uri.scheme == "file") {
            File(requireNotNull(uri.path)).inputStream()
        } else {
            requireNotNull(appContext.contentResolver.openInputStream(uri)) { "无法读取 ${attachment.name}" }
        }
    }

    private suspend fun downloadArtifacts(raw: String, target: DeviceTarget): String = withContext(Dispatchers.IO) {
        val match = Regex("""\n\n\[TRINE_ARTIFACTS\]\n(\{[\s\S]*\})\s*$""").find(raw)
            ?: return@withContext raw
        val cleaned = raw.substring(0, match.range.first).trimEnd()
        val root = runCatching { json.parseToJsonElement(match.groupValues[1]).jsonObject }.getOrNull()
            ?: return@withContext cleaned
        val directory = File(
            appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir,
            "Trine",
        ).apply { mkdirs() }
        val downloaded = mutableListOf<File>()
        val failures = mutableListOf<String>()
        for (element in root["files"] as? JsonArray ?: JsonArray(emptyList())) {
            val row = runCatching { element.jsonObject }.getOrNull() ?: continue
            val name = File(row.string("name").orEmpty()).name.takeIf { it.isNotBlank() } ?: "artifact"
            val url = row.string("url").orEmpty()
            val expectedSize = row.string("size")?.toLongOrNull() ?: 0L
            val expectedHash = row.string("sha256").orEmpty().lowercase()
            if (!url.startsWith(target.transferUrl.trimEnd('/') + "/download")) {
                failures += "$name（来源不匹配）"
                continue
            }
            if (expectedSize !in 0..MAX_REMOTE_BYTES || (expectedHash.isNotBlank() && !expectedHash.matches(Regex("[a-f0-9]{64}")))) {
                failures += "$name（校验信息无效）"
                continue
            }
            val targetFile = uniqueFile(directory, name)
            val tempFile = File(directory, ".${targetFile.name}.${UUID.randomUUID()}.part")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var actualSize = 0L
                http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val body = requireNotNull(response.body)
                    body.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                actualSize += count
                                check(actualSize <= MAX_REMOTE_BYTES) { "文件过大" }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
                val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                check(expectedSize == 0L || actualSize == expectedSize) { "文件大小不匹配" }
                check(expectedHash.isBlank() || actualHash == expectedHash) { "文件校验失败" }
                check(tempFile.renameTo(targetFile)) { "无法保存文件" }
                downloaded += targetFile
            } catch (e: Exception) {
                tempFile.delete()
                failures += "$name（${e.message ?: e.javaClass.simpleName}）"
            }
        }
        val lines = buildList {
            add(cleaned)
            if (downloaded.isNotEmpty()) add("回传文件：" + downloaded.joinToString("、") { it.name })
            if (failures.isNotEmpty()) add("未下载：" + failures.joinToString("、"))
        }.filter { it.isNotBlank() }
        lines.joinToString("\n\n")
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "apk" -> "application/vnd.android.package-archive"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "json" -> "application/json"
        "txt", "md" -> "text/plain"
        else -> "application/octet-stream"
    }

    private fun uniqueFile(directory: File, requested: String): File {
        val safe = File(requested).name.take(180).ifBlank { "artifact" }
        val direct = File(directory, safe)
        if (!direct.exists()) return direct
        val stem = safe.substringBeforeLast('.', safe)
        val extension = safe.substringAfterLast('.', "").let { if (it.isBlank()) "" else ".$it" }
        for (index in 2..999) {
            val candidate = File(directory, "$stem ($index)$extension")
            if (!candidate.exists()) return candidate
        }
        return File(directory, "${UUID.randomUUID()}-$safe")
    }

    private suspend fun <T> connection(block: suspend (com.wangzan101.mika.core.cap.mcp.McpEndpoint) -> T): Result<T> {
        val enabled = mcp.servers.value.filter { it.enabled }
        val likely = enabled.filter { config ->
            val text = "${config.name} ${config.url} ${config.presetId.orEmpty()}".lowercase()
            "device-sync" in text || "trine" in text || "codex" in text || "cloud" in text || "worker" in text
        }
        val configs = (likely.ifEmpty { enabled })
            .sortedByDescending { config ->
                val text = "${config.name} ${config.url} ${config.presetId.orEmpty()}".lowercase()
                when {
                    "trine" in text -> 4
                    "device-sync" in text -> 3
                    "codex" in text || "cloud" in text -> 2
                    else -> 1
                }
            }
        var lastFailure: Throwable? = null
        for (config in configs) {
            val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                withContext(kotlinx.coroutines.Dispatchers.IO) { mcp.connect(config) }
            }
            if (connected == null) {
                lastFailure = IllegalStateException("连接 ${config.name} 超时")
                continue
            }
            if (connected.isFailure) {
                lastFailure = connected.exceptionOrNull()
                continue
            }
            val connection = connected.getOrThrow()
            val endpoint = connection.endpoint
            if (endpoint.tools().none { it.name == "trine_send_task" || it.name == "codex_send_task" }) {
                (endpoint as? Closeable)?.let { runCatching { it.close() } }
                continue
            }
            return try {
                Result.success(block(endpoint))
            } catch (e: Throwable) {
                Result.failure(e)
            } finally {
                (endpoint as? Closeable)?.let { runCatching { it.close() } }
            }
        }
        return Result.failure(lastFailure ?: IllegalStateException("没有可用的 Trine 设备库 MCP 连接"))
    }

    private fun toolName(endpoint: com.wangzan101.mika.core.cap.mcp.McpEndpoint, suffix: String): String {
        val trine = "trine_$suffix"
        return if (endpoint.tools().any { it.name == trine }) trine else "codex_$suffix"
    }

    private fun parseObject(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    private fun taskObject(root: JsonObject): JsonObject =
        (root["task"] as? JsonObject) ?: root

    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private companion object {
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val MAX_REMOTE_BYTES = 512L * 1024L * 1024L
    }

}
