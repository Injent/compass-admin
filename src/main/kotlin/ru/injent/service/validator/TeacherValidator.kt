package ru.injent.service.validator

import ru.injent.service.teacher.TeacherService
import ru.injent.util.normalizedSpaces

/**
 * Валидатор соответствия преподавателей в расписании базе данных преподавателей.
 */
class TeacherValidator(
    private val teacherService: TeacherService,
) : SheetValidator {
    override fun SheetValidatorScope.validate() {
        val shortTeacherNames = teacherService.getAll()
            .map { teacher -> teacher.shortName.normalizedSpaces() }
            .filter(String::isNotBlank)
            .toSet()

        lessonCells().forEach { cell ->
            cell.test {
                value.orEmpty()
                    .lines()
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .flatMap(String::lessonTeacherNames)
                    .filter(String::isLessonTeacherNameFormatValid)
                    .forEach { teacherName ->
                        if (teacherName !in shortTeacherNames) {
                            error(UNKNOWN_TEACHER_MESSAGE)
                        }
                    }
            }
        }
    }
}

// This exact message also identifies teacher errors in existing workbook manifests.
internal const val UNKNOWN_TEACHER_MESSAGE =
    "Этого преподавателя нет в базе данных. Если вы уверены что он есть, то добавьте информацию о нем во вкладке Преподаватели"
