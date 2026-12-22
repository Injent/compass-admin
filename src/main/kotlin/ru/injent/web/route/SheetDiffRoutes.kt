package ru.injent.web.route

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.freemarker.FreeMarkerContent
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.injent.domain.FileStatus
import ru.injent.service.workbook.InvalidScheduleWorkbookException
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.service.workbook.MAX_INPUT_BYTES
import ru.injent.service.workbook.WorkbookNotFoundException
import ru.injent.util.XlsxContentType
import ru.injent.util.contentDisposition
import ru.injent.util.hasSpreadsheetExtension
import java.nio.file.Files

fun Routing.sheetDiffPage(scheduleService: LocalScheduleService) {
    get("/sheetdiff") {
        call.respond(FreeMarkerContent("index.html", indexModel(call)))
    }
    post("/api/sheetdiff/{fileId}") {
        val file = scheduleService.files.value.firstOrNull {
            it.fileId == call.parameters["fileId"] && it.status != FileStatus.EMPTY
        }
        if (file == null) {
            call.respond(HttpStatusCode.NotFound, mapOf("error" to "Активный файл не найден"))
            return@post
        }
        val uploads = try {
            receiveScheduleFiles(call.receiveMultipart())
        } catch (error: ScheduleFileTooLargeException) {
            call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to error.message))
            return@post
        }
        try {
            val upload = uploads.singleOrNull()
            if (upload == null || !upload.name.hasSpreadsheetExtension() || upload.content.length() > MAX_INPUT_BYTES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Выберите один файл XLSX или XLS размером до 50 МБ"))
                return@post
            }
            val result = withContext(Dispatchers.IO) { Files.createTempFile("schedule-diff-", ".xlsx") }
            try {
                scheduleService.compare(file.fileId, upload.content.toPath(), result)
                call.response.header(HttpHeaders.ContentDisposition, contentDisposition("Сравнение ${file.name}.xlsx"))
                call.respondOutputStream(XlsxContentType) {
                    val output = this
                    withContext(Dispatchers.IO) { Files.copy(result, output) }
                }
            } finally {
                Files.deleteIfExists(result)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: WorkbookNotFoundException) {
            call.respond(HttpStatusCode.NotFound, mapOf("error" to "Активный файл не найден"))
        } catch (error: InvalidScheduleWorkbookException) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Не удалось прочитать Excel: файл повреждён, пуст или защищён паролем"))
        } catch (error: Exception) {
            call.application.environment.log.error("Sheet comparison failed", error)
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Не удалось сравнить файлы. Попробуйте снова."))
        } finally {
            uploads.forEach { it.content.delete() }
        }
    }
}
