package ru.injent.service.validator

import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import ru.injent.service.workbook.PoiSheet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScheduleTableBoundsTest {
    @Test
    fun `schedule bounds follow bordered cells instead of fixed rows`() {
        val scope = sheet(
            row(cell("Служебная строка")),
            row(cell("Расписание 2024", bordered = true), cell(), cell(), cell()),
            row(cell(bordered = true), cell("1 корпус", true), cell("2 корпус", true), cell("ПРИ-101", true)),
            row(cell(bordered = true), cell(bordered = true), cell(bordered = true), cell(bordered = true)),
            row(cell("понедельник", true), cell(bordered = true), cell(bordered = true), cell("Математика", true)),
            row(cell(bordered = true)),
            row(cell(), cell(), cell(), cell("Примечание после таблицы")),
        )

        assertEquals(1, scope.firstScheduleRowIdx)
        assertEquals(2, scope.headerRowIdx)
        assertEquals(4, scope.firstDayRowIdx)
        assertEquals(3, scope.subheaderRowIdx)
        assertEquals(5, scope.lastScheduleRowIdx)
        assertEquals(listOf("ПРИ-101"), scope.scheduleGroupNames())
        assertEquals(listOf("Математика"), scope.lessonCells().map(Cell::value))

        with(LegendValidator()) { scope.validate() }
        assertFalse(
            scope.getAccumulatedErrors().any {
                it.comment == "Таблица расписания должна начинаться не раньше второй строки"
            }
        )
    }

    @Test
    fun `schedule table cannot start on first row`() {
        val scope = sheet(row(cell(bordered = true)))

        with(LegendValidator()) { scope.validate() }

        assertTrue(
            scope.getAccumulatedErrors().any {
                it.comment == "Таблица расписания должна начинаться не раньше второй строки"
            }
        )
    }

    @Test
    fun `title on first row is not treated as schedule table start`() {
        val scope = sheet(
            row(cell("Расписание", bordered = true), cell(), cell(), cell()),
            row(cell(bordered = true), cell("1 корпус", true), cell("2 корпус", true), cell("ПРИ-101", true)),
            row(cell("понедельник", true), cell("08.30-10.05", true), cell("09.00-10.35", true), cell("Математика", true)),
        )

        with(LegendValidator()) { scope.validate() }

        assertEquals(0, scope.firstScheduleRowIdx)
        assertEquals(1, scope.headerRowIdx)
        assertFalse(
            scope.getAccumulatedErrors().any {
                it.comment == "Таблица расписания должна начинаться не раньше второй строки"
            }
        )
    }

    @Test
    fun `top-only border does not extend schedule table`() {
        val scope = sheet(
            row(cell(bordered = true)),
            row(cell(bordered = true)),
            row(cell(topBordered = true)),
        )

        assertEquals(0, scope.firstScheduleRowIdx)
        assertEquals(1, scope.lastScheduleRowIdx)
    }

    @Test
    fun `subject details in round brackets are rejected`() {
        val scope = sheet(
            row(cell(), cell("1 корпус", true), cell("2 корпус", true), cell("ПРИ-101", true)),
            row(
                cell("понедельник", true),
                cell("08.30-10.05", true),
                cell("09.00-10.35", true),
                cell("Математика (геометрия) №103 (Кузечева А.В.)", true),
            ),
        )

        with(LessonValidator()) { scope.validate() }

        assertEquals(
            listOf("В круглых скобках должен быть указан только преподаватель. Используйте тире чтобы указать дополнительную информацию"),
            scope.getAccumulatedErrors().map(CellError::comment),
        )
    }

    @Test
    fun `horizontal weekdays and text below schedule are ignored by time validation`() {
        val scope = sheet(
            rows = listOf(
                row(cell("Служебная строка")),
                row(cell("Расписание", true), cell(), cell(), cell()),
                row(cell(bordered = true), cell("1 корпус", true), cell("2 корпус", true), cell("ИСТМ-101", true)),
                row(cell(bordered = true), cell(bordered = true), cell(bordered = true), cell(bordered = true)),
                row(cell("понедельник", true), cell(bordered = true), cell(bordered = true), cell("Самостоятельная работа", true)),
                row(cell("вторник", true), cell(bordered = true), cell(bordered = true), cell("Самостоятельная работа", true)),
                row(cell("среда", true), cell(bordered = true), cell(bordered = true), cell("Самостоятельная работа", true)),
                row(cell("четверг", true), cell(bordered = true), cell(bordered = true), cell("Самостоятельная работа", true)),
                row(cell("суббота", true), cell("11.50-13.25", true), cell("12.20-13.55", true), cell("Пара", true)),
                row(cell(bordered = true), cell("14.00-15.35", true), cell("14.30-16.05", true), cell("Пара", true)),
                row(cell(), cell(), cell(), cell()),
                row(cell(), cell("Начальник учебного отдела", true), cell(bordered = true), cell("С.В.Турова", true)),
            ),
            merges = listOf(
                merge(2, 3, 1, 1),
                merge(2, 3, 2, 2),
                merge(2, 3, 3, 3),
                merge(4, 4, 0, 2),
                merge(5, 5, 0, 2),
                merge(6, 6, 0, 2),
                merge(7, 7, 0, 2),
                merge(8, 9, 0, 0),
            ),
        )

        with(LegendValidator()) { scope.validate() }
        val comments = scope.getAccumulatedErrors().map(CellError::comment)

        assertEquals(9, scope.lastScheduleRowIdx)
        assertEquals(emptyList(), scope.getAccumulatedErrors().filter { it.colIdx == 2 && it.rowIdx in 8..9 })
        assertFalse("В границах дня недели должны быть ячейки времени" in comments)
        assertFalse("Между ячейками времени не должно быть пустых ячеек" in comments)
        assertFalse("После последнего дня недели не должно быть данных вне его объединенной ячейки" in comments)
    }

    @Test
    fun `wide primary group is valid when first day follows header`() {
        val scope = sheet(
            rows = listOf(
                row(cell(bordered = true), cell("1 корпус", true), cell("2 корпус", true), cell("ТМОм-101", true), cell(bordered = true)),
                row(cell("пятница", true), cell("11.50-13.25", true), cell("12.20-13.55", true), cell("Методы и технологии", true), cell(bordered = true)),
                row(cell(bordered = true), cell("14.00-15.35", true), cell("14.30-16.05", true), cell("Организация производственных процессов", true), cell(bordered = true)),
            ),
            merges = listOf(
                merge(0, 0, 3, 4),
                merge(1, 2, 0, 0),
                merge(1, 1, 3, 4),
                merge(2, 2, 3, 4),
            ),
        )

        with(LegendValidator()) { scope.validate() }

        assertEquals(0, scope.headerRowIdx)
        assertEquals(1, scope.firstDayRowIdx)
        assertEquals(null, scope.subheaderRowIdx)
        assertEquals(listOf("ТМОм-101"), scope.scheduleGroupNames())
        assertEquals(
            listOf("Методы и технологии", "Организация производственных процессов"),
            scope.lessonCells().map(Cell::value),
        )
        assertFalse(
            scope.getAccumulatedErrors().any {
                it.comment == "Заголовок без подзаголовков не должен объединяться по столбцам"
            }
        )
    }

    private fun sheet(vararg rows: List<FixtureCell>): SheetValidatorScope =
        sheet(rows.toList(), emptyList())

    private fun sheet(rows: List<List<FixtureCell>>, merges: List<CellRangeAddress>): SheetValidatorScope =
        XSSFWorkbook().use { workbook ->
            val sheet = workbook.createSheet()
            val bottomBorder = workbook.createCellStyle().apply { borderBottom = BorderStyle.THIN }
            val topBorder = workbook.createCellStyle().apply { borderTop = BorderStyle.THIN }
            rows.forEachIndexed { rowIndex, entries ->
                val row = sheet.createRow(rowIndex)
                entries.forEachIndexed { column, fixture ->
                    val cell = row.createCell(column)
                    fixture.value?.let(cell::setCellValue)
                    if (fixture.bordered) cell.cellStyle = bottomBorder
                    if (fixture.topBordered) cell.cellStyle = topBorder
                }
            }
            merges.forEach(sheet::addMergedRegion)
            SheetValidatorScope(PoiSheet(sheet).validationRows())
        }

    private fun merge(startRow: Int, endRow: Int, startCol: Int, endCol: Int): CellRangeAddress =
        CellRangeAddress(startRow, endRow, startCol, endCol)

    private fun row(vararg cells: FixtureCell): List<FixtureCell> = cells.toList()

    private fun cell(value: String? = null, bordered: Boolean = false, topBordered: Boolean = false): FixtureCell =
        FixtureCell(value, bordered, topBordered)

    private data class FixtureCell(val value: String?, val bordered: Boolean, val topBordered: Boolean)
}
