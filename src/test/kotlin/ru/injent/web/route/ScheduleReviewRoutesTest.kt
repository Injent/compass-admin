package ru.injent.web.route

import freemarker.cache.FileTemplateLoader
import io.ktor.client.call.body
import io.ktor.client.request.basicAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.freemarker.FreeMarker
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import ru.injent.database.ScheduleFileApprovalsTable
import ru.injent.database.ScheduleGroupsTable
import ru.injent.database.ScheduleReviewTable
import ru.injent.database.TeachersTable
import ru.injent.service.ScheduleChangeTracker
import ru.injent.service.ScheduleGroupService
import ru.injent.service.auth.AuthService
import ru.injent.service.config.Access
import ru.injent.service.config.AppConfig
import ru.injent.service.config.CompassApiConfig
import ru.injent.service.config.GigaChatConfig
import ru.injent.service.teacher.TeacherService
import ru.injent.service.validator.LegendValidator
import ru.injent.service.validator.LessonValidator
import ru.injent.service.validator.TeacherValidator
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.service.workbook.ScheduleReviewService
import ru.injent.util.XlsContentType
import ru.injent.web.dto.ScheduleReviewFile
import ru.injent.web.dto.SiteScheduleUpdate
import ru.injent.web.dto.SiteUpdatesResult
import ru.injent.web.middleware.installAuthGuard
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScheduleReviewRoutesTest {
    @Test
    fun `site updates require a key and both Excel formats can be reviewed and moved`() = testApplication {
        val directory = createTempDirectory("schedule-review-test-").toFile()
        try {
            val database = Database.connect("jdbc:sqlite:${directory.resolve("test.db")}", driver = "org.sqlite.JDBC")
            transaction(database) {
                SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable, ScheduleReviewTable)
            }
            val config = AppConfig(
                GigaChatConfig("", "", 0, ""),
                CompassApiConfig("", "compass-api-key"),
                Access.Role.entries.map { Access(it, it.name, "password") },
            )
            val logger = LoggerFactory.getLogger(javaClass)
            val schedule = LocalScheduleService(
                directory.toPath().resolve("schedules"), logger, Dispatchers.IO,
                LegendValidator(), LessonValidator(), TeacherValidator(TeacherService(database)),
                ScheduleGroupService(database), ScheduleChangeTracker(database),
            )
            schedule.loadFiles().getOrThrow()
            val xls = workbookBytes(HSSFWorkbook())
            val xlsx = workbookBytes(XSSFWorkbook())
            val review = ScheduleReviewService(database, schedule, logger) { uri ->
                if (uri.path.endsWith(".xls")) xls else xlsx
            }
            application {
                install(ContentNegotiation) { json() }
                install(FreeMarker) { templateLoader = FileTemplateLoader(File("templates")) }
                install(SSE)
                installAuthGuard(AuthService(config), config.compassApiConfig.apiKey)
                routing { scheduleReviewPage(review, schedule) }
            }
            val updates = listOf(
                SiteScheduleUpdate("Первый курс", "https://bgitu.ru/files/schedule.xls"),
                SiteScheduleUpdate("Второй курс", "https://bgitu.ru/files/schedule.xlsx"),
                SiteScheduleUpdate("Третий курс", "https://bgitu.ru/files/third.xlsx"),
                SiteScheduleUpdate("Четвёртый курс", "https://bgitu.ru/files/fourth.xlsx"),
            )
            suspend fun ingest(key: String) = client.post("/api/siteUpdates") {
                header("X-Api-Key", key)
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(updates))
            }

            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/siteUpdates") { basicAuth("SUPERUSER", "password") }.status)
            assertEquals(HttpStatusCode.Unauthorized, ingest("wrong-key").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/schedule/review").status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/schedule/review") { basicAuth("PROFKOM", "password") }.status)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/schedule/review/accept-all") { basicAuth("PROFKOM", "password") }.status)
            assertEquals(HttpStatusCode.OK, client.get("/schedule/review") { basicAuth("USER", "password") }.status)

            val received = ingest(config.compassApiConfig.apiKey)
            assertEquals(HttpStatusCode.OK, received.status, received.bodyAsText())
            assertEquals(4, Json.decodeFromString<SiteUpdatesResult>(received.bodyAsText()).added)
            assertEquals(0, Json.decodeFromString<SiteUpdatesResult>(ingest(config.compassApiConfig.apiKey).bodyAsText()).added)
            val queue = client.get("/api/schedule/review") { basicAuth("USER", "password") }
            val files = Json.decodeFromString<List<ScheduleReviewFile>>(queue.bodyAsText())
            assertEquals(4, files.size)
            assertEquals(files, ScheduleReviewService(database, schedule, logger).files.value)
            assertTrue(schedule.files.value.isEmpty())

            val first = files.single { it.name == "Первый курс" }
            val download = client.get("/api/schedule/review/${first.id}/download") { basicAuth("USER", "password") }
            assertEquals(XlsContentType, download.contentType())
            assertContentEquals(xls, download.body<ByteArray>())
            val rejected = files.single { it.name == "Четвёртый курс" }
            assertEquals(HttpStatusCode.NoContent, client.post("/api/schedule/review/${rejected.id}/reject") { basicAuth("USER", "password") }.status)
            assertEquals(HttpStatusCode.NoContent, client.post("/api/schedule/review/${first.id}/accept") { basicAuth("USER", "password") }.status)
            assertEquals(listOf("Первый курс"), schedule.files.value.map { it.name })
            assertEquals(setOf("Второй курс", "Третий курс"), review.files.value.map { it.name }.toSet())
            assertEquals(HttpStatusCode.NoContent, client.post("/api/schedule/review/accept-all") { basicAuth("USER", "password") }.status)
            assertTrue(review.files.value.isEmpty())
            assertEquals(setOf("Первый курс", "Второй курс", "Третий курс"), schedule.files.value.map { it.name }.toSet())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun workbookBytes(workbook: Workbook): ByteArray = workbook.use {
        it.createSheet("Расписание").createRow(0).createCell(0).setCellValue("Расписание")
        ByteArrayOutputStream().also(it::write).toByteArray()
    }
}
