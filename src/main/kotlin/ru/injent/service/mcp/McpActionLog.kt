package ru.injent.service.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.poi.ss.util.CellReference
import org.slf4j.Logger

internal class McpActionLog(private val logger: Logger) {
    fun listedFiles(files: List<McpScheduleFile>) {
        logger.info("MCP listed active schedule files {} ({} total)", quotedList(files.map { it.name }), files.size)
    }

    fun readErrors(result: McpScheduleErrors, offset: Int) {
        logger.info("MCP read validation errors in {} sheet {} at offset {} ({} of {} returned)",
            quoted(result.file.name), quoted(result.sheetName), offset, result.errors.size, result.total)
    }

    fun updatedCells(result: McpScheduleChange) {
        val location = result.location()
        if (result.cellChanges.isEmpty()) {
            logger.info("MCP found no cell values to change in {}", location)
        }
        for (change in result.cellChanges) {
            logger.info("MCP changed cell {} in {} from {} to {}",
                change.address, location, quoted(change.before), quoted(change.after))
        }
    }

    fun deletedColumns(result: McpScheduleChange) {
        val location = result.location()
        for (column in result.deletedColumns) {
            val groups = result.affectedGroupHeaders.filter { column in it.column..it.lastColumn }
            val groupNames = quotedList(groups.map { it.name }.distinct())
            val replacements = result.replacements.filter { column in it.removed.column..it.removed.lastColumn }
            val kept = if (replacements.isEmpty()) "" else " and kept " + replacements.keptCopies()
            logger.info("MCP deleted column {} in {} (groups {}){}",
                CellReference.convertNumToColString(column), location, groupNames, kept)
        }
    }

    fun deletedFile(result: McpScheduleChange) {
        val kept = if (result.replacements.isEmpty()) "" else " and kept " + result.replacements.keptCopies()
        logger.info("MCP moved schedule file {} to trash (groups {}){}",
            quoted(result.file.name), quotedList(result.removedGroups), kept)
    }

    fun foundDuplicates(groupName: String?, duplicates: List<McpDuplicateGroup>) {
        val query = groupName?.let(::quoted) ?: "all groups"
        logger.info("MCP searched for duplicate schedule groups matching {} ({} found)", query, duplicates.size)
    }

    fun searchedTeachers(query: String, candidates: List<McpTeacherCandidate>) {
        val names = quotedList(candidates.map { it.teacher.shortName })
        logger.info("MCP searched the teacher database for {} and found {} ({} total)",
            quoted(query), names, candidates.size)
    }

    fun resolvedTeacher(query: String, result: McpTeacherResult) {
        val names = quotedList(result.teachers.map { it.shortName })
        val outcome = when (result.status) {
            "created_initials_only" -> "added $names with initials only"
            "created_from_official_source" -> {
                val fullName = result.teachers.single().let {
                    listOf(it.lastName, it.firstName, it.middleName).filter(String::isNotBlank).joinToString(" ")
                }
                "added ${quoted(fullName)} using the source supplied by the agent ${quoted(result.sourceUrl.orEmpty())}"
            }
            "needs_agent_search" -> "returned local candidates ${quotedList(result.candidates.map { it.teacher.shortName })}" +
                " for the agent to review and search official sources"
            else -> "found $names in the teacher database"
        }
        logger.info("MCP looked up teacher {} and {}", quoted(query), outcome)
    }

    fun failed(tool: String, arguments: JsonObject, reason: String, cause: Exception? = null) {
        val target = listOf("fileId" to "file ID", "query" to "query", "groupName" to "group")
            .firstNotNullOfOrNull { (key, label) ->
                (arguments[key] as? JsonPrimitive)?.takeIf { it.isString }?.let { " for $label $it" }
            }.orEmpty()
        val message = "MCP could not complete $tool$target. $reason"
        if (cause == null) logger.warn(message) else logger.error(message, cause)
    }

    private fun McpScheduleChange.location(): String =
        "file ${quoted(file.name)}" + sheetName?.let { " sheet ${quoted(it)}" }.orEmpty()

    private fun List<McpGroupReplacement>.keptCopies(): String =
        distinctBy { it.keepFile.fileId to it.keepName }.joinToString {
            "${quoted(it.keepName)} in ${quoted(it.keepFile.name)}"
        }
}

private fun quoted(value: String): String = JsonPrimitive(value).toString()

private fun quotedList(values: List<String>): String = values.joinToString(prefix = "[", postfix = "]", transform = ::quoted)
