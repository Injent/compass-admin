package ru.injent.web.route

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.request.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.*
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import ru.injent.database.*
import ru.injent.service.ScheduleChangeTracker
import ru.injent.service.ScheduleGroupService
import ru.injent.service.auth.AuthService
import ru.injent.service.config.Access
import ru.injent.service.config.AppConfig
import ru.injent.service.config.CompassApiConfig
import ru.injent.service.config.GigaChatConfig
import ru.injent.service.mcp.*
import ru.injent.service.teacher.TeacherService
import ru.injent.service.validator.LegendValidator
import ru.injent.service.validator.LessonValidator
import ru.injent.service.validator.TeacherValidator
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.web.dto.FILTER_DELETED
import ru.injent.web.dto.ScheduleApprovalState
import ru.injent.web.dto.ScheduleApprovalStatus
import ru.injent.web.dto.scheduleView
import ru.injent.web.middleware.installAuthGuard
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class McpRoutesTest {
    @Test
    fun `only administrators issue keys and rotation invalidates the old bearer key`() = withMcp { _, _, _, _, _ ->
        suspend fun rotate(user: String) = client.post("/api/mcp/key") {
            basicAuth(user, "test-password")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        suspend fun initialize(key: String) = client.post("/mcp") {
            bearerAuth(key)
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}""")
        }
        for (role in listOf("USER", "PROFKOM")) {
            assertEquals(HttpStatusCode.Forbidden, rotate(role).status)
            for (url in listOf("/mcp/settings", "/api/mcp/settings", "/api/mcp/audit")) {
                assertEquals(HttpStatusCode.Forbidden, client.get(url) { basicAuth(role, "test-password") }.status)
            }
        }
        val key = rotate("SUPERUSER").mcpJson()["key"]!!.jsonPrimitive.content
        val response = initialize(key)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("2025-11-25", response.mcpJson()["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/mcp") { basicAuth("SUPERUSER", "test-password") }.status)
        assertEquals(HttpStatusCode.MethodNotAllowed, client.get("/mcp") { bearerAuth(key) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/mcp") {
            bearerAuth(key)
            header(HttpHeaders.Origin, "https://unrelated.example")
        }.status)
        val newKey = rotate("SUPERUSER").mcpJson()["key"]!!.jsonPrimitive.content
        assertNotEquals(key, newKey)
        assertEquals(HttpStatusCode.Unauthorized, initialize(key).status)
        assertEquals(HttpStatusCode.OK, initialize(newKey).status)
        val audit = client.get("/api/mcp/audit") { basicAuth("SUPERUSER", "test-password") }.bodyAsText()
        assertTrue("Rotated MCP API key" in audit)
        assertFalse(key in audit || newKey in audit)
    }

    @Test
    fun `schedule calls return values and keep the latest group name while removing older columns`() = withMcp { schedules, store, _, root, logs ->
        val key = store.rotate("SUPERUSER")
        val oldWorkbook = root.resolve("old.xlsx").also { workbook(it, listOf("ТСП(спо)-101", "ПРИ-101"), "Ошибка.") }
        val newWorkbook = root.resolve("new.xlsx").also { workbook(it, listOf("ТСПспо-101"), "") }
        schedules.upload("Старое", oldWorkbook)
        schedules.upload("Новое", newWorkbook)
        val old = schedules.mcpFiles().single { it.name == "Старое" }
        val newest = schedules.mcpFiles().single { it.name == "Новое" }

        suspend fun call(name: String, args: JsonObject = buildJsonObject {}) = callMcp(key, name, args)

        val oldArgs = buildJsonObject { put("fileId", old.fileId); put("revision", old.revision) }
        val duplicate = call("find_duplicate_groups", buildJsonObject { put("groupName", "ТСП (СПО)-101") })
            .content()["duplicates"]!!.jsonArray.single().jsonObject
        assertEquals(newest.fileId, duplicate["preferredFileId"]!!.jsonPrimitive.content)
        val errors = call("get_schedule_errors", buildJsonObject { put("fileId", old.fileId) }).content()["errors"]!!.jsonArray
        assertTrue(errors.any { it.jsonObject["address"]?.jsonPrimitive?.content == "D3" &&
            it.jsonObject["value"]?.jsonPrimitive?.content == "Ошибка." })
        val update = JsonObject(oldArgs + ("changes" to Json.parseToJsonElement("""[{"row":2,"column":3,"value":"Математика"}]""")))
        val changed = call("update_schedule_cells", update).content()
        assertEquals("Ошибка.", changed["cellChanges"]!!.jsonArray.single().jsonObject["before"]!!.jsonPrimitive.content)
        assertTrue(call("resolve_duplicate_groups", oldArgs)["isError"]!!.jsonPrimitive.boolean)
        val editRevision = changed["file"]!!.jsonObject["revision"]!!
        val currentArgs = JsonObject(oldArgs + ("revision" to editRevision))
        assertTrue(call("delete_schedule_file", currentArgs)["isError"]!!.jsonPrimitive.boolean)
        val resolved = call("resolve_duplicate_groups", currentArgs).content()
        assertEquals(listOf(3), resolved["deletedColumns"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(listOf("ПРИ-101"), schedules.mcpFiles().single { it.fileId == old.fileId }.groups)
        assertEquals(listOf("ТСПспо-101"), schedules.mcpFiles().single { it.fileId == newest.fileId }.groups)
        assertEquals(listOf("тсп(спо)-101"), schedules.groupsToRemove())
        assertTrue(store.audit(null, 30).any { it.action == "Updated schedule cells" && "Ошибка." in it.details })

        val approval = MutableStateFlow(ScheduleApprovalState.idle())
        val compass = createClient { install(ClientContentNegotiation) { json() } }
        compass.use {
            schedules.withScheduleOperation {
                sendApprovedScheduleFiles(schedules, AppConfig(GigaChatConfig("", "", 0, ""),
                    CompassApiConfig("https://compass.test", ""), emptyList()), it, approval,
                    LoggerFactory.getLogger(javaClass))
            }
        }
        assertEquals(ScheduleApprovalStatus.SUCCESS, approval.value.status, approval.value.message)
        assertEquals(emptyList(), schedules.groupsToRemove())

        val replacement = root.resolve("replacement.xlsx").also { workbook(it, listOf("ПРИ-101"), "") }
        schedules.upload("Замена", replacement)
        val afterResolve = schedules.mcpFiles().single { it.fileId == old.fileId }
        val originalWorkbook = schedules.getEditorWorkbook(old.fileId)
        val deleted = call("delete_schedule_file", JsonObject(oldArgs + ("revision" to JsonPrimitive(afterResolve.revision)))).content()
        assertTrue(deleted["deletedFile"]!!.jsonPrimitive.boolean)
        assertEquals("EMPTY", deleted["file"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertTrue(schedules.mcpFiles().none { it.fileId == old.fileId })

        schedules.upload("Старое", oldWorkbook)
        val reuploaded = schedules.mcpFiles().single { it.name == "Старое" }
        assertNotEquals(old.fileId, reuploaded.fileId)
        schedules.loadFiles().getOrThrow()
        val trash = scheduleView(schedules.files.value, filter = FILTER_DELETED).files.single()
        assertEquals(old.fileId, trash.fileId)
        assertEquals("Удалён", trash.statusText)

        schedules.freeFiles(listOf(reuploaded.fileId)).getOrThrow()
        schedules.restore(old.fileId).getOrThrow()
        assertEquals(originalWorkbook, schedules.getEditorWorkbook(old.fileId))
        assertEquals(listOf("ПРИ-101"), schedules.mcpFiles().single { it.fileId == old.fileId }.groups)
        val restored = schedules.mcpFiles().single { it.fileId == old.fileId }
        val removed = call("delete_schedule_columns", buildJsonObject {
            put("fileId", old.fileId)
            put("revision", restored.revision)
            putJsonArray("columns") { add(3) }
        }).content()
        assertEquals(listOf("ПРИ-101"), removed["removedGroups"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(schedules.mcpFiles().single { it.fileId == old.fileId }.groups.isEmpty())

        call("list_schedule_files")
        val teacherQuery = buildJsonObject { put("query", "Адамвич И.Ю.") }
        val lookup = call("resolve_teacher", teacherQuery).content()
        assertEquals("needs_agent_search", lookup["status"]!!.jsonPrimitive.content)
        assertTrue(lookup["teachers"]!!.jsonArray.isEmpty())
        val source = "https://bgitu.ru/sveden/employees/"
        val resolvedTeacher = call("resolve_teacher", buildJsonObject {
            put("query", "Адамвич И.Ю.")
            putJsonObject("officialTeacher") {
                put("lastName", "Адамович")
                put("firstName", "Игорь")
                put("middleName", "Юрьевич")
                put("sourceUrl", source)
            }
        }).content()
        assertEquals("created_from_official_source", resolvedTeacher["status"]!!.jsonPrimitive.content)
        assertEquals(source, resolvedTeacher["sourceUrl"]!!.jsonPrimitive.content)
        call("search_teachers", buildJsonObject { put("query", "Адамвич И.Ю.") })
        val messages = logs.list.map { it.formattedMessage }.filter { it.startsWith("MCP ") }
        assertTrue(messages.any { it.contains("""read validation errors in "Старое" sheet "Расписание"""") })
        assertTrue(messages.any { it.contains("""changed cell D3 in file "Старое" sheet "Расписание" from "Ошибка." to "Математика"""") })
        assertTrue(messages.any { it.contains("""deleted column D in file "Старое" sheet "Расписание" (groups ["ТСП(спо)-101"]) and kept "ТСПспо-101" in "Новое"""") })
        assertTrue(messages.any { it.contains("""deleted column D in file "Старое" sheet "Расписание" (groups ["ПРИ-101"])""") })
        assertTrue(messages.any { it.contains("""moved schedule file "Старое" to trash (groups ["ПРИ-101"])""") })
        assertTrue(messages.any { it.contains("""searched for duplicate schedule groups matching "ТСП (СПО)-101"""") })
        assertTrue(messages.any { it.contains("""looked up teacher "Адамвич И.Ю." and added "Адамович Игорь Юрьевич"""") && source in it })
        assertTrue(messages.any { it.contains("""searched the teacher database for "Адамвич И.Ю." and found ["Адамович И.Ю."] (1 total)""") })
        assertTrue(messages.any { it.contains("listed active schedule files") && it.contains("Новое") && it.contains("Замена") && it.endsWith("(3 total)") })
        assertTrue(messages.none { "status=" in it || "auditId=" in it || key in it })
    }

    @Test
    fun `bulk corrections share error messages and save independent files despite a stale revision`() = withMcp { schedules, store, _, root, _ ->
        val key = store.rotate("SUPERUSER")
        val files = (1..3).map { number ->
            val name = "Пачка $number"
            val path = root.resolve("batch-$number.xlsx")
            workbook(path, listOf("ПРИ-10$number"), "Математика.")
            schedules.upload(name, path)
            schedules.mcpFiles().single { it.name == name }
        }
        val page = callMcp(key, "get_schedule_errors_batch", buildJsonObject {
            putJsonArray("files") {
                for (file in files) addJsonObject { put("fileId", file.fileId) }
            }
        }).content()
        val messages = page.getValue("messages").jsonArray
        assertEquals(1, messages.size)
        val pages = page.getValue("files").jsonArray.map { it.jsonObject }
        assertEquals(files.map { it.revision }, pages.map { it.getValue("revision").jsonPrimitive.content })
        assertTrue(pages.all { file ->
            val cell = file.getValue("cells").jsonArray.single().jsonObject
            cell.getValue("value").jsonPrimitive.content == "Математика." &&
                cell.getValue("messageIds").jsonArray.single().jsonPrimitive.int == 0
        })

        val write = callMcp(key, "update_schedule_cells_batch", buildJsonObject {
            putJsonArray("files") {
                files.forEachIndexed { index, file ->
                    addJsonObject {
                        put("fileId", file.fileId)
                        put("revision", if (index == 1) "stale" else file.revision)
                        put("changes", Json.parseToJsonElement("""[{"row":2,"column":3,"value":"Математика"}]"""))
                    }
                }
            }
        })
        assertFalse(write.getValue("isError").jsonPrimitive.boolean)
        val result = write.content()
        val saved = result.getValue("files").jsonArray.map { it.jsonObject }
        assertEquals(listOf(files.first().fileId, files.last().fileId), saved.map { it.getValue("fileId").jsonPrimitive.content })
        assertTrue(saved.all { it.getValue("changedCells").jsonPrimitive.int == 1 && it.getValue("remainingErrors").jsonPrimitive.int == 0 })
        val failure = result.getValue("failures").jsonArray.single().jsonObject
        assertEquals(files[1].fileId, failure.getValue("fileId").jsonPrimitive.content)
        assertContains(failure.getValue("error").jsonPrimitive.content, "revision changed")
        assertEquals(files[1].revision, schedules.getEditorWorkbook(files[1].fileId).revision)
        assertFalse("Математика" in result.toString())
        val audit = store.audit(null, 30).single { it.action == "Updated schedule cells in batch" }
        assertEquals("Partial", audit.status)
        assertContains(audit.details, """"before":"Математика.","after":"Математика"""")
    }

    @Test
    fun `duplicate removal preserves a retained subgroup in a shared merged header`() = withMcp { schedules, _, _, root, _ ->
        val oldWorkbook = root.resolve("old.xlsx").also { workbook(it, listOf("ТСП", ""), "", subgroups = listOf("101", "102")) }
        val newWorkbook = root.resolve("new.xlsx").also { workbook(it, listOf("ТСП101"), "") }
        schedules.upload("Старое", oldWorkbook)
        schedules.upload("Новое", newWorkbook)
        val old = schedules.mcpFiles().single { it.name == "Старое" }
        val result = schedules.mcpResolveDuplicates(old.fileId, old.revision)
        assertEquals(listOf(3), result.deletedColumns)
        assertEquals(listOf("ТСП(102)"), result.file.groups)
        val cells = schedules.getEditorWorkbook(old.fileId).sheets.single().cells
        assertEquals("ТСП", cells.single { it.row == 1 && it.col == 3 }.text)
        assertEquals("102", cells.single { it.row == 2 && it.col == 3 }.text)
    }

    @Test
    fun `teacher lookup uses agent supplied names or explicitly requested initials`() = withMcp { _, _, teachers, _, _ ->
        val lookup = teachers.resolve("Адамвич И.Ю.")
        assertEquals("needs_agent_search", lookup.status)
        assertTrue(teachers.search("Адамвич И.Ю.", 5).isEmpty())
        val official = McpTeacherEvidence("Адамович", "Игорь", "Юрьевич", "https://bgitu.ru/sveden/employees/")
        val resolved = teachers.resolve("Адамвич И.Ю.", officialTeacher = official)
        assertEquals("created_from_official_source", resolved.status)
        assertEquals(official.sourceUrl, resolved.sourceUrl)
        assertEquals("found_in_database", teachers.resolve("Адамвич И.Ю.", officialTeacher = official).status)
        assertEquals("Адамович И.Ю.", teachers.search("Адамвич И.Ю.", 5).first().teacher.shortName)
        assertEquals("Адамович И.Ю.", teachers.search("Адамович И.В.", 5).first().teacher.shortName)
        val similar = teachers.resolve("Адамович И.В.")
        assertEquals("needs_agent_search", similar.status)
        assertEquals("Адамович И.Ю.", similar.candidates.single().teacher.shortName)
        val initials = teachers.resolve("Перелыгин Ё.П.", acceptUnverifiedInitials = true)
        assertEquals("created_initials_only", initials.status)
        assertEquals("Перелыгин Ё.П.", initials.teachers.single().shortName)
        assertTrue(initials.teachers.single().initialsOnly)
        assertEquals(initials.teachers, teachers.resolve("Перелыгин Ё.П.").teachers)
    }

    private fun withMcp(block: suspend io.ktor.server.testing.ApplicationTestBuilder.(
        LocalScheduleService, McpAccessStore, McpTeacherTools, Path, ListAppender<ILoggingEvent>,
    ) -> Unit) =
        testApplication {
            val root = Files.createTempDirectory("compass-mcp-test-")
            val logger = LoggerFactory.getLogger("${javaClass.name}.${root.fileName}") as Logger
            val logs = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(logs)
            try {
                val database = Database.connect("jdbc:sqlite:${root.resolve("compass.db")}", driver = "org.sqlite.JDBC")
                transaction(database) {
                    SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable, ServerSettingsTable, McpAuditTable)
                }
                val teacherService = TeacherService(database)
                val schedules = LocalScheduleService(root.resolve("schedules"), logger, Dispatchers.IO,
                    LegendValidator(), LessonValidator(), TeacherValidator(teacherService), ScheduleGroupService(database),
                    ScheduleChangeTracker(database))
                schedules.loadFiles().getOrThrow()
                val store = McpAccessStore(database)
                val teachers = McpTeacherTools(teacherService)
                val auth = AuthService(AppConfig(GigaChatConfig("", "", 0, ""), CompassApiConfig("", ""),
                    Access.Role.entries.map { Access(it, it.name, "test-password") }))
                application {
                    install(ContentNegotiation) { json() }
                    installAuthGuard(auth)
                    routing { mcpRoutes(auth, store, McpTools(schedules, teachers, store, logger), logger) }
                }
                externalServices {
                    hosts("https://compass.test") {
                        routing {
                            post("/uploadNewSchedules") { call.respondText("Uploaded") }
                            post("/removeGroups") {
                                assertEquals(listOf("тсп(спо)-101"), Json.decodeFromString<List<String>>(call.receiveText()))
                                call.respondText("Removed")
                            }
                        }
                    }
                }
                block(schedules, store, teachers, root, logs)
            } finally {
                logger.detachAppender(logs)
                logs.stop()
                root.toFile().deleteRecursively()
            }
        }

    private fun workbook(path: Path, groups: List<String>, lesson: String, subgroups: List<String> = emptyList()) {
        XSSFWorkbook().use { book ->
            val sheet = book.createSheet("Расписание")
            val border = book.createCellStyle().apply { borderBottom = BorderStyle.THIN }
            val red = book.createCellStyle().apply {
                cloneStyleFrom(border)
                setFont(book.createFont().apply { color = IndexedColors.RED.index })
            }
            val header = sheet.createRow(1)
            (listOf("", "1 корпус", "2 корпус") + groups).forEachIndexed { column, text ->
                header.createCell(column).apply { setCellValue(text); cellStyle = if (column == 2) red else border }
            }
            if (subgroups.isNotEmpty()) {
                sheet.addMergedRegion(CellRangeAddress(1, 1, 3, 4))
                val subheader = sheet.createRow(2)
                subgroups.forEachIndexed { index, text ->
                    subheader.createCell(index + 3).apply { setCellValue(text); cellStyle = border }
                }
            }
            val day = sheet.createRow(if (subgroups.isEmpty()) 2 else 3)
            day.createCell(0).apply { setCellValue("понедельник"); cellStyle = border }
            sheet.addMergedRegion(CellRangeAddress(day.rowNum, day.rowNum, 0, 2))
            day.createCell(3).apply { setCellValue(lesson); cellStyle = border }
            Files.newOutputStream(path).use(book::write)
        }
    }

    private suspend fun io.ktor.client.statement.HttpResponse.mcpJson(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.content(): JsonObject = getValue("structuredContent").jsonObject

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.callMcp(key: String, name: String, arguments: JsonObject) =
        client.post("/mcp") {
            contentType(ContentType.Application.Json)
            bearerAuth(key)
            header("MCP-Protocol-Version", "2026-07-28")
            header("Mcp-Method", "tools/call")
            header("Mcp-Name", name)
            setBody(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                putJsonObject("params") {
                    put("name", name)
                    put("arguments", arguments)
                    putJsonObject("_meta") { put("io.modelcontextprotocol/protocolVersion", "2026-07-28") }
                }
            }.toString())
        }.mcpJson().getValue("result").jsonObject
}
