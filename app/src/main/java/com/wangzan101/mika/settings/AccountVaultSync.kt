package com.wangzan101.mika.settings

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class AccountVaultState(
    val configured: Boolean = false,
    val account: String = "",
    val accountId: String = "",
    val revision: Long = 0,
    val keyCount: Int = 0,
    val busy: Boolean = false,
    val lastSyncedAt: Long? = null,
    val error: String? = null,
)

private data class SavedVaultState(
    val accountId: String,
    val username: String,
    val configId: String,
    val salt: String,
    val revision: Long,
    val wrappedKey: String,
    val lastPayloadHash: String,
    val lastSyncedAt: Long,
)

private data class AccountEndpoint(val configId: String, val baseUrl: String, val token: String?)
private class AccountRequestException(val code: Int, message: String) : IllegalStateException(message)

/**
 * Account-scoped encrypted provider vault. Provider configuration and raw provider keys are encrypted
 * on-device. The Worker only stores the KDF salt, AES-GCM ciphertext and a monotonic revision.
 */
class AccountVaultSync(
    dir: File,
    private val providers: ProviderStore,
    private val mcp: McpServerStore,
    private val localCipher: KeyCipher,
    /** LAN endpoint shared with other signed-in devices, never sent to the Worker in clear. */
    private val mirrorInfo: () -> MirrorShareInfo? = { null },
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Runs while the account token is still available, so a device can remove its cloud identity. */
    private val onSignOut: suspend () -> Unit = {},
    /** Account service endpoint; tests override it while production uses the deployed Worker. */
    private val serviceUrl: String = DEFAULT_SERVICE_URL,
    /** Previous account endpoint accepted only for an in-place config migration. */
    private val legacyServiceUrl: String = LEGACY_SERVICE_URL,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serviceHost = runCatching { serviceUrl.trimEnd('/').toHttpUrlOrNull()?.host }.getOrNull().orEmpty()
    private val stateFile = File(dir, "account-vault-local.json")
    private var saved: SavedVaultState? = loadSaved()
    private val _state = MutableStateFlow(
        AccountVaultState(
            configured = saved != null,
            account = saved?.username.orEmpty(),
            accountId = saved?.accountId.orEmpty(),
            revision = saved?.revision ?: 0,
            keyCount = providers.keys.size,
            lastSyncedAt = saved?.lastSyncedAt,
        ),
    )
    val state: StateFlow<AccountVaultState> = _state.asStateFlow()

    init {
        migrateLegacyEndpoint()
    }

    @OptIn(FlowPreview::class)
    fun start(scope: CoroutineScope) {
        if (saved != null) scope.launch(Dispatchers.IO) { syncNow() }
        scope.launch(Dispatchers.Default) {
            providers.providerKeyRevisions.drop(1).debounce(900).collect {
                if (saved != null) syncNow()
            }
        }
    }

    suspend fun connect(username: String, password: String): Result<Unit> =
        authenticate(username, password, createAccount = false)

    suspend fun register(username: String, password: String): Result<Unit> =
        authenticate(username, password, createAccount = true)

    suspend fun requestEmailCode(value: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            update(busy = true, error = null)
            val email = value.trim().lowercase()
            require(validEmail(email)) { "请输入有效邮箱" }
            val endpoint = ensureEndpoint()
            request(endpoint, "POST", "/api/auth/email-code", body = buildJsonObject {
                put("email", email)
            })
            update(account = email)
            update(busy = false, error = null)
        }.onFailure { update(busy = false, error = it.userMessage()) }
    }

    suspend fun verifyEmailCode(value: String, code: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            update(busy = true, error = null)
            val email = value.trim().lowercase()
            require(validEmail(email)) { "请输入有效邮箱" }
            require(code.trim().matches(Regex("\\d{6}"))) { "请输入 6 位邮箱验证码" }
            val endpoint = ensureEndpoint()
            val response = request(endpoint, "POST", "/api/auth/email-code/verify", body = buildJsonObject {
                put("email", email)
                put("code", code.trim())
            })
            rememberEmailSession(endpoint, response, email)
            update(busy = false, error = null)
        }.onFailure { update(busy = false, error = it.userMessage()) }
    }

    private suspend fun rememberEmailSession(endpoint: AccountEndpoint, response: JsonObject, email: String) {
        val token = response.string("token") ?: error("账号服务没有返回登录令牌")
        mcp.setToken(endpoint.configId, token)
        mcp.setEnabled(endpoint.configId, true)
        val authed = endpoint.copy(token = token)
        val me = request(authed, "GET", "/api/me", token = token)
        val accountId = me.string("id") ?: error("账号服务没有返回账号 ID")
        update(account = me.string("username") ?: email, accountId = accountId)
    }

    private suspend fun authenticate(username: String, password: String, createAccount: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                update(busy = true, error = null)
                val name = username.trim()
                require(validEmail(name) || name.matches(ACCOUNT_NAME)) { "请输入有效邮箱或账号" }
                require(password.length >= 8) { "密码至少 8 位" }
                val endpoint = ensureEndpoint()
                val body = if (createAccount) {
                    val salt = AccountVaultCrypto.randomSalt()
                    buildJsonObject {
                        put("username", name)
                        put("salt", salt)
                        put("verifier", AccountVaultCrypto.passwordVerifier(password, salt))
                    }
                } else {
                    val challenge = request(endpoint, "GET", "/api/auth/challenge?username=" + encode(name))
                    val accountSalt = challenge.string("salt") ?: error("账号服务没有返回登录参数")
                    buildJsonObject {
                        put("username", name)
                        put("verifier", AccountVaultCrypto.passwordVerifier(password, accountSalt))
                    }
                }
                val path = if (createAccount) "/api/auth/register-verifier" else "/api/auth/login-verifier"
                val login = request(endpoint, "POST", path, body = body)
                val token = login.string("token") ?: error("账号服务没有返回登录令牌")
                mcp.setToken(endpoint.configId, token)
                mcp.setEnabled(endpoint.configId, true)
                val authed = endpoint.copy(token = token)
                val me = request(authed, "GET", "/api/me", token = token)
                val accountId = me.string("id") ?: error("账号服务没有返回账号 ID")
                val remote = request(authed, "GET", "/api/vault", token = token)
                if (remote.boolean("exists")) {
                    val remoteSalt = remote.string("salt") ?: error("云端密钥库缺少盐")
                    val revision = remote.long("revision")
                    val payload = remote.string("payload") ?: error("云端密钥库缺少内容")
                    val key = AccountVaultCrypto.deriveVaultKey(password, remoteSalt)
                    val remoteSnapshot = ProviderVaultSnapshot.decode(
                        String(AccountVaultCrypto.decrypt(key, payload, accountId), Charsets.UTF_8), json,
                    )
                    val local = localSnapshot()
                    providers.importProviderVault(remoteSnapshot, preferRemote = local.keys.isEmpty())
                    val merged = localSnapshot()
                    if (local.keys.isNotEmpty()) {
                        push(authed, token, accountId, key, remoteSalt, revision, merged)
                        remember(accountId, name, endpoint.configId, remoteSalt, revision + 1, key, merged)
                    } else {
                        remember(accountId, name, endpoint.configId, remoteSalt, revision, key, remoteSnapshot)
                    }
                } else {
                    val salt = AccountVaultCrypto.randomSalt()
                    val key = AccountVaultCrypto.deriveVaultKey(password, salt)
                    val local = localSnapshot()
                    push(authed, token, accountId, key, salt, 0, local)
                    remember(accountId, name, endpoint.configId, salt, 1, key, local)
                }
                update(busy = false, error = null)
            }.onFailure { update(busy = false, error = it.userMessage()) }
        }

    /** Sign out this device, removing its cloud device identity while the account token is still available. */
    suspend fun signOut() = withContext(Dispatchers.IO) {
        update(busy = true, error = null)
        val endpoint = endpoint(saved?.configId)
        runCatching { onSignOut() }
        endpoint?.let {
            mcp.setToken(it.configId, null)
            mcp.setEnabled(it.configId, false)
        }
        forgetLocalBinding()
        update(busy = false, error = null)
    }

    suspend fun syncNow(): Result<Unit> = withContext(Dispatchers.IO) {
        val current = saved ?: return@withContext Result.failure(IllegalStateException("尚未连接账号密钥库"))
        runCatching {
            update(busy = true, error = null)
            val endpoint = endpoint(current.configId) ?: error("Trine 设备库连接已移除")
            val token = endpoint.token?.takeIf { it.isNotBlank() } ?: error("账号登录已过期，请重新连接账号")
            val remote = request(endpoint, "GET", "/api/vault", token = token)
            if (!remote.boolean("exists")) error("云端密钥库不存在，请重新连接账号")
            val salt = remote.string("salt") ?: error("云端密钥库缺少盐")
            if (salt != current.salt) error("账号密钥库已更换，请重新连接账号")
            val revision = remote.long("revision")
            val payload = remote.string("payload") ?: error("云端密钥库缺少内容")
            val key = loadKey(current)
            val remoteSnapshot = ProviderVaultSnapshot.decode(
                String(AccountVaultCrypto.decrypt(key, payload, current.accountId), Charsets.UTF_8), json,
            )
            val local = localSnapshot()
            val dirty = local.hash() != current.lastPayloadHash
            if (revision > current.revision && !dirty) {
                // The vault is a portable backup, not the source of truth for API
                // keys. A newer remote revision may add missing providers, but it
                // must never replace a key already present on this device.
                providers.importProviderVault(remoteSnapshot, preferRemote = false)
                remember(current.accountId, current.username, endpoint.configId, salt, revision, key, remoteSnapshot)
            } else if (dirty) {
                providers.importProviderVault(remoteSnapshot, preferRemote = false)
                val merged = localSnapshot()
                val nextRevision = push(endpoint, token, current.accountId, key, salt, revision, merged)
                remember(current.accountId, current.username, endpoint.configId, salt, nextRevision, key, merged)
            } else {
                remember(current.accountId, current.username, endpoint.configId, salt, revision, key, remoteSnapshot)
            }
            update(busy = false, error = null)
        }.onFailure { update(busy = false, error = it.userMessage()) }
    }

    fun forgetLocalBinding() {
        saved = null
        if (stateFile.exists()) stateFile.delete()
        update(configured = false, account = "", accountId = "", revision = 0, busy = false, error = null)
    }

    private fun push(
        endpoint: AccountEndpoint,
        token: String,
        accountId: String,
        key: ByteArray,
        salt: String,
        expectedRevision: Long,
        snapshot: ProviderVaultSnapshot,
    ): Long {
        val payload = AccountVaultCrypto.encrypt(key, snapshot.encode().toByteArray(Charsets.UTF_8), accountId)
        val response = request(endpoint, "PUT", "/api/vault", token = token, body = buildJsonObject {
            put("salt", salt)
            put("revision", expectedRevision)
            put("payload", payload)
        })
        return response.long("revision").takeIf { it > 0 } ?: (expectedRevision + 1)
    }

    private fun remember(
        accountId: String,
        username: String,
        configId: String,
        salt: String,
        revision: Long,
        key: ByteArray,
        snapshot: ProviderVaultSnapshot,
    ) {
        val next = SavedVaultState(
            accountId = accountId,
            username = username,
            configId = configId,
            salt = salt,
            revision = revision,
            wrappedKey = Base64.getEncoder().encodeToString(localCipher.encrypt(key)),
            lastPayloadHash = snapshot.hash(),
            lastSyncedAt = clock(),
        )
        saved = next
        val root = buildJsonObject {
            put("accountId", next.accountId)
            put("username", next.username)
            put("configId", next.configId)
            put("salt", next.salt)
            put("revision", next.revision)
            put("wrappedKey", next.wrappedKey)
            put("lastPayloadHash", next.lastPayloadHash)
            put("lastSyncedAt", next.lastSyncedAt)
        }
        stateFile.parentFile?.mkdirs()
        val temp = File(stateFile.parentFile, stateFile.name + ".tmp")
        temp.writeText(root.toString())
        Files.move(temp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        update(configured = true, account = username, accountId = accountId, revision = revision, lastSyncedAt = next.lastSyncedAt)
    }

    private fun loadKey(value: SavedVaultState): ByteArray =
        localCipher.decrypt(Base64.getDecoder().decode(value.wrappedKey))

    private fun localSnapshot(): ProviderVaultSnapshot =
        providers.exportProviderVault().copy(mirror = mirrorInfo())

    private fun loadSaved(): SavedVaultState? = runCatching {
        if (!stateFile.isFile) return null
        val row = json.parseToJsonElement(stateFile.readText()).jsonObject
        SavedVaultState(
            row.string("accountId") ?: return null,
            row.string("username") ?: return null,
            row.string("configId") ?: return null,
            row.string("salt") ?: return null,
            row.long("revision"),
            row.string("wrappedKey") ?: return null,
            row.string("lastPayloadHash") ?: return null,
            row.long("lastSyncedAt"),
        )
    }.getOrNull()

    private fun endpoint(configId: String? = null): AccountEndpoint? = mcp.servers.value.asSequence()
        .filter { it.enabled && it.url.endsWith("/mcp") && (configId == null || it.id == configId) }
        .mapNotNull { config ->
            val endpoint = endpointOf(config) ?: return@mapNotNull null
            val score = when {
                serviceHost.isNotBlank() && config.url.contains(serviceHost, true) -> 3
                config.name.contains("device-sync", true) || config.name.contains("trine", true) -> 2
                else -> 1
            }
            score to endpoint
        }
        .sortedByDescending { it.first }
        .map { it.second }
        .firstOrNull()

    private fun ensureEndpoint(): AccountEndpoint {
        val existing = mcp.servers.value.firstOrNull { it.url.trimEnd('/') == serviceUrl.trimEnd('/') }
        existing?.let { return endpointOf(it) ?: error("Trine 账号服务地址无效") }
        migrateLegacyEndpoint()?.let { return it }
        endpoint()?.let { return it }
        val created = mcp.add(McpServerConfig(
            name = "Trine account",
            url = serviceUrl,
            allowLocalHttp = serviceUrl.startsWith("http://"),
        )).getOrThrow()
        if (!created.enabled) mcp.setEnabled(created.id, true)
        return endpointOf(created) ?: error("Trine 账号服务地址无效")
    }

    private fun migrateLegacyEndpoint(): AccountEndpoint? {
        val legacy = mcp.servers.value.firstOrNull { it.url.trimEnd('/') == legacyServiceUrl.trimEnd('/') }
            ?: return null
        val migrated = mcp.update(legacy.copy(name = "Trine account", url = serviceUrl, enabled = true)).getOrThrow()
        return endpointOf(migrated)
    }

    private fun endpointOf(config: McpServerConfig): AccountEndpoint? {
        val parsed = config.url.trimEnd('/').toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath.removeSuffix("/mcp").trimEnd('/')
        val base = parsed.newBuilder().encodedPath(path.ifBlank { "/" }).query(null).fragment(null).build()
            .toString().trimEnd('/')
        return AccountEndpoint(config.id, base, mcp.token(config.id))
    }

    private fun request(
        endpoint: AccountEndpoint,
        method: String,
        path: String,
        token: String? = null,
        body: JsonObject? = null,
    ): JsonObject {
        val builder = Request.Builder().url(endpoint.baseUrl + path)
            .header("accept", "application/json")
        if (!token.isNullOrBlank()) builder.header("authorization", "Bearer " + token)
        val payload = body?.toString()?.toRequestBody("application/json".toMediaType())
        builder.method(method, payload)
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val data = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }
            if (!response.isSuccessful) {
                val message = data.string("error") ?: ("HTTP " + response.code)
                throw AccountRequestException(response.code, if (response.code == 401) "账号登录已过期" else message)
            }
            return data
        }
    }

    private fun update(
        configured: Boolean = _state.value.configured,
        account: String = _state.value.account,
        revision: Long = _state.value.revision,
        accountId: String = _state.value.accountId,
        busy: Boolean = _state.value.busy,
        lastSyncedAt: Long? = _state.value.lastSyncedAt,
        error: String? = _state.value.error,
    ) {
        _state.value = AccountVaultState(configured, account, accountId, revision, providers.keys.size, busy, lastSyncedAt, error)
    }

    private fun Throwable.userMessage(): String = message
        ?.replace(Regex("(?i)bearer\\s+[a-z0-9._-]+"), "Bearer ***")
        ?.take(240)
        ?: this::class.simpleName
        ?: "同步失败"

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
    private fun validEmail(value: String): Boolean = value.length <= 254 && EMAIL.matches(value)
    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.long(key: String): Long = this[key]?.jsonPrimitive?.longOrNull ?: 0L
    private fun JsonObject.boolean(key: String): Boolean = this[key]?.jsonPrimitive?.contentOrNull == "true"

    private companion object {
        const val DEFAULT_SERVICE_URL = "https://8-134-204-147.sslip.io/mcp"
        const val LEGACY_SERVICE_URL = "https://device-sync.wj202239010118.workers.dev/mcp"
        val ACCOUNT_NAME = Regex("^[A-Za-z0-9._-]{3,40}$")
        val EMAIL = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
    }
}
