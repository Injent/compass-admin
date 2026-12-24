package ru.injent.web.route

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.FailToConnectException
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.InputProvider
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.content.MultiPartData
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.util.logging.Logger
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.streams.asInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import ru.injent.domain.FileStatus
import ru.injent.domain.ScheduleFile
import ru.injent.service.config.AppConfig
import ru.injent.service.config.CompassApiConfig
import ru.injent.service.workbook.InvalidScheduleWorkbookException
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.service.workbook.MAX_INPUT_BYTES
import ru.injent.util.XlsxContentType
import ru.injent.util.ensureXlsxExtension
import ru.injent.util.hasSpreadsheetExtension
import ru.injent.util.multipartFileDisposition
import ru.injent.util.removeSpreadsheetExtension
import ru.injent.util.toLogText
import ru.injent.web.dto.CompassApiResponse
import ru.injent.web.dto.ScheduleApprovalState
import ru.injent.web.dto.ScheduleApprovalStatus
import ru.injent.web.dto.UploadResult
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val REMOVE_GROUPS_RETRY_COUNT = 3
private const val REMOVE_GROUPS_MAX_ATTEMPTS = REMOVE_GROUPS_RETRY_COUNT + 1
private val REMOVE_GROUPS_RETRY_DELAY = 10.minutes
private const val SCHEDULE_SEND_MAX_ATTEMPTS = 3
private val SCHEDULE_SEND_RETRY_DELAY = 5.seconds

/**
 * Обработчик отправки согласованного расписания на внешний API Compass.
 */
suspend fun sendApprovedScheduleFiles(
    scheduleService: LocalScheduleService,
    appConfig: AppConfig,
    httpClient: HttpClient,
    approvalState: MutableStateFlow<ScheduleApprovalState>,
    logger: Logger,
    sendAllFiles: Boolean = false,
) {
    try {
        logger.info("Schedule submission started")
        require(scheduleService.filesLoaded.value) { "Расписание ещё загружается" }
        scheduleService.refreshScheduleGroups().getOrThrow()
        val files = scheduleService.files.value
            .filter { file -> file.status != FileStatus.EMPTY }

        val conflictGroups = files
            .flatMap(ScheduleFile::conflictGroups)
            .distinct()
            .sorted()
        require(conflictGroups.isEmpty()) {
            "Конфликтующие группы: ${conflictGroups.joinToString(", ")}"
        }
        require(files.all { file -> file.status == FileStatus.VALID }) {
            "Все файлы должны быть проверены без ошибок"
        }
        val groupsToRemove = scheduleService.groupsToRemove()
        val filesToSend = if (sendAllFiles) files else files.filter(ScheduleFile::hasChanges)

        approvalState.value = ScheduleApprovalState.running(10)

        var scheduleResponse: CompassApiResponse? = null
        if (filesToSend.isNotEmpty()) {
            scheduleResponse = scheduleService.withXlsxExports(filesToSend.map { it.fileId }) { exports ->
                sendScheduleWithRetry(appConfig, httpClient, filesToSend, exports)
            }
        }

        var removedGroupsResponse: CompassApiResponse? = null
        if (groupsToRemove.isNotEmpty()) {
            approvalState.value = ScheduleApprovalState.running(80)
            removedGroupsResponse = sendRemovedGroupsWithRetry(
                appConfig = appConfig,
                httpClient = httpClient,
                normalizedGroupNames = groupsToRemove,
            )
            scheduleService.deleteSyncedGroups(groupsToRemove)
        }

        scheduleService.markScheduleApproved(filesToSend, files.mapTo(mutableSetOf(), ScheduleFile::fileId))

        val removedGroupsText = groupsToRemove
            .takeIf(List<String>::isNotEmpty)
            ?.joinToString(", ")
            ?: "нет"
        logger.info(
            "Schedule submission completed: filesSent=${filesToSend.size}, " +
                "removedGroups=$removedGroupsText, " +
                "uploadNewSchedules=${scheduleResponse?.toLogText() ?: "not requested (no files to send)"}, " +
                "removeGroups=${removedGroupsResponse?.toLogText() ?: "not requested"}"
        )
        approvalState.value = ScheduleApprovalState(
            status = ScheduleApprovalStatus.SUCCESS,
            progress = 100,
            message = if (filesToSend.isEmpty() && groupsToRemove.isEmpty()) "Нет изменений для отправки" else "Расписание отправлено: файлов ${filesToSend.size}"
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        logger.error("Schedule submission failed", error)
        approvalState.value = ScheduleApprovalState(
            status = ScheduleApprovalStatus.ERROR,
            progress = approvalState.value.progress,
            message = error.message ?: "Отправка расписания прервана"
        )
    }
}

private suspend fun sendScheduleWithRetry(
    appConfig: AppConfig,
    httpClient: HttpClient,
    files: List<ScheduleFile>,
    exports: Map<String, Path>,
): CompassApiResponse {
    val response = retryCompassConnection(SCHEDULE_SEND_MAX_ATTEMPTS, SCHEDULE_SEND_RETRY_DELAY) {
        httpClient.post(appConfig.compassApiConfig.approveScheduleUrl()) {
            expectSuccess = false
            header(HttpHeaders.Authorization, "Bearer ${appConfig.compassApiConfig.apiKey}")
            timeout {
                // Сервер обрабатывает расписание до 15 минут; оставляем запас на передачу файлов.
                requestTimeoutMillis = 20.minutes.inWholeMilliseconds
                socketTimeoutMillis = 20.minutes.inWholeMilliseconds
                connectTimeoutMillis = 10_000
            }
            setBody(
                MultiPartFormDataContent(
                    formData {
                        files.forEach { file ->
                            val fileName = file.name.ensureXlsxExtension()
                            append(
                                "files",
                                InputProvider {
                                    Files.newInputStream(exports.getValue(file.fileId)).asInput()
                                },
                                Headers.build {
                                    append(HttpHeaders.ContentDisposition, multipartFileDisposition("files", fileName))
                                    append(HttpHeaders.ContentType, XlsxContentType.toString())
                                }
                            )
                        }
                    }
                )
            )
        }
    }
    val body = response.bodyAsText()
    if (response.status.value !in 200..299) {
        error(compassError("Не удалось отправить расписание", response.status, body))
    }
    return CompassApiResponse(response.status, body)
}

private suspend fun sendRemovedGroupsWithRetry(
    appConfig: AppConfig,
    httpClient: HttpClient,
    normalizedGroupNames: List<String>,
): CompassApiResponse {
    val response = retryCompassConnection(REMOVE_GROUPS_MAX_ATTEMPTS, REMOVE_GROUPS_RETRY_DELAY) {
        httpClient.post(appConfig.compassApiConfig.removeGroupsUrl()) {
            expectSuccess = false
            header(HttpHeaders.Authorization, "Bearer ${appConfig.compassApiConfig.apiKey}")
            contentType(ContentType.Application.Json)
            setBody(normalizedGroupNames)
        }
    }
    val body = response.bodyAsText()
    if (response.status != HttpStatusCode.OK) {
        error(compassError("Не удалось удалить группы в Compass", response.status, body))
    }
    return CompassApiResponse(response.status, body)
}

private suspend fun retryCompassConnection(
    maxAttempts: Int,
    retryDelay: Duration,
    request: suspend () -> HttpResponse,
): HttpResponse {
    for (attempt in 1 until maxAttempts) {
        try {
            return request()
        } catch (error: Exception) {
            when (error) {
                is ConnectTimeoutException, is FailToConnectException, is ConnectException,
                is NoRouteToHostException, is UnknownHostException, is UnresolvedAddressException -> delay(retryDelay)
                else -> throw error
            }
        }
    }
    return request()
}

private fun compassError(action: String, status: HttpStatusCode, body: String): String {
    val detail = try {
        (Json.parseToJsonElement(body) as? JsonObject)?.get("detail")
    } catch (_: IllegalArgumentException) {
        null
    }
    val message = when (detail) {
        null, JsonNull -> null
        is JsonPrimitive -> detail.content
        else -> detail.toString()
    }
    if (!message.isNullOrBlank()) return message

    val responseText = body.takeIf(String::isNotBlank)?.let { ", ${it.toLogText()}" }.orEmpty()
    return "$action (HTTP ${status.value})$responseText"
}

internal data class PendingScheduleFile(val name: String, val content: File)

internal class ScheduleFileTooLargeException : IllegalArgumentException("Размер файла должен быть не больше 50 МБ")

internal suspend fun receiveScheduleFiles(multipart: MultiPartData): List<PendingScheduleFile> {
    val files = mutableListOf<PendingScheduleFile>()
    try {
        multipart.forEachPart { part ->
            try {
                if (part is PartData.FileItem) {
                    val name = part.originalFileName.orEmpty().substringAfterLast('/').substringAfterLast('\\')
                    val file = File.createTempFile("schedule-upload-", ".tmp")
                    files += PendingScheduleFile(name, file)
                    withContext(Dispatchers.IO) {
                        part.provider().toInputStream().use { input ->
                            file.outputStream().use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                var total = 0L
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    if (total > MAX_INPUT_BYTES) throw ScheduleFileTooLargeException()
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                }
            } finally {
                part.release()
            }
        }
        return files
    } catch (error: Throwable) {
        files.forEach { it.content.delete() }
        throw error
    }
}

internal suspend fun uploadScheduleFiles(
    scheduleService: LocalScheduleService,
    files: List<PendingScheduleFile>,
): UploadResult {
    val errors = mutableListOf<String>()
    for (file in files) {
        val name = file.name.removeSpreadsheetExtension()
        if (!file.name.hasSpreadsheetExtension() || name.isBlank()) {
            errors += "Поддерживаются файлы XLS и XLSX"
            continue
        }
        try {
            scheduleService.upload(name, file.content.toPath())
        } catch (error: InvalidScheduleWorkbookException) {
            errors += error.message.orEmpty()
        }
    }
    return UploadResult(error = errors.distinct().joinToString("\n").takeIf(String::isNotEmpty))
}

private fun CompassApiResponse.toLogText(): String =
    "status=${status.value}, response=${body.toLogText()}"

private fun CompassApiConfig.approveScheduleUrl(): String =
    host.trimEnd('/') + "/uploadNewSchedules"

private fun CompassApiConfig.removeGroupsUrl(): String =
    host.trimEnd('/') + "/removeGroups"
