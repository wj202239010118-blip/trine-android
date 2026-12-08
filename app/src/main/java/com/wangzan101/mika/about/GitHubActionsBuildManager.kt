package com.wangzan101.mika.about

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Environment
import androidx.core.content.FileProvider
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.UUID

/** GitHub token 只以 Keystore AES-GCM 密文落盘；设置页只读取“是否已配置”。 */
class GitHubActionsCredentialStore(private val file: File, private val cipher: KeyCipher) {
    @Synchronized
    fun save(token: String) {
        val clean = token.trim()
        if (clean.length !in 20..512 || clean.any(Char::isWhitespace)) {
            throw GitHubActionsException(GitHubActionsException.Kind.Unauthorized)
        }
        file.parentFile?.let {
            if (!it.exists() && !it.mkdirs()) throw GitHubActionsException(GitHubActionsException.Kind.Storage)
        }
        val part = File(file.path + ".part")
        try {
            FileOutputStream(part).use { output ->
                output.write(cipher.encrypt(clean.toByteArray(Charsets.UTF_8)))
                output.fd.sync()
            }
            if (!part.renameTo(file)) {
                if (file.exists() && !file.delete()) throw GitHubActionsException(GitHubActionsException.Kind.Storage)
                if (!part.renameTo(file)) throw GitHubActionsException(GitHubActionsException.Kind.Storage)
            }
        } catch (e: GitHubActionsException) {
            throw e
        } catch (e: Exception) {
            throw GitHubActionsException(GitHubActionsException.Kind.Storage, e)
        } finally {
            part.delete()
        }
    }

    @Synchronized
    fun read(): String? {
        if (!file.isFile) return null
        return try {
            cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun configured(): Boolean = read() != null

    @Synchronized
    fun clear() {
        if (file.exists() && !file.delete()) throw GitHubActionsException(GitHubActionsException.Kind.Storage)
    }
}

data class GitHubActionsBuildState(
    val phase: GitHubBuildPhase = GitHubBuildPhase.Idle,
    val run: GitHubBuildRun? = null,
    val artifact: GitHubBuildArtifact? = null,
    val problem: GitHubActionsException.Kind? = null,
    val tokenConfigured: Boolean = false,
    val buildType: String = "perf",
    val runTests: Boolean = false,
    val installReady: Boolean = false,
) {
    val busy: Boolean get() = phase in setOf(
        GitHubBuildPhase.Dispatching, GitHubBuildPhase.Queued, GitHubBuildPhase.Running,
        GitHubBuildPhase.Downloading,
    )
}

/**
 * 手机端 Actions 构建门面。网络请求只在用户点“开始构建/刷新/下载”时发生，不设后台 watchdog。
 * 运行查询有总超时，下载后只把摘要、包名、版本和签名都通过的 APK 交给系统安装器。
 */
class GitHubActionsBuildManager(
    private val context: Context,
    private val scope: CoroutineScope,
    cipher: KeyCipher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val credentials = GitHubActionsCredentialStore(File(context.filesDir, "settings/github-actions-token.enc"), cipher)
    private val client = GitHubActionsClient(
        NetProxy.shared.client(OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)),
        userAgent = "Trine/${BuildConfig.VERSION_NAME}",
    )
    private val directory: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw GitHubActionsException(GitHubActionsException.Kind.Storage), "updates/actions")
    private val _state = MutableStateFlow(initialState())
    val state = _state.asStateFlow()
    private var job: Job? = null

    private fun initialState() = GitHubActionsBuildState(
        tokenConfigured = credentials.configured(),
        buildType = prefs.getString(KEY_BUILD_TYPE, "perf").takeIf { it == "debug" } ?: "perf",
        runTests = prefs.getBoolean(KEY_RUN_TESTS, false),
    )

    fun setBuildType(value: String) {
        if (value != "perf" && value != "debug") return
        prefs.edit().putString(KEY_BUILD_TYPE, value).apply()
        _state.value = _state.value.copy(buildType = value)
    }

    fun setRunTests(value: Boolean) {
        prefs.edit().putBoolean(KEY_RUN_TESTS, value).apply()
        _state.value = _state.value.copy(runTests = value)
    }

    fun saveToken(token: String) {
        try {
            credentials.save(token)
            _state.value = _state.value.copy(tokenConfigured = true, problem = null)
        } catch (e: Exception) {
            val kind = (e as? GitHubActionsException)?.kind ?: GitHubActionsException.Kind.Storage
            _state.value = _state.value.copy(problem = kind)
        }
    }

    fun clearToken() {
        try {
            credentials.clear()
            _state.value = _state.value.copy(tokenConfigured = false, problem = null)
        } catch (e: Exception) {
            val kind = (e as? GitHubActionsException)?.kind ?: GitHubActionsException.Kind.Storage
            _state.value = _state.value.copy(problem = kind)
        }
    }

    fun startBuild() {
        if (job?.isActive == true) return
        val token = credentials.read()
        if (token == null) {
            _state.value = _state.value.copy(tokenConfigured = false, problem = GitHubActionsException.Kind.Unauthorized)
            return
        }
        val request = GitHubBuildRequest(
            _state.value.buildType,
            _state.value.runTests,
            UUID.randomUUID().toString(),
        )
        _state.value = _state.value.copy(
            phase = GitHubBuildPhase.Dispatching, problem = null, run = null, artifact = null, installReady = false,
        )
        clearArtifact()
        job = scope.launch {
            try {
                val dispatchedAt = clock()
                val ref = GitHubActionsProtocol.DEFAULT_REF
                val expectedHeadSha = client.branchHead(token, ref)
                client.dispatch(token, request, ref)
                val run = awaitDispatchedRun(token, dispatchedAt, expectedHeadSha, request.requestId)
                remember(run)
                follow(token, run)
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(phase = GitHubBuildPhase.Idle)
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** 进程重启或用户回页时只查一次；仍在跑的运行会继续有界轮询。 */
    fun refresh() {
        if (job?.isActive == true) return
        val token = credentials.read() ?: run {
            _state.value = _state.value.copy(tokenConfigured = false, problem = GitHubActionsException.Kind.Unauthorized)
            return
        }
        val savedId = prefs.getLong(KEY_RUN_ID, -1L).takeIf { it > 0 } ?: return
        job = scope.launch {
            try {
                val run = GitHubActionsProtocol.parseRun(client.run(token, savedId))
                remember(run)
                if (run.phase in setOf(GitHubBuildPhase.Queued, GitHubBuildPhase.Running)) follow(token, run)
                else if (run.phase == GitHubBuildPhase.Succeeded) loadArtifact(token, run.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    fun download() {
        if (job?.isActive == true) return
        val token = credentials.read() ?: run {
            _state.value = _state.value.copy(tokenConfigured = false, problem = GitHubActionsException.Kind.Unauthorized)
            return
        }
        val artifact = _state.value.artifact ?: run {
            _state.value = _state.value.copy(problem = GitHubActionsException.Kind.ArtifactMissing)
            return
        }
        _state.value = _state.value.copy(phase = GitHubBuildPhase.Downloading, problem = null, installReady = false)
        job = scope.launch {
            val zip = File(directory, "actions-${artifact.id}.zip")
            val apk = File(directory, "trine-actions-${artifact.id}.apk")
            try {
                directory.mkdirs()
                client.downloadArtifact(token, artifact.id, zip)
                val extracted = SafeActionsArtifact.extract(zip, apk, android.os.Build.SUPPORTED_ABIS.toList())
                verifyApk(extracted)
                _state.value = _state.value.copy(phase = GitHubBuildPhase.Ready, installReady = true, problem = null)
            } catch (e: CancellationException) {
                apk.delete()
                _state.value = _state.value.copy(phase = GitHubBuildPhase.Failed)
                throw e
            } catch (e: Exception) {
                apk.delete()
                fail(e)
            } finally {
                zip.delete()
            }
        }
    }

    fun installIntent(): Intent {
        try {
            val apk = currentApk() ?: throw GitHubActionsException(GitHubActionsException.Kind.ApkMissing)
            verifyApk(ExtractedActionsApk(apk, ApkIntegrity.sha256(apk), apk.length(), apk.name))
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updatefiles", apk)
            return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } catch (e: Exception) {
            val kind = (e as? GitHubActionsException)?.kind ?: GitHubActionsException.Kind.ApkMissing
            _state.value = _state.value.copy(phase = GitHubBuildPhase.Failed, installReady = false, problem = kind)
            throw GitHubActionsException(kind, e)
        }
    }

    fun cancel() {
        val token = credentials.read()
        val remoteRun = _state.value.run?.takeIf {
            it.phase in setOf(GitHubBuildPhase.Queued, GitHubBuildPhase.Running)
        }
        job?.cancel()
        job = null
        _state.value = _state.value.copy(phase = GitHubBuildPhase.Idle, problem = null)
        if (token != null && remoteRun != null) {
            scope.launch {
                runCatching { client.cancel(token, remoteRun.id) }
            }
        }
    }

    private suspend fun awaitDispatchedRun(
        token: String,
        dispatchedAt: Long,
        expectedHeadSha: String,
        requestId: String,
    ): GitHubBuildRun {
        repeat(DISCOVERY_ATTEMPTS) {
            delay(DISCOVERY_DELAY_MILLIS)
            GitHubActionsProtocol.findDispatchedRun(
                client.runs(token), dispatchedAt, expectedHeadSha, requestId,
            )?.let { return it }
        }
        throw GitHubActionsException(GitHubActionsException.Kind.RunNotFound)
    }

    private suspend fun follow(token: String, first: GitHubBuildRun) {
        var run = first
        val deadline = clock() + BUILD_TIMEOUT_MILLIS
        while (run.phase in setOf(GitHubBuildPhase.Queued, GitHubBuildPhase.Running)) {
            if (clock() >= deadline) throw GitHubActionsException(GitHubActionsException.Kind.RunFailed)
            _state.value = _state.value.copy(phase = run.phase, run = run, problem = null)
            delay(POLL_DELAY_MILLIS)
            run = GitHubActionsProtocol.parseRun(client.run(token, run.id))
            remember(run)
        }
        when (run.phase) {
            GitHubBuildPhase.Succeeded -> loadArtifact(token, run.id)
            GitHubBuildPhase.Failed -> throw GitHubActionsException(GitHubActionsException.Kind.RunFailed)
            GitHubBuildPhase.Cancelled -> _state.value = _state.value.copy(phase = GitHubBuildPhase.Cancelled)
            else -> Unit
        }
    }

    private suspend fun loadArtifact(token: String, runId: Long) {
        val artifact = GitHubActionsProtocol.parseArtifact(client.artifacts(token, runId))
            ?: throw GitHubActionsException(GitHubActionsException.Kind.ArtifactMissing)
        _state.value = _state.value.copy(
            phase = GitHubBuildPhase.Succeeded, artifact = artifact, installReady = currentApk()?.isFile == true,
            problem = null,
        )
    }

    private fun remember(run: GitHubBuildRun) {
        prefs.edit().putLong(KEY_RUN_ID, run.id).putString(KEY_RUN_URL, run.htmlUrl).apply()
        _state.value = _state.value.copy(phase = run.phase, run = run, problem = null)
    }

    private fun fail(error: Exception) {
        val kind = (error as? GitHubActionsException)?.kind ?: GitHubActionsException.Kind.Http
        _state.value = _state.value.copy(phase = GitHubBuildPhase.Failed, problem = kind)
    }

    private fun clearArtifact() {
        directory.listFiles()?.forEach { if (it.isFile && it.name.startsWith("trine-actions-")) it.delete() }
    }

    private fun currentApk(): File? {
        val id = _state.value.artifact?.id ?: return null
        return File(directory, "trine-actions-$id.apk").takeIf { it.isFile }
    }

    private fun verifyApk(extracted: ExtractedActionsApk) {
        if (extracted.bytes <= 0 || extracted.file.length() != extracted.bytes) {
            throw GitHubActionsException(GitHubActionsException.Kind.ArtifactInvalid)
        }
        ApkIntegrity.verify(extracted.file, extracted.bytes, "sha256:${extracted.sha256}")
        val archive = context.packageManager.getPackageArchiveInfo(extracted.file.path, SIGNING_FLAGS)
            ?: throw GitHubActionsException(GitHubActionsException.Kind.ApkMissing)
        val installed = context.packageManager.getPackageInfo(context.packageName, SIGNING_FLAGS)
        if (archive.packageName != context.packageName || archive.longVersionCode <= installed.longVersionCode) {
            throw GitHubActionsException(GitHubActionsException.Kind.ArtifactInvalid)
        }
        try {
            ApkIntegrity.requireSameSigner(installed.signers(), archive.signers(), archive.signerHistory())
        } catch (_: ApkRejected) {
            throw GitHubActionsException(GitHubActionsException.Kind.ArtifactInvalid)
        }
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.signers(): Set<String> =
        (signingInfo?.apkContentsSigners ?: signatures).orEmpty().map { ApkIntegrity.sha256(it.toByteArray()) }.toSet()

    @Suppress("DEPRECATION")
    private fun PackageInfo.signerHistory(): Set<String> {
        val info = signingInfo ?: return emptySet()
        if (info.hasMultipleSigners()) return emptySet()
        return info.signingCertificateHistory.orEmpty().map { ApkIntegrity.sha256(it.toByteArray()) }.toSet()
    }

    private companion object {
        const val PREFS = "github-actions-build"
        const val KEY_RUN_ID = "run_id"
        const val KEY_RUN_URL = "run_url"
        const val KEY_BUILD_TYPE = "build_type"
        const val KEY_RUN_TESTS = "run_tests"
        const val DISCOVERY_ATTEMPTS = 10
        const val DISCOVERY_DELAY_MILLIS = 3_000L
        const val POLL_DELAY_MILLIS = 8_000L
        const val BUILD_TIMEOUT_MILLIS = 35L * 60 * 1_000
        @Suppress("DEPRECATION")
        const val SIGNING_FLAGS = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
    }
}
