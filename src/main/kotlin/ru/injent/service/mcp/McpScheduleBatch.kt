package ru.injent.service.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import ru.injent.service.workbook.LocalScheduleService

internal data class McpToolExecution(
    val result: JsonObject,
    val auditResult: JsonObject = result,
    val auditStatus: String = "Succeeded",
)

internal data class McpErrorPage(val fileId: String, val offset: Int)

internal class McpScheduleBatch(private val schedules: LocalScheduleService, private val log: McpActionLog) {
    suspend fun read(pages: List<McpErrorPage>, limit: Int): McpToolExecution {
        val messages = linkedMapOf<String, Int>()
        val files = mutableListOf<JsonObject>()
        val auditFiles = mutableListOf<JsonObject>()
        val failures = mutableListOf<JsonObject>()

        for (page in pages) {
            val result = try {
                schedules.mcpErrors(page.fileId, page.offset, limit)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failures += failure("get_schedule_errors_batch", page.fileId, error)
                continue
            }
            log.readErrors(result, page.offset)
            val file = buildJsonObject {
                put("fileId", result.file.fileId)
                put("name", result.file.name)
                put("revision", result.file.revision)
                put("sheetName", result.sheetName)
                put("total", result.total)
                result.nextOffset?.let { put("nextOffset", it) }
            }
            auditFiles += JsonObject(file + ("returned" to JsonPrimitive(result.errors.size)))
            val cells = buildJsonArray {
                for (error in result.errors) {
                    addJsonObject {
                        put("row", error.row)
                        put("column", error.column)
                        put("value", error.value)
                        put("messageIds", JsonArray(error.messages.map { message ->
                            JsonPrimitive(messages.getOrPut(message) { messages.size })
                        }))
                    }
                }
            }
            files += JsonObject(file + ("cells" to cells))
        }

        return execution(
            output = buildJsonObject {
                put("messages", JsonArray(messages.keys.map(::JsonPrimitive)))
                put("files", JsonArray(files))
                put("failures", JsonArray(failures))
            },
            audit = batchResult(auditFiles, failures),
            files = files,
            failures = failures,
        )
    }

    suspend fun write(edits: List<McpFileEdits>): McpToolExecution {
        val files = mutableListOf<JsonObject>()
        val auditFiles = mutableListOf<JsonObject>()
        val failures = mutableListOf<JsonObject>()

        for ((request, result) in edits.zip(schedules.mcpEditCellsBatch(edits))) {
            result.fold(
                onSuccess = { saved ->
                    val change = saved.change
                    log.updatedCells(change)
                    files += buildJsonObject {
                        put("fileId", change.file.fileId)
                        put("revision", change.file.revision)
                        put("changedCells", change.cellChanges.size)
                        put("remainingErrors", saved.remainingErrors)
                    }
                    auditFiles += Json.encodeToJsonElement(change).jsonObject
                },
                onFailure = { error -> failures += failure("update_schedule_cells_batch", request.fileId, error) },
            )
        }

        return execution(batchResult(files, failures), batchResult(auditFiles, failures), files, failures)
    }

    private fun failure(tool: String, fileId: String, error: Throwable): JsonObject {
        val description = error.mcpDescription()
        val target = buildJsonObject { put("fileId", fileId) }
        log.failed(tool, target, description, (error as? Exception)?.takeIf { description == "Tool execution failed." })
        return JsonObject(target + ("error" to JsonPrimitive(description)))
    }

    private fun batchResult(files: List<JsonObject>, failures: List<JsonObject>) = buildJsonObject {
        put("files", JsonArray(files))
        put("failures", JsonArray(failures))
    }

    private fun execution(
        output: JsonObject, audit: JsonObject, files: List<JsonObject>, failures: List<JsonObject>,
    ) = McpToolExecution(output, audit, when {
        failures.isEmpty() -> "Succeeded"
        files.isEmpty() -> "Failed"
        else -> "Partial"
    })
}
