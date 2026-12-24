package ru.injent.service.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.slf4j.Logger
import ru.injent.service.workbook.InvalidWorkbookChangesException
import ru.injent.service.workbook.LocalScheduleService
import ru.injent.service.workbook.WorkbookNotFoundException
import ru.injent.service.workbook.WorkbookRevisionConflictException

private val toolJson = Json { encodeDefaults = true }
private const val MAX_BATCH_FILES = 10
private const val MAX_BATCH_CELL_EDITS = 500
private const val MAX_CELL_EDITS_PER_FILE = 200

internal class McpTools(
    private val schedules: LocalScheduleService,
    private val teachers: McpTeacherTools,
    private val audit: McpAccessStore,
    logger: Logger,
) {
    private val actionLog = McpActionLog(logger)
    private val scheduleBatch = McpScheduleBatch(schedules, actionLog)
    private val fileId = text("ID returned by list_schedule_files.")
    private val revision = text("Revision from the error page or file listing used to prepare the edits.")
    private val position = integer("Zero-based position on the first schedule sheet.", 0)
    private val query = text("Teacher surname and one or two initials, for example Иванов И.И.")
    private val fileArgs = listOf("fileId" to fileId, "revision" to revision)
    private val errorOffset = integer("First error to return. Defaults to 0. Use the previous nextOffset to continue.", 0)
    private val cellEdit = schema(listOf(
        "row" to position, "column" to position, "value" to text("New cell text. An empty value clears the cell."),
    ))

    private val tools = listOf(
        tool("list_schedule_files", "List active schedule files, their revisions, upload times and groups.", "Listed schedule files"),
        tool("get_schedule_errors", "Read validation messages and displayed cell values from the first schedule sheet.",
            "Read schedule validation errors", listOf("fileId" to fileId),
            listOf("offset" to errorOffset, "limit" to integer("Page size. Defaults to 50.", 1, 200))),
        tool("get_schedule_errors_batch", """
            Read errors and cell values from up to $MAX_BATCH_FILES schedule files in one call. Each file has its own
            revision and pagination offset. Cells use zero-based row and column coordinates. messageIds are zero-based
            indices into the shared messages array. Request another page using nextOffset only when it is present.
        """.trimIndent(),
            "Read schedule validation errors in batch",
            listOf("files" to array(schema(listOf("fileId" to fileId), listOf("offset" to errorOffset)), MAX_BATCH_FILES)),
            listOf("limitPerFile" to integer("Maximum errors per file. Defaults to 25.", 1, 50))),
        tool("update_schedule_cells", "Replace displayed cell values on the first schedule sheet. An empty value clears a cell.",
            "Updated schedule cells", fileArgs + ("changes" to array(cellEdit, 100)), destructive = true),
        tool("update_schedule_cells_batch", """
            Save corrected cells across multiple files in one call. Combine all edits for a file under its fileId and
            revision. Send up to $MAX_BATCH_FILES files, $MAX_CELL_EDITS_PER_FILE cells per file and $MAX_BATCH_CELL_EDITS
            cells total. Each file is saved independently. The result gives the new revision, changed cell count and
            remaining error count for every saved file. Refresh and retry only the files in failures.
        """.trimIndent(),
            "Updated schedule cells in batch",
            listOf("files" to array(schema(fileArgs + ("changes" to array(cellEdit, MAX_CELL_EDITS_PER_FILE))), MAX_BATCH_FILES)),
            destructive = true),
        tool("delete_schedule_columns", """
            Delete the specified columns from the file identified by fileId and revision on the first schedule sheet.
            Use zero-based column indices from the current revision. All indices refer to the sheet before deletion.
            When all groups in an older file have newer replacements, use delete_schedule_file to keep the workbook in the trash.
            For partial duplicates, prefer resolve_duplicate_groups because it checks the newest uploads and preserves shared headers.
            If deleting columns manually, delete only columns belonging to the duplicate in the older file. Keep the newest file
            and all unrelated groups. Read the updated file and check its groups after deletion.
        """.trimIndent(),
            "Deleted schedule columns", fileArgs + ("columns" to array(position, 100)), destructive = true),
        tool("find_duplicate_groups", """
            Find groups present in multiple active schedule files, including aliases such as ТСП(спо)-101 and ТСПспо-101.
            Without groupName, search all groups. Each result includes copies with fileId, revision, uploadedAt, group name
            and column positions. preferredFileId identifies the newest upload when its timestamp is unique.
            When the user requests duplicate cleanup, use delete_schedule_file for an older file whose groups all have newer
            replacements. Use resolve_duplicate_groups when the file contains groups to retain. Pass each older file's
            fileId and revision, then call find_duplicate_groups again to verify the result.
            If preferredFileId is null, leave the columns for that group in place and report the tied upload times.
        """.trimIndent(),
            "Searched for duplicate schedule groups", optional = listOf("groupName" to text("Filter by group name or alias."))),
        tool("resolve_duplicate_groups", """
            Remove every group column in the specified older file that has a copy in a more recently uploaded file.
            Pass the older file's fileId and current revision from find_duplicate_groups or list_schedule_files.
            Never pass preferredFileId as the file to edit. The server selects the newest copy for each group, deletes the
            corresponding columns from this older file, and preserves unrelated groups and shared headers.
            The previous revision can be restored with Undo in the editor.
            This call changes one file only. If duplicates occur in several older files, call it once per older file,
            using its current revision. Check deletedColumns, removedGroups and replacements in each result.
            Refresh find_duplicate_groups after all calls. If a revision conflict occurs, list the files again and retry
            with the current revision. If every group in an older file has a newer replacement, use delete_schedule_file
            before editing columns to preserve the entire workbook in the trash.
        """.trimIndent(),
            "Resolved duplicate schedule groups", listOf(
                "fileId" to text("ID of the older file to modify. Never use preferredFileId."),
                "revision" to text("Current revision of that older file from the duplicate result or list_schedule_files."),
            ), destructive = true),
        tool("delete_schedule_file", """
            Move the entire workbook to the «Удалённые» section if it has no groups or every group has a newer replacement.
            The workbook stays available through «Восстановить» in Compass Admin. Report the move to the user.
        """.trimIndent(),
            "Moved schedule file to trash", fileArgs, destructive = true),
        tool("search_teachers", "Find teachers in the database even if the surname or initials contain typos. Lower distance indicates a closer match.",
            "Searched the teacher database", listOf("query" to text("Surname, short name, or full name.")),
            listOf("limit" to integer("Maximum results. Defaults to 10.", 1, 30))),
        tool("resolve_teacher", """
            Look up a teacher by surname and initials in the local database. A needs_agent_search result includes any
            similar records for review. If you cannot identify a local match, use your web tools to search the BGITU
            website or official BGITU communities. Call this tool again with the original query and officialTeacher
            containing the name and source URL you found. If your search yields no reliable match, pass
            acceptUnverifiedInitials to save the original surname and initials. Report an incomplete lookup if web access
            is unavailable.
        """.trimIndent(),
            "Resolved teacher identity", listOf("query" to query),
            listOf(
                "officialTeacher" to schema(
                    listOf(
                        "lastName" to text("Surname as written in the official source."),
                        "firstName" to text("Full given name as written in the official source."),
                        "sourceUrl" to text("Direct URL of the official page or post checked by the agent."),
                    ),
                    listOf("middleName" to text("Full patronymic if present in the official source.")),
                ),
                "acceptUnverifiedInitials" to buildJsonObject {
                    put("type", "boolean")
                    put("description", "Set to true after reviewing candidates and searching official sources without a reliable match.")
                },
            ), readOnly = false),
    ).associateBy { it.definition.name }

    fun definitions(): JsonObject = buildJsonObject {
        put("tools", toolJson.encodeToJsonElement(tools.values.map { it.definition }))
    }

    fun hasTool(name: String): Boolean = name in tools

    suspend fun call(name: String, arguments: JsonObject): JsonObject {
        val tool = tools.getValue(name)
        if (tool.readOnly) return executeAudited(tool, arguments)
        // A dropped client connection must not interrupt the audit of a committed change.
        return withContext(NonCancellable) { executeAudited(tool, arguments) }
    }

    private suspend fun executeAudited(tool: RegisteredTool, arguments: JsonObject): JsonObject {
        val name = tool.definition.name
        val accepted = JsonObject(arguments.filterKeys { it in tool.argumentNames })
        val id = audit.start(tool.action, accepted)
        var committed: JsonObject? = null
        try {
            require(accepted.size == arguments.size) { "Unexpected tool argument." }
            val execution = when (name) {
                "get_schedule_errors_batch" -> scheduleBatch.read(
                    accepted.batchFiles(setOf("fileId", "offset")).map { file ->
                        McpErrorPage(file.string("fileId"), file.number("offset", 0, Int.MAX_VALUE, 0))
                    },
                    accepted.number("limitPerFile", 1, 50, 25),
                )
                "update_schedule_cells_batch" -> {
                    val files = accepted.batchFiles(setOf("fileId", "revision", "changes")).map { file ->
                        McpFileEdits(file.string("fileId"), file.string("revision"), file.cellEdits(MAX_CELL_EDITS_PER_FILE))
                    }
                    require(files.sumOf { it.changes.size } <= MAX_BATCH_CELL_EDITS) {
                        "A batch can update at most $MAX_BATCH_CELL_EDITS cells."
                    }
                    scheduleBatch.write(files)
                }
                else -> McpToolExecution(execute(name, accepted))
            }
            val result = execution.result
            committed = execution.auditResult
            if (name == "resolve_teacher" && schedules.filesLoaded.value &&
                result["status"]?.jsonPrimitive?.content?.startsWith("created_") == true) {
                schedules.revalidateTeacherErrors()
            }
            logResult(id, tool, accepted, execution.auditResult, execution.auditStatus)
            return toolResult(result, isError = execution.auditStatus == "Failed")
        } catch (error: CancellationException) {
            val result = committed
            val reason = "The request was cancelled."
            if (result == null) actionLog.failed(name, accepted, reason)
            logResult(id, tool, accepted, result ?: message(reason), if (result == null) "Cancelled" else "Succeeded")
            throw error
        } catch (error: Exception) {
            val description = error.mcpDescription()
            val outcome = message(description)
            val actual = committed
            logResult(id, tool, accepted, if (actual == null) outcome else buildJsonObject {
                put("applied", actual)
                put("error", description)
            }, "Failed")
            actionLog.failed(name, accepted, description, error.takeIf { description == "Tool execution failed." })
            return toolResult(outcome, isError = true)
        }
    }

    private suspend fun execute(name: String, input: JsonObject): JsonObject = when (name) {
        "list_schedule_files" -> payload("files", schedules.mcpFiles().also(actionLog::listedFiles))
        "get_schedule_errors" -> {
            val offset = input.number("offset", 0, Int.MAX_VALUE, 0)
            val result = schedules.mcpErrors(input.string("fileId"), offset, input.number("limit", 1, 200, 50))
            actionLog.readErrors(result, offset)
            encode(result)
        }
        "update_schedule_cells" -> encode(schedules.mcpEditCells(input.string("fileId"), input.string("revision"), input.cellEdits(100))
            .also(actionLog::updatedCells))
        "delete_schedule_columns" -> encode(schedules.mcpDeleteColumns(input.string("fileId"), input.string("revision"),
            input.items("columns").map { it.integerValue("columns", 0, Int.MAX_VALUE) }).also(actionLog::deletedColumns))
        "find_duplicate_groups" -> {
            val groupName = if ("groupName" in input) input.string("groupName", 160) else null
            val result = schedules.mcpDuplicateGroups(groupName)
            actionLog.foundDuplicates(groupName, result)
            payload("duplicates", result)
        }
        "resolve_duplicate_groups" -> encode(schedules.mcpResolveDuplicates(input.string("fileId"), input.string("revision"))
            .also(actionLog::deletedColumns))
        "delete_schedule_file" -> encode(schedules.mcpTrashFile(input.string("fileId"), input.string("revision"))
            .also(actionLog::deletedFile))
        "search_teachers" -> {
            val query = input.string("query", 320)
            val result = teachers.search(query, input.number("limit", 1, 30, 10))
            actionLog.searchedTeachers(query, result)
            payload("candidates", result)
        }
        "resolve_teacher" -> {
            val query = input.string("query", 160)
            val result = teachers.resolve(query, input.flag("acceptUnverifiedInitials"), input.officialTeacher())
            actionLog.resolvedTeacher(query, result)
            encode(result)
        }
        else -> error("Unknown MCP tool")
    }

    private suspend fun logResult(id: Long, tool: RegisteredTool, arguments: JsonObject, result: JsonObject, outcome: String) {
        withContext(NonCancellable) {
            val summary = when (tool.definition.name) {
                "get_schedule_errors" -> buildJsonObject {
                    (result["file"] as? JsonObject)?.get("name")?.let { put("fileName", it) }
                    result["sheetName"]?.let { put("sheetName", it) }
                    put("returned", (result["errors"] as? JsonArray)?.size ?: 0)
                    result["total"]?.let { put("total", it) }
                    result["error"]?.let { put("error", it) }
                }
                else -> result
            }
            audit.finish(id, outcome, buildJsonObject {
                put("arguments", arguments)
                put("result", summary)
            })
        }
    }
}

@Serializable
private data class ToolDefinition(val name: String, val description: String, val inputSchema: JsonObject, val annotations: JsonObject)

private data class RegisteredTool(
    val definition: ToolDefinition,
    val action: String,
    val argumentNames: Set<String>,
    val readOnly: Boolean,
)

private fun tool(
    name: String,
    description: String,
    action: String,
    required: List<Pair<String, JsonObject>> = emptyList(),
    optional: List<Pair<String, JsonObject>> = emptyList(),
    destructive: Boolean = false,
    readOnly: Boolean = !destructive,
) = RegisteredTool(ToolDefinition(name, description, schema(required, optional), buildJsonObject {
    put("readOnlyHint", readOnly)
    if (!readOnly) put("destructiveHint", destructive)
    put("openWorldHint", false)
}), action, (required + optional).map { it.first }.toSet(), readOnly)

private fun schema(required: List<Pair<String, JsonObject>>, optional: List<Pair<String, JsonObject>> = emptyList()) = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject((required + optional).toMap()))
    put("required", JsonArray(required.map { JsonPrimitive(it.first) }))
    put("additionalProperties", false)
}

private fun text(description: String) = buildJsonObject { put("type", "string"); put("description", description) }
private fun integer(description: String, min: Int, max: Int? = null) = buildJsonObject {
    put("type", "integer")
    put("description", description)
    put("minimum", min)
    if (max != null) put("maximum", max)
}

private fun array(items: JsonObject, max: Int) = buildJsonObject {
    put("type", "array")
    put("items", items)
    put("minItems", 1)
    put("maxItems", max)
}

private inline fun <reified T> encode(value: T) = toolJson.encodeToJsonElement(value).jsonObject
private inline fun <reified T> payload(key: String, value: T) = buildJsonObject { put(key, toolJson.encodeToJsonElement(value)) }
private fun message(error: String) = buildJsonObject { put("error", error) }

private fun toolResult(result: JsonObject, isError: Boolean = false) = buildJsonObject {
    putJsonArray("content") {
        addJsonObject {
            put("type", "text")
            put("text", result.toString())
        }
    }
    put("structuredContent", result)
    put("isError", isError)
}

private fun JsonObject.string(key: String, limit: Int = 128, allowEmpty: Boolean = false): String {
    val value = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    require(value != null && value.length <= limit && (allowEmpty || value.isNotBlank())) { "Invalid string argument: $key." }
    return value
}

private fun JsonObject.number(key: String, min: Int = 0, max: Int = Int.MAX_VALUE, default: Int? = null): Int =
    if (key !in this && default != null) default else get(key).integerValue(key, min, max)

private fun JsonElement?.integerValue(key: String, min: Int, max: Int): Int {
    val value = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    require(value != null && value in min..max) { "Invalid integer argument: $key." }
    return value
}

private fun JsonObject.items(key: String, max: Int = 100): JsonArray {
    val values = get(key) as? JsonArray
    require(values != null && values.size in 1..max) { "Expected 1 to $max items in $key." }
    return values
}

private fun JsonObject.cellEdits(max: Int): List<McpCellEdit> = items("changes", max).map { item ->
    val cell = item as? JsonObject ?: throw IllegalArgumentException("Expected a cell change object.")
    require(cell.keys == setOf("row", "column", "value")) { "A cell change requires row, column and value." }
    McpCellEdit(cell.number("row"), cell.number("column"), cell.string("value", 32_767, allowEmpty = true))
}

private fun JsonObject.batchFiles(fields: Set<String>): List<JsonObject> {
    val files = items("files", MAX_BATCH_FILES).map {
        val file = it as? JsonObject ?: throw IllegalArgumentException("Expected a file object.")
        require(file.keys.all(fields::contains)) { "Unexpected batch file field." }
        file
    }
    require(files.distinctBy { it.string("fileId") }.size == files.size) { "Use each fileId only once per batch." }
    return files
}

internal fun Throwable.mcpDescription(): String = when (this) {
    is WorkbookNotFoundException -> "Schedule file not found."
    is WorkbookRevisionConflictException -> "Schedule file revision changed. Read the file again."
    is InvalidWorkbookChangesException -> "The requested edit is incompatible with the workbook layout or cell format."
    is IllegalArgumentException, is IllegalStateException ->
        message?.takeIf { it.all { c -> !c.isISOControl() && c.code < 128 } } ?: "Invalid arguments or workbook state."
    else -> "Tool execution failed."
}

private fun JsonObject.flag(key: String): Boolean {
    if (key !in this) return false
    return (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: throw IllegalArgumentException("Invalid boolean argument: $key.")
}

private fun JsonObject.officialTeacher(): McpTeacherEvidence? {
    if ("officialTeacher" !in this) return null
    val evidence = get("officialTeacher") as? JsonObject
        ?: throw IllegalArgumentException("Expected an officialTeacher object.")
    require(evidence.keys.all { it in setOf("lastName", "firstName", "middleName", "sourceUrl") }) {
        "Unexpected officialTeacher field."
    }
    return McpTeacherEvidence(
        lastName = evidence.string("lastName", 160).trim(),
        firstName = evidence.string("firstName", 160).trim(),
        middleName = if ("middleName" in evidence) evidence.string("middleName", 160, allowEmpty = true).trim() else "",
        sourceUrl = evidence.string("sourceUrl", 2048).trim(),
    )
}
