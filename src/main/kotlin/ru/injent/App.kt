package ru.injent

import freemarker.cache.FileTemplateLoader
import freemarker.template.Configuration
import freemarker.template.TemplateExceptionHandler
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.config.*
import io.ktor.server.freemarker.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.defaultheaders.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.resources.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.util.logging.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import org.koin.ktor.ext.get
import org.koin.ktor.plugin.Koin
import ru.injent.database.databaseModule
import ru.injent.infrastructure.firebase.FirebasePushNotificationSender
import ru.injent.service.auth.AuthService
import ru.injent.service.config.AppConfig
import ru.injent.service.config.RemoteConfigService
import ru.injent.service.config.FinSupportSettingsService
import ru.injent.service.mcp.McpAccessStore
import ru.injent.service.mcp.McpTeacherTools
import ru.injent.service.mcp.McpTools
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.service.workbook.ScheduleReviewService
import ru.injent.service.teacher.TeacherService
import ru.injent.service.validator.validatorModule
import ru.injent.service.wordcorrection.wordCorrectionModule
import ru.injent.web.middleware.installAuthGuard
import ru.injent.web.route.*
import java.io.File
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * Конфигурирует плагины Ktor, внедрение зависимостей Koin и маршруты приложения.
 */
fun Application.configureApp() {
    val appConfig = runCatching {
        environment.config.getAs<AppConfig>()
    }.getOrElse { e ->
        log.error("Can't load config. Stopping server...", e)
        engine.stop()
        return
    }

    install(SSE)
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                coerceInputValues = true
            }
        )
    }
    install(Resources)
    install(CORS) {
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Delete)

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Origin)
        allowHeader(HttpHeaders.Authorization)
        allowHeader("X-API-Key")
        allowHeader("MCP-Protocol-Version")
        allowHeader("Mcp-Method")
        allowHeader("Mcp-Name")
        allowHeader(HttpHeaders.AccessControlAllowOrigin)

        anyHost()
        allowCredentials = true
    }

    install(DefaultHeaders) {
        header(HttpHeaders.CacheControl, "no-store")
    }
    install(XForwardedHeaders)
    install(Koin) {
        modules(
            module {
                single<Logger> { environment.log }
                single { appConfig }
                single<CoroutineDispatcher> { Dispatchers.IO }
                single {
                    HttpClient(CIO) {
                        expectSuccess = true
                        install(io.ktor.client.plugins.contentnegotiation.ContentNegotiation) {
                            json(
                                Json {
                                    ignoreUnknownKeys = true
                                    coerceInputValues = true
                                }
                            )
                        }
                        install(HttpTimeout) {
                            requestTimeoutMillis = 120_000
                            connectTimeoutMillis = 10_000
                        }
                    }
                }
                singleOf(::TeacherService)
                singleOf(::AuthService)
                singleOf(::RemoteConfigService)
                single {
                    val directory = System.getenv("COMPASS_SCHEDULE_DIR")?.let(Path::of)
                        ?: System.getenv("COMPASS_DB_PATH")?.let { Path.of(it).resolveSibling("schedules") }
                        ?: Path.of("data", "schedules")
                    LocalScheduleService(directory, get(), get(), get(), get(), get(), get(), get())
                }
                single<Configuration> {
                    Configuration(Configuration.VERSION_2_3_32).apply {
                        templateLoader = FileTemplateLoader(File("templates"))
                        defaultEncoding = "UTF-8"
                        templateExceptionHandler = TemplateExceptionHandler.RETHROW_HANDLER
                        logTemplateExceptions = true
                        wrapUncheckedExceptions = true
                    }
                }
            },
            databaseModule,
            validatorModule,
            wordCorrectionModule
        )
    }
    val templateConfiguration = get<Configuration>()
    install(FreeMarker) {
        templateLoader = templateConfiguration.templateLoader
    }

    val authService = get<AuthService>()
    installAuthGuard(authService, appConfig.compassApiConfig.apiKey)

    val scheduleService = get<LocalScheduleService>()
    val httpClient = get<HttpClient>()
    val teacherService = get<TeacherService>()
    val mcpAccess = get<McpAccessStore>()
    val mcpTools = McpTools(scheduleService, McpTeacherTools(teacherService), mcpAccess, log)
    val remoteConfigService = get<RemoteConfigService>()
    val notificationSender = FirebasePushNotificationSender(File("google/firebase-secret.json"), log)
    monitor.subscribe(ApplicationStopped) { notificationSender.close() }

    launch {
        while (true) {
            val result = scheduleService.loadFiles()
            if (result.isSuccess) break
            log.warn("Unable to load schedule files; retrying in 30 seconds", result.exceptionOrNull())
            delay(30.seconds)
        }
    }
    routing {
        staticAssets()
        authPage(authService)
        indexPage()
        guidePage()
        schedulePage(scheduleService, appConfig, httpClient, this@configureApp, log)
        scheduleReviewPage(ScheduleReviewService(get(), scheduleService, log), scheduleService)
        teachersPage(teacherService, scheduleService, this@configureApp)
        configPage(remoteConfigService)
        finSupportPage(get<FinSupportSettingsService>())
        notificationRoutes(authService, notificationSender)
        mcpRoutes(authService, mcpAccess, mcpTools, log)
        editorPage(scheduleService, templateConfiguration)
    }
}
