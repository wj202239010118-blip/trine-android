package com.wangzan101.mika.about

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** GitHub Actions 构建结果的状态;界面只认识这些有限状态。 */
enum class GitHubBuildPhase {
    Idle,
    Dispatching,
    Queued,
    Running,
    Succeeded,
    Failed,
    Cancelled,
    Downloading,
    Ready,
}

/** 一次 GitHub Actions 构建的可持久化摘要,不包含 token。 */
data class GitHubBuildRun(
    val id: Long,
    val number: Long?,
    val status: String,
    val conclusion: String?,
    val htmlUrl: String,
    val headSha: String?,
    val createdAtMillis: Long?,
    val displayTitle: String?,
) {
    val phase: GitHubBuildPhase
        get() = when {
            status.equals("queued", ignoreCase = true) || status.equals("requested", ignoreCase = true) ||
                status.equals("waiting", ignoreCase = true) -> GitHubBuildPhase.Queued
            status.equals("in_progress", ignoreCase = true) -> GitHubBuildPhase.Running
            !status.equals("completed", ignoreCase = true) -> GitHubBuildPhase.Running
            conclusion.equals("success", ignoreCase = true) -> GitHubBuildPhase.Succeeded
            conclusion.equals("cancelled", ignoreCase = true) || conclusion.equals("timed_out", ignoreCase = true) ||
                conclusion.equals("skipped", ignoreCase = true) -> GitHubBuildPhase.Cancelled
            else -> GitHubBuildPhase.Failed
        }
}

data class GitHubBuildArtifact(
    val id: Long,
    val name: String,
    val sizeInBytes: Long,
    val expired: Boolean,
)

data class GitHubBuildRequest(val buildType: String, val runTests: Boolean, val requestId: String) {
    init {
        require(buildType == "perf" || buildType == "debug")
        require(requestId.matches(Regex("[A-Za-z0-9_-]{8,64}")))
    }
}

data class ExtractedActionsApk(
    val file: File,
    val sha256: String,
    val bytes: Long,
    val artifactName: String,
)

class GitHubActionsException(val kind: Kind, cause: Throwable? = null) : Exception(kind.name, cause) {
    enum class Kind {
        Http,
        Unauthorized,
        RunNotFound,
        RunFailed,
        ArtifactMissing,
        ArtifactExpired,
        ArtifactInvalid,
        ArtifactTooLarge,
        ApkMissing,
        ManifestInvalid,
        DigestMismatch,
        Storage,
    }
}

/** GitHub API 的固定路径与 JSON 解析。这里不保存 token,方便单元测试覆盖协议。 */
internal object GitHubActionsProtocol {
    const val OWNER = "wj202239010118-blip"
    const val REPOSITORY = "trine-peer-build-20261204155538"
    const val WORKFLOW_FILE = "trine-peer-build.yml"
    const val DEFAULT_REF = "main"
    const val WORKFLOW_PATH = ".github/workflows/$WORKFLOW_FILE"
    const val WEB_URL = "https://github.com/$OWNER/$REPOSITORY/actions/workflows/$WORKFLOW_FILE"
    const val MAX_ARTIFACT_BYTES = 512L * 1024 * 1024
    const val MAX_APK_BYTES = 384L * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 64L * 1024
    const val MAX_ENTRIES = 128
    private const val RUN_DISCOVERY_SLACK_MILLIS = 120_000L

    fun dispatchPath() = "/repos/$OWNER/$REPOSITORY/actions/workflows/$WORKFLOW_FILE/dispatches"
    fun runsPath(ref: String = DEFAULT_REF) =
        "/repos/$OWNER/$REPOSITORY/actions/runs?event=workflow_dispatch&branch=${encodeQuery(ref)}&per_page=30"
    fun runPath(id: Long) = "/repos/$OWNER/$REPOSITORY/actions/runs/$id"
    fun refPath(ref: String = DEFAULT_REF): String {
        require(ref.isNotBlank() && !ref.contains("..") && ref.none(Char::isWhitespace))
        return "/repos/$OWNER/$REPOSITORY/git/ref/heads/$ref"
    }
    fun artifactsPath(id: Long) = "/repos/$OWNER/$REPOSITORY/actions/runs/$id/artifacts?per_page=30"
    fun artifactPath(id: Long) = "/repos/$OWNER/$REPOSITORY/actions/artifacts/$id/zip"
    fun cancelPath(id: Long) = "/repos/$OWNER/$REPOSITORY/actions/runs/$id/cancel"

    fun dispatchBody(request: GitHubBuildRequest, ref: String = DEFAULT_REF): String = buildJsonObject {
        put("ref", ref)
        put("inputs", buildJsonObject {
            put("build_type", request.buildType)
            put("run_tests", request.runTests.toString())
            put("request_id", request.requestId)
        })
    }.toString()

    fun parseRun(body: String): GitHubBuildRun {
        val o = Json.parseToJsonElement(body).jsonObject
        return run(o) ?: throw GitHubActionsException(GitHubActionsException.Kind.ArtifactInvalid)
    }

    /** 从 dispatch 后的一页运行记录里找这次提交;GitHub 的 dispatch 响应里没有 run id。 */
    fun findDispatchedRun(
        body: String,
        dispatchedAtMillis: Long,
        expectedHeadSha: String? = null,
        expectedRequestId: String,
    ): GitHubBuildRun? {
        val array = Json.parseToJsonElement(body).jsonObject["workflow_runs"]?.jsonArray ?: return null
        return array.asSequence()
            .mapNotNull { element -> run(element.jsonObject) }
            .filter { expectedHeadSha == null || it.headSha.equals(expectedHeadSha, ignoreCase = true) }
            .filter { it.displayTitle == "Trine Android $expectedRequestId" }
            .filter { it.createdAtMillis == null || it.createdAtMillis >= dispatchedAtMillis - RUN_DISCOVERY_SLACK_MILLIS }
            .maxByOrNull { it.createdAtMillis ?: 0L }
    }

    fun parseRefHead(body: String): String {
        val sha = Json.parseToJsonElement(body).jsonObject["object"]?.jsonObject
            ?.get("sha")?.jsonPrimitive?.contentOrNull
        if (sha.isNullOrBlank() || sha.length !in 7..64 || sha.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
            throw GitHubActionsException(GitHubActionsException.Kind.Http)
        }
        return sha
    }

    fun parseArtifact(body: String): GitHubBuildArtifact? {
        val array = Json.parseToJsonElement(body).jsonObject["artifacts"]?.jsonArray ?: return null
        return array.asSequence()
            .mapNotNull { element ->
                val o = element.jsonObject
                val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (!name.startsWith("Trine-Android-")) return@mapNotNull null
                GitHubBuildArtifact(
                    id = o["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null,
                    name = name,
                    sizeInBytes = o["size_in_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
                    expired = o["expired"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
            .filterNot { it.expired }
            .maxByOrNull { it.id }
    }

    fun parseChecksums(text: String): Map<String, String> {
        val entries = LinkedHashMap<String, String>()
        text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { line ->
            val match = CHECKSUM_LINE.matchEntire(line)
                ?: throw GitHubActionsException(GitHubActionsException.Kind.ManifestInvalid)
            val name = match.groupValues[2].removePrefix("*")
            if (name.contains('/') || name.contains('\\') || name == "." || name == ".." ||
                !name.endsWith(".apk", ignoreCase = true)) {
                throw GitHubActionsException(GitHubActionsException.Kind.ManifestInvalid)
            }
            if (entries.put(name, match.groupValues[1].lowercase()) != null) {
                throw GitHubActionsException(GitHubActionsException.Kind.ManifestInvalid)
            }
        }
        if (entries.isEmpty()) throw GitHubActionsException(GitHubActionsException.Kind.ManifestInvalid)
        return entries
    }

    private fun run(o: JsonObject): GitHubBuildRun? {
        val path = o["path"]?.jsonPrimitive?.contentOrNull
        if (path != null && path != WORKFLOW_PATH) return null
        val id = o["id"]?.jsonPrimitive?.longOrNull ?: return null
        return GitHubBuildRun(
            id = id,
            number = o["run_number"]?.jsonPrimitive?.longOrNull,
            status = o["status"]?.jsonPrimitive?.contentOrNull.orEmpty().ifEmpty { "queued" },
            conclusion = o["conclusion"]?.jsonPrimitive?.contentOrNull,
            htmlUrl = o["html_url"]?.jsonPrimitive?.contentOrNull ?: WEB_URL,
            headSha = o["head_sha"]?.jsonPrimitive?.contentOrNull,
            createdAtMillis = o["created_at"]?.jsonPrimitive?.contentOrNull?.let(::instantMillis),
            displayTitle = o["display_title"]?.jsonPrimitive?.contentOrNull,
        )
    }

    private fun instantMillis(value: String): Long? = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
    private fun encodeQuery(value: String) = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())

    private val CHECKSUM_LINE = Regex("^([0-9a-fA-F]{64})[ \\t]+(.+)$")
}

/** 带认证的 GitHub Actions API 客户端。token 只在单次请求里出现,不保存在字段或异常里。 */
internal class GitHubActionsClient(
    private val http: OkHttpClient,
    private val apiRoot: String = "https://api.github.com/",
    private val userAgent: String,
) {
    suspend fun dispatch(token: String, request: GitHubBuildRequest, ref: String = GitHubActionsProtocol.DEFAULT_REF) {
        val body = GitHubActionsProtocol.dispatchBody(request, ref)
        execute(token, request(GitHubActionsProtocol.dispatchPath())
            .post(body.toRequestBody(JSON)).build(), expectJson = false)
    }

    suspend fun branchHead(token: String, ref: String = GitHubActionsProtocol.DEFAULT_REF): String =
        GitHubActionsProtocol.parseRefHead(execute(token, request(GitHubActionsProtocol.refPath(ref)).build()))

    suspend fun runs(token: String): String = execute(token, request(GitHubActionsProtocol.runsPath()).build())

    suspend fun run(token: String, id: Long): String =
        execute(token, request(GitHubActionsProtocol.runPath(id)).build())

    suspend fun cancel(token: String, id: Long) {
        execute(
            token,
            request(GitHubActionsProtocol.cancelPath(id)).post(ByteArray(0).toRequestBody()).build(),
            expectJson = false,
        )
    }

    suspend fun artifacts(token: String, runId: Long): String =
        execute(token, request(GitHubActionsProtocol.artifactsPath(runId)).build())

    suspend fun downloadArtifact(token: String, artifactId: Long, target: File) {
        val req = request(GitHubActionsProtocol.artifactPath(artifactId)).auth(token).build()
        val call = http.newCall(req)
        try {
            withContext(Dispatchers.IO) { call.execute() }.use { response ->
                requireHttp(response.code)
                val body = response.body ?: throw GitHubActionsException(GitHubActionsException.Kind.ArtifactMissing)
                if (body.contentLength() > GitHubActionsProtocol.MAX_ARTIFACT_BYTES) {
                    throw GitHubActionsException(GitHubActionsException.Kind.ArtifactTooLarge)
                }
                target.parentFile?.mkdirs()
                val part = File(target.path + ".part")
                try {
                    body.byteStream().use { input -> part.outputStream().buffered().use { output ->
                        copyLimited(input, output, GitHubActionsProtocol.MAX_ARTIFACT_BYTES)
                    } }
                    if (part.length() == 0L) throw GitHubActionsException(GitHubActionsException.Kind.ArtifactMissing)
                    check(target.delete() || !target.exists())
                    check(part.renameTo(target)) { "could not finalize artifact" }
                } finally {
                    part.delete()
                }
            }
        } catch (e: GitHubActionsException) {
            throw e
        } catch (e: Exception) {
            throw GitHubActionsException(GitHubActionsException.Kind.Http, e)
        } finally {
            call.cancel()
        }
    }

    private suspend fun execute(token: String, request: Request, expectJson: Boolean = true): String {
        val call = http.newCall(request.withAuth(token))
        try {
            return withContext(Dispatchers.IO) {
                call.execute().use { response ->
                    requireHttp(response.code)
                    if (!expectJson) "" else response.body?.string()
                        ?: throw GitHubActionsException(GitHubActionsException.Kind.Http)
                }
            }
        } catch (e: GitHubActionsException) {
            throw e
        } catch (e: Exception) {
            throw GitHubActionsException(GitHubActionsException.Kind.Http, e)
        } finally {
            call.cancel()
        }
    }

    private fun request(path: String): Request.Builder {
        val url = checkNotNull(apiRoot.toHttpUrl().resolve(path.removePrefix("/")))
        return Request.Builder().url(url).header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", userAgent)
    }

    private fun requireHttp(code: Int) {
        if (code == 401 || code == 403) throw GitHubActionsException(GitHubActionsException.Kind.Unauthorized)
        if (code !in 200..299) throw GitHubActionsException(GitHubActionsException.Kind.Http)
    }

    private fun Request.Builder.auth(token: String): Request.Builder = header("Authorization", "Bearer $token")

    private fun Request.withAuth(token: String): Request = newBuilder().header("Authorization", "Bearer $token").build()

    private fun copyLimited(input: InputStream, output: java.io.OutputStream, limit: Long): Long {
        var total = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw GitHubActionsException(GitHubActionsException.Kind.ArtifactTooLarge)
            output.write(buffer, 0, n)
        }
        return total
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * 从 Actions 的 ZIP 中只取一个 APK。路径穿越、嵌套异常、超限解压和非 APK 条目都被拒绝；
 * APK 必须与 ZIP 内的 SHA256SUMS.txt 一致。
 */
internal object SafeActionsArtifact {
    fun extract(zipFile: File, destination: File, preferredAbis: List<String>): ExtractedActionsApk {
        if (!zipFile.isFile || zipFile.length() == 0L) throw artifactInvalid()
        if (zipFile.length() > GitHubActionsProtocol.MAX_ARTIFACT_BYTES) {
            throw GitHubActionsException(GitHubActionsException.Kind.ArtifactTooLarge)
        }
        val manifest = readManifest(zipFile)
        val wanted = when {
            preferredAbis.any { it.contains("arm64", ignoreCase = true) } -> listOf("arm64-v8a", "universal")
            else -> listOf("universal")
        }
        val entryName = selectApkEntry(zipFile, wanted)
        val baseName = entryName.substringAfterLast('/').substringAfterLast('\\')
        val expected = manifest[baseName] ?: throw artifactInvalid()
        destination.parentFile?.let {
            if (!it.exists() && !it.mkdirs()) throw GitHubActionsException(GitHubActionsException.Kind.Storage)
        }
        val part = File(destination.path + ".part")
        try {
            var written = 0L
            val digest = MessageDigest.getInstance("SHA-256")
            ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                var entries = 0
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries++
                    requireSafe(entry.name)
                if (entries > GitHubActionsProtocol.MAX_ENTRIES) throw artifactInvalid()
                if (entry.isDirectory) continue
                    if (entry.name != entryName) continue
                    part.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            written += n
                            if (written > GitHubActionsProtocol.MAX_APK_BYTES) {
                                throw GitHubActionsException(GitHubActionsException.Kind.ArtifactTooLarge)
                            }
                            digest.update(buffer, 0, n)
                            output.write(buffer, 0, n)
                        }
                    }
                    break
                }
            }
            if (written == 0L) throw artifactInvalid()
            val actual = digest.digest().hex()
            if (!actual.equals(expected, ignoreCase = true)) {
                throw GitHubActionsException(GitHubActionsException.Kind.DigestMismatch)
            }
            if (!destination.delete() && destination.exists()) throw GitHubActionsException(GitHubActionsException.Kind.Storage)
            if (!part.renameTo(destination)) throw GitHubActionsException(GitHubActionsException.Kind.Storage)
            return ExtractedActionsApk(destination, actual, written, entryName)
        } finally {
            part.delete()
        }
    }

    private fun readManifest(zipFile: File): Map<String, String> {
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                requireSafe(entry.name)
                if (entries > GitHubActionsProtocol.MAX_ENTRIES) throw artifactInvalid()
                if (entry.isDirectory || entry.name.substringAfterLast('/') != "SHA256SUMS.txt") continue
                val bytes = zip.readLimited(GitHubActionsProtocol.MAX_MANIFEST_BYTES)
                return GitHubActionsProtocol.parseChecksums(bytes.toString(Charsets.UTF_8))
            }
        }
        throw GitHubActionsException(GitHubActionsException.Kind.ManifestInvalid)
    }

    private fun selectApkEntry(zipFile: File, preferred: List<String>): String {
        val apks = ArrayList<String>()
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                requireSafe(entry.name)
                if (entries > GitHubActionsProtocol.MAX_ENTRIES) throw artifactInvalid()
                if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) apks += entry.name
            }
        }
        if (apks.isEmpty()) throw GitHubActionsException(GitHubActionsException.Kind.ApkMissing)
        for (tag in preferred) {
            apks.firstOrNull { it.substringAfterLast('/').contains(tag, ignoreCase = true) }?.let { return it }
        }
        return apks.singleOrNull() ?: apks.firstOrNull { it.substringAfterLast('/').contains("universal", true) }
            ?: throw GitHubActionsException(GitHubActionsException.Kind.ApkMissing)
    }

    private fun requireSafe(name: String) {
        if (name.isBlank() || name.startsWith('/') || name.startsWith('\\') || name.contains(':')) throw artifactInvalid()
        if (name.split('/', '\\').any { it == ".." || it == "." || it.isEmpty() && name.isNotEmpty() && !name.endsWith('/') }) {
            throw artifactInvalid()
        }
    }

    private fun InputStream.readLimited(limit: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw artifactInvalid()
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun artifactInvalid() = GitHubActionsException(GitHubActionsException.Kind.ArtifactInvalid)
}
