package ru.injent.web.route

import io.ktor.client.HttpClient
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.freemarker.FreeMarkerContent
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.sse.sse
import io.ktor.server.sse.heartbeat
import io.ktor.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import ru.injent.domain.FileStatus
import ru.injent.domain.ScheduleFile
import ru.injent.service.config.AppConfig
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.util.XlsxContentType
import ru.injent.util.ZipContentType
import ru.injent.util.contentDisposition
import ru.injent.util.ensureXlsxExtension
import ru.injent.util.scheduleArchiveFileName
import ru.injent.util.withInvalidPrefix
import ru.injent.web.dto.ApiError
import ru.injent.web.dto.DeleteScheduleRequest
import ru.injent.web.dto.ScheduleApprovalPreview
import ru.injent.web.dto.ScheduleApprovalState
import ru.injent.web.dto.ScheduleApprovalStatus
import ru.injent.web.dto.ScheduleUploadState
import ru.injent.web.dto.scheduleView
import kotlin.time.Duration.Companion.seconds

/**
 * Маршруты API расписания (загрузка, удаление, сброс, публикация и скачивание).
 */
fun Routing.schedulePage(
    scheduleService: LocalScheduleService,
    appConfig: AppConfig,
    httpClient: HttpClient,
    applicationScope: CoroutineScope,
    logger: Logger,
) {
    sheetDiffPage(scheduleService)
    val uploadState = MutableStateFlow(ScheduleUploadState())
    val approvalState = MutableStateFlow(ScheduleApprovalState.idle())

    get("/api/schedule") {
        call.respond(
            scheduleView(
                files = scheduleService.files.value,
                upload = uploadState.value,
                filter = call.scheduleFilter,
                filesLoaded = scheduleService.filesLoaded.value,
                validationProgress = scheduleService.processingProgress,
            )
        )
    }

    post("/api/schedule/upload") {
        val previous = uploadState.value
        if (previous.running || !uploadState.compareAndSet(previous, ScheduleUploadState(running = true))) {
            call.respond(HttpStatusCode.Conflict, mapOf("error" to "Загрузка файлов уже выполняется"))
            return@post
        }
        val files = try {
            receiveScheduleFiles(call.receiveMultipart())
        } catch (error: ScheduleFileTooLargeException) {
            uploadState.value = ScheduleUploadState(error = error.message)
            call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to error.message))
            return@post
        } catch (error: Throwable) {
            uploadState.value = ScheduleUploadState(error = "Не удалось принять файлы")
            throw error
        }
        val job = applicationScope.launch {
            try {
                val result = uploadScheduleFiles(scheduleService, files)
                uploadState.value = ScheduleUploadState(error = result.error)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logger.error("Schedule upload failed", error)
                uploadState.value = ScheduleUploadState(error = error.message ?: "Не удалось загрузить файлы")
            }
        }
        job.invokeOnCompletion { files.forEach { it.content.delete() } }
        call.respond(HttpStatusCode.Accepted, scheduleView(
            files = scheduleService.files.value,
            upload = uploadState.value,
            filter = call.scheduleFilter,
            filesLoaded = scheduleService.filesLoaded.value,
            validationProgress = scheduleService.processingProgress,
        ))
    }

    post("/api/schedule/delete") {
        val requestedIds = call.receive<DeleteScheduleRequest>().ids.distinct()
        if (requestedIds.isNotEmpty() && !scheduleService.filesLoaded.value) {
            val loaded = withTimeoutOrNull(10.seconds) { scheduleService.filesLoaded.first { it } }
            if (loaded == null) {
                call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Расписание ещё загружается"))
                return@post
            }
        }
        val existingIds = scheduleService.files.value.map(ScheduleFile::fileId).toSet()
        val fileIds = requestedIds.filter(existingIds::contains)
        val error = if (fileIds.isEmpty()) {
            "Выберите файлы для удаления"
        } else {
            scheduleService.freeFiles(fileIds).exceptionOrNull()?.message
        }
        call.respond(
            status = if (error == null) HttpStatusCode.OK else HttpStatusCode.BadRequest,
            message = scheduleView(
                files = scheduleService.files.value,
                upload = uploadState.value,
                error = error,
                filter = call.scheduleFilter,
                filesLoaded = scheduleService.filesLoaded.value,
                validationProgress = scheduleService.processingProgress,
            )
        )
    }

    post("/api/schedule/restore/{fileId}") {
        val fileId = call.parameters["fileId"].orEmpty()
        val existingFile = scheduleService.files.value.firstOrNull { it.fileId == fileId }
        val error = when {
            existingFile == null -> "Файл не найден"
            existingFile.status != FileStatus.EMPTY -> "Файл уже восстановлен"
            else -> runCatching { scheduleService.restore(fileId).getOrThrow() }.exceptionOrNull()?.message
        }
        call.respond(
            status = if (error == null) HttpStatusCode.OK else HttpStatusCode.BadRequest,
            message = scheduleView(
                files = scheduleService.files.value,
                upload = uploadState.value,
                error = error,
                filter = call.scheduleFilter,
                filesLoaded = scheduleService.filesLoaded.value,
                validationProgress = scheduleService.processingProgress,
            )
        )
    }

    sse("/api/schedule/events") {
        heartbeat { period = 15.seconds }
        scheduleService.scheduleUpdates
            .onStart { emit(scheduleService.files.value) }
            .combine(uploadState) { files, upload -> files to upload }
            .collect { (files, upload) ->
                send(
                    data = Json.encodeToString(
                        scheduleView(files, upload = upload, filter = call.scheduleFilter, filesLoaded = scheduleService.filesLoaded.value, validationProgress = scheduleService.processingProgress)
                    ),
                    event = "schedule"
                )
            }
    }

    get("/api/schedule/approve/preview") {
        val files = scheduleService.files.value.filter { it.status != FileStatus.EMPTY }
        call.respond(
            ScheduleApprovalPreview(
                groupsToRemove = scheduleService.groupsToRemove(),
                duplicateGroups = files.flatMap(ScheduleFile::conflictGroups).distinct().sorted(),
            )
        )
    }

    post("/api/schedule/approve") {
        if (uploadState.value.running) {
            call.respond(HttpStatusCode.Conflict, mapOf("error" to "Дождитесь загрузки файлов"))
            return@post
        }
        if (approvalState.value.status != ScheduleApprovalStatus.IDLE &&
            approvalState.value.status != ScheduleApprovalStatus.ERROR
        ) {
            call.respond(HttpStatusCode.Accepted)
            return@post
        }

        val sendAllFiles = call.request.queryParameters["sendAllFiles"] == "true"
        approvalState.value = ScheduleApprovalState(ScheduleApprovalStatus.RUNNING, 0, "Файлы отправляются")
        applicationScope.launch {
            scheduleService.withScheduleOperation {
                sendApprovedScheduleFiles(scheduleService, appConfig, httpClient, approvalState, logger, sendAllFiles)
            }
            if (approvalState.value.status == ScheduleApprovalStatus.SUCCESS) {
                delay(5.seconds)
                if (approvalState.value.status == ScheduleApprovalStatus.SUCCESS) {
                    approvalState.value = ScheduleApprovalState.idle()
                }
            }
        }
        call.respond(HttpStatusCode.Accepted)
    }

    sse("/api/schedule/approve/events") {
        heartbeat { period = 15.seconds }
        approvalState.collect { state ->
            send(data = Json.encodeToString(state), event = "approval")
        }
    }

    get("/schedule") {
        call.respond(FreeMarkerContent("index.html", indexModel(call)))
    }

    get("/schedule/download") {
        val files = scheduleService.files.value
            .filter { file -> file.status != FileStatus.EMPTY }

        if (files.isEmpty()) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }

        call.response.header(
            HttpHeaders.ContentDisposition,
            contentDisposition(scheduleArchiveFileName())
        )
        call.respondOutputStream(ZipContentType) {
            scheduleService.exportAsZipTo(
                files.associate { file ->
                    file.fileId to file.name.withInvalidPrefix(file.status).ensureXlsxExtension()
                },
                this
            ).getOrThrow()
        }
    }

    get("/schedule/download/{fileId}") {
        val fileId = call.parameters["fileId"].orEmpty()
        val file = scheduleService.files.value.firstOrNull { file -> file.fileId == fileId }

        if (file == null || file.status == FileStatus.EMPTY) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }

        call.response.header(
            HttpHeaders.ContentDisposition,
            contentDisposition(file.name.ensureXlsxExtension())
        )
        call.respondOutputStream(XlsxContentType) {
            scheduleService.exportAsXlsxTo(fileId, this).getOrThrow()
        }
    }
}

private val ApplicationCall.scheduleFilter: String
    get() = request.queryParameters["f"] ?: request.queryParameters["filter"] ?: "all"
