package ru.injent.web.route

import freemarker.cache.FileTemplateLoader
import freemarker.template.Configuration
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE as ClientSSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFColor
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
import ru.injent.service.validator.UNKNOWN_TEACHER_MESSAGE
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.web.dto.DeleteScheduleRequest
import ru.injent.web.dto.EditorCellChange
import ru.injent.web.dto.EditorUpdateRequest
import ru.injent.web.dto.EditorWorkbook
import ru.injent.web.dto.ScheduleApprovalState
import ru.injent.web.dto.ScheduleApprovalStatus
import ru.injent.web.dto.ScheduleView
import ru.injent.web.dto.TeacherInput
import ru.injent.web.middleware.installAuthGuard
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class LocalScheduleEditorTest {
    private val templates = Configuration(Configuration.VERSION_2_3_32).apply {
        templateLoader = FileTemplateLoader(File("templates"))
        defaultEncoding = "UTF-8"
    }

    @Test
    fun `renaming duplicate groups clears old Excel warnings and updates other editors`() = runBlocking {
        val directory = createTempDirectory("schedule-group-conflict-test-").toFile()
        try {
            val database = Database.connect("jdbc:sqlite:${directory.resolve("test.db")}", driver = "org.sqlite.JDBC")
            transaction(database) { SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable) }
            val service = LocalScheduleService(
                directory.toPath().resolve("schedules"), LoggerFactory.getLogger(javaClass), Dispatchers.IO,
                LegendValidator(), LessonValidator(), TeacherValidator(TeacherService(database)),
                ScheduleGroupService(database), ScheduleChangeTracker(database),
            )
            service.loadFiles().getOrThrow()

            val group = "ПРИ-101"
            val conflictPrefix = "Такая группа уже есть в файле "
            suspend fun upload(name: String, note: String): String {
                val file = directory.resolve("$name.xlsx")
                file.writeBytes(workbookWithLesson(group, "Математика", note))
                service.upload(name, file.toPath())
                return service.files.value.single { it.name == name }.fileId
            }
            fun EditorWorkbook.header() = sheets.single().cells.single { it.row == 1 && it.col == 3 }
            suspend fun rename(id: String, name: String) = service.updateEditorWorkbook(id, EditorUpdateRequest(
                service.getEditorWorkbook(id).revision, listOf(EditorCellChange(0, 1, 3, name)),
            )).header()

            val first = upload("Первое", conflictPrefix + "Второе")
            val second = upload("Второе", conflictPrefix + "Первое")
            val third = upload("Третье", "Обычное примечание")
            val conflict = service.getEditorWorkbook(first).header()
            assertEquals(conflictPrefix + "Второе, Третье", conflict.error)
            assertNull(conflict.note)
            assertNull(conflict.style?.backgroundColor)

            withTimeout(10.seconds) {
                val subscribed = CompletableDeferred<Unit>()
                val refreshed = async {
                    service.editorFileUpdates(first).onEach { subscribed.complete(Unit) }.drop(1).first()
                }
                subscribed.await()
                val renamed = rename(second, "ПРИ-102")
                assertNull(renamed.error)
                assertNull(renamed.note)
                assertNull(renamed.style?.backgroundColor)
                assertEquals(listOf(group), refreshed.await().conflictGroups)
                assertEquals(conflictPrefix + "Третье", service.getEditorWorkbook(first).header().error)
            }

            val renamed = rename(third, "ПРИ-103")
            assertNull(renamed.error)
            assertEquals("Обычное примечание", renamed.note)
            assertEquals("#f4c6c3", renamed.style?.backgroundColor)
            val cleared = service.getEditorWorkbook(first).header()
            assertNull(cleared.error)
            assertNull(cleared.note)
            assertNull(cleared.style?.backgroundColor)
            assertTrue(service.files.value.all { it.conflictGroups.isEmpty() })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `open editor status stream reports when the last validation error is fixed`() = runBlocking<Unit> {
        val directory = createTempDirectory("schedule-status-test-").toFile()
        try {
            val database = Database.connect("jdbc:sqlite:${directory.resolve("test.db")}", driver = "org.sqlite.JDBC")
            transaction(database) { SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable) }
            val service = LocalScheduleService(
                directory.toPath().resolve("schedules"), LoggerFactory.getLogger(javaClass), Dispatchers.IO,
                LegendValidator(), LessonValidator(), TeacherValidator(TeacherService(database)),
                ScheduleGroupService(database), ScheduleChangeTracker(database),
            )
            service.loadFiles().getOrThrow()
            val file = directory.resolve("schedule.xlsx")
            file.writeBytes(workbookWithLesson("ПРИ-101", "Математика."))
            service.upload("ПРИ-101", file.toPath())
            val fileId = service.files.value.single().fileId
            val before = service.getEditorWorkbook(fileId)
            assertEquals(1, before.sheets.single().cells.count { it.error != null })

            val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                install(ContentNegotiation) { json() }
                install(SSE)
                routing { editorPage(service, templates) }
            }.start()
            try {
                val port = server.engine.resolvedConnectors().single().port
                val baseUrl = "http://127.0.0.1:$port"
                HttpClient(CIO) { install(ClientSSE) }.use { client ->
                    withTimeout(10.seconds) {
                        client.sse("$baseUrl/schedule/status/sse/$fileId") {
                            val received = incoming.take(2).withIndex().onEach { (index, event) ->
                                assertEquals("StatusUpdate", event.event)
                                val html = assertNotNull(event.data)
                                if (index == 0) {
                                    assertContains(html, """data-revision="${before.revision}"""")
                                    assertContains(html, "class=\"editor-document-status\" data-state=\"INVALID\"")
                                    assertContains(html, "<m3e-shape class=\"file-status-badge\" name=\"triangle\"")
                                    assertContains(html, "<m3e-icon name=\"exclamation\" variant=\"rounded\" filled")
                                    assertContains(html, "Найдены ошибки")
                                    val edit = EditorUpdateRequest(before.revision, listOf(EditorCellChange(0, 2, 3, "Математика")))
                                    val response = client.put("$baseUrl/api/schedule/editor/$fileId") {
                                        contentType(ContentType.Application.Json)
                                        setBody(Json.encodeToString(edit))
                                    }
                                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                                } else {
                                    assertFalse(html.contains("""data-revision="${before.revision}""""))
                                    assertContains(html, "class=\"editor-document-status\" data-state=\"VALID\"")
                                    assertContains(html, "<m3e-shape class=\"file-status-badge\" name=\"sunny\"")
                                    assertContains(html, "<m3e-icon name=\"check\" variant=\"rounded\" filled")
                                    assertContains(html, "Файл проверен")
                                }
                            }.count()
                            assertEquals(2, received)
                        }
                    }
                }
            } finally {
                server.stop(gracePeriodMillis = 0, timeoutMillis = 1000)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `adding a teacher checks every affected workbook and refreshes errors in open editors`() {
        val directory = createTempDirectory("schedule-teacher-test-").toFile()
        try {
            val database = Database.connect("jdbc:sqlite:${directory.resolve("test.db")}", driver = "org.sqlite.JDBC")
            transaction(database) { SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable) }
            val teachers = TeacherService(database)
            val service = LocalScheduleService(
                directory.toPath().resolve("schedules"), LoggerFactory.getLogger(javaClass), Dispatchers.IO,
                LegendValidator(), LessonValidator(), TeacherValidator(teachers),
                ScheduleGroupService(database), ScheduleChangeTracker(database),
            )
            testApplication {
                service.loadFiles().getOrThrow()
                application {
                    install(ContentNegotiation) { json() }
                    install(SSE)
                    val scope = this
                    routing { teachersPage(teachers, service, scope) }
                }
                suspend fun upload(group: String, lesson: String) = directory.resolve("$group.xlsx").let { file ->
                    file.writeBytes(workbookWithLesson(group, lesson))
                    service.upload(group, file.toPath())
                    service.files.value.first { it.name == group }
                }
                val clean = upload("ПРИ-101", "Математика (Иванов И.И.)")
                val mixed = upload("ПРИ-102", "Физика № (Иванов И.И.)")
                val other = upload("ПРИ-103", "Химия (Петров П.П.)")
                val cleanBefore = service.getEditorWorkbook(clean.fileId)
                val mixedBefore = service.getEditorWorkbook(mixed.fileId)
                val otherBefore = service.getEditorWorkbook(other.fileId)
                assertEquals(UNKNOWN_TEACHER_MESSAGE, cleanBefore.sheets.single().cells.single { it.col == 3 && it.row == 2 }.error)
                assertTrue(mixedBefore.sheets.single().cells.any { it.error.orEmpty().contains(UNKNOWN_TEACHER_MESSAGE) })

                withTimeout(10.seconds) {
                    val subscribed = CompletableDeferred<Unit>()
                    val refreshed = async {
                        service.editorFileUpdates(mixed.fileId).onEach { subscribed.complete(Unit) }.drop(1).first()
                    }
                    subscribed.await()
                    val response = client.post("/api/teachers") {
                        contentType(ContentType.Application.Json)
                        setBody(Json.encodeToString(TeacherInput("Иванов", "Иван", "Иванович")))
                    }
                    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                    assertEquals(FileStatus.INVALID, refreshed.await().status)
                }

                val cleanAfter = service.getEditorWorkbook(clean.fileId)
                val mixedAfter = service.getEditorWorkbook(mixed.fileId)
                assertEquals(FileStatus.VALID, service.files.value.first { it.fileId == clean.fileId }.status)
                assertTrue(cleanAfter.sheets.single().cells.none { it.error != null })
                assertEquals(
                    "После символа № должен сразу идти корректный номер аудитории",
                    mixedAfter.sheets.single().cells.single { it.col == 3 && it.row == 2 }.error,
                )
                assertEquals(cleanBefore.revision, cleanAfter.revision)
                assertEquals(mixedBefore.revision, mixedAfter.revision)
                assertEquals(clean.copy(status = FileStatus.VALID), service.files.value.first { it.fileId == clean.fileId })
                assertEquals(otherBefore, service.getEditorWorkbook(other.fileId))
                service.loadFiles().getOrThrow()
                assertEquals(cleanAfter, service.getEditorWorkbook(clean.fileId))
                assertEquals(mixedAfter, service.getEditorWorkbook(mixed.fileId))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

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
                            editorPage(scheduleService, templates)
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
                    assertEquals(10.0, style.fontSizePt)
                    assertEquals(-90, style.rotation)
                    assertTrue(sheet.cells.first { it.row == 1 && it.col == 0 }.editable)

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
                        assertEquals("Второй лист", workbook.getSheetAt(1).sheetName)
                    }

                    val undo = authenticated.put(editor) {
                        contentType(ContentType.Application.Json)
                        setBody(Json.encodeToString(EditorUpdateRequest(after.revision, undo = true)))
                    }
                    assertEquals(HttpStatusCode.OK, undo.status, undo.bodyAsText())
                    val restored = Json.decodeFromString<EditorWorkbook>(undo.bodyAsText())
                    assertEquals(before.sheets, restored.sheets)
                    assertEquals(0, restored.undoCount)
                    assertNotEquals(before.revision, restored.revision)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `deleting selected files waits for schedules to load after a restart`() {
        val directory = createTempDirectory("schedule-delete-test-").toFile()
        try {
            val database = Database.connect("jdbc:sqlite:${directory.resolve("test.db")}", driver = "org.sqlite.JDBC")
            transaction(database) { SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable) }
            val logger = LoggerFactory.getLogger(javaClass)
            fun service() = LocalScheduleService(
                directory.toPath().resolve("schedules"), logger, Dispatchers.IO,
                LegendValidator(), LessonValidator(), TeacherValidator(TeacherService(database)),
                ScheduleGroupService(database), ScheduleChangeTracker(database),
            )

            val fileIds = runBlocking {
                val beforeRestart = service()
                beforeRestart.loadFiles().getOrThrow()
                for (group in listOf("ПРИ-101", "ПРИ-102")) {
                    val workbook = directory.resolve("$group.xlsx").apply { writeBytes(workbookWithLesson(group, "Математика")) }
                    beforeRestart.upload(group, workbook.toPath())
                }
                beforeRestart.files.value.map { it.fileId }
            }
            val afterRestart = service()
            val config = AppConfig(GigaChatConfig("", "", 0, ""), CompassApiConfig("", ""), emptyList())

            HttpClient(CIO).use { compassClient ->
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(SSE)
                        val scope = this
                        routing { schedulePage(afterRestart, config, compassClient, scope, logger) }
                    }
                    startApplication()

                    withTimeout(10.seconds) {
                        val deletion = async {
                            client.post("/api/schedule/delete?f=all") {
                                contentType(ContentType.Application.Json)
                                setBody(Json.encodeToString(DeleteScheduleRequest(fileIds)))
                            }
                        }
                        val prematureResponse = withTimeoutOrNull(1.seconds) { deletion.await() }
                        assertNull(prematureResponse, "Delete responded before loading with ${prematureResponse?.status}")

                        afterRestart.loadFiles().getOrThrow()
                        val response = deletion.await()
                        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                        assertTrue(Json.decodeFromString<ScheduleView>(response.bodyAsText()).files.isEmpty())

                        val deleted = client.get("/api/schedule?f=deleted")
                        val deletedFiles = Json.decodeFromString<ScheduleView>(deleted.bodyAsText()).files
                        assertEquals(fileIds.toSet(), deletedFiles.map { it.fileId }.toSet())
                        assertTrue(deletedFiles.all { it.status == FileStatus.EMPTY.name })
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `sending all schedules reports Compass detail after one rejected request`() = testApplication {
        val directory = createTempDirectory("schedule-submit-test-").toFile()
        try {
            val database = Database.connect("jdbc:sqlite:${directory.resolve("test.db")}", driver = "org.sqlite.JDBC")
            transaction(database) { SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable) }
            val logger = LoggerFactory.getLogger(javaClass)
            val service = LocalScheduleService(
                directory.toPath().resolve("schedules"), logger, Dispatchers.IO,
                LegendValidator(), LessonValidator(), TeacherValidator(TeacherService(database)),
                ScheduleGroupService(database), ScheduleChangeTracker(database),
            )
            service.loadFiles().getOrThrow()
            val file = directory.resolve("schedule.xlsx").apply {
                writeBytes(workbookWithLesson("ПРИ-101", "Математика"))
            }
            service.upload("Расписание", file.toPath())
            val stored = service.files.value.single()
            assertEquals(FileStatus.VALID, stored.status)
            service.markScheduleApproved(listOf(stored), setOf(stored.fileId))

            val compassHost = "http://compass.test"
            val detail = "Не удалось прочитать цвет ячейки"
            val requests = AtomicInteger()
            externalServices {
                hosts(compassHost) {
                    routing {
                        post("/uploadNewSchedules") {
                            requests.incrementAndGet()
                            call.respondText(
                                """{"detail":"$detail"}""",
                                ContentType.Application.Json,
                                HttpStatusCode.UnprocessableEntity,
                            )
                        }
                    }
                }
            }

            val config = AppConfig(GigaChatConfig("", "", 0, ""), CompassApiConfig(compassHost, ""), emptyList())
            val state = MutableStateFlow(ScheduleApprovalState.running(0))
            createClient { expectSuccess = true }.use { compassClient ->
                sendApprovedScheduleFiles(service, config, compassClient, state, logger, sendAllFiles = true)
            }
            assertEquals(1, requests.get())
            assertEquals(ScheduleApprovalStatus.ERROR, state.value.status)
            assertEquals(detail, state.value.message)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun workbookWithLesson(group: String, lesson: String, groupNote: String? = null): ByteArray = XSSFWorkbook().use { workbook ->
        val sheet = workbook.createSheet("Расписание")
        val bordered = workbook.createCellStyle().apply { borderBottom = BorderStyle.THIN }
        val red = workbook.createCellStyle().apply {
            cloneStyleFrom(bordered)
            setFont(workbook.createFont().apply { color = IndexedColors.RED.index })
        }
        val header = sheet.createRow(1)
        listOf("", "1 корпус", "2 корпус", group).forEachIndexed { column, text ->
            header.createCell(column).apply {
                setCellValue(text)
                cellStyle = if (column == 2) red else bordered
            }
        }
        if (groupNote != null) {
            header.getCell(3).apply {
                cellStyle = workbook.createCellStyle().apply {
                    cloneStyleFrom(bordered)
                    fillPattern = FillPatternType.SOLID_FOREGROUND
                    setFillForegroundColor(XSSFColor(byteArrayOf(0xf4.toByte(), 0xc6.toByte(), 0xc3.toByte())))
                }
                cellComment = sheet.createDrawingPatriarch()
                    .createCellComment(workbook.creationHelper.createClientAnchor().apply {
                        setCol1(3)
                        row1 = 1
                    }).apply {
                        string = workbook.creationHelper.createRichTextString(groupNote)
                    }
            }
        }
        val day = sheet.createRow(2)
        day.createCell(0).apply {
            setCellValue("понедельник")
            cellStyle = bordered
        }
        sheet.addMergedRegion(CellRangeAddress(2, 2, 0, 2))
        day.createCell(3).apply {
            setCellValue(lesson)
            cellStyle = bordered
        }
        ByteArrayOutputStream().use { result ->
            workbook.write(result)
            result.toByteArray()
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
                fontHeightInPoints = 10
                color = IndexedColors.DARK_RED.index
            })
            fillForegroundColor = IndexedColors.LIGHT_YELLOW.index
            fillPattern = FillPatternType.SOLID_FOREGROUND
            borderBottom = BorderStyle.THIN
            wrapText = true
            alignment = HorizontalAlignment.CENTER
            verticalAlignment = VerticalAlignment.CENTER
            rotation = 90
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
        workbook.createSheet("Второй лист")
        ByteArrayOutputStream().use { result ->
            workbook.write(result)
            result.toByteArray()
        }
    }
}
