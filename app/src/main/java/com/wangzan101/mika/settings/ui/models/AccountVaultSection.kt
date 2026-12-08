package com.wangzan101.mika.settings.ui.models

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.settings.AccountVaultState
import com.wangzan101.mika.settings.AccountVaultSync
import com.wangzan101.mika.sync.CloudDeviceBridge
import com.wangzan101.mika.sync.CloudDeviceState
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.InputRow
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
internal fun AccountVaultSection(vault: AccountVaultSync, cloudDevice: CloudDeviceBridge? = null) {
    val state by vault.state.collectAsState()
    val cloud by if (cloudDevice == null) remember { mutableStateOf<CloudDeviceState?>(null) } else cloudDevice.state.collectAsState()
    val connected = state.configured || cloud?.configured == true
    val accountLabel = state.account.ifBlank { cloud?.accountName.orEmpty() }.ifBlank { cloud?.accountId.orEmpty() }
    var open by remember { mutableStateOf(false) }
    GroupCard(Modifier.padding(bottom = 8.dp)) {
        ListRow(
            MikaIcons.Shield,
            "Trine 设备库",
            accountVaultSubtitle(state, cloud, connected, accountLabel),
            first = true,
            onClick = { open = true },
            modifier = Modifier.testTag("account-vault"),
        ) { Text(if (connected) "已连接" else "未连接", style = MikaType.Caption, color = MikaTheme.colors.ink3) }
    }
    if (open) AccountVaultDialog(vault, state, cloudDevice, cloud, connected, accountLabel) { open = false }
}

private fun accountVaultSubtitle(state: AccountVaultState, cloud: CloudDeviceState?, connected: Boolean, accountLabel: String): String = when {
    state.busy -> "正在与云端核对…"
    state.error != null -> state.error
    connected && !cloud?.devices.isNullOrEmpty() ->
        accountLabel + " · " + cloud!!.devices.count { it.online } + "/" + cloud.devices.size + " 台设备在线"
    connected -> accountLabel + " · 设备库正在同步"
    else -> "登录同一账号，手机和电脑自动进入同一设备库"
}

@Composable
private fun AccountVaultDialog(
    vault: AccountVaultSync,
    state: AccountVaultState,
    cloudDevice: CloudDeviceBridge?,
    cloud: CloudDeviceState?,
    connected: Boolean,
    accountLabel: String,
    onDismiss: () -> Unit,
) {
    val colors = MikaTheme.colors
    val scope = rememberCoroutineScope()
    var email by remember(connected) { mutableStateOf(if (connected) accountLabel else "") }
    var verificationCode by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }
    val lastSync = state.lastSyncedAt?.let {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it))
    }
    LaunchedEffect(connected) {
        if (connected) cloudDevice?.refreshDevicesNow()
    }

    MikaDialog(
        onDismissRequest = { if (!state.busy) onDismiss() },
        title = { Text("Trine 设备库") },
        text = {
            Column {
                Text(
                    "手机和电脑登录同一账号后会自动出现在这里。打开授权的在线设备可以直接被调用；关闭授权后只保留身份，不接收任务。",
                    style = MikaType.Body,
                    color = colors.ink2,
                )
                if (connected) {
                    Text(
                        "账号：" + accountLabel + "\n账号 ID：" + state.accountId.ifBlank { cloud?.accountId.orEmpty() } + "\n" +
                            (if (state.configured) {
                                state.keyCount.toString() + " 个 API Key 已端到端加密 · 版本 " + state.revision +
                                    (lastSync?.let { " · 最近同步 " + it }.orEmpty())
                            } else {
                                "API Key 尚未绑定到这个账号"
                            }),
                        Modifier.padding(top = 12.dp, bottom = 6.dp),
                        style = MikaType.Hint,
                        color = colors.ink3,
                    )
                    val devices = cloud?.devices.orEmpty()
                    Text("已授权设备", Modifier.padding(top = 8.dp, bottom = 4.dp), style = MikaType.Hint, color = colors.ink3)
                    if (devices.isEmpty()) {
                        Text("设备库正在同步…", style = MikaType.Hint, color = colors.ink3)
                    } else {
                        Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                            devices.forEach { device ->
                                val local = device.id == cloud?.deviceId
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(device.name + if (local) " · 本机" else "", style = MikaType.Body, color = colors.ink)
                                        Text(
                                            (if (device.online) "在线" else "离线") + " · " +
                                                if (device.allowControl) "允许被调用" else "不接收任务",
                                            style = MikaType.Hint,
                                            color = if (device.allowControl) colors.ok else colors.ink3,
                                        )
                                    }
                                    MikaSwitch(
                                        checked = device.allowControl,
                                        onCheckedChange = { allowed ->
                                            scope.launch { cloudDevice?.setControlAllowed(device.id, allowed) }
                                        },
                                        enabled = cloudDevice != null,
                                        modifier = Modifier.testTag("device-library-control-${device.id}"),
                                    )
                                }
                            }
                        }
                    }
                }
                if (!connected) {
                    InputRow(
                        label = "邮箱",
                        value = email,
                        onChange = { email = it },
                        placeholder = "name@example.com",
                        keyboard = KeyboardType.Email,
                        first = true,
                        modifier = Modifier.testTag("account-vault-username"),
                    )
                    InputRow(
                        label = "邮箱验证码",
                        value = verificationCode,
                        onChange = { verificationCode = it.filter(Char::isDigit).take(6) },
                        placeholder = "先发送邮箱验证码",
                        keyboard = KeyboardType.Number,
                        modifier = Modifier.testTag("account-vault-password"),
                    )
                }
                state.error?.let {
                    Text(it, Modifier.padding(top = 8.dp), style = MikaType.Hint, color = colors.bad)
                }
                if (connected) {
                    TextButton(
                        enabled = !state.busy,
                        onClick = {
                            scope.launch {
                                vault.signOut()
                                onDismiss()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("account-vault-forget"),
                    ) {
                        Text("退出账号并断开本机设备", color = colors.bad)
                    }
                }
            }
        },
        confirmButton = {
            if (!connected || state.configured) {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        scope.launch {
                            if (connected) {
                                vault.syncNow()
                                if (vault.state.value.error == null) onDismiss()
                            } else if (!codeSent || verificationCode.isBlank()) {
                                vault.requestEmailCode(email)
                                if (vault.state.value.error == null) codeSent = true
                            } else {
                                vault.verifyEmailCode(email, verificationCode)
                                if (vault.state.value.error == null) onDismiss()
                            }
                        }
                    },
                    modifier = Modifier.testTag("account-vault-submit"),
                ) {
                    Text(
                        when {
                            state.busy -> "处理中…"
                            connected -> "立即同步密钥库"
                            !codeSent || verificationCode.isBlank() -> "发送邮箱验证码"
                            else -> "验证并登录"
                        },
                    )
                }
            }
        },
        dismissButton = { TextButton(enabled = !state.busy, onClick = onDismiss) { Text("关闭") } },
    )
}
