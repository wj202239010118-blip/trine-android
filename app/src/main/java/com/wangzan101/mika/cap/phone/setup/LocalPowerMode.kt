package com.wangzan101.mika.cap.phone.setup

import android.content.Context
import android.provider.Settings
import com.wangzan101.mika.core.device.adb.AdbConnection
import com.wangzan101.mika.core.device.adb.AdbConnectionException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom

/** 本机回环端口的现状。[activePort] 只在当前开机轮次有效。 */
data class LocalPowerState(
    val enabled: Boolean = false,
    val activePort: Int? = null,
    val busy: Boolean = false,
    /** 用户开启了，但这一轮还没找到可切换的无线调试连接。 */
    val needsBootstrap: Boolean = false,
    /** 最近一次切换或重连失败。端口仍可能保留，下一次连接会再试。 */
    val failed: Boolean = false,
    /** 最近一次失败的可读原因，供设置页排查；不含密钥。 */
    val lastError: String? = null,
    /** 经典 TCP 端口首次使用时，系统可能要求确认一次 USB 调试授权。 */
    val needsAuthorization: Boolean = false,
)

internal object LocalPowerPorts {
    const val FIRST = 49152
    const val LAST = 65535

    fun usable(port: Int, savedBoot: Int, currentBoot: Int): Boolean =
        port in FIRST..LAST && savedBoot >= 0 && savedBoot == currentBoot

    fun choose(random: SecureRandom, isFree: (Int) -> Boolean): Int? {
        repeat(32) {
            val port = FIRST + random.nextInt(LAST - FIRST + 1)
            if (isFree(port)) return port
        }
        return null
    }
}

/** 本地 ADB 建连只允许第一次尝试拉起系统授权页，后续重试必须静默。 */
internal fun localPowerAllowsAuthorization(attempt: Int): Boolean = attempt == 0

/** 同一次开机、同一个回环端口最多自动拉起一次系统授权页；进程重启后仍按落盘记录抑制。 */
internal fun localPowerNeedsAuthorizationPrompt(
    port: Int,
    boot: Int,
    promptedThisProcess: Int?,
    promptedPort: Int,
    promptedBoot: Int,
): Boolean = promptedThisProcess != port && !(promptedPort == port && promptedBoot == boot)

/**
 * 把已连通的无线调试 adbd 切成经典 TCP 端口，并只从 127.0.0.1 续连。
 *
 * 这是当前开机轮次的增强，不是持久权限：重启后 Android 会清掉 `service.adb.tcp.port`，
 * 此时 [LocalPowerPorts.usable] 会拒绝旧端口，调用方自然退回无线调试。
 */
class LocalPowerMode(
    context: Context,
    private val openBootstrap: suspend () -> AdbConnection,
    private val openLocal: (port: Int, allowAuthorization: Boolean) -> AdbConnection,
    private val prepareClassicAccess: suspend () -> Unit = {},
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val operation = Mutex()
    private val _state = MutableStateFlow(readState())
    val state: StateFlow<LocalPowerState> = _state.asStateFlow()
    private var authorizationPromptPort: Int? = null

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) allowNextAuthorizationPrompt()
        _state.value = readState().copy(enabled = enabled, busy = !enabled, needsBootstrap = false, failed = false)
    }

    /** 用户明确点“启用/重试”后，允许再拉起一次系统授权页。 */
    @Synchronized fun allowNextAuthorizationPrompt() {
        authorizationPromptPort = null
        prefs.edit().remove(KEY_PROMPT_PORT).remove(KEY_PROMPT_BOOT).apply()
    }

    /** 引擎已经有无线连接时先试它，免得再扫一次端口。 */
    suspend fun arm(preferredBootstrap: AdbConnection? = null, allowAuthorization: Boolean = false): Boolean =
        operation.withLock { armLocked(preferredBootstrap, allowAuthorization) }

    private suspend fun armLocked(preferredBootstrap: AdbConnection?, allowAuthorization: Boolean): Boolean {
        if (!_state.value.enabled) return false
        runCatching { prepareClassicAccess() }
        savedPort()?.let { existing ->
            try {
                openLocal(existing, allowAuthorization && claimAuthorizationPrompt(existing)).use {
                    _state.value = readState().copy(busy = false, activePort = existing, failed = false)
                    return true
                }
            } catch (e: AdbConnectionException) {
                if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
                    // 公钥已写进系统授权表，但当前 adbd 仍缓存着旧的钥匙列表。
                    // 通过 TLS bootstrap 再下同一次 tcpip，让 adbd 重启时重新读取授权表。
                    val reloaded = runCatching {
                        openBootstrap().use { requestTcpip(it, existing) }
                    }.getOrDefault(false)
                    if (reloaded) {
                        repeat(5) {
                            try {
                                openLocal(existing, false).use {
                                    _state.value = readState().copy(
                                        busy = false, activePort = existing, failed = false,
                                        needsAuthorization = false, lastError = null,
                                    )
                                    return true
                                }
                            } catch (_: Exception) {
                                if (it < 4) delay(500L + it * 350L)
                            }
                        }
                    }
                    _state.value = readState().copy(
                        busy = false, activePort = existing, failed = true,
                        lastError = e.diagnostic(), needsAuthorization = true,
                    )
                    return false
                }
                clearSavedPort()
            } catch (e: Exception) {
                _state.value = _state.value.copy(lastError = e.diagnostic())
                clearSavedPort()
            }
        }
        _state.value = _state.value.copy(busy = true, needsBootstrap = false, failed = false)
        val port = LocalPowerPorts.choose(random, ::canBind) ?: run {
            _state.value = readState().copy(busy = false, failed = true)
            return false
        }
        // adbd 重启时连接会先断，所以先把端口和这次开机轮次记下来。
        prefs.edit().putInt(KEY_PORT, port).putInt(KEY_BOOT, bootCount()).commit()
        var opened = false
        try {
            preferredBootstrap?.let { opened = requestTcpip(it, port) }
            if (!opened) {
                openBootstrap().use { opened = requestTcpip(it, port) }
            }
        } catch (_: Exception) {
            // 已连通的无线端口可能在命令返回前就随 adbd 一起断开；端口是否起来由下面的重连决定。
            opened = true
        }
        if (!opened) {
            clearSavedPort()
            _state.value = readState().copy(busy = false, failed = true)
            return false
        }
        var awaitingAuthorization = false
        repeat(8) { attempt ->
            try {
                // 只让第一次尝试拉起系统授权页。后续重试必须静默，否则用户还没点完当前弹窗时，
                // 连续连接会把多个 UsbDebuggingActivity 叠起来。
                openLocal(port, allowAuthorization && localPowerAllowsAuthorization(attempt) && claimAuthorizationPrompt(port)).use {
                    _state.value = readState().copy(busy = false, activePort = port, failed = false, needsAuthorization = false)
                    return true
                }
            } catch (e: AdbConnectionException) {
                if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
                    awaitingAuthorization = true
                    _state.value = _state.value.copy(needsAuthorization = true)
                }
                _state.value = _state.value.copy(lastError = e.diagnostic())
                if (attempt < 7) delay(400L + attempt * 250L)
            } catch (e: Exception) {
                _state.value = _state.value.copy(lastError = e.diagnostic())
                if (attempt < 7) delay(400L + attempt * 250L)
            }
        }
        if (!awaitingAuthorization) clearSavedPort()
        _state.value = readState().copy(
            busy = false, activePort = if (awaitingAuthorization) port else null, failed = true,
            lastError = _state.value.lastError, needsAuthorization = awaitingAuthorization,
        )
        return false
    }

    /** 引擎每次重连时先走这里；端口已因重启失效时返回 null，让原无线调试链路继续。 */
    fun connectActive(): AdbConnection? {
        if (!_state.value.enabled) return null
        val port = savedPort() ?: run {
            _state.value = readState().copy(enabled = true, needsBootstrap = true)
            return null
        }
        return try {
            // 后台重连只复用已存在的授权；只有用户明确点“启用/重试”才允许拉起系统弹窗。
            openLocal(port, false).also {
                _state.value = readState().copy(enabled = true, activePort = port, busy = false, failed = false, needsAuthorization = false)
            }
        } catch (e: Exception) {
            _state.value = readState().copy(
                enabled = true, activePort = port, failed = true, lastError = e.diagnostic(),
                needsAuthorization = (e as? AdbConnectionException)?.reason == AdbConnectionException.Reason.UNAUTHORIZED,
            )
            null
        }
    }

    /** App 进程刚起来时静默核对保存的端口；需要授权时留给用户明确点“重试”。 */
    suspend fun verify(): Boolean {
        if (!_state.value.enabled) return false
        val port = savedPort() ?: return false
        runCatching { prepareClassicAccess() }
        return try {
            openLocal(port, false).use {
                _state.value = readState().copy(enabled = true, activePort = port, busy = false, failed = false, needsAuthorization = false)
                true
            }
        } catch (e: Exception) {
            _state.value = readState().copy(
                enabled = true, activePort = port, failed = true, lastError = e.diagnostic(),
                needsAuthorization = (e as? AdbConnectionException)?.reason == AdbConnectionException.Reason.UNAUTHORIZED,
            )
            false
        }
    }

    /** 关闭时尽量让 adbd 回到 USB 模式；做不到也会忘掉端口，并如实标成失败。 */
    suspend fun disarm() = operation.withLock { disarmLocked() }

    private suspend fun disarmLocked() {
        val port = savedPort()
        if (port == null) {
            _state.value = LocalPowerState(enabled = false)
            return
        }
        var restored = false
        restored = runCatching {
            openLocal(port, false).use { it.open("usb:").close() }
            true
        }.getOrDefault(false)
        if (!restored) {
            restored = runCatching {
                openBootstrap().use { it.open("usb:").close() }
                true
            }.getOrDefault(false)
        }
        forgetPort()
        _state.value = LocalPowerState(enabled = false, failed = !restored)
    }

    private suspend fun requestTcpip(connection: AdbConnection, port: Int): Boolean = try {
        val stream = connection.open("tcpip:$port")
        delay(250L)
        stream.close()
        true
    } catch (_: Exception) {
        // tcpip 会主动重启 adbd，因此请求已被接受后连接消失是正常结果。
        true
    }

    @Synchronized private fun claimAuthorizationPrompt(port: Int): Boolean {
        val boot = bootCount()
        val promptedPort = prefs.getInt(KEY_PROMPT_PORT, -1)
        val promptedBoot = prefs.getInt(KEY_PROMPT_BOOT, -1)
        if (!localPowerNeedsAuthorizationPrompt(port, boot, authorizationPromptPort, promptedPort, promptedBoot)) {
            authorizationPromptPort = port
            return false
        }
        authorizationPromptPort = port
        // 进程可能在用户点完弹窗后马上被重建；授权抑制必须跨进程保存，否则同一端口会再次弹窗。
        prefs.edit().putInt(KEY_PROMPT_PORT, port).putInt(KEY_PROMPT_BOOT, boot).commit()
        return true
    }

    private fun savedPort(): Int? {
        val port = prefs.getInt(KEY_PORT, -1)
        val boot = prefs.getInt(KEY_BOOT, -1)
        val current = bootCount()
        if (!LocalPowerPorts.usable(port, boot, current)) {
            if (port > 0) clearSavedPort()
            return null
        }
        return port
    }

    private fun clearSavedPort() {
        prefs.edit().remove(KEY_PORT).remove(KEY_BOOT).apply()
    }

    private fun forgetPort() = clearSavedPort()

    private fun bootCount(): Int = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun canBind(port: Int): Boolean = runCatching {
        ServerSocket().use { it.bind(InetSocketAddress(InetAddress.getByName(LOCALHOST), port)) }
        true
    }.getOrDefault(false)

    private fun readState(): LocalPowerState {
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        return LocalPowerState(enabled = enabled, activePort = if (enabled) savedPort() else null)
    }

    private fun Exception.diagnostic(): String =
        (message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName)
            .replace('\n', ' ').replace('\r', ' ').take(180)

    private companion object {
        const val PREFS = "builtin_shell"
        const val KEY_ENABLED = "local_power_enabled"
        const val KEY_PORT = "local_power_port"
        const val KEY_BOOT = "local_power_boot"
        const val KEY_PROMPT_PORT = "local_power_prompt_port"
        const val KEY_PROMPT_BOOT = "local_power_prompt_boot"
        const val LOCALHOST = "127.0.0.1"
    }
}
