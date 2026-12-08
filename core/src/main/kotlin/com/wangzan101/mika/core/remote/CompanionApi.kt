package com.wangzan101.mika.core.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.net.URLDecoder

/**
 * 普通 HTTP/JSON 的只读 Web 控制台入口,和任务 API 并列挂在 [RemoteTaskApi.ROOT] 下。
 * 认证由调用方统一完成(局域网 [RemoteHost]、出站隧道 [RelayClient]),这里只管路由、分页和截断。
 */
class CompanionApi(
    private val companion: RemoteCompanion,
    private val screenEnabled: () -> Boolean = { true },
) {

    fun handle(req: HttpRequest): HttpResponse = try {
        req.header("accept")?.lowercase()?.let {
            if ("application/json" !in it && "*/*" !in it && "application/*" !in it)
                throw ApiError(406, "not_acceptable", "Accept must include application/json")
        }
        route(req)
    } catch (e: ApiError) {
        RemoteTaskApi.error(e.status, e.code, e.message.orEmpty(), e.allow?.let { mapOf("Allow" to it) }.orEmpty())
    }

    private fun route(req: HttpRequest): HttpResponse {
        val query = query(req)
        if (req.path in setOf(SCREEN, SCREEN_POINT, SCREEN_ELEMENTS, SCREEN_GESTURE, SCREEN_TEXT) && !screenEnabled()) {
            throw ApiError(403, "screen_disabled", "Live screen access is off on the phone")
        }
        if (req.path == CONVERSATIONS) {
            method(req, "GET")
            if (query.keys.any { it != "limit" }) invalid("Only limit is supported")
            val limit = query["limit"]?.let(::positive) ?: RemoteCompanion.DEFAULT_LIST
            if (limit > RemoteCompanion.MAX_LIST) invalid("limit must be between 1 and ${RemoteCompanion.MAX_LIST}")
            return ok(buildJsonObject {
                putJsonArray("conversations") {
                    companion.conversations(limit).forEach { c ->
                        add(buildJsonObject {
                            put("conversation", c.id)
                            put("title", c.title)
                            put("updated_at_ms", c.updatedAtMs)
                            c.pinnedAtMs?.let { put("pinned_at_ms", it) }
                            put("turn_count", c.turnCount)
                        })
                    }
                }
            })
        }
        if (req.path == RUNNING) {
            method(req, "GET")
            if (query.isNotEmpty()) invalid("This endpoint accepts no query parameters")
            return ok(buildJsonObject {
                putJsonArray("running") {
                    companion.running().forEach { r ->
                        add(buildJsonObject {
                            put("conversation", r.conversationId)
                            put("goal", r.goal)
                            put("status", r.status)
                            r.runId?.let { put("run_id", it) }
                            r.step?.let { put("step", it) }
                            r.progress?.let { put("progress", it) }
                            r.question?.let { put("question", it) }
                            if (r.options.isNotEmpty()) putJsonArray("options") { r.options.forEach { add(it) } }
                            put("needs_you", r.needsYou)
                            put("truncated", r.truncated)
                        })
                    }
                }
            })
        }
        if (req.path == SCREEN) {
            method(req, "GET")
            if (query.keys.any { it != "conversation" }) invalid("Only conversation is supported")
            val screen = companion.screen(query["conversation"])
                ?: throw ApiError(404, "screen_unavailable", "No current task screen")
            return HttpResponse(200, screen.jpeg, mapOf(
                "Content-Type" to "image/jpeg",
                "Cache-Control" to "no-store",
                "X-Screen-Width" to screen.width.toString(),
                "X-Screen-Height" to screen.height.toString(),
                "X-Screen-Conversation" to screen.conversationId.orEmpty(),
            ))
        }
        if (req.path == SCREEN_POINT) {
            method(req, "GET")
            if (query.keys.any { it != "conversation" && it != "x" && it != "y" }) invalid("Only conversation, x and y are supported")
            val x = query["x"]?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: invalid("x must be between 0 and 1")
            val y = query["y"]?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: invalid("y must be between 0 and 1")
            val point = companion.screenPoint(query["conversation"], x, y)
                ?: throw ApiError(404, "screen_unavailable", "No current task screen")
            return ok(buildJsonObject {
                put("conversation", point.conversationId.orEmpty())
                put("x", point.x)
                put("y", point.y)
                put("input_width", point.inputWidth)
                put("input_height", point.inputHeight)
                point.snapshotId?.let { put("snapshot_id", it) }
                point.ref?.let { put("ref", it) }
                point.role?.let { put("role", it) }
                point.name?.let { put("name", it) }
                if (point.bounds.size == 4) putJsonArray("bounds") { point.bounds.forEach { add(it) } }
                point.packageName?.let { put("package", it) }
                point.webUrl?.let { put("url", it) }
                point.webTitle?.let { put("title", it) }
                put("secret", point.secret)
            })
        }
        if (req.path == SCREEN_ELEMENTS) {
            method(req, "GET")
            if (query.keys.any { it != "conversation" }) invalid("Only conversation is supported")
            return ok(buildJsonObject {
                putJsonArray("elements") {
                    companion.screenElements(query["conversation"]).forEach { element ->
                        add(buildJsonObject {
                            put("snapshot_id", element.snapshotId)
                            put("ref", element.ref)
                            put("role", element.role)
                            put("name", element.name)
                            putJsonArray("bounds") { element.bounds.forEach { add(it) } }
                            put("clickable", element.clickable)
                            put("editable", element.editable)
                            element.packageName?.let { put("package", it) }
                            element.webUrl?.let { put("url", it) }
                            element.webTitle?.let { put("title", it) }
                            put("secret", element.secret)
                        })
                    }
                }
            })
        }
        if (req.path == SCREEN_GESTURE) {
            if (req.method != "POST") throw ApiError(405, "method_not_allowed", "Method not allowed", "POST")
            val body = runCatching { Json.parseToJsonElement(req.body.toString(Charsets.UTF_8)).jsonObject }.getOrElse { invalid("JSON body required") }
            fun coordinate(name: String): Double =
                (body[name] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
                    ?: invalid(name + " must be between 0 and 1")
            val ok = companion.screenGesture(
                (body["conversation"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull,
                coordinate("startX"), coordinate("startY"), coordinate("endX"), coordinate("endY"),
                (body["duration"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull()?.coerceIn(50, 5000) ?: 260,
            )
            return HttpResponse.json(if (ok) 200 else 409, buildJsonObject { put("ok", ok) }.toString())
        }
        if (req.path == SCREEN_TEXT) {
            if (req.method != "POST") throw ApiError(405, "method_not_allowed", "Method not allowed", "POST")
            val body = runCatching { Json.parseToJsonElement(req.body.toString(Charsets.UTF_8)).jsonObject }.getOrElse { invalid("JSON body required") }
            val text = (body["text"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: invalid("text must not be empty")
            if (text.length > 8_000) invalid("text is too long")
            val ok = companion.screenText(
                (body["conversation"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull,
                text,
            )
            return HttpResponse.json(if (ok) 200 else 409, buildJsonObject { put("ok", ok) }.toString())
        }
        if (!req.path.startsWith("$CONVERSATIONS/")) throw ApiError(404, "not_found", "No such endpoint")
        val id = req.path.removePrefix("$CONVERSATIONS/")
        if (!ID.matches(id)) throw ApiError(404, "not_found", "No such endpoint")
        method(req, "GET")
        if (query.keys.any { it != "from" && it != "limit" }) invalid("Only from and limit are supported")
        val from = query["from"]?.let(::nonNegative) ?: RemoteCompanion.TAIL
        val limit = query["limit"]?.let(::positive) ?: RemoteCompanion.DEFAULT_PAGE
        if (limit > RemoteCompanion.MAX_PAGE) invalid("limit must be between 1 and ${RemoteCompanion.MAX_PAGE}")
        val page = companion.conversation(id, from, limit) ?: throw ApiError(404, "not_found", "No such conversation")
        return ok(buildJsonObject {
            put("conversation", page.id)
            put("title", page.title)
            put("total", page.total)
            put("from", page.from)
            putJsonArray("turns") {
                page.turns.forEach { t ->
                    add(buildJsonObject {
                        put("index", t.index)
                        put("user_text", t.userText)
                        put("outcome", t.outcome)
                        put("status", t.status)
                        t.note?.let { put("note", it) }
                        t.runId?.let { put("run_id", it) }
                        if (t.steers.isNotEmpty()) putJsonArray("steers") { t.steers.forEach { add(it) } }
                        put("truncated", t.truncated)
                    })
                }
            }
        })
    }

    private fun positive(raw: String): Int =
        raw.toIntOrNull()?.takeIf { it >= 1 } ?: invalid("limit must be a positive integer")

    private fun nonNegative(raw: String): Int =
        raw.toIntOrNull()?.takeIf { it >= 0 } ?: invalid("from must be a non-negative integer")

    private fun method(req: HttpRequest, expected: String) {
        if (req.method != expected) throw ApiError(405, "method_not_allowed", "Method not allowed", expected)
    }

    private fun invalid(message: String): Nothing = throw ApiError(400, "invalid_argument", message)

    private fun query(req: HttpRequest): Map<String, String> {
        if (req.query.isEmpty()) return emptyMap()
        val fields = req.query.split('&').map {
            val pair = it.split('=', limit = 2)
            if (pair.size != 2) invalid("Malformed query")
            try { URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8") }
            catch (_: IllegalArgumentException) { invalid("Malformed query") }
        }
        if (fields.map { it.first }.distinct().size != fields.size) invalid("Duplicate query parameter")
        return fields.toMap()
    }

    private fun ok(body: JsonObject) = HttpResponse.json(200, body.toString())

    private class ApiError(val status: Int, val code: String, message: String, val allow: String? = null) : Exception(message)

    companion object {
        const val CONVERSATIONS = "${RemoteTaskApi.ROOT}/conversations"
        const val RUNNING = "${RemoteTaskApi.ROOT}/running"
        const val SCREEN = "${RemoteTaskApi.ROOT}/screen.jpg"
        const val SCREEN_POINT = "${RemoteTaskApi.ROOT}/screen/point"
        const val SCREEN_ELEMENTS = "${RemoteTaskApi.ROOT}/screen/elements"
        const val SCREEN_GESTURE = "${RemoteTaskApi.ROOT}/screen/gesture"
        const val SCREEN_TEXT = "${RemoteTaskApi.ROOT}/screen/text"
        private val ID = Regex("[A-Za-z0-9_-]+")

        /** [RemoteEndpoints] 据此把只读控制台的路径交给这里,其余仍走任务 API。 */
        fun owns(path: String) = path == CONVERSATIONS || path == RUNNING || path == SCREEN || path == SCREEN_POINT || path == SCREEN_ELEMENTS || path == SCREEN_GESTURE || path == SCREEN_TEXT || path.startsWith("$CONVERSATIONS/")

        fun isScreenPath(path: String) = path == SCREEN || path == SCREEN_POINT || path == SCREEN_ELEMENTS || path == SCREEN_GESTURE || path == SCREEN_TEXT
    }
}
