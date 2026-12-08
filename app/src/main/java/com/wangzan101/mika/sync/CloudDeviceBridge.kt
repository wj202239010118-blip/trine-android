package com.wangzan101.mika.sync

import android.content.Context
import android.os.Build
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.ProjectStore
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.remote.RemoteStatus
import com.wangzan101.mika.core.remote.StartOutcome
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.McpServerStore
import com.wangzan101.mika.task.RemoteTaskHub
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class CloudDeviceSummary(
    val id: String,
    val accountId: String,
    val name: String,
    val kind: String,
    val capabilities: List<String> = emptyList(),
    val allowControl: Boolean = false,
    val online: Boolean = false,
    val lastSeenAt: Long? = null,
)

data class CloudDeviceState(
    val configured: Boolean = false,
    val online: Boolean = false,
    val accountId: String = "",
    val accountName: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val lastSeenAt: Long? = null,
    val lastTaskId: String? = null,
    val error: String? = null,
    val devices: List<CloudDeviceSummary> = emptyList(),
)

@Serializable
private data class SavedCloudDevice(
    val accountId: String,
    val deviceId: String,
    val deviceSecret: String,
    val name: String,
)

private data class CloudEndpoint(val configId: String, val baseUrl: String, val token: String)
private class CloudRequestException(val code: Int, message: String) : IllegalStateException(message)

@Serializable
internal data class SharedThreadMeta(
    val title: String?,
    val pinnedAt: Long?,
    val archived: Boolean,
)

@Serializable
private data class ThreadMetaBaseline(val threads: Map<String, SharedThreadMeta> = emptyMap())

internal enum class ThreadMetaOwner { Local, Remote }

/**
 * Decide which side owns thread metadata. The baseline is the last value this device
 * successfully observed on the cloud. If local metadata diverged from that baseline,
 * the user changed it offline (or another local task did), so it must win. Otherwise a
 * changed cloud value is safe to apply.
 */
internal fun reconcileThreadMeta(local: SharedThreadMeta, remote: SharedThreadMeta, baseline: SharedThreadMeta?): ThreadMetaOwner? = when {
    baseline == null -> ThreadMetaOwner.Remote
    local == baseline -> if (remote == baseline) null else ThreadMetaOwner.Remote
    else -> ThreadMetaOwner.Local
}

/**
 * The phone-side executor for the shared Trine thread bus. It reuses RemoteTaskHub so
 * a Worker turn and the local task keep the same request id and conversation id.
 */
class CloudDeviceBridge(
    context: Context,
    private val mcp: McpServerStore,
    private val tasks: RemoteTaskHub,
    private val conversations: ConversationStore,
    private val projects: ProjectStore,
    private val cipher: KeyCipher,
    private val name: String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() }
        .joinToString(" ")
        .ifBlank { "Android" },
    private val capabilities: List<String> = listOf(
        "android", "apps", "ui-automation", "files", "screen", "microphone", "camera"
    ),
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
) {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val credentialsFile = File(appContext.filesDir, "settings/cloud-device.json")
    private val started = AtomicBoolean(false)
    private var runtimeScope: CoroutineScope? = null
    private val watching = mutableSetOf<String>()
    private val syncedThreads = mutableMapOf<String, String>()
    private val threadMetaFile = File(appContext.filesDir, "settings/cloud-thread-meta.json")
    private var threadMetaBaselineNeedsSave = false
    private val threadMetaBaseline = loadThreadMetaBaseline()
    private val _state = MutableStateFlow(CloudDeviceState(deviceName = name))
    val state: StateFlow<CloudDeviceState> = _state.asStateFlow()
    private var saved: SavedCloudDevice? = loadSaved()
    private var verifiedAt = 0L
    private var devicesRefreshedAt = 0L
    private var verifiedConfigId = ""
    private var verifiedTokenFingerprint = 0

    init {
        if (threadMetaBaselineNeedsSave) {
            runCatching { saveThreadMetaBaseline() }
        }
        saved?.let {
            _state.value = _state.value.copy(
                configured = true,
                accountId = it.accountId,
                deviceId = it.deviceId,
                deviceName = it.name,
            )
        }
    }

    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        runtimeScope = scope
        scope.launch(Dispatchers.IO) { pollLoop() }
        scope.launch(Dispatchers.IO) { syncLoop() }
    }

    /** Remove this device from the current account before the local account token is cleared. */
    suspend fun signOut() = withContext(Dispatchers.IO) {
        val endpoint = endpoint()
        val current = saved
        if (endpoint != null && current != null) {
            runCatching { request(endpoint, "DELETE", "/api/devices/${encode(current.deviceId)}") }
        }
        forgetDevice()
    }

    suspend fun refreshDevicesNow(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = endpoint() ?: error("尚未登录 Trine 设备库")
            refreshDeviceLibrary(endpoint, force = true)
        }
    }

    suspend fun setControlAllowed(deviceId: String, allowed: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = endpoint() ?: error("尚未登录 Trine 设备库")
            request(endpoint, "PATCH", "/api/devices/${encode(deviceId)}", body = buildJsonObject {
                put("allowControl", JsonPrimitive(allowed))
            }) ?: error("设备库没有返回更新结果")
            refreshDeviceLibrary(endpoint, force = true)
        }
    }

    private suspend fun syncLoop() {
        while (currentCoroutineContext().isActive) {
            try {
                val endpoint = endpoint()
                if (endpoint == null) {
                    delay(8000)
                    continue
                }
                syncThreads(endpoint)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The executor loop owns user-visible errors; thread projection retries quietly.
            }
            // Thread metadata is not a control channel: the executor long-poll
            // already delivers work promptly. A slower metadata sweep keeps the
            // drawer shared without paying for a full list every 15 seconds.
            delay(30_000)
        }
    }

    private suspend fun syncThreads(endpoint: CloudEndpoint) {
        var baselineChanged = false
        val threads = buildList {
            for (archived in listOf(false, true)) {
                val response = request(endpoint, "GET", "/api/threads?archived=$archived&limit=100") ?: continue
                addAll((response["threads"] as? JsonArray).orEmpty())
            }
        }.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
            .distinctBy { it.string("id") }
            .sortedByDescending { it.string("updatedAt").orEmpty() }
            .take(100)
            .forEach { row ->
                val threadId = row.string("id") ?: return@forEach
                val updatedAt = row.string("updatedAt").orEmpty()
                if (syncedThreads[threadId] == updatedAt) return@forEach
                val detail = request(endpoint, "GET", "/api/threads/${encode(threadId)}") ?: return@forEach
                val turns = SharedTurnProjection.fromWorker(detail["turns"] as? JsonArray)
                conversations.mergeRemoteThread(threadId, row.string("title").orEmpty(), turns)
                baselineChanged = syncThreadMeta(endpoint, threadId, row) || baselineChanged
                val projectName = row.string("project").orEmpty()
                if (projectName.isNotBlank()) {
                    val project = projects.projects.value.firstOrNull { it.name == projectName }
                        ?: projects.create(projectName).getOrNull()
                    if (project != null) conversations.setProject(threadId, project.id)
                }
                syncedThreads[threadId] = updatedAt
            }
        if (baselineChanged) saveThreadMetaBaseline()
    }

    /**
     * The baseline survives process restarts. Without it, the first sync after launch
     * cannot distinguish a local offline edit from stale cloud state and will overwrite
     * the user's pin, archive or title. Local changes are also written back to the cloud
     * so another device sees the result.
     */
    private suspend fun syncThreadMeta(endpoint: CloudEndpoint, threadId: String, row: JsonObject): Boolean {
        val remote = row.threadMeta()
        val previous = threadMetaBaseline[threadId]
        val local = conversations.threadMeta(threadId)
        when (reconcileThreadMeta(local, remote, previous)) {
            null -> return false
            ThreadMetaOwner.Local -> {
                val updated = request(
                    endpoint,
                    "PATCH",
                    "/api/threads/${encode(threadId)}",
                    body = buildJsonObject {
                        local.title?.takeIf { it.isNotBlank() }?.let { put("title", JsonPrimitive(it)) }
                        put("pinned", JsonPrimitive(local.pinnedAt != null))
                        put("archived", JsonPrimitive(local.archived))
                    },
                )?.get("thread")?.jsonObject?.threadMeta() ?: local
                threadMetaBaseline[threadId] = updated
                return true
            }
            ThreadMetaOwner.Remote -> {
                conversations.applyThreadMeta(threadId, remote)
                threadMetaBaseline[threadId] = remote
                return true
            }
        }
    }

    private fun ConversationStore.threadMeta(threadId: String) = SharedThreadMeta(
        title = title(threadId),
        pinnedAt = pinnedAt(threadId),
        archived = archivedAt(threadId) != null,
    )

    private fun ConversationStore.applyThreadMeta(threadId: String, meta: SharedThreadMeta) {
        val title = meta.title.orEmpty().trim()
        if (title.isNotBlank() && title(threadId) != title) rename(threadId, title)
        val pinnedAt = pinnedAt(threadId)
        if ((pinnedAt != null) != (meta.pinnedAt != null)) {
            setPinned(threadId, meta.pinnedAt != null, meta.pinnedAt ?: System.currentTimeMillis())
        }
        if ((archivedAt(threadId) != null) != meta.archived) {
            setArchived(threadId, meta.archived, System.currentTimeMillis())
        }
    }

    private fun JsonObject.threadMeta() = SharedThreadMeta(
        title = string("title")?.trim()?.takeIf { it.isNotBlank() },
        pinnedAt = this["pinnedAt"]?.jsonPrimitive?.longOrNull,
        archived = this["archived"]?.jsonPrimitive?.booleanOrNull == true,
    )

    private fun loadThreadMetaBaseline(): MutableMap<String, SharedThreadMeta> = runCatching {
        check(threadMetaFile.isFile) { "metadata baseline is not present" }
        val clear = cipher.decrypt(Base64.getDecoder().decode(threadMetaFile.readText()))
        json.decodeFromString<ThreadMetaBaseline>(clear.toString(Charsets.UTF_8)).threads.toMutableMap()
    }.getOrElse {
        // v0.0.29 and earlier had no persisted baseline. Seed from local state on the
        // first v0.0.30 launch so an upgrade cannot be mistaken for a fresh device and
        // have its pins, archives or renamed titles replaced by older cloud metadata.
        val seeded = conversations.list(includeArchived = true).associate { summary ->
            summary.id to SharedThreadMeta(
                title = conversations.title(summary.id),
                pinnedAt = summary.pinnedAt,
                archived = summary.archivedAt != null,
            )
        }.toMutableMap()
        threadMetaBaselineNeedsSave = seeded.isNotEmpty()
        seeded
    }

    private fun saveThreadMetaBaseline() {
        val clear = json.encodeToString(ThreadMetaBaseline(threadMetaBaseline.toMap()))
        val payload = cipher.encrypt(clear.toByteArray(Charsets.UTF_8))
        threadMetaFile.parentFile?.mkdirs()
        val temp = File(threadMetaFile.parentFile, threadMetaFile.name + ".tmp")
        temp.writeText(Base64.getEncoder().encodeToString(payload))
        Files.move(
            temp.toPath(),
            threadMetaFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    private suspend fun pollLoop() {
        while (currentCoroutineContext().isActive) {
            try {
                val endpoint = endpoint()
                if (endpoint == null) {
                    delay(8000)
                    continue
                }
                val device = ensureDevice(endpoint)
                refreshDeviceLibrary(endpoint)
                _state.value = _state.value.copy(
                    configured = true,
                    online = true,
                    accountId = device.accountId,
                    deviceId = device.deviceId,
                    deviceName = device.name,
                    error = null,
                )
                val task = nextTask(endpoint, device)
                if (task == null) {
                    _state.value = _state.value.copy(lastSeenAt = System.currentTimeMillis())
                    delay(500)
                    continue
                }
                execute(endpoint, device, task)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (error is CloudRequestException && error.code in setOf(401, 403, 404)) forgetDevice()
                _state.value = _state.value.copy(online = false, error = error.message?.take(240))
                delay(4000)
            }
        }
    }

    private suspend fun ensureDevice(endpoint: CloudEndpoint): SavedCloudDevice {
        val now = System.currentTimeMillis()
        val current = saved
        if (current != null &&
            endpoint.configId == verifiedConfigId &&
            endpoint.token.hashCode() == verifiedTokenFingerprint &&
            now - verifiedAt < ACCOUNT_VERIFY_MS
        ) return current
        val me = request(endpoint, "GET", "/api/me") ?: error("账号服务没有返回设备账号")
        val accountId = me.string("id") ?: error("账号服务没有返回账号 ID")
        val accountName = me.string("username").orEmpty()
        _state.value = _state.value.copy(accountId = accountId, accountName = accountName)
        if (current != null && current.accountId == accountId) {
            return try {
                publishProfile(endpoint, current)
                rememberVerification(endpoint)
                current
            } catch (error: CloudRequestException) {
                if (error.code != 404) throw error
                register(endpoint, accountId)
            }
        }
        forgetDevice()
        return register(endpoint, accountId)
    }

    private fun publishProfile(endpoint: CloudEndpoint, device: SavedCloudDevice) {
        request(endpoint, "PATCH", "/api/devices/${encode(device.deviceId)}", body = JsonObject(mapOf(
            "name" to JsonPrimitive(name),
            "capabilities" to kotlinx.serialization.json.JsonArray(capabilities.map(::JsonPrimitive)),
            "allowControl" to JsonPrimitive(true),
        )))
    }

    private fun register(endpoint: CloudEndpoint, accountId: String): SavedCloudDevice {
        val created = request(endpoint, "POST", "/api/devices", body = JsonObject(mapOf(
            "name" to JsonPrimitive(name),
            "kind" to JsonPrimitive("trine-android"),
            "capabilities" to kotlinx.serialization.json.JsonArray(capabilities.map(::JsonPrimitive)),
        ))) ?: error("设备注册失败")
        val returnedAccountId = created.string("accountId") ?: error("设备注册没有返回账号归属")
        if (returnedAccountId != accountId) error("设备注册返回了其他账号的设备")
        val next = SavedCloudDevice(
            accountId = accountId,
            deviceId = created.string("id") ?: error("设备注册没有返回 ID"),
            deviceSecret = created.string("deviceSecret") ?: error("设备注册没有返回密钥"),
            name = name,
        )
        save(next)
        saved = next
        rememberVerification(endpoint)
        _state.value = _state.value.copy(
            configured = true,
            accountId = accountId,
            deviceId = next.deviceId,
            deviceName = next.name,
        )
        return next
    }

    private fun rememberVerification(endpoint: CloudEndpoint) {
        verifiedAt = System.currentTimeMillis()
        verifiedConfigId = endpoint.configId
        verifiedTokenFingerprint = endpoint.token.hashCode()
    }

    private fun forgetDevice() {
        saved = null
        verifiedAt = 0L
        verifiedConfigId = ""
        verifiedTokenFingerprint = 0
        runCatching { credentialsFile.delete() }
        _state.value = _state.value.copy(configured = false, online = false, accountId = "", accountName = "", deviceId = "")
    }

    private fun refreshDeviceLibrary(endpoint: CloudEndpoint, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - devicesRefreshedAt < DEVICE_REFRESH_MS) return
        val response = runCatching { request(endpoint, "GET", "/api/devices") }.getOrNull() ?: return
        val devices = parseCloudDevices(response["devices"] as? JsonArray)
        devicesRefreshedAt = now
        _state.value = _state.value.copy(devices = devices)
    }

    private suspend fun nextTask(endpoint: CloudEndpoint, device: SavedCloudDevice): JsonObject? {
        val data = request(endpoint, "GET", "/api/device/${encode(device.deviceId)}/next?wait=20", secret = device.deviceSecret)
        return data?.get("task")?.jsonObject
    }

    private suspend fun execute(endpoint: CloudEndpoint, device: SavedCloudDevice, envelope: JsonObject) {
        val taskId = envelope.string("id") ?: envelope.string("turnId") ?: return
        val threadId = envelope.string("trineThreadId") ?: envelope.string("threadId") ?: envelope.string("conversationId") ?: return
        val lease = envelope.string("leaseToken").orEmpty()
        _state.value = _state.value.copy(lastTaskId = taskId)
        val kind = envelope.string("kind").orEmpty()
        if (kind == "thread-answer") {
            val answer = envelope.string("answer") ?: envelope.string("body").orEmpty()
            if (!tasks.answer(taskId, answer)) {
                report(endpoint, device, taskId, "failed", error = "本机任务已不再等待这个回答", lease = lease)
                return
            }
        } else {
            // A new executor may not have seen the earlier turns yet. Project them
            // into the same local conversation before launching the model task, so
            // cross-device work keeps one visible history and one task cognition.
            conversations.mergeRemoteThread(threadId, "", SharedTurnProjection.fromWorker(envelope["context"] as? JsonArray))
            when (val started = tasks.start(envelope.string("body").orEmpty(), threadId, requestId = taskId)) {
                is StartOutcome.Refused -> {
                    report(endpoint, device, taskId, "failed", error = started.message, lease = lease)
                    return
                }
                is StartOutcome.Started -> Unit
            }
        }
        watchInBackground(endpoint, device, taskId, lease)
    }

    private fun watchInBackground(endpoint: CloudEndpoint, device: SavedCloudDevice, taskId: String, lease: String) {
        synchronized(watching) { if (!watching.add(taskId)) return }
        val scope = runtimeScope ?: return
        scope.launch(Dispatchers.IO) {
            try {
                awaitAndReport(endpoint, device, taskId, lease)
            } finally {
                synchronized(watching) { watching.remove(taskId) }
            }
        }
    }

    private suspend fun awaitAndReport(endpoint: CloudEndpoint, device: SavedCloudDevice, taskId: String, lease: String) {
        var lastStatus = ""
        var lastReportAt = 0L
        while (currentCoroutineContext().isActive) {
            val task = runCatching { tasks.get(taskId) }.getOrNull()
            if (task == null) {
                report(endpoint, device, taskId, "failed", error = "手机任务记录不存在", lease = lease)
                return
            }
            val status = RemoteStatus.of(task.state)
            val now = System.currentTimeMillis()
            when {
                status == RemoteStatus.DONE -> {
                    report(endpoint, device, taskId, "done", result = RemoteStatus.describe(task).toString(), lease = lease)
                    return
                }
                status == RemoteStatus.FAILED || status == RemoteStatus.CANCELLED -> {
                    report(endpoint, device, taskId, if (status == RemoteStatus.CANCELLED) "cancelled" else "failed",
                        result = RemoteStatus.describe(task).toString(), error = RemoteStatus.describe(task).string("reason").orEmpty(), lease = lease)
                    return
                }
                status == RemoteStatus.WAITING_FOR_ANSWER || status == RemoteStatus.WAITING_ON_PHONE -> {
                    if (status != lastStatus) {
                        val prompt = RemoteStatus.describe(task).string("question")
                            ?: RemoteStatus.describe(task).string("message")
                            ?: RemoteStatus.ON_PHONE_NOTE
                        report(endpoint, device, taskId, "needs_input", result = prompt, lease = lease)
                        lastStatus = status
                    }
                    delay(1000)
                    continue
                }
                status != lastStatus || now - lastReportAt >= 20_000 -> {
                    report(endpoint, device, taskId, "running", result = RemoteStatus.describe(task).toString(), lease = lease)
                    lastStatus = status
                    lastReportAt = now
                }
            }
            delay(1000)
        }
    }

    private suspend fun report(
        endpoint: CloudEndpoint,
        device: SavedCloudDevice,
        turnId: String,
        status: String,
        result: String = "",
        error: String = "",
        lease: String,
    ) {
        request(endpoint, "POST", "/api/device/${encode(device.deviceId)}/messages/${encode(turnId)}", secret = device.deviceSecret, body = JsonObject(mapOf(
            "status" to JsonPrimitive(status),
            "result" to JsonPrimitive(result.take(250_000)),
            "error" to JsonPrimitive(error.take(16_000)),
            "leaseToken" to JsonPrimitive(lease),
        )))
    }

    private fun endpoint(): CloudEndpoint? {
        val candidate = mcp.servers.value.asSequence()
            .filter { it.enabled && it.url.endsWith("/mcp") }
            .mapNotNull { config ->
                val token = mcp.token(config.id)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val parsed = config.url.trimEnd('/').toHttpUrlOrNull() ?: return@mapNotNull null
                val basePath = parsed.encodedPath.removeSuffix("/mcp").trimEnd('/')
                val base = parsed.newBuilder().encodedPath(basePath.ifBlank { "/" }).query(null).fragment(null).build()
                    .toString().trimEnd('/')
                val score = when {
                    parsed.host.equals(PRIMARY_ACCOUNT_HOST, ignoreCase = true) -> 4
                    parsed.host.equals(LEGACY_ACCOUNT_HOST, ignoreCase = true) -> 0
                    config.name.contains("device-sync", true) || config.name.contains("trine", true) -> 2
                    else -> 1
                }
                score to CloudEndpoint(config.id, base, token)
            }
            .sortedByDescending { it.first }
            .map { it.second }
            .firstOrNull()
        if (candidate != null && verifiedTokenFingerprint != 0 && candidate.token.hashCode() != verifiedTokenFingerprint) {
            forgetDevice()
            return null
        }
        return candidate
    }

    private fun request(
        endpoint: CloudEndpoint,
        method: String,
        path: String,
        secret: String? = null,
        body: JsonObject? = null,
    ): JsonObject? {
        val builder = Request.Builder().url(endpoint.baseUrl + path).header("accept", "application/json")
        builder.header("authorization", "Bearer ${endpoint.token}")
        if (!secret.isNullOrBlank()) builder.header("x-device-secret", secret)
        val payload = body?.toString()?.toRequestBody("application/json".toMediaType())
        builder.method(method, payload)
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (response.code == 204) return null
            val data = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }
            if (!response.isSuccessful) throw CloudRequestException(response.code, data.string("error") ?: "HTTP ${response.code}")
            return data
        }
    }

    private fun loadSaved(): SavedCloudDevice? = runCatching {
        if (!credentialsFile.isFile) return null
        val encrypted = Base64.getDecoder().decode(credentialsFile.readText())
        json.decodeFromString<SavedCloudDevice>(cipher.decrypt(encrypted).toString(Charsets.UTF_8))
    }.getOrNull()

    private fun save(device: SavedCloudDevice) {
        val payload = cipher.encrypt(json.encodeToString(device).toByteArray(Charsets.UTF_8))
        credentialsFile.parentFile?.mkdirs()
        val temp = File(credentialsFile.parentFile, credentialsFile.name + ".tmp")
        temp.writeText(Base64.getEncoder().encodeToString(payload))
        Files.move(temp.toPath(), credentialsFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private companion object {
        const val ACCOUNT_VERIFY_MS = 120_000L
        const val DEVICE_REFRESH_MS = 30_000L
        const val PRIMARY_ACCOUNT_HOST = "8-134-204-147.sslip.io"
        const val LEGACY_ACCOUNT_HOST = "device-sync.wj202239010118.workers.dev"
    }
}
