package ru.injent.service.teacher

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import ru.injent.database.TeachersTable
import ru.injent.domain.Teacher

/**
 * Сервис управления записями преподавателей в базе данных.
 */
class TeacherService(
    private val database: Database,
) {
    private val changes = MutableStateFlow(0L)
    internal val updates: Flow<List<Teacher>> = changes.map { withContext(Dispatchers.IO) { getAll() } }

    fun getAll(): List<Teacher> = transaction(database) {
        TeachersTable
            .selectAll()
            .orderBy(TeachersTable.lastName to SortOrder.ASC, TeachersTable.firstName to SortOrder.ASC)
            .map { row ->
                Teacher(
                    id = row[TeachersTable.id].value,
                    lastName = row[TeachersTable.lastName],
                    firstName = row[TeachersTable.firstName],
                    middleName = row[TeachersTable.middleName],
                    departments = row[TeachersTable.departments],
                )
            }
    }

    fun create(
        lastName: String,
        firstName: String,
        middleName: String,
        departments: String? = null,
    ): Int = transaction(database) {
        insertTeacher(lastName, firstName, middleName, departments)
    }.also { notifyChanged() }

    private fun insertTeacher(lastName: String, firstName: String, middleName: String, departments: String?): Int =
        TeachersTable.insertAndGetId {
            it[TeachersTable.lastName] = lastName.trim()
            it[TeachersTable.firstName] = firstName.trim()
            it[TeachersTable.middleName] = middleName.trim()
            it[TeachersTable.departments] = departments?.trim().orEmpty()
        }.value

    internal fun findOrCreate(
        lastName: String,
        firstName: String,
        middleName: String,
        matches: (Teacher) -> Boolean,
    ): Pair<List<Teacher>, Boolean> = transaction(database) {
        val existing = getAll().filter(matches)
        if (existing.isNotEmpty()) return@transaction existing to false
        val id = insertTeacher(lastName, firstName, middleName, null)
        listOf(Teacher(id, lastName, firstName, middleName, "")) to true
    }.also { if (it.second) notifyChanged() }

    @Synchronized
    private fun notifyChanged() {
        changes.value++
    }

    fun update(
        id: Int,
        lastName: String,
        firstName: String,
        middleName: String,
        departments: String?,
    ) = transaction(database) {
        TeachersTable.update({ TeachersTable.id eq id }) {
            it[TeachersTable.lastName] = lastName.trim()
            it[TeachersTable.firstName] = firstName.trim()
            it[TeachersTable.middleName] = middleName.trim()
            if (departments != null) {
                it[TeachersTable.departments] = departments.trim()
            }
        }
    }.also { if (it > 0) notifyChanged() }

    fun delete(id: Int) = transaction(database) {
        TeachersTable.deleteWhere { TeachersTable.id eq id }
    }.also { if (it > 0) notifyChanged() }

    fun delete(ids: Collection<Int>) = transaction(database) {
        ids.forEach { id ->
            TeachersTable.deleteWhere { TeachersTable.id eq id }
        }
    }.also { if (ids.isNotEmpty()) notifyChanged() }
}
