package ru.injent.web.route

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.freemarker.FreeMarkerContent
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import org.slf4j.Logger
import ru.injent.service.auth.AuthService
import ru.injent.service.mcp.McpAccessStore
import ru.injent.service.mcp.McpTools
import ru.injent.web.middleware.MCP_ENDPOINT
import java.net.URI
import java.util.Base64

private const val PROTOCOL_VERSION = "MCP-Protocol-Version"
private const val MODERN_PROTOCOL = "2026-07-28"
private const val META_VERSION = "io.modelcontextprotocol/protocolVersion"
private const val MAX_REQUEST_BYTES = 2L * 1024 * 1024
private val legacyVersions = listOf("2025-11-25", "2025-06-18", "2025-03-26")
private val supportedVersions = JsonArray((listOf(MODERN_PROTOCOL) + legacyVersions).map(::JsonPrimitive))
private val mcpCapabilities = buildJsonObject { putJsonObject("tools") {} }
private val serverInfo = buildJsonObject { put("name", "compass-admin"); put("version", "1.0.0") }
private val MCP_INSTRUCTIONS = """
    Inspect the schedule and teacher candidates before editing. Rows and columns are zero-based.
    Carry out the requested schedule edits directly within the scope of the task.
    For corrections across several files, use get_schedule_errors_batch to read their errors together.
    Prepare the corrections before writing, then send them together with update_schedule_cells_batch.
    Group changes by file and pass the revision from the error page. Use remainingErrors to decide
    whether to reread a saved file, and refresh a failed file before retrying a revision conflict.
    For unknown teachers, check the database with search_teachers and review possible matches.
    Use your own web tools to search official BGITU sources when the database has no reliable match.
    Start with https://bgitu.ru/sveden/employees/ or the official university channel https://t.me/bgituofficial.
    Once you identify the teacher, pass the surname and initials from the cell as query and send the verified full name
    and direct source URL in officialTeacher. If an official search yields no reliable match, use acceptUnverifiedInitials
    to record the surname and initials from the cell. If you cannot access the web, report the lookup as incomplete.
    When correcting a cell, replace the teacher's name with shortName from the selected or saved record.
    When the user requests duplicate cleanup, call find_duplicate_groups and keep each preferredFileId.
    Use delete_schedule_file to move an entire outdated file to «Удалённые» if it has no groups or all its groups
    have newer replacements. The user can restore it from that section. When an older file has groups to retain,
    use resolve_duplicate_groups to remove only the superseded columns. Pass the older file's fileId and revision.
    Inspect each result, then run find_duplicate_groups again.
    Schedule publication takes place in Compass Admin.
""".trimIndent()

internal fun Routing.mcpRoutes(auth: AuthService, access: McpAccessStore, tools: McpTools, logger: Logger) {
    val rateLimit = McpRateLimit()
    get("/mcp/settings") {
        call.respond(FreeMarkerContent("index.html", indexModel(call)))
    }
    get("/api/mcp/settings") {
        if (!call.checkOrigin()) return@get
        call.respond(mapOf("hasKey" to access.enabled()))
    }
    post("/api/mcp/key") {
        if (!call.checkOrigin()) return@post
        if (!call.request.contentType().match(ContentType.Application.Json)) {
            call.respond(HttpStatusCode.UnsupportedMediaType)
            return@post
        }
        val admin = requireNotNull(auth.authenticate(call))
        val key = access.rotate(admin.login)
        logger.info("MCP API key issued by administrator {}", admin.login)
        call.respond(mapOf("key" to key))
    }
    get("/api/mcp/audit") {
        if (!call.checkOrigin()) return@get
        val before = call.request.queryParameters["before"]?.toLongOrNull()?.takeIf { it > 0 }
        call.respond(access.audit(before, 30))
    }

    post(MCP_ENDPOINT) {
        if (!call.checkMcpAccess(access)) return@post
        try {
            call.handleMcp(tools, rateLimit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.error("MCP request handling failed", error)
            call.rpcError(JsonNull, -32603, "Internal error", HttpStatusCode.InternalServerError)
        }
    }
    get(MCP_ENDPOINT) { if (call.checkMcpAccess(access)) call.mcpMethodNotAllowed() }
    delete(MCP_ENDPOINT) { if (call.checkMcpAccess(access)) call.mcpMethodNotAllowed() }
}

private suspend fun ApplicationCall.handleMcp(tools: McpTools, rateLimit: McpRateLimit) {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respond(HttpStatusCode.UnsupportedMediaType)
        return
    }
    val raw = receiveChannel().readRemaining(MAX_REQUEST_BYTES + 1).readByteArray()
    if (raw.size > MAX_REQUEST_BYTES) {
        respond(HttpStatusCode.PayloadTooLarge)
        return
    }
    val payload = try {
        Json.parseToJsonElement(raw.decodeToString(throwOnInvalidSequence = true))
    } catch (_: SerializationException) {
        return rpcError(JsonNull, -32700, "Parse error", HttpStatusCode.BadRequest)
    } catch (_: java.nio.charset.CharacterCodingException) {
        return rpcError(JsonNull, -32700, "Invalid UTF-8", HttpStatusCode.BadRequest)
    }
    val rpc = payload as? JsonObject
    val method = rpc?.get("method")?.stringValue()
    val id = rpc?.get("id")
    if (rpc?.get("jsonrpc")?.stringValue() != "2.0" || method.isNullOrBlank() ||
        id != null && (id !is JsonPrimitive || id == JsonNull || !id.isString && id.longOrNull == null)) {
        return rpcError(JsonNull, -32600, "Invalid request", HttpStatusCode.BadRequest)
    }
    val params = rpc["params"] as? JsonObject
    if ("params" in rpc && params == null) return rpcError(id ?: JsonNull, -32602, "Invalid params", HttpStatusCode.BadRequest)
    if (id == null) {
        respond(HttpStatusCode.Accepted)
        return
    }

    val versionHeader = request.headers[PROTOCOL_VERSION]
    val metaVersion = (params?.get("_meta") as? JsonObject)?.get(META_VERSION)?.stringValue()
    val modern = method == "server/discover" || metaVersion != null || versionHeader == MODERN_PROTOCOL
    val name = params?.get("name")?.stringValue()
    if (modern) {
        if (versionHeader == null || versionHeader != metaVersion || request.headers["Mcp-Method"] != method ||
            method == "tools/call" && (name == null || request.headers["Mcp-Name"]?.mcpHeaderValue() != name)) {
            return rpcError(id, -32020, "MCP headers do not match request metadata", HttpStatusCode.BadRequest)
        }
        if (versionHeader != MODERN_PROTOCOL) {
            return rpcError(id, -32022, "Unsupported protocol version", HttpStatusCode.BadRequest, buildJsonObject {
                put("supported", supportedVersions)
                put("requested", versionHeader)
            })
        }
    } else if (method != "initialize" && versionHeader != null && versionHeader !in legacyVersions) {
        return rpcError(id, -32600, "Unsupported protocol version", HttpStatusCode.BadRequest)
    }

    val result = when (method) {
        "initialize" -> {
            if (modern) return rpcError(id, -32601, "Method not found", HttpStatusCode.NotFound)
            val requested = params?.get("protocolVersion")?.stringValue()
                ?: return rpcError(id, -32602, "Missing protocol version")
            buildJsonObject {
                put("protocolVersion", requested.takeIf { it in legacyVersions } ?: legacyVersions.first())
                put("capabilities", mcpCapabilities)
                put("serverInfo", serverInfo)
                put("instructions", MCP_INSTRUCTIONS)
            }
        }
        "server/discover" -> buildJsonObject {
            put("supportedVersions", supportedVersions)
            put("capabilities", mcpCapabilities)
            putJsonObject("_meta") { put("io.modelcontextprotocol/serverInfo", serverInfo) }
            put("instructions", MCP_INSTRUCTIONS)
        }
        "ping" -> buildJsonObject {}
        "tools/list" -> tools.definitions()
        "tools/call" -> {
            if (name == null || !tools.hasTool(name)) return rpcError(id, -32602, "Unknown or missing tool name")
            val arguments = params["arguments"]
            if (arguments != null && arguments !is JsonObject) return rpcError(id, -32602, "Invalid tool arguments")
            if (!rateLimit.accept()) {
                response.header(HttpHeaders.RetryAfter, "60")
                return rpcError(id, -32000, "MCP tool rate limit exceeded", HttpStatusCode.TooManyRequests)
            }
            tools.call(name, arguments ?: buildJsonObject {})
        }
        else -> return rpcError(id, -32601, "Method not found", if (modern) HttpStatusCode.NotFound else HttpStatusCode.OK)
    }
    val body = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", if (modern && method != "ping") JsonObject(result + ("resultType" to JsonPrimitive("complete"))) else result)
    }
    respondText(body.toString(), ContentType.Application.Json)
}

private suspend fun ApplicationCall.rpcError(
    id: JsonElement,
    code: Int,
    message: String,
    status: HttpStatusCode = HttpStatusCode.OK,
    data: JsonObject? = null,
) {
    val body = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
            if (data != null) put("data", data)
        }
    }
    respondText(body.toString(), ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.checkMcpAccess(access: McpAccessStore): Boolean {
    if (!checkOrigin()) return false
    val authorization = request.headers[HttpHeaders.Authorization].orEmpty()
    val key = authorization.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substringAfter(' ')
    if (key != null && access.accepts(key)) return true
    response.header(HttpHeaders.WWWAuthenticate, "Bearer realm=\"Compass Admin MCP\"")
    respond(HttpStatusCode.Unauthorized)
    return false
}

private suspend fun ApplicationCall.checkOrigin(): Boolean {
    val origin = request.headers[HttpHeaders.Origin] ?: return true
    val uri = runCatching { URI(origin) }.getOrNull()
    val target = request.origin
    val port = uri?.port?.takeIf { it != -1 } ?: if (uri?.scheme == "https") 443 else 80
    if (uri != null && uri.scheme.equals(target.scheme, ignoreCase = true) &&
        uri.host.equals(target.serverHost, ignoreCase = true) && port == target.serverPort &&
        uri.rawPath.isNullOrEmpty() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) return true
    respond(HttpStatusCode.Forbidden)
    return false
}

private suspend fun ApplicationCall.mcpMethodNotAllowed() {
    response.header(HttpHeaders.Allow, "POST")
    respond(HttpStatusCode.MethodNotAllowed)
}

private fun JsonElement.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun String.mcpHeaderValue(): String? {
    if (!startsWith("=?base64?") || !endsWith("?=")) return this
    return runCatching { Base64.getDecoder().decode(removePrefix("=?base64?").removeSuffix("?=")).decodeToString() }.getOrNull()
}

private class McpRateLimit {
    private val starts = ArrayDeque<Long>()

    @Synchronized
    fun accept(): Boolean {
        val now = System.nanoTime()
        while (starts.firstOrNull()?.let { now - it >= 60_000_000_000L } == true) starts.removeFirst()
        if (starts.size >= 120) return false
        starts.addLast(now)
        return true
    }
}
