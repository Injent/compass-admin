package ru.injent.service.workbook

import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.Cell
import org.apache.poi.ss.usermodel.CellStyle
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.ss.util.CellAddress
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFCell
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFColor
import org.apache.poi.xssf.usermodel.XSSFFont
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType
import ru.injent.web.dto.EditorBorders
import ru.injent.web.dto.EditorCell
import ru.injent.web.dto.EditorCellChange
import ru.injent.web.dto.EditorCellStyle
import ru.injent.web.dto.EditorMerge
import ru.injent.web.dto.EditorSheet
import ru.injent.web.dto.EditorWorkbook
import java.security.MessageDigest
import kotlin.math.roundToInt
import ru.injent.service.validator.Cell as ValidationCell

internal const val GROUP_CONFLICT_NOTE_PREFIX = "Такая группа уже есть в файле "
private const val LEGACY_VALIDATION_FILL = "#f4c6c3"

internal class PoiSheet(val sheet: Sheet) {
    val merges: List<CellRangeAddress> = sheet.mergedRegions
    private val comments = sheet.cellComments
    private val mergeOrigins = merges.associateBy { it.firstRow to it.firstColumn }
    private val lastMergeColumnByRow = merges.groupingBy { it.firstRow }
        .fold(-1) { last, merge -> maxOf(last, merge.firstColumn) }

    val rowCount = maxOf(
        1, sheet.lastRowNum + 1,
        (merges.maxOfOrNull { it.lastRow } ?: -1) + 1,
        (comments.keys.maxOfOrNull { it.row } ?: -1) + 1,
    )
    val columnCount = maxOf(
        1, sheet.maxOfOrNull { it.lastCellNum.toInt() } ?: 0,
        (merges.maxOfOrNull { it.lastColumn } ?: -1) + 1,
        (comments.keys.maxOfOrNull { it.column } ?: -1) + 1,
    )
    private lateinit var mergedCells: ByteArray

    fun indexMergedCells() {
        mergedCells = ByteArray(rowCount * columnCount)
        for (merge in merges) {
            for (row in merge.firstRow..merge.lastRow) for (col in merge.firstColumn..merge.lastColumn) {
                val position = row * columnCount + col
                require(mergedCells[position].toInt() == 0) { "В книге есть пересекающиеся объединения ячеек" }
                mergedCells[position] = if (row == merge.firstRow && col == merge.firstColumn) 1 else 2
            }
        }
    }

    private val formatter = DataFormatter().apply { setUseCachedValuesForFormulaCells(true) }
    private val styles = mutableMapOf<Short, EditorCellStyle>()

    fun validationRows(): List<List<ValidationCell>> {
        if (!::mergedCells.isInitialized) indexMergedCells()
        return List(rowCount, ::validationRow)
    }

    private fun validationRow(row: Int): List<ValidationCell> {
        val physicalRow = sheet.getRow(row)
        val columns = maxOf(physicalRow?.lastCellNum?.toInt() ?: 0, 0)
        val mergedColumns = (lastMergeColumnByRow[row] ?: -1) + 1
        return List(maxOf(columns, mergedColumns)) { col ->
            val cell = physicalRow?.getCell(col)
            val merge = mergeOrigins[row to col]
            val style = formatAt(row, col)
            val borders = style?.borders
            ValidationCell(
                rowIdx = row,
                colIdx = col,
                endRowIdx = merge?.lastRow ?: row,
                endColIdx = merge?.lastColumn ?: col,
                rawValue = cell?.takeUnless { isCovered(row, col) }?.let(formatter::formatCellValue),
                isRedText = style?.fontColor?.substring(1, 3)?.toInt(16)?.let { it >= 230 } ?: false,
                isBoldText = style?.bold ?: false,
                borders = borders?.let {
                    ValidationCell.Borders(it.top != null, it.left != null, it.right != null, it.bottom != null)
                },
            )
        }
    }

    fun editorSheet(errors: Map<Pair<Int, Int>, String>): EditorSheet {
        val positions = buildSet {
            sheet.forEach { row -> row.forEach { add(it.rowIndex to it.columnIndex) } }
            addAll(mergeOrigins.keys)
            addAll(comments.keys.map { it.row to it.column })
            addAll(errors.keys)
            val styledColumns = (0 until columnCount).filter { col ->
                sheet.getColumnStyle(col)?.index?.toInt()?.let { it != 0 } == true
            }
            for (row in 0 until rowCount) {
                val columns = if (sheet.getRow(row)?.isFormatted == true) 0 until columnCount else styledColumns
                columns.forEach { add(row to it) }
            }
        }
        return EditorSheet(
            name = sheet.sheetName,
            rowHeights = List(rowCount) { row ->
                val physicalRow = sheet.getRow(row)
                val height = physicalRow?.heightInPoints ?: sheet.defaultRowHeightInPoints
                (height * 96 / 72).roundToInt().coerceAtLeast(1)
            },
            columnWidths = List(columnCount) { sheet.getColumnWidthInPixels(it).roundToInt().coerceAtLeast(1) },
            merges = merges.map { EditorMerge(it.firstRow, it.firstColumn, it.lastRow - it.firstRow + 1, it.lastColumn - it.firstColumn + 1) },
            cells = positions.map { (row, col) ->
                val cell = sheet.getRow(row)?.getCell(col)
                val note = comments[CellAddress(row, col)]?.string?.string
                val style = formatAt(row, col)?.withGeneralAlignment(cell)
                // Older exports stored the duplicate-group warning and fill in the workbook itself.
                val legacyConflict = note?.startsWith(GROUP_CONFLICT_NOTE_PREFIX) == true
                EditorCell(
                    row = row,
                    col = col,
                    text = formatter.formatCellValue(cell),
                    editable = cell?.isPartOfArrayFormulaGroup != true,
                    note = note.takeUnless { legacyConflict },
                    error = errors[row to col],
                    style = if (legacyConflict && style?.backgroundColor == LEGACY_VALIDATION_FILL) {
                        style.copy(backgroundColor = null)
                    } else style,
                )
            }
        )
    }

    fun canEdit(row: Int, col: Int): Boolean {
        if (row !in 0 until rowCount || col !in 0 until columnCount) return false
        if (sheet.getRow(row)?.getCell(col)?.isPartOfArrayFormulaGroup == true) return false
        return !isCovered(row, col)
    }

    private fun isCovered(row: Int, col: Int): Boolean = mergedCells[row * columnCount + col].toInt() == 2

    fun cellText(row: Int, column: Int): String = formatter.formatCellValue(sheet.getRow(row)?.getCell(column))

    fun write(change: EditorCellChange): Boolean {
        val existing = sheet.getRow(change.row)?.getCell(change.col)
        if (cellText(change.row, change.col) == change.text) return false

        val cell = existing ?: getOrCreateCell(change.row, change.col)
        // POI leaves the old inline text in place if setCellValue is used directly.
        if (change.text.isEmpty() || cell.cellType == CellType.FORMULA || cell is XSSFCell && cell.ctCell.t == STCellType.INLINE_STR) {
            cell.setBlank()
        }
        if (change.text.isNotEmpty()) cell.setCellValue(change.text)
        return true
    }

    fun getOrCreateCell(row: Int, col: Int): Cell {
        val physicalRow = sheet.getRow(row) ?: sheet.createRow(row)
        return physicalRow.getCell(col) ?: physicalRow.createCell(col).also {
            (physicalRow.rowStyle ?: sheet.getColumnStyle(col))?.let { style -> it.cellStyle = style }
        }
    }

    fun mergeStartingAt(row: Int, col: Int): CellRangeAddress? = mergeOrigins[row to col]

    private fun baseStyle(row: Int, col: Int): EditorCellStyle? {
        val physicalRow = sheet.getRow(row)
        val cellStyle = physicalRow?.getCell(col)?.cellStyle ?: physicalRow?.rowStyle ?: sheet.getColumnStyle(col)
        return cellStyle?.let { style -> styles.getOrPut(style.index) { sheet.workbook.editorStyle(style) } }
    }

    private fun formatAt(row: Int, col: Int): EditorCellStyle? {
        val base = baseStyle(row, col)
        val merge = mergeOrigins[row to col] ?: return base
        val headBorders = base?.borders
        val bottom = headBorders?.bottom ?: (merge.firstColumn..merge.lastColumn).firstNotNullOfOrNull {
            baseStyle(merge.lastRow, it)?.borders?.bottom
        }
        val right = headBorders?.right ?: (merge.firstRow..merge.lastRow).firstNotNullOfOrNull {
            baseStyle(it, merge.lastColumn)?.borders?.right
        }
        if (bottom == null && right == null) return base
        return (base ?: EditorCellStyle()).copy(borders = (headBorders ?: EditorBorders()).copy(right = right, bottom = bottom))
    }
}

internal fun Workbook.editorSheets(): List<PoiSheet> {
    require(numberOfSheets in 1..50) { "В книге должно быть от 1 до 50 листов" }
    val sheets = map(::PoiSheet)
    require(sheets.sumOf { it.rowCount.toLong() * it.columnCount } <= 200_000) {
        "Размер листов превышает 200 000 ячеек"
    }
    sheets.forEach(PoiSheet::indexMergedCells)
    return sheets
}

internal fun List<PoiSheet>.snapshot(entry: StoredSchedule, errors: Map<Pair<Int, Int>, String>): EditorWorkbook =
    EditorWorkbook(entry.revision, listOf(first().editorSheet(errors)), entry.undoRevisions.size)

private fun EditorCellStyle.withGeneralAlignment(cell: Cell?): EditorCellStyle {
    if (horizontalAlign != null || cell == null) return this
    val type = if (cell.cellType == CellType.FORMULA) cell.cachedFormulaResultType else cell.cellType
    return when (type) {
        CellType.NUMERIC -> copy(horizontalAlign = "right")
        CellType.BOOLEAN, CellType.ERROR -> copy(horizontalAlign = "center")
        else -> this
    }
}

private fun Workbook.editorStyle(style: CellStyle): EditorCellStyle {
    val font = getFontAt(style.fontIndex)
    val xssf = style as? XSSFCellStyle
    val styleFont = font as? XSSFFont
    fun border(type: BorderStyle, color: XSSFColor?, index: Short): String? {
        val css = when (type) {
            BorderStyle.NONE -> return null
            BorderStyle.DOTTED -> "1px dotted"
            BorderStyle.DASHED, BorderStyle.DASH_DOT, BorderStyle.DASH_DOT_DOT -> "1px dashed"
            BorderStyle.MEDIUM_DASHED, BorderStyle.MEDIUM_DASH_DOT, BorderStyle.MEDIUM_DASH_DOT_DOT,
            BorderStyle.SLANTED_DASH_DOT -> "2px dashed"
            BorderStyle.MEDIUM -> "2px solid"
            BorderStyle.THICK -> "3px solid"
            BorderStyle.DOUBLE -> "3px double"
            else -> "1px solid"
        }
        return "$css ${cssColor(color, index) ?: "#000000"}"
    }
    val borders = EditorBorders(
        top = border(style.borderTop, xssf?.topBorderXSSFColor, style.topBorderColor),
        right = border(style.borderRight, xssf?.rightBorderXSSFColor, style.rightBorderColor),
        bottom = border(style.borderBottom, xssf?.bottomBorderXSSFColor, style.bottomBorderColor),
        left = border(style.borderLeft, xssf?.leftBorderXSSFColor, style.leftBorderColor),
    )
    return EditorCellStyle(
        fontColor = cssColor(styleFont?.xssfColor, font.color),
        backgroundColor = when (style.fillPattern) {
            FillPatternType.NO_FILL -> null
            FillPatternType.SOLID_FOREGROUND -> cssColor(xssf?.fillForegroundXSSFColor, style.fillForegroundColor)
            else -> cssColor(xssf?.fillBackgroundXSSFColor, style.fillBackgroundColor)
                ?: cssColor(xssf?.fillForegroundXSSFColor, style.fillForegroundColor)
        },
        bold = font.bold,
        fontSizePt = (font.fontHeight.toInt() and 0xffff) / 20.0,
        fontFamily = font.fontName,
        rotation = when (val rotation = style.rotation.toInt()) {
            in -90..90 -> -rotation
            in 91..180 -> rotation - 90
            else -> 0
        },
        wrap = style.wrapText,
        horizontalAlign = when (style.alignment) {
            HorizontalAlignment.LEFT -> "left"
            HorizontalAlignment.CENTER, HorizontalAlignment.CENTER_SELECTION -> "center"
            HorizontalAlignment.RIGHT -> "right"
            HorizontalAlignment.JUSTIFY, HorizontalAlignment.DISTRIBUTED -> "justify"
            else -> null
        },
        verticalAlign = when (style.verticalAlignment) {
            VerticalAlignment.TOP -> "top"
            VerticalAlignment.CENTER, VerticalAlignment.JUSTIFY, VerticalAlignment.DISTRIBUTED -> "middle"
            VerticalAlignment.BOTTOM -> "bottom"
        },
        borders = borders.takeUnless { it == EditorBorders() },
    )
}

internal fun Workbook.cssColor(color: XSSFColor?, index: Short): String? {
    val channels = when (this) {
        is HSSFWorkbook -> customPalette.getColor(index)?.triplet?.map(Short::toInt)
        is XSSFWorkbook -> {
            val rgb = color?.rgb ?: color?.takeIf(XSSFColor::isThemed)?.let { theme?.getThemeColor(it.theme)?.rgb }
            rgb?.map { it.toInt() and 0xff }?.map { base ->
                val tint = color?.tint ?: 0.0
                (if (tint < 0) base * (1 + tint) else base + (255 - base) * tint).roundToInt().coerceIn(0, 255)
            }
        }
        else -> null
    }?.takeIf { it.size == 3 } ?: return null
    return channels.joinToString(prefix = "#", separator = "") { "%02x".format(it) }
}

internal fun Workbook.scheduleFingerprint(fileName: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(value: Any) {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8))
        digest.update(bytes)
    }
    add(fileName)
    for (sheet in this) {
        add("sheet")
        add(sheet.sheetName)
        sheet.mergedRegions.sortedWith(compareBy({ it.firstRow }, { it.firstColumn })).forEach {
            add("merge")
            add(it.formatAsString())
        }
        for (row in sheet) for (cell in row) {
            if (cell.cellType == CellType.BLANK) continue
            add("cell")
            add(cell.rowIndex)
            add(cell.columnIndex)
            add(cell.cellType)
            val type = if (cell.cellType == CellType.FORMULA) {
                add(cell.cellFormula)
                cell.cachedFormulaResultType
            } else cell.cellType
            when (type) {
                CellType.STRING -> add(cell.stringCellValue)
                CellType.NUMERIC -> add(cell.numericCellValue)
                CellType.BOOLEAN -> add(cell.booleanCellValue)
                CellType.ERROR -> add(cell.errorCellValue)
                else -> Unit
            }
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
