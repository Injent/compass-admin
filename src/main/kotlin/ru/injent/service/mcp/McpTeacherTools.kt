package ru.injent.service.mcp

import kotlinx.serialization.Serializable
import ru.injent.domain.Teacher
import ru.injent.service.teacher.TeacherService
import java.net.URI

private val surnamePattern = "[\\p{L}][\\p{L}'’\\-]{1,158}"
private val shortNamePattern = Regex("^($surnamePattern)\\s+([\\p{L}])\\.?\\s*([\\p{L}])?\\.?$")
private val fullNamePattern = Regex("^($surnamePattern)\\s+($surnamePattern)(?:\\s+($surnamePattern))?$")
private val teacherNamePart = Regex("[\\p{L}][\\p{L}\\p{M} '’\\-]{0,159}")

private data class TeacherNameQuery(val lastName: String, val initials: String) {
    fun matches(last: String, first: String, middle: String): Boolean =
        last.nameKey() == lastName.nameKey() && initialsOf(first, middle).nameKey().startsWith(initials.nameKey())

    fun distanceTo(last: String, first: String, middle: String): Int? {
        val surname = last.nameKey()
        val input = lastName.nameKey()
        val surnameDistance = if (initials.isEmpty() && surname.startsWith(input)) 0 else editDistance(input, surname)
        val actualInitials = initialsOf(first, middle).nameKey()
        val inputInitials = initials.nameKey()
        val initialDistance = if (actualInitials.startsWith(inputInitials)) 0 else editDistance(inputInitials, actualInitials)
        val score = surnameDistance + initialDistance
        val limit = if (input.length >= 5) 2 else 1
        return score.takeIf { it <= limit && (surnameDistance == 0 || initialDistance <= 1) }
    }
}

@Serializable
internal data class McpTeacher(
    val id: Int,
    val lastName: String,
    val firstName: String,
    val middleName: String,
    val shortName: String,
    val departments: String,
    val initialsOnly: Boolean,
)

@Serializable
internal data class McpTeacherCandidate(val teacher: McpTeacher, val distance: Int)

@Serializable
internal data class McpTeacherResult(
    val status: String,
    val teachers: List<McpTeacher> = emptyList(),
    val candidates: List<McpTeacherCandidate> = emptyList(),
    val sourceUrl: String? = null,
)

internal data class McpTeacherEvidence(
    val lastName: String,
    val firstName: String,
    val middleName: String,
    val sourceUrl: String,
) {
    init {
        require(lastName.matches(teacherNamePart) && firstName.matches(teacherNamePart) && firstName.length > 1 &&
            (middleName.isEmpty() || middleName.matches(teacherNamePart) && middleName.length > 1)) {
            "Provide the full names listed in the official source."
        }
        val source = runCatching { URI(sourceUrl) }.getOrNull()
        require(source?.scheme?.lowercase() in setOf("https", "http") && source?.host != null && source.userInfo == null) {
            "Provide an HTTP or HTTPS URL for the official source."
        }
    }

    fun matches(teacher: Teacher): Boolean {
        if (teacher.lastName.nameKey() != lastName.nameKey()) return false
        if (teacher.hasInitialsOnly()) {
            return initialsOf(teacher.firstName, teacher.middleName).nameKey() == initialsOf(firstName, middleName).nameKey()
        }
        return teacher.firstName.nameKey() == firstName.nameKey() && teacher.middleName.nameKey() == middleName.nameKey()
    }
}

internal class McpTeacherTools(
    private val teachers: TeacherService,
) {
    fun search(query: String, limit: Int): List<McpTeacherCandidate> {
        val parsed = parseTeacherQuery(query)
        return candidates(teachers.getAll(), parsed).take(limit)
    }

    fun resolve(
        query: String,
        acceptUnverifiedInitials: Boolean = false,
        officialTeacher: McpTeacherEvidence? = null,
    ): McpTeacherResult {
        val name = parseTeacherQuery(query, requireInitials = true)
        require(officialTeacher == null || !acceptUnverifiedInitials) {
            "Choose official teacher details or the initials-only fallback."
        }
        if (officialTeacher != null) {
            val (records, created) = teachers.findOrCreate(
                officialTeacher.lastName, officialTeacher.firstName, officialTeacher.middleName, officialTeacher::matches,
            )
            return if (created) McpTeacherResult(
                "created_from_official_source", teachers = records.map(Teacher::mcpView), sourceUrl = officialTeacher.sourceUrl,
            ) else found(records)
        }

        val local = teachers.getAll()
        val exact = local.filter { name.matches(it.lastName, it.firstName, it.middleName) }
        if (exact.isNotEmpty()) return found(exact)
        if (!acceptUnverifiedInitials) {
            return McpTeacherResult("needs_agent_search", candidates = candidates(local, name).take(10))
        }

        val firstName = name.initials.first().toString()
        val middleName = name.initials.getOrNull(1)?.toString().orEmpty()
        val (records, created) = teachers.findOrCreate(name.lastName, firstName, middleName) {
            name.matches(it.lastName, it.firstName, it.middleName)
        }
        return if (created) McpTeacherResult("created_initials_only", teachers = records.map(Teacher::mcpView)) else found(records)
    }

    private fun found(records: List<Teacher>) = McpTeacherResult(
        if (records.size == 1) "found_in_database" else "multiple_database_matches",
        teachers = records.map(Teacher::mcpView),
    )

    private fun candidates(records: List<Teacher>, query: TeacherNameQuery): List<McpTeacherCandidate> =
        records.mapNotNull { teacher ->
            query.distanceTo(teacher.lastName, teacher.firstName, teacher.middleName)?.let { score ->
                McpTeacherCandidate(teacher.mcpView(), score)
            }
        }.sortedWith(compareBy({ it.distance }, { it.teacher.shortName }, { it.teacher.id }))
}

private fun parseTeacherQuery(raw: String, requireInitials: Boolean = false): TeacherNameQuery {
    val value = raw.trim().removeSurrounding("(", ")").trim()
    shortNamePattern.matchEntire(value)?.let { match ->
        val (last, first, middle) = match.destructured
        return TeacherNameQuery(last.replaceFirstChar(Char::uppercaseChar), initialsOf(first, middle))
    }
    if (!requireInitials) {
        fullNamePattern.matchEntire(value)?.let { match ->
            val (last, first, middle) = match.destructured
            return TeacherNameQuery(last, initialsOf(first, middle))
        }
        if (value.matches(Regex(surnamePattern))) return TeacherNameQuery(value, "")
    }
    throw IllegalArgumentException("Use a surname followed by one or two initials, for example Иванов И.И.")
}

private fun Teacher.mcpView() = McpTeacher(id, lastName, firstName, middleName, shortName, departments,
    hasInitialsOnly())

private fun Teacher.hasInitialsOnly() = firstName.length == 1 && middleName.length <= 1
private fun String.nameKey() = lowercase().replace('ё', 'е').replace('’', '\'')
private fun initialsOf(first: String, middle: String) =
    listOfNotNull(first.firstOrNull(), middle.firstOrNull()).joinToString("").uppercase()

private fun editDistance(first: String, second: String): Int {
    val distances = Array(first.length + 1) { IntArray(second.length + 1) }
    for (i in 0..first.length) distances[i][0] = i
    for (j in 0..second.length) distances[0][j] = j
    for (i in first.indices) for (j in second.indices) {
        distances[i + 1][j + 1] = minOf(
            distances[i][j + 1] + 1, distances[i + 1][j] + 1,
            distances[i][j] + if (first[i] == second[j]) 0 else 1,
        )
        if (i > 0 && j > 0 && first[i] == second[j - 1] && first[i - 1] == second[j]) {
            distances[i + 1][j + 1] = minOf(distances[i + 1][j + 1], distances[i - 1][j - 1] + 1)
        }
    }
    return distances[first.length][second.length]
}
