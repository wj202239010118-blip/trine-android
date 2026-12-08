package com.wangzan101.mika.about.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.about.GitHubActionsBuildState
import com.wangzan101.mika.about.GitHubActionsException
import com.wangzan101.mika.about.GitHubBuildPhase
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import java.util.Locale

@Composable
internal fun actionsPhaseLabel(phase: GitHubBuildPhase): String = stringResource(
    when (phase) {
        GitHubBuildPhase.Idle -> R.string.about_actions_phase_idle
        GitHubBuildPhase.Dispatching -> R.string.about_actions_phase_dispatching
        GitHubBuildPhase.Queued -> R.string.about_actions_phase_queued
        GitHubBuildPhase.Running -> R.string.about_actions_phase_running
        GitHubBuildPhase.Succeeded -> R.string.about_actions_phase_succeeded
        GitHubBuildPhase.Failed -> R.string.about_actions_phase_failed
        GitHubBuildPhase.Cancelled -> R.string.about_actions_phase_cancelled
        GitHubBuildPhase.Downloading -> R.string.about_actions_phase_downloading
        GitHubBuildPhase.Ready -> R.string.about_actions_phase_ready
    },
)

@Composable
internal fun ActionsBuildSheet(
    state: GitHubActionsBuildState,
    onSaveToken: (String) -> Unit,
    onClearToken: () -> Unit,
    onBuildType: (String) -> Unit,
    onRunTests: (Boolean) -> Unit,
    onStart: () -> Unit,
    onRefresh: () -> Unit,
    onDownload: () -> Unit,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MikaTheme.colors
    var token by rememberSaveable { mutableStateOf("") }
    AboutSheetFrame(
        stringResource(R.string.about_actions_title),
        stringResource(R.string.about_actions_sub),
        "actions-build-sheet",
        onDismiss,
    ) {
        if (state.tokenConfigured) {
            Column(
                Modifier.fillMaxWidth().padding(top = 16.dp)
                    .background(colors.okSoft, MikaShapes.Chip).padding(14.dp),
            ) {
                Text(
                    stringResource(R.string.about_actions_token_configured),
                    style = MikaType.Label,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.ok,
                )
                MikaButton(
                    stringResource(R.string.about_actions_token_clear),
                    onClearToken,
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    kind = ButtonKind.Tonal,
                    size = ButtonSize.Medium,
                    enabled = !state.busy,
                )
            }
        } else {
            MikaTextField(
                value = token,
                onValueChange = { token = it },
                modifier = Modifier.padding(top = 16.dp),
                label = { Text(stringResource(R.string.about_actions_token)) },
                placeholder = { Text(stringResource(R.string.about_actions_token_hint)) },
                supportingText = { Text(stringResource(R.string.about_actions_token_note)) },
                visualTransformation = PasswordVisualTransformation(),
                isError = state.problem == GitHubActionsException.Kind.Unauthorized,
                singleLine = true,
            )
            MikaButton(
                stringResource(R.string.about_actions_token_save),
                onClick = { onSaveToken(token) },
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                size = ButtonSize.Medium,
                enabled = token.isNotBlank(),
            )
        }

        Text(
            stringResource(R.string.about_actions_build_type),
            Modifier.padding(top = 20.dp, bottom = 8.dp),
            style = MikaType.Label,
            color = colors.ink2,
        )
        SegmentedControl(
            options = listOf(
                stringResource(R.string.about_actions_perf),
                stringResource(R.string.about_actions_debug),
            ),
            selected = if (state.buildType == "debug") 1 else 0,
            onSelect = { onBuildType(if (it == 1) "debug" else "perf") },
            tags = listOf("actions-build-perf", "actions-build-debug"),
        )

        Row(
            Modifier.fillMaxWidth().padding(top = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.about_actions_run_tests), style = MikaType.Label, color = colors.ink)
                Text(
                    stringResource(R.string.about_actions_run_tests_note),
                    Modifier.padding(top = 2.dp),
                    style = MikaType.Hint,
                    color = colors.ink3,
                )
            }
            MikaSwitch(state.runTests, onRunTests, enabled = !state.busy)
        }

        BuildStatus(state)

        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MikaButton(
                stringResource(R.string.about_actions_start),
                onStart,
                Modifier.weight(1f),
                size = ButtonSize.Medium,
                enabled = state.tokenConfigured && !state.busy,
            )
            MikaButton(
                stringResource(R.string.about_actions_refresh),
                onRefresh,
                Modifier.weight(1f),
                kind = ButtonKind.Tonal,
                size = ButtonSize.Medium,
                enabled = state.tokenConfigured && !state.busy,
            )
        }
        if (state.busy) {
            MikaButton(
                stringResource(R.string.about_actions_cancel),
                onCancel,
                Modifier.fillMaxWidth().padding(top = 8.dp),
                kind = ButtonKind.Tonal,
                size = ButtonSize.Medium,
            )
        }
        if (state.phase == GitHubBuildPhase.Succeeded && state.artifact != null && !state.installReady) {
            MikaButton(
                stringResource(R.string.about_actions_download),
                onDownload,
                Modifier.fillMaxWidth().padding(top = 8.dp),
                size = ButtonSize.Medium,
            )
        }
        if (state.installReady) {
            MikaButton(
                stringResource(R.string.about_actions_install),
                onInstall,
                Modifier.fillMaxWidth().padding(top = 8.dp),
                size = ButtonSize.Medium,
            )
        }
    }
}

@Composable
private fun BuildStatus(state: GitHubActionsBuildState) {
    val colors = MikaTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(top = 18.dp)
            .background(colors.fill, MikaShapes.Chip).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        StatusLine(stringResource(R.string.about_actions_status), actionsPhaseLabel(state.phase))
        state.run?.number?.let { StatusLine("Run", "#$it") }
        state.artifact?.let { artifact ->
            StatusLine(
                stringResource(R.string.about_actions_artifact),
                stringResource(
                    R.string.about_actions_artifact_size,
                    artifact.name,
                    formatBytes(artifact.sizeInBytes),
                ),
            )
        }
        state.problem?.let { problem ->
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.greySoft))
            Text(actionsProblemLabel(problem), style = MikaType.Hint, color = colors.bad)
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    val colors = MikaTheme.colors
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(1f), style = MikaType.Hint, color = colors.ink3)
        Text(value, style = MikaType.Hint.copy(fontWeight = FontWeight.Medium), color = colors.ink2)
    }
}

@Composable
private fun actionsProblemLabel(kind: GitHubActionsException.Kind): String = stringResource(
    when (kind) {
        GitHubActionsException.Kind.Http -> R.string.about_actions_problem_http
        GitHubActionsException.Kind.Unauthorized -> R.string.about_actions_problem_unauthorized
        GitHubActionsException.Kind.RunNotFound -> R.string.about_actions_problem_run_not_found
        GitHubActionsException.Kind.RunFailed -> R.string.about_actions_problem_run_failed
        GitHubActionsException.Kind.ArtifactMissing -> R.string.about_actions_problem_artifact_missing
        GitHubActionsException.Kind.ArtifactExpired -> R.string.about_actions_problem_artifact_expired
        GitHubActionsException.Kind.ArtifactInvalid -> R.string.about_actions_problem_artifact_invalid
        GitHubActionsException.Kind.ArtifactTooLarge -> R.string.about_actions_problem_artifact_too_large
        GitHubActionsException.Kind.ApkMissing -> R.string.about_actions_problem_apk_missing
        GitHubActionsException.Kind.ManifestInvalid -> R.string.about_actions_problem_manifest_invalid
        GitHubActionsException.Kind.DigestMismatch -> R.string.about_actions_problem_digest_mismatch
        GitHubActionsException.Kind.Storage -> R.string.about_actions_problem_storage
    },
)

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
