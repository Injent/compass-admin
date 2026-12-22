package ru.injent.web.route

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import ru.injent.database.ScheduleFileApprovalsTable
import ru.injent.database.ScheduleGroupsTable
import ru.injent.database.TeachersTable
import ru.injent.domain.FileStatus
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
import ru.injent.web.dto.EditorCellChange
import ru.injent.web.dto.EditorUpdateRequest
import ru.injent.web.dto.EditorWorkbook
import ru.injent.web.middleware.installAuthGuard
import java.io.ByteArrayOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class LocalScheduleEditorTest {
    @Test
    fun `uploaded workbook can be edited locally and stale revisions cannot overwrite it`() {
        val directory = createTempDirectory("schedule-editor-test-").toFile()
        try {
            val database = Database.connect("jdbc:sqlite:${directory.resolve("test.db")}", driver = "org.sqlite.JDBC")
            transaction(database) { SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable) }
            val config = AppConfig(
                GigaChatConfig("", "", 0, ""),
                CompassApiConfig("", "compass-api-key"),
                listOf(Access(Access.Role.USER, "editor", "password")),
            )
            val logger = LoggerFactory.getLogger(LocalScheduleEditorTest::class.java)
            val scheduleService = LocalScheduleService(
                directory.toPath().resolve("schedules"),
                logger,
                Dispatchers.IO,
                LegendValidator(),
                LessonValidator(),
                TeacherValidator(TeacherService(database)),
                ScheduleGroupService(database),
                ScheduleChangeTracker(database),
            )

            HttpClient(CIO).use { compassClient ->
                testApplication {
                    scheduleService.loadFiles().getOrThrow()
                    application {
                        install(ContentNegotiation) { json() }
                        install(SSE)
                        installAuthGuard(AuthService(config), scheduleApiKey = config.compassApiConfig.apiKey)
                        val scope = this
                        routing {
                            schedulePage(scheduleService, config, compassClient, scope, logger)
                            editorPage(scheduleService)
                        }
                    }
                    val authenticated = createClient {
                        defaultRequest { basicAuth("editor", "password") }
                    }
                    val uploaded = authenticated.post("/api/schedule/upload") {
                        setBody(MultiPartFormDataContent(formData {
                            append("files", workbookBytes(), Headers.build {
                                append(HttpHeaders.ContentDisposition, "filename=\"schedule.xlsx\"")
                            })
                        }))
                    }
                    assertEquals(HttpStatusCode.Accepted, uploaded.status, uploaded.bodyAsText())
                    val files = withTimeout(10.seconds) {
                        scheduleService.files.first { list -> list.any { it.status in setOf(FileStatus.VALID, FileStatus.INVALID) } }
                    }
                    val fileId = files.single().fileId
                    val editor = "/api/schedule/editor/$fileId"
                    assertEquals(HttpStatusCode.Unauthorized, client.get(editor).status)
                    val initial = authenticated.get(editor)
                    assertEquals(HttpStatusCode.OK, initial.status, initial.bodyAsText())
                    val before = Json.decodeFromString<EditorWorkbook>(initial.bodyAsText())
                    val sheet = before.sheets.single()
                    val styledCell = sheet.cells.first { it.row == 0 && it.col == 0 }
                    val style = assertNotNull(styledCell.style)
                    assertEquals("Текст\nна двух строках", styledCell.text)
                    assertEquals("Примечание из Excel", styledCell.note)
                    assertTrue(style.bold && style.wrap)
                    assertEquals("center", style.horizontalAlign)
                    assertEquals("middle", style.verticalAlign)
                    assertNotNull(style.backgroundColor)
                    assertNotNull(style.fontColor)
                    assertNotNull(style.borders?.bottom)
                    assertEquals(2, sheet.merges.single().colSpan)
                    assertTrue(sheet.rowHeights[0] > sheet.rowHeights[1])
                    assertTrue(sheet.columnWidths[0] > sheet.columnWidths[1])
                    assertFalse(sheet.cells.first { it.row == 1 && it.col == 0 }.editable)

                    val edit = EditorUpdateRequest(before.revision, listOf(EditorCellChange(0, 0, 0, "Исправлено\nи сохранено")))
                    val saved = authenticated.put(editor) {
                        contentType(ContentType.Application.Json)
                        setBody(Json.encodeToString(edit))
                    }
                    assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
                    val after = Json.decodeFromString<EditorWorkbook>(saved.bodyAsText())
                    assertNotEquals(before.revision, after.revision)
                    assertEquals("Исправлено\nи сохранено", after.sheets.single().cells.first().text)
                    val stale = authenticated.put(editor) {
                        contentType(ContentType.Application.Json)
                        setBody(Json.encodeToString(edit))
                    }
                    assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())

                    val download = authenticated.get("/schedule/download/$fileId")
                    assertEquals(HttpStatusCode.OK, download.status)
                    WorkbookFactory.create(download.body<ByteArray>().inputStream()).use { workbook ->
                        val revised = workbook.getSheetAt(0)
                        val cell = revised.getRow(0).getCell(0)
                        assertEquals("Исправлено\nи сохранено", cell.stringCellValue)
                        assertEquals("Примечание из Excel", cell.cellComment.string.string)
                        assertTrue(cell.cellStyle.wrapText)
                        assertEquals(HorizontalAlignment.CENTER, cell.cellStyle.alignment)
                        assertEquals(BorderStyle.THIN, cell.cellStyle.borderBottom)
                        assertEquals("1+2", revised.getRow(1).getCell(0).cellFormula)
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun workbookBytes(): ByteArray = XSSFWorkbook().use { workbook ->
        val sheet = workbook.createSheet("Расписание")
        val header = sheet.createRow(0)
        header.heightInPoints = 48f
        sheet.setColumnWidth(0, 30 * 256)
        val cell = header.createCell(0)
        cell.setCellValue("Текст\nна двух строках")
        cell.cellStyle = workbook.createCellStyle().apply {
            setFont(workbook.createFont().apply {
                bold = true
                color = IndexedColors.DARK_RED.index
            })
            fillForegroundColor = IndexedColors.LIGHT_YELLOW.index
            fillPattern = FillPatternType.SOLID_FOREGROUND
            borderBottom = BorderStyle.THIN
            wrapText = true
            alignment = HorizontalAlignment.CENTER
            verticalAlignment = VerticalAlignment.CENTER
        }
        cell.cellComment = sheet.createDrawingPatriarch()
            .createCellComment(workbook.creationHelper.createClientAnchor().apply {
                setCol1(1)
                setCol2(2)
                row1 = 0
                row2 = 2
            }).apply {
                string = workbook.creationHelper.createRichTextString("Примечание из Excel")
            }
        sheet.addMergedRegion(CellRangeAddress(0, 0, 0, 1))
        sheet.createRow(1).createCell(0).cellFormula = "1+2"
        ByteArrayOutputStream().use { result ->
            workbook.write(result)
            result.toByteArray()
        }
    }
}
