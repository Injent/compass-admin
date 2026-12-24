package ru.injent.service.workbook

import io.ktor.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import ru.injent.database.ScheduleReviewTable
import ru.injent.util.formatScheduleDate
import ru.injent.util.removeSpreadsheetExtension
import ru.injent.web.dto.ScheduleReviewFile
import ru.injent.web.dto.SiteScheduleUpdate
import ru.injent.web.dto.SiteUpdatesResult
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Instant

internal class ScheduleReviewService(
    private val database: Database,
    private val scheduleService: LocalScheduleService,
    private val logger: Logger,
    private val download: (URI) -> ByteArray = ::downloadSiteSchedule,
) {
    private val queueLock = Mutex()
    private val pending = MutableStateFlow(readQueue())
    val files = pending.asStateFlow()

    suspend fun enqueue(updates: List<SiteScheduleUpdate>): SiteUpdatesResult {
        val sources = updates.map { update ->
            val name = update.name.trim().removeSpreadsheetExtension().trim()
            require(name.isNotEmpty()) { "Укажите имя файла расписания" }
            val uri = runCatching { URI(update.url) }.getOrNull()
            require(uri?.scheme.equals("https", ignoreCase = true) &&
                uri?.host?.lowercase() in siteScheduleHosts &&
                uri?.port in setOf(-1, 443) && uri?.userInfo == null && uri?.fragment == null
            ) { "Укажите HTTPS-ссылку на файл с сайта расписаний" }
            name to requireNotNull(uri)
        }.distinct()

        var added = 0
        val errors = mutableListOf<String>()
        for ((name, uri) in sources) {
            val stored = try {
                withContext(Dispatchers.IO) {
                    val content = download(uri)
                    val extension = withTemporaryWorkbook(content) { path ->
                        val extension = inspectUpload(path)
                        openWorkbook(path).use { workbook ->
                            require(workbook.excelExtension() == extension && workbook.numberOfSheets > 0) {
                                "Поддерживаются файлы XLS и XLSX"
                            }
                        }
                        extension
                    }
                    val fingerprint = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
                    updateQueue {
                        transaction(database) {
                            ScheduleReviewTable.insertIgnore {
                                it[ScheduleReviewTable.name] = name
                                it[sourceUrl] = uri.toASCIIString()
                                it[createdAt] = Clock.System.now().toEpochMilliseconds()
                                it[ScheduleReviewTable.extension] = extension
                                it[ScheduleReviewTable.fingerprint] = fingerprint
                                it[ScheduleReviewTable.content] = ExposedBlob(content)
                            }.insertedCount > 0
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("Unable to queue site schedule", error)
                errors += "Не удалось получить Excel «$name»"
                false
            }
            if (stored) added++
        }
        return SiteUpdatesResult(added, errors)
    }

    suspend fun download(id: Long): ReviewDownload? = withContext(Dispatchers.IO) { readContent(id) }

    suspend fun reject(id: Long): Boolean = updateQueue { delete(id) }

    suspend fun accept(id: Long? = null): List<String> = updateQueue {
        val selection = if (id == null) pending.value.asReversed() else {
            listOf(pending.value.firstOrNull { it.id == id } ?: throw WorkbookNotFoundException())
        }
        selection.mapNotNull { file ->
            try {
                val workbook = readContent(file.id) ?: throw WorkbookNotFoundException()
                withContext(NonCancellable) {
                    withTemporaryWorkbook(workbook.content) { path -> scheduleService.upload(file.name, path) }
                    delete(file.id)
                }
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: InvalidScheduleWorkbookException) {
                error.message
            } catch (error: Exception) {
                logger.error("Unable to accept site schedule ${file.id}", error)
                "Не удалось принять «${file.name}»"
            }
        }
    }

    private suspend fun <T> updateQueue(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        queueLock.withLock {
            try {
                block()
            } finally {
                pending.value = readQueue()
            }
        }
    }

    private fun readQueue() = transaction(database) {
        with(ScheduleReviewTable) {
            select(id, name, createdAt).orderBy(id to SortOrder.DESC).map {
                val created = it[createdAt]
                ScheduleReviewFile(it[id], it[name], Instant.fromEpochMilliseconds(created).formatScheduleDate(), created)
            }
        }
    }

    private fun readContent(fileId: Long) = transaction(database) {
        with(ScheduleReviewTable) {
            select(name, extension, content).where { id eq fileId }.singleOrNull()?.let {
                ReviewDownload(it[name], it[extension], it[content].bytes)
            }
        }
    }

    private fun delete(fileId: Long) = transaction(database) {
        ScheduleReviewTable.deleteWhere { id eq fileId } > 0
    }
}

internal data class ReviewDownload(val name: String, val extension: String, val content: ByteArray)

private val siteScheduleHosts = System.getenv("COMPASS_SCHEDULE_SOURCE_HOSTS")
    ?.split(',')?.map { it.trim().lowercase() }?.filter(String::isNotEmpty)?.toSet()
    ?: setOf("bgitu.ru", "www.bgitu.ru")

private suspend fun <T> withTemporaryWorkbook(content: ByteArray, block: suspend (Path) -> T): T {
    val path = Files.createTempFile("schedule-review-", ".tmp")
    try {
        Files.write(path, content)
        return block(path)
    } finally {
        Files.deleteIfExists(path)
    }
}

private fun downloadSiteSchedule(uri: URI): ByteArray {
    val connection = uri.toURL().openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        check(connection.responseCode == HttpURLConnection.HTTP_OK) { "HTTP ${connection.responseCode}" }
        require(connection.contentLengthLong <= MAX_INPUT_BYTES) { "Размер файла должен быть не больше 50 МБ" }
        return connection.inputStream.use { it.readNBytes(MAX_INPUT_BYTES.toInt() + 1) }
    } finally {
        connection.disconnect()
    }
}
