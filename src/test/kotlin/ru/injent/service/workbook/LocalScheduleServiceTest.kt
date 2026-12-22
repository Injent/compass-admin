package ru.injent.service.workbook

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType
import org.slf4j.LoggerFactory
import ru.injent.database.ScheduleFileApprovalsTable
import ru.injent.database.ScheduleGroupsTable
import ru.injent.database.TeachersTable
import ru.injent.domain.FileStatus
import ru.injent.service.ScheduleChangeTracker
import ru.injent.service.ScheduleGroupService
import ru.injent.service.teacher.TeacherService
import ru.injent.service.validator.LegendValidator
import ru.injent.service.validator.LessonValidator
import ru.injent.service.validator.TeacherValidator
import ru.injent.web.dto.EditorCellChange
import ru.injent.web.dto.EditorUpdateRequest
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class LocalScheduleServiceTest {
    @Test
    fun `rewrites inline text while retaining Excel note and style`() = runBlocking {
        withStore { root, service ->
            val incoming = root.resolve("inline.xlsx")
            XSSFWorkbook().use { workbook ->
                val sheet = workbook.createSheet("Расписание")
                val cell = sheet.createRow(0).createCell(0)
                cell.ctCell.t = STCellType.INLINE_STR
                cell.ctCell.addNewIs().t = "исходное значение"
                cell.cellStyle = workbook.createCellStyle().apply { wrapText = true }
                cell.cellComment = sheet.createDrawingPatriarch()
                    .createCellComment(workbook.creationHelper.createClientAnchor()).apply {
                        string = workbook.creationHelper.createRichTextString("примечание")
                    }
                Files.newOutputStream(incoming).use(workbook::write)
            }
            service.upload("Расписание", incoming)
            val id = service.files.value.single().fileId
            val before = service.getEditorWorkbook(id)
            assertEquals("исходное значение", before.sheets.single().cells.single().text)
            val after = service.updateEditorWorkbook(id, EditorUpdateRequest(
                before.revision, listOf(EditorCellChange(0, 0, 0, "новое значение")),
            ))
            val cell = after.sheets.single().cells.single()
            assertNotEquals(before.revision, after.revision)
            assertEquals("новое значение", cell.text)
            assertEquals("примечание", cell.note)
            assertEquals(true, cell.style?.wrap)
            assertEquals(after, service.getEditorWorkbook(id))
        }
    }

    @Test
    fun `imports legacy workbook under original ID and restores it from local storage after restart`() = runBlocking {
        withStore { root, service ->
            val folder = Files.createDirectories(root.resolve("import/legacy_id-5"))
            val incoming = folder.resolve("Расписание.xls")
            HSSFWorkbook().use { workbook ->
                val sheet = workbook.createSheet("Расписание")
                sheet.createRow(0).createCell(0).setCellValue("Заголовок")
                val cell = sheet.createRow(1).createCell(0)
                cell.setCellValue("Расписание")
                cell.cellStyle = workbook.createCellStyle().apply {
                    fillPattern = FillPatternType.SOLID_FOREGROUND
                    fillForegroundColor = IndexedColors.LIGHT_YELLOW.index
                    borderBottom = BorderStyle.MEDIUM
                }
                val formula = sheet.getRow(1).createCell(1).apply { cellFormula = "1+2" }
                workbook.creationHelper.createFormulaEvaluator().evaluateFormulaCell(formula)
                Files.newOutputStream(incoming).use(workbook::write)
            }
            service.loadFiles().getOrThrow()
            val id = "legacy_id-5"
            assertEquals(id, service.files.value.single().fileId)
            val before = service.getEditorWorkbook(id)
            assertEquals("#ffff99", before.sheets.single().cells.first { it.row == 1 && it.col == 0 }.style?.backgroundColor)
            val exported = ByteArrayOutputStream()
            service.exportAsXlsxTo(id, exported).getOrThrow()
            XSSFWorkbook(exported.toByteArray().inputStream()).use {
                val sheet = it.getSheetAt(0)
                assertEquals("Расписание", sheet.getRow(1).getCell(0).stringCellValue)
                assertEquals(BorderStyle.MEDIUM, sheet.getRow(1).getCell(0).cellStyle.borderBottom)
                assertEquals("1+2", sheet.getRow(1).getCell(1).cellFormula)
                assertEquals(3.0, sheet.getRow(1).getCell(1).numericCellValue)
            }
            val result = root.resolve("comparison.xlsx")
            service.compare(id, incoming, result)
            openWorkbook(result).use { workbook ->
                assertEquals(listOf("Старое", "Новое"), workbook.map { it.sheetName })
            }
            service.freeFiles(listOf(id)).getOrThrow()
            assertFailsWith<WorkbookNotFoundException> { service.getEditorWorkbook(id) }

            val restarted = createService(root)
            restarted.loadFiles().getOrThrow()
            assertEquals(FileStatus.EMPTY, restarted.files.value.single().status)
            restarted.restore(id).getOrThrow()
            assertEquals(before, restarted.getEditorWorkbook(id))
            assertNull(restarted.files.value.singleOrNull { it.fileId != id })
        }
    }

    @Test
    fun `local approval ignores pending removals from legacy files awaiting import`() = runBlocking {
        withStore { root, service ->
            val groups = ScheduleGroupService(openDatabase(root))
            groups.syncGroups("awaiting-import", listOf("ИСТ-101"))
            groups.markFilesDeleted(listOf("awaiting-import"))
            assertEquals(listOf("ист-101"), groups.groupsToRemove())
            service.loadFiles().getOrThrow()
            assertEquals(emptyList(), service.groupsToRemove())
        }
    }

    private suspend fun withStore(block: suspend (Path, LocalScheduleService) -> Unit) {
        val root = Files.createTempDirectory("local-schedules-test-")
        try {
            val service = createService(root)
            service.loadFiles().getOrThrow()
            block(root, service)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun createService(root: Path): LocalScheduleService {
        val database = openDatabase(root)
        transaction(database) { SchemaUtils.create(TeachersTable, ScheduleGroupsTable, ScheduleFileApprovalsTable) }
        return LocalScheduleService(
            root, LoggerFactory.getLogger(javaClass), Dispatchers.IO,
            LegendValidator(), LessonValidator(), TeacherValidator(TeacherService(database)),
            ScheduleGroupService(database), ScheduleChangeTracker(database),
        )
    }

    private fun openDatabase(root: Path): Database =
        Database.connect("jdbc:sqlite:${root.resolve("compass.db")}", driver = "org.sqlite.JDBC")
}
