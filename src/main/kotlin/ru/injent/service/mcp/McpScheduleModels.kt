package ru.injent.service.mcp

import kotlinx.serialization.Serializable
import ru.injent.domain.FileStatus
import ru.injent.service.validator.GroupHeaderCell
import kotlin.time.Instant

@Serializable
internal data class McpScheduleFile(
    val fileId: String,
    val name: String,
    val revision: String,
    val uploadedAt: Instant,
    val status: FileStatus,
    val groups: List<String>,
)

@Serializable
internal data class McpScheduleErrors(
    val file: McpScheduleFile,
    val sheetName: String,
    val errors: List<McpCellError>,
    val total: Int,
    val nextOffset: Int? = null,
)

@Serializable
internal data class McpCellError(val row: Int, val column: Int, val address: String, val value: String, val messages: List<String>)

@Serializable
internal data class McpCellEdit(val row: Int, val column: Int, val value: String)

internal data class McpFileEdits(val fileId: String, val revision: String, val changes: List<McpCellEdit>)

internal data class McpSavedFileEdits(val change: McpScheduleChange, val remainingErrors: Int)

@Serializable
internal data class McpCellChange(val row: Int, val column: Int, val address: String, val before: String, val after: String)

@Serializable
internal data class McpScheduleChange(
    val file: McpScheduleFile,
    val previousRevision: String,
    val cellChanges: List<McpCellChange> = emptyList(),
    val deletedColumns: List<Int> = emptyList(),
    val removedGroups: List<String> = emptyList(),
    val replacements: List<McpGroupReplacement> = emptyList(),
    val deletedFile: Boolean = false,
    val sheetName: String? = null,
    val affectedGroupHeaders: List<GroupHeaderCell> = emptyList(),
)

@Serializable
internal data class McpGroupReplacement(
    val removed: GroupHeaderCell,
    val keepFile: McpScheduleFile,
    val keepName: String,
)

@Serializable
internal data class McpDuplicateGroup(val identity: String, val preferredFileId: String?, val copies: List<McpGroupCopy>)

@Serializable
internal data class McpGroupCopy(val file: McpScheduleFile, val group: GroupHeaderCell)
