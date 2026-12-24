package ru.injent.web.middleware

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.util.AttributeKey
import ru.injent.service.auth.AuthService
import ru.injent.service.config.Access
import java.net.URLEncoder

const val SCHEDULE_CONFIG_PATH = "/api/schedules/config"
const val SCHEDULE_CONFIG_API_KEY_HEADER = "X-Api-Key"
internal const val SITE_UPDATES_PATH = "/api/siteUpdates"
internal const val MCP_ENDPOINT = "/mcp"

private val authenticatedRoleKey = AttributeKey<Access.Role>("AuthenticatedRole")

internal val ApplicationCall.authenticatedRole: Access.Role?
    get() = attributes.getOrNull(authenticatedRoleKey)

/**
 * Устанавливает перехватчик проверки авторизации для защиты эндпоинтов.
 */
fun Application.installAuthGuard(authService: AuthService, scheduleApiKey: String? = null) {
    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()

        if (path == SCHEDULE_CONFIG_PATH || path == SITE_UPDATES_PATH) {
            if (scheduleApiKey.isNullOrBlank() || call.request.headers[SCHEDULE_CONFIG_API_KEY_HEADER] != scheduleApiKey) {
                call.respond(HttpStatusCode.Unauthorized)
                finish()
            }
            return@intercept
        }

        if (path == MCP_ENDPOINT || path.isPublicAuthPath()) return@intercept

        val user = authService.authenticate(call)
        if (user == null) {
            if (call.shouldRedirectToAuth()) {
                call.respondRedirect("/auth?next=${call.request.uri.encodeNextUrl()}")
            } else {
                val (headerName, headerValue) = authService.challengeHeader()
                call.response.header(headerName, headerValue)
                call.respond(HttpStatusCode.Unauthorized)
            }
            finish()
            return@intercept
        }
        call.attributes.put(authenticatedRoleKey, user.role)

        if (user.role == Access.Role.PROFKOM) {
            if (path == "/") {
                call.respondRedirect("/finsupport")
                finish()
                return@intercept
            }
            if (path != "/finsupport" && path != "/api/finsupport" && path != "/auth/logout") {
                call.respond(HttpStatusCode.Forbidden)
                finish()
                return@intercept
            }
        }

        if (((path == "/finsupport" || path == "/api/finsupport" || path.startsWith("/api/finsupport/")) && user.role !in setOf(Access.Role.PROFKOM, Access.Role.SUPERUSER)) ||
            ((path.startsWith("/config") || path == "/mcp/settings" ||
                path == "/api/mcp" || path.startsWith("/api/mcp/")) && user.role != Access.Role.SUPERUSER)) {
            call.respond(HttpStatusCode.Forbidden)
            finish()
        }
    }
}

private fun String.isPublicAuthPath(): Boolean =
    this == "/auth" || this == "/auth/login" || startsWith("/static/")

private fun ApplicationCall.shouldRedirectToAuth(): Boolean =
    request.httpMethod.value == "GET" &&
        request.headers["HX-Request"] != "true" &&
        request.headers[HttpHeaders.Accept].orEmpty().contains("text/html", ignoreCase = true)

private fun String.encodeNextUrl(): String =
    URLEncoder.encode(this, Charsets.UTF_8).replace("+", "%20")
