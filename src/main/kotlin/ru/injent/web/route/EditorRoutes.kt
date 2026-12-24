package ru.injent.web.route

import freemarker.template.Configuration
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.freemarker.FreeMarkerContent
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import io.ktor.utils.io.readBuffer
import kotlinx.io.readString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import ru.injent.domain.FileStatus
import ru.injent.service.workbook.InvalidWorkbookChangesException
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.service.workbook.WorkbookNotFoundException
import ru.injent.service.workbook.WorkbookRevisionConflictException
import ru.injent.web.dto.ApiError
import ru.injent.web.dto.EditorUpdateRequest
import ru.injent.web.dto.fileModel
import kotlin.time.Duration.Companion.seconds

private const val MAX_EDITOR_UPDATE_BYTES = 16 * 1024 * 1024

/**
 * Страница редактора, чтение и сохранение книги, поток статусов проверки.
 */
fun Routing.editorPage(scheduleService: LocalScheduleService, templateConfiguration: Configuration) {
    get("/schedule/editor/{fileId}") {
        val fileId = call.parameters["fileId"].orEmpty()
        val file = scheduleService.files.value.find { it.fileId == fileId && it.status != FileStatus.EMPTY }
            ?: return@get call.respond(HttpStatusCode.NotFound, "File not found")

        call.respond(FreeMarkerContent("schedule/editor.html", fileModel(file)))
    }

    route("/api/schedule/editor/{fileId}") {
        get {
            try {
                call.respond(scheduleService.getEditorWorkbook(call.parameters["fileId"].orEmpty()))
            } catch (_: WorkbookNotFoundException) {
                call.respond(HttpStatusCode.NotFound, ApiError("Файл расписания не найден"))
            }
        }

        put {
            if (!call.isSameOriginRequest()) {
                call.respond(HttpStatusCode.Forbidden)
                return@put
            }
            if (call.request.contentType().withoutParameters() != ContentType.Application.Json) {
                call.respond(HttpStatusCode.UnsupportedMediaType, ApiError("Ожидается запрос в формате JSON"))
                return@put
            }
            val body = call.receiveChannel().readBuffer(MAX_EDITOR_UPDATE_BYTES + 1)
            if (body.size > MAX_EDITOR_UPDATE_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ApiError("Слишком большой объём изменений"))
                return@put
            }
            try {
                val request = Json.decodeFromString<EditorUpdateRequest>(body.readString())
                call.respond(scheduleService.updateEditorWorkbook(call.parameters["fileId"].orEmpty(), request))
            } catch (_: WorkbookNotFoundException) {
                call.respond(HttpStatusCode.NotFound, ApiError("Файл расписания не найден"))
            } catch (_: WorkbookRevisionConflictException) {
                call.respond(HttpStatusCode.Conflict, ApiError("Файл уже изменился. Обновите редактор перед сохранением."))
            } catch (error: InvalidWorkbookChangesException) {
                call.respond(HttpStatusCode.BadRequest, ApiError(error.message ?: "Не удалось применить изменения"))
            } catch (_: SerializationException) {
                call.respond(HttpStatusCode.BadRequest, ApiError("Неверный формат изменений"))
            }
        }
    }

    sse("/schedule/status/sse/{fileId}") {
        heartbeat { period = 15.seconds }
        val fileId = call.parameters["fileId"].orEmpty()

        scheduleService.editorUpdates(fileId)
            .collect { state ->
                send(
                    data = templateConfiguration.renderTemplate(
                        "schedule/editor_status.html",
                        fileModel(state.file) + ("revision" to state.revision.orEmpty()),
                    ),
                    event = "StatusUpdate"
                )
            }
    }
}
