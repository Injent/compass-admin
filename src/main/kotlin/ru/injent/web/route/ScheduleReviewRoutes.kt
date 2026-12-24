package ru.injent.web.route

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.freemarker.FreeMarkerContent
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.serialization.json.Json
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.service.workbook.ScheduleReviewService
import ru.injent.service.workbook.WorkbookNotFoundException
import ru.injent.util.XlsContentType
import ru.injent.util.XlsxContentType
import ru.injent.util.contentDisposition
import ru.injent.web.dto.ApiError
import ru.injent.web.dto.SiteScheduleUpdate
import ru.injent.web.middleware.SITE_UPDATES_PATH
import kotlin.time.Duration.Companion.seconds

internal fun Routing.scheduleReviewPage(review: ScheduleReviewService, schedule: LocalScheduleService) {
    post(SITE_UPDATES_PATH) {
        val updates = call.receive<List<SiteScheduleUpdate>>()
        val result = try {
            review.enqueue(updates)
        } catch (error: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest, ApiError(error.message ?: "Проверьте список расписаний"))
            return@post
        }
        call.respond(if (result.errors.isEmpty()) HttpStatusCode.OK else HttpStatusCode.BadGateway, result)
    }

    get("/schedule/review") {
        call.respond(FreeMarkerContent("index.html", indexModel(call)))
    }

    get("/api/schedule/review") {
        call.respond(review.files.value)
    }

    sse("/api/schedule/review/events") {
        heartbeat { period = 15.seconds }
        review.files.collect { files -> send(data = Json.encodeToString(files), event = "review") }
    }

    get("/api/schedule/review/{id}/download") {
        val file = call.parameters["id"]?.toLongOrNull()?.let { review.download(it) }
        if (file == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        call.response.header(HttpHeaders.ContentDisposition, contentDisposition("${file.name}.${file.extension}"))
        call.respondBytes(file.content, if (file.extension == "xls") XlsContentType else XlsxContentType)
    }

    post("/api/schedule/review/{id}/reject") {
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null || !review.reject(id)) {
            call.respond(HttpStatusCode.NotFound, ApiError("Файл уже снят с рассмотрения"))
            return@post
        }
        call.respond(HttpStatusCode.NoContent)
    }

    post("/api/schedule/review/{id}/accept") {
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null) {
            call.respond(HttpStatusCode.NotFound, ApiError("Файл не найден"))
            return@post
        }
        call.acceptSiteSchedules(schedule, review, id)
    }

    post("/api/schedule/review/accept-all") {
        call.acceptSiteSchedules(schedule, review)
    }
}

private suspend fun ApplicationCall.acceptSiteSchedules(
    schedule: LocalScheduleService,
    review: ScheduleReviewService,
    id: Long? = null,
) {
    if (!schedule.filesLoaded.value) {
        respond(HttpStatusCode.ServiceUnavailable, ApiError("Расписание ещё загружается"))
        return
    }
    val errors = try {
        review.accept(id)
    } catch (error: WorkbookNotFoundException) {
        respond(HttpStatusCode.NotFound, ApiError("Файл уже снят с рассмотрения"))
        return
    }
    if (errors.isEmpty()) respond(HttpStatusCode.NoContent)
    else respond(HttpStatusCode.UnprocessableEntity, ApiError(errors.joinToString(". ")))
}
