package ru.injent.service.workbook

import org.apache.poi.hssf.usermodel.HSSFSheet
import org.apache.poi.ss.usermodel.CellCopyPolicy
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.ss.util.CellUtil
import ru.injent.web.dto.EditorLayoutChange
import ru.injent.web.dto.EditorLayoutChangeType
import ru.injent.web.dto.EditorMergeChange
import ru.injent.web.dto.EditorMergeChangeType
import kotlin.math.roundToInt

internal fun PoiSheet.applyLayoutChanges(changes: List<EditorLayoutChange>): Boolean {
    val deletions = changes.filter { it.type == EditorLayoutChangeType.DELETE_ROW || it.type == EditorLayoutChangeType.DELETE_COLUMN }
    if (deletions.size > 1 || (deletions.isNotEmpty() && changes.last() != deletions.single())) {
        throw InvalidWorkbookChangesException("Удаляйте по одной строке или столбцу за раз")
    }

    var changed = false
    for ((type, index, pixels) in changes) {
        when (type) {
            EditorLayoutChangeType.ROW_HEIGHT -> {
                if (index !in 0 until rowCount || pixels == null || pixels !in 1..546) {
                    throw InvalidWorkbookChangesException("Недопустимая высота строки")
                }
                val row = sheet.getRow(index)
                val height = row?.heightInPoints ?: sheet.defaultRowHeightInPoints
                if ((height * 96 / 72).roundToInt().coerceAtLeast(1) != pixels) {
                    (row ?: sheet.createRow(index)).heightInPoints = pixels * 72f / 96f
                    changed = true
                }
            }
            EditorLayoutChangeType.COLUMN_WIDTH -> {
                if (index !in 0 until columnCount || pixels == null || pixels !in 1..1785) {
                    throw InvalidWorkbookChangesException("Недопустимая ширина столбца")
                }
                if (sheet.getColumnWidthInPixels(index).roundToInt().coerceAtLeast(1) != pixels) {
                    sheet.resizeColumn(index, pixels)
                    changed = true
                }
            }
            EditorLayoutChangeType.DELETE_ROW -> {
                if (rowCount < 2 || index !in 0 until rowCount) throw InvalidWorkbookChangesException("Эту строку нельзя удалить")
                sheet.deleteAxis(index, rowCount, rows = true)
                changed = true
            }
            EditorLayoutChangeType.DELETE_COLUMN -> {
                if (columnCount < 2 || index !in 0 until columnCount) throw InvalidWorkbookChangesException("Этот столбец нельзя удалить")
                sheet.deleteAxis(index, columnCount, rows = false)
                changed = true
            }
        }
    }
    return changed
}

internal fun PoiSheet.applyMergeChange(change: EditorMergeChange): Boolean {
    val (top, left, bottom, right, type) = change
    if (top !in 0..bottom || bottom >= rowCount || left !in 0..right || right >= columnCount) {
        throw InvalidWorkbookChangesException("Диапазон ячеек выходит за пределы листа")
    }
    val selection = CellRangeAddress(top, bottom, left, right)
    if (type == EditorMergeChangeType.UNMERGE) {
        val affected = merges.withIndex().filter { it.value.intersects(selection) }
        if (affected.isEmpty()) return false
        for ((_, range) in affected) {
            // An empty merged range may define the last row or column of the sheet.
            getOrCreateCell(range.lastRow, range.lastColumn)
        }
        sheet.removeMergedRegions(affected.map { it.index })
        return true
    }

    val range = expandMergedRange(selection)
    if (range.numberOfCells < 2) throw InvalidWorkbookChangesException("Выделите не менее двух ячеек")
    val affected = merges.withIndex().filter { it.value.intersects(range) }
    if (affected.singleOrNull()?.value == range) return false
    sheet.removeMergedRegions(affected.map { it.index })
    try {
        sheet.addMergedRegion(range)
    } catch (error: IllegalStateException) {
        throw InvalidWorkbookChangesException("Диапазон пересекается с формулой массива")
    }
    return true
}

internal fun PoiSheet.expandMergedRange(range: CellRangeAddress): CellRangeAddress {
    do {
        val previousSize = range.numberOfCells
        for (merge in merges) {
            if (!range.intersects(merge)) continue
            range.firstRow = minOf(range.firstRow, merge.firstRow)
            range.lastRow = maxOf(range.lastRow, merge.lastRow)
            range.firstColumn = minOf(range.firstColumn, merge.firstColumn)
            range.lastColumn = maxOf(range.lastColumn, merge.lastColumn)
        }
    } while (previousSize != range.numberOfCells)
    return range
}

private fun Sheet.resizeColumn(index: Int, pixels: Int) {
    // HSSF uses a different conversion factor once a column has a custom width.
    repeat(2) {
        val currentWidth = getColumnWidthInPixels(index)
        if (currentWidth.roundToInt() == pixels) return
        val unitsPerPixel = if (currentWidth > 0) getColumnWidth(index) / currentWidth else 256f / 7f
        setColumnWidth(index, (pixels * unitsPerPixel).roundToInt().coerceIn(1, 255 * 256))
    }
}

internal fun PoiSheet.deleteColumns(columns: List<Int>, preserveMergedValues: Boolean) {
    require(columns.isNotEmpty() && columns.distinct().size == columns.size &&
        columns.size < columnCount && columns.all { it in 0 until columnCount }) { "Invalid column positions." }
    // Move an anchor only if its merged range still has a surviving column.
    for ((offset, column) in columns.sortedDescending().withIndex()) {
        if (preserveMergedValues) {
            for (range in sheet.mergedRegions.filter { it.firstColumn == column && it.lastColumn > column }) {
                val row = sheet.getRow(range.firstRow) ?: continue
                val source = row.getCell(column) ?: continue
                val target = row.getCell(column + 1) ?: row.createCell(column + 1)
                val targetIsEmpty = target.cellType == CellType.BLANK ||
                    target.cellType == CellType.STRING && target.stringCellValue.isEmpty()
                require(!source.isPartOfArrayFormulaGroup && targetIsEmpty && target.hyperlink == null &&
                    target.cellComment == null && source.cellComment == null) {
                    "A merged cell has content or a comment that requires manual review."
                }
                target.setBlank()
                CellUtil.copyCell(source, target, CellCopyPolicy(), null)
            }
        }
        sheet.deleteAxis(column, columnCount - offset, rows = false)
    }
}

private fun Sheet.deleteAxis(index: Int, count: Int, rows: Boolean) {
    val affected = mergedRegions.withIndex().filter { (_, range) ->
        index in if (rows) range.firstRow..range.lastRow else range.firstColumn..range.lastColumn
    }
    val comments = cellComments.values.toList()
    // Removing the original cells first also removes their comments and hyperlinks.
    // POI then adjusts formulas and ranges for the cells that move.
    try {
        removeMergedRegions(affected.map { it.index })
        for (comment in comments) {
            if ((if (rows) comment.row else comment.column) == index) {
                val row = getRow(comment.row) ?: createRow(comment.row)
                (row.getCell(comment.column) ?: row.createCell(comment.column)).removeCellComment()
            }
        }
        if (rows) {
            getRow(index)?.let(::removeRow)
            if (index + 1 < count) {
                shiftRows(index + 1, count - 1, -1, true, false)
                // HSSF can retain an empty record with the last source row's old height.
                getRow(count - 1)?.let(::removeRow)
            }
        } else {
            val columns = (index + 1 until count).map { col ->
                ColumnLayout(getColumnWidth(col), isColumnHidden(col), getColumnStyle(col))
            }
            for (row in this) row.getCell(index)?.let(row::removeCell)
            if (index + 1 < count) shiftColumns(index + 1, count - 1, -1)
            for ((offset, layout) in columns.withIndex()) {
                val col = index + offset
                setColumnWidth(col, layout.width)
                setColumnHidden(col, layout.hidden)
                setDefaultColumnStyle(col, layout.style ?: workbook.getCellStyleAt(0))
            }
            setColumnWidth(count - 1, defaultColumnWidth * 256)
            setColumnHidden(count - 1, false)
            setDefaultColumnStyle(count - 1, workbook.getCellStyleAt(0))

            if (this is HSSFSheet) {
                comments.filter { it.column > index }.sortedBy { it.column }.forEach { it.column-- }
            }
        }
        for ((_, range) in affected) {
            val lastRow = range.lastRow - if (rows) 1 else 0
            val lastColumn = range.lastColumn - if (rows) 0 else 1
            if (lastRow >= range.firstRow && lastColumn >= range.firstColumn) {
                val shortened = CellRangeAddress(range.firstRow, lastRow, range.firstColumn, lastColumn)
                if (shortened.numberOfCells > 1) addMergedRegion(shortened)
            }
        }
    } catch (error: IllegalStateException) {
        throw InvalidWorkbookChangesException(error.message ?: "Не удалось изменить размер листа")
    }
}

private data class ColumnLayout(
    val width: Int,
    val hidden: Boolean,
    val style: org.apache.poi.ss.usermodel.CellStyle?,
)
