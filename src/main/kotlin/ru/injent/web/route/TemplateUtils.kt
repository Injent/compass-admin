package ru.injent.web.route

import freemarker.template.Configuration
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import ru.injent.service.config.Access
import ru.injent.web.dto.normalizeScheduleFilter
import ru.injent.web.middleware.authenticatedRole
import java.io.StringWriter
import java.util.Properties

private val appVersion = Properties().apply {
    requireNotNull(Access::class.java.getResourceAsStream("/app-version.properties")).use { load(it) }
}.getProperty("version")

/**
 * Рендерит Freemarker шаблон по имени и контекстной модели.
 */
fun Configuration.renderTemplate(templateName: String, model: Map<String, Any?>): String {
    val writer = StringWriter()
    getTemplate(templateName).process(model, writer)
    return writer.toString()
}

/**
 * Создает модель для главного шаблона index.html.
 */
fun indexModel(call: ApplicationCall): Map<String, Any> {
    val role = call.authenticatedRole
    val canAccessConfig = role == Access.Role.SUPERUSER
    return mapOf(
        "initialContentUrl" to call.initialContentUrl(canAccessConfig),
        "canAccessConfig" to canAccessConfig,
        "canAccessFinSupport" to (role == Access.Role.PROFKOM || canAccessConfig),
        "canAccessNotifications" to (role == Access.Role.SUPERUSER),
        "appVersion" to if (canAccessConfig) appVersion else "",
    )
}

private fun ApplicationCall.initialContentUrl(canAccessConfig: Boolean): String {
    if (request.path() == "/sheetdiff") return "/sheetdiff"
    if (request.path().startsWith("/teachers")) {
        return "/teachers"
    }
    if (canAccessConfig && request.path().startsWith("/config")) {
        return "/config"
    }

    val filter = (request.queryParameters["f"] ?: request.queryParameters["filter"] ?: "all")
        .normalizeScheduleFilter()
    return if (filter == "all") "/schedule" else "/schedule?f=$filter"
}
