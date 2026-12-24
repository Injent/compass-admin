package ru.injent.service.workbook

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.util.CellRangeAddress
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
import ru.injent.web.dto.EditorBorderPreset
import ru.injent.web.dto.EditorCellChange
import ru.injent.web.dto.EditorFontColor
import ru.injent.web.dto.EditorFormatChange
import ru.injent.web.dto.EditorLayoutChange
import ru.injent.web.dto.EditorLayoutChangeType
import ru.injent.web.dto.EditorMerge
import ru.injent.web.dto.EditorMergeChange
import ru.injent.web.dto.EditorMergeChangeType
import ru.injent.web.dto.EditorUpdateRequest
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class LocalScheduleServiceTest {
    @Test
    fun `uploads Excel with incomplete font colors`() = runBlocking {
        withStore { root, service ->
            val incoming = root.resolve("colors.xlsx")
            XSSFWorkbook().use { workbook ->
                val row = workbook.createSheet("Расписание").createRow(0)
                val colors = listOf(byteArrayOf(), byteArrayOf(-1), byteArrayOf(-1, 0, 0))
                colors.forEachIndexed { column, rgb ->
                    val font = workbook.createFont().apply { ctFont.addNewColor().rgb = rgb }
                    row.createCell(column).apply {
                        setCellValue("Ячейка ${column + 1}")
                        cellStyle = workbook.createCellStyle().apply { setFont(font) }
                    }
                }
                Files.newOutputStream(incoming).use(workbook::write)
            }

            service.upload("Цвета", incoming)
            val file = service.files.value.single()
            val cells = service.getEditorWorkbook(file.fileId).sheets.single().cells.sortedBy { it.col }
            assertEquals(listOf(null, null, "#ff0000"), cells.map { it.style?.fontColor })

            fun assertNormalized(workbook: XSSFWorkbook) {
                val row = workbook.getSheetAt(0).getRow(0)
                val colors = row.map { workbook.getFontAt(it.cellStyle.fontIndex).ctFont.getColorArray(0) }
                assertEquals(listOf(false, false, true), colors.map { it.isSetRgb })
                assertEquals(listOf<Byte>(-1, -1, 0, 0), colors.last().rgb.toList())
            }

            val store = ScheduleWorkbookStore(root)
            val stored = store.path(store.readEntries().single())
            openWorkbook(stored).use { assertNormalized(it as XSSFWorkbook) }

            // An existing revision can still contain the original, unnormalized styles.
            Files.copy(incoming, stored, REPLACE_EXISTING)
            val exported = ByteArrayOutputStream()
            service.exportAsXlsxTo(file.fileId, exported).getOrThrow()
            XSSFWorkbook(exported.toByteArray().inputStream()).use(::assertNormalized)
        }
    }

    @Test
    fun `persists cell formatting and range borders in Excel files`() = runBlocking {
        withStore { root, service ->
            for ((extension, book) in listOf("xlsx" to XSSFWorkbook(), "xls" to HSSFWorkbook())) {
                val path = root.resolve("format.$extension")
                book.use { workbook ->
                    val sheet = workbook.createSheet("Расписание")
                    val cell = sheet.createRow(0).createCell(0)
                    cell.setCellValue("Заголовок")
                    cell.cellStyle = workbook.createCellStyle().apply {
                        wrapText = true
                        setFont(workbook.createFont().apply { italic = true })
                    }
                    sheet.addMergedRegion(CellRangeAddress(0, 0, 0, 1))
                    sheet.createRow(2).createCell(2).setCellValue("Другая ячейка")
                    Files.newOutputStream(path).use(workbook::write)
                }
                service.upload("Формат $extension", path)
                val id = service.files.value.single { it.name == "Формат $extension" }.fileId
                val before = service.getEditorWorkbook(id)
                val formatted = service.updateEditorWorkbook(id, EditorUpdateRequest(
                    before.revision, formatChanges = listOf(
                        EditorFormatChange(0, 0, 1, 1, bold = true, fontColor = EditorFontColor.RED, center = true,
                            border = EditorBorderPreset.THICK_OUTER),
                    ),
                ))
                val cells = formatted.sheets.single().cells.associateBy { it.row to it.col }
                val merged = cells.getValue(0 to 0).style
                assertEquals(true, merged?.bold)
                assertEquals(true, merged?.wrap)
                assertEquals("#ff0000", merged?.fontColor)
                assertEquals("center", merged?.horizontalAlign)
                assertEquals("middle", merged?.verticalAlign)
                assertEquals("3px solid #000000", merged?.borders?.right)
                assertNull(merged?.borders?.bottom)
                assertNull(cells.getValue(1 to 0).style?.borders?.right)
                assertEquals("3px solid #000000", cells.getValue(1 to 1).style?.borders?.bottom)

                val reset = service.updateEditorWorkbook(id, EditorUpdateRequest(
                    formatted.revision,
                    changes = listOf(EditorCellChange(0, 1, 1, "Новый текст")),
                    formatChanges = listOf(EditorFormatChange(0, 1, 0, 1, bold = false, fontColor = EditorFontColor.AUTO,
                        border = EditorBorderPreset.NONE)),
                ))
                val resetCells = reset.sheets.single().cells.associateBy { it.row to it.col }
                val cleared = resetCells.getValue(0 to 0).style
                assertEquals(false, cleared?.bold)
                assertNotEquals("#ff0000", cleared?.fontColor)
                assertNull(cleared?.borders)
                assertEquals("#ff0000", resetCells.getValue(1 to 1).style?.fontColor)
                assertEquals("Новый текст", resetCells.getValue(1 to 1).text)
                assertEquals(reset, service.getEditorWorkbook(id))

                val exported = ByteArrayOutputStream()
                service.exportAsXlsxTo(id, exported).getOrThrow()
                XSSFWorkbook(exported.toByteArray().inputStream()).use { workbook ->
                    val sheet = workbook.getSheetAt(0)
                    val header = sheet.getRow(0).getCell(0)
                    assertEquals(true, workbook.getFontAt(header.cellStyle.fontIndex).italic)
                    assertEquals(BorderStyle.NONE, sheet.getRow(0).getCell(1).cellStyle.borderRight)
                    assertEquals(BorderStyle.THICK, sheet.getRow(1).getCell(1).cellStyle.borderBottom)
                }
            }
        }
    }

    @Test
    fun `merges and unmerges Excel ranges without losing covered values`() = runBlocking {
        withStore { root, service ->
            for ((extension, book) in listOf("xlsx" to XSSFWorkbook(), "xls" to HSSFWorkbook())) {
                val path = root.resolve("merge.$extension")
                book.use { workbook ->
                    val sheet = workbook.createSheet("Расписание")
                    sheet.createRow(0).apply {
                        createCell(0).setCellValue("Верхняя левая")
                        createCell(1).setCellValue("Скрытое значение")
                    }
                    sheet.addMergedRegion(CellRangeAddress(1, 2, 1, 2))
                    Files.newOutputStream(path).use(workbook::write)
                }
                service.upload("Объединение $extension", path)
                val id = service.files.value.single { it.name == "Объединение $extension" }.fileId
                val before = service.getEditorWorkbook(id)
                val merged = service.updateEditorWorkbook(id, EditorUpdateRequest(before.revision,
                    mergeChange = EditorMergeChange(0, 0, 1, 1, EditorMergeChangeType.MERGE),
                ))
                assertEquals(listOf(EditorMerge(0, 0, 3, 3)), merged.sheets.single().merges)
                assertEquals(merged, service.getEditorWorkbook(id))

                val split = service.updateEditorWorkbook(id, EditorUpdateRequest(merged.revision,
                    mergeChange = EditorMergeChange(2, 2, 2, 2, EditorMergeChangeType.UNMERGE),
                ))
                val sheet = split.sheets.single()
                assertEquals(emptyList(), sheet.merges)
                assertEquals(3, sheet.rowHeights.size)
                assertEquals(3, sheet.columnWidths.size)
                assertEquals("Скрытое значение", sheet.cells.single { it.row == 0 && it.col == 1 }.text)
                assertEquals(split, service.getEditorWorkbook(id))
                val undone = service.updateEditorWorkbook(id, EditorUpdateRequest(split.revision, undo = true))
                assertEquals(merged.sheets, undone.sheets)

                assertFailsWith<InvalidWorkbookChangesException> {
                    service.updateEditorWorkbook(id, EditorUpdateRequest(undone.revision,
                        mergeChange = EditorMergeChange(0, 0, 3, 1, EditorMergeChangeType.MERGE),
                    ))
                }
                assertEquals(undone, service.getEditorWorkbook(id))
            }
        }
    }

    @Test
    fun `resizes and deletes rows and columns in Excel files while preserving other sheets`() = runBlocking {
        withStore { root, service ->
            for ((extension, book) in listOf("xlsx" to XSSFWorkbook(), "xls" to HSSFWorkbook())) {
                val incoming = root.resolve("layout.$extension")
                book.use { workbook ->
                    val sheet = workbook.createSheet("Расписание")
                    sheet.createRow(0).createCell(0).setCellValue("Заголовок")
                    sheet.addMergedRegion(CellRangeAddress(0, 0, 0, 2))
                    sheet.createRow(1).createCell(1).setCellValue("Удалить")
                    sheet.createRow(2).createCell(2).cellFormula = "1+2"
                    workbook.createSheet("Приложение").createRow(0).createCell(0).setCellValue("Сохранить")
                    Files.newOutputStream(incoming).use(workbook::write)
                }
                service.upload("Размеры $extension", incoming)
                val id = service.files.value.first { it.name == "Размеры $extension" }.fileId
                fun layout(revision: String, type: EditorLayoutChangeType, index: Int, pixels: Int? = null) =
                    EditorUpdateRequest(revision, layoutChanges = listOf(EditorLayoutChange(type, index, pixels)))
                val before = service.getEditorWorkbook(id)
                val widened = service.updateEditorWorkbook(id, layout(before.revision, EditorLayoutChangeType.COLUMN_WIDTH, 2, 134))
                val resized = service.updateEditorWorkbook(id, layout(widened.revision, EditorLayoutChangeType.ROW_HEIGHT, 2, 64))
                assertEquals(134, resized.sheets.single().columnWidths[2])
                assertEquals(64, resized.sheets.single().rowHeights[2])
                val columns = service.updateEditorWorkbook(id, layout(resized.revision, EditorLayoutChangeType.DELETE_COLUMN, 1))
                val rows = service.updateEditorWorkbook(id, layout(columns.revision, EditorLayoutChangeType.DELETE_ROW, 1))
                assertEquals(listOf(0, 1), rows.sheets.single().columnWidths.indices.toList())
                assertEquals(134, rows.sheets.single().columnWidths[1])
                assertEquals(64, rows.sheets.single().rowHeights[1])
                assertEquals(2, rows.sheets.single().merges.single().colSpan)
                assertEquals(rows, service.getEditorWorkbook(id))

                val formulaReplacement = service.updateEditorWorkbook(id, EditorUpdateRequest(
                    rows.revision, listOf(EditorCellChange(0, 1, 1, "=текст")),
                ))
                assertEquals("=текст", formulaReplacement.sheets.single().cells.first { it.row == 1 && it.col == 1 }.text)
                val exported = ByteArrayOutputStream()
                service.exportAsXlsxTo(id, exported).getOrThrow()
                XSSFWorkbook(exported.toByteArray().inputStream()).use { workbook ->
                    assertEquals("=текст", workbook.getSheetAt(0).getRow(1).getCell(1).stringCellValue)
                    assertEquals("Сохранить", workbook.getSheetAt(1).getRow(0).getCell(0).stringCellValue)
                }

                val reopened = createService(root)
                reopened.loadFiles().getOrThrow()
                var previous = reopened.getEditorWorkbook(id)
                assertEquals(5, previous.undoCount)
                for (expected in listOf(rows, columns, resized, widened, before)) {
                    val undone = reopened.updateEditorWorkbook(id, EditorUpdateRequest(previous.revision, undo = true))
                    assertEquals(expected.sheets, undone.sheets)
                    assertEquals(expected.undoCount, undone.undoCount)
                    assertNotEquals(expected.revision, undone.revision)
                    previous = undone
                }
                assertEquals(previous, reopened.updateEditorWorkbook(id, EditorUpdateRequest(previous.revision, undo = true)))
                assertFailsWith<WorkbookRevisionConflictException> {
                    reopened.updateEditorWorkbook(id, EditorUpdateRequest(before.revision, undo = true))
                }
                val restored = root.resolve("workbooks").resolve(id).resolve("${previous.revision}.$extension")
                assertEquals(-1L, Files.mismatch(incoming, restored))
                service.loadFiles().getOrThrow()
            }
        }
    }

    @Test
    fun `retains at most 75 saved editor actions`() = runBlocking {
        withStore { root, service ->
            val incoming = root.resolve("history.xls")
            HSSFWorkbook().use { workbook ->
                workbook.createSheet("Расписание").createRow(0).createCell(0).setCellValue("0")
                Files.newOutputStream(incoming).use(workbook::write)
            }
            service.upload("История", incoming)
            val id = service.files.value.single().fileId
            var snapshot = service.getEditorWorkbook(id)
            for (step in 1..76) {
                snapshot = service.updateEditorWorkbook(id, EditorUpdateRequest(
                    snapshot.revision, changes = listOf(EditorCellChange(0, 0, 0, step.toString())),
                ))
            }
            assertEquals(75, snapshot.undoCount)
            assertEquals(snapshot, service.updateEditorWorkbook(id, EditorUpdateRequest(
                snapshot.revision, changes = listOf(EditorCellChange(0, 0, 0, "76")),
            )))
            val slot = root.resolve("workbooks").resolve(id)
            assertEquals(76L, Files.list(slot).use { files -> files.filter { it.toString().endsWith(".xls") }.count() })
            for (step in 75 downTo 1) {
                snapshot = service.updateEditorWorkbook(id, EditorUpdateRequest(snapshot.revision, undo = true))
                assertEquals(step.toString(), snapshot.sheets.single().cells.single().text)
            }
            assertEquals(0, snapshot.undoCount)
            assertEquals(1L, Files.list(slot).use { files -> files.filter { it.toString().endsWith(".xls") }.count() })
        }
    }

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
