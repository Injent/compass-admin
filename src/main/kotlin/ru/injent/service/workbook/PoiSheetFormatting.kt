package ru.injent.service.workbook

import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.CellStyle
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.Font
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFColor
import org.apache.poi.xssf.usermodel.XSSFFont
import ru.injent.web.dto.EditorBorderPreset
import ru.injent.web.dto.EditorFontColor
import ru.injent.web.dto.EditorFormatChange

internal fun PoiSheet.applyFormatChanges(changes: List<EditorFormatChange>): Boolean {
    if (changes.isEmpty()) return false
    val formatter = CellFormatter(this)
    var formattedCells = 0L
    var edited = false
    for (change in changes) {
        if (change.top !in 0..change.bottom || change.bottom >= rowCount ||
            change.left !in 0..change.right || change.right >= columnCount
        ) {
            throw InvalidWorkbookChangesException("Диапазон форматирования выходит за пределы листа")
        }
        val range = expandMergedRange(CellRangeAddress(change.top, change.bottom, change.left, change.right))
        formattedCells += range.numberOfCells
        if (formattedCells > 200_000) throw InvalidWorkbookChangesException("Слишком много ячеек для форматирования")
        for (row in range.firstRow..range.lastRow) for (col in range.firstColumn..range.lastColumn) {
            if (!canEdit(row, col)) continue
            val cellRange = mergeStartingAt(row, col) ?: CellRangeAddress(row, row, col, col)
            if (formatter.apply(change, range, cellRange)) edited = true
        }
    }
    return edited
}

private class CellFormatter(private val poiSheet: PoiSheet) {
    private val sheet = poiSheet.sheet
    private val workbook = sheet.workbook
    private val defaultStyle = workbook.getCellStyleAt(if (workbook is HSSFWorkbook) 15 else 0)
    private val fonts = mutableMapOf<FontChange, Font>()
    private val styles = mutableMapOf<StyleChange, CellStyle>()

    fun apply(change: EditorFormatChange, selection: CellRangeAddress, cell: CellRangeAddress): Boolean {
        if (change.clear) return clear(cell)

        val border = change.border
        if (border == null) return applyAt(cell.firstRow, cell.firstColumn, change.bold, change.fontColor, change.center, Borders())

        val strength = when (border) {
            EditorBorderPreset.NONE -> BorderStyle.NONE
            EditorBorderPreset.THICK_OUTER -> BorderStyle.THICK
            else -> BorderStyle.THIN
        }
        val top = border.includes(EditorBorderPreset.TOP, cell.firstRow == selection.firstRow)
        val right = border.includes(EditorBorderPreset.RIGHT, cell.lastColumn == selection.lastColumn)
        val bottom = border.includes(EditorBorderPreset.BOTTOM, cell.lastRow == selection.lastRow)
        val left = border.includes(EditorBorderPreset.LEFT, cell.firstColumn == selection.firstColumn)
        var edited = false
        for (row in cell.firstRow..cell.lastRow) for (col in cell.firstColumn..cell.lastColumn) {
            val origin = row == cell.firstRow && col == cell.firstColumn
            val clear = border == EditorBorderPreset.NONE
            val borders = Borders(
                strength.takeIf { clear || top && row == cell.firstRow },
                strength.takeIf { clear || right && (col == cell.lastColumn || origin) },
                strength.takeIf { clear || bottom && (row == cell.lastRow || origin) },
                strength.takeIf { clear || left && col == cell.firstColumn },
            )
            if (applyAt(row, col, change.bold.takeIf { origin }, change.fontColor.takeIf { origin }, origin && change.center, borders)) {
                edited = true
            }
        }
        return edited
    }

    private fun clear(range: CellRangeAddress): Boolean {
        var edited = false
        for (row in range.firstRow..range.lastRow) for (col in range.firstColumn..range.lastColumn) {
            val cell = sheet.getRow(row)?.getCell(col)
            if (cell?.isPartOfArrayFormulaGroup == true) continue
            if (cell != null && cell.cellType != CellType.BLANK) {
                cell.setBlank()
                edited = true
            }
            if (sheet.styleAt(row, col).index != defaultStyle.index) {
                (cell ?: poiSheet.getOrCreateCell(row, col)).cellStyle = defaultStyle
                edited = true
            }
        }
        return edited
    }

    private fun applyAt(row: Int, col: Int, bold: Boolean?, color: EditorFontColor?, center: Boolean, borders: Borders): Boolean {
        val base = sheet.styleAt(row, col)
        val font = workbook.getFontAt(base.fontIndex)
        val fontChange = FontChange(
            font.index,
            bold?.takeIf { it != font.bold },
            color?.takeUnless { workbook.matchesColor(font, it) },
        )
        val centerChanged = center && (base.alignment != HorizontalAlignment.CENTER || base.verticalAlignment != VerticalAlignment.CENTER)
        val borderChange = borders.differenceFrom(base)
        if (fontChange.bold == null && fontChange.color == null && !centerChanged && borderChange == Borders()) return false

        val cell = poiSheet.getOrCreateCell(row, col)
        cell.cellStyle = styles.getOrPut(StyleChange(base.index, fontChange, centerChanged, borderChange)) {
            val style = try {
                workbook.createCellStyle()
            } catch (_: IllegalStateException) {
                throw InvalidWorkbookChangesException("В книге достигнут предел количества стилей Excel")
            }
            style.cloneStyleFrom(base)
            if (fontChange.bold != null || fontChange.color != null) {
                style.setFont(fonts.getOrPut(fontChange) { workbook.copyFont(font, fontChange) })
            }
            if (centerChanged) {
                style.alignment = HorizontalAlignment.CENTER
                style.verticalAlignment = VerticalAlignment.CENTER
            }
            borderChange.applyTo(style)
            style
        }
        return true
    }
}

private fun EditorBorderPreset.includes(edge: EditorBorderPreset, onPerimeter: Boolean): Boolean =
    this == EditorBorderPreset.ALL || onPerimeter &&
        (this == edge || this == EditorBorderPreset.OUTER || this == EditorBorderPreset.THICK_OUTER)

private fun Sheet.styleAt(row: Int, col: Int): CellStyle {
    val physicalRow = getRow(row)
    return physicalRow?.getCell(col)?.cellStyle ?: physicalRow?.rowStyle ?: getColumnStyle(col)
        ?: workbook.getCellStyleAt(if (workbook is HSSFWorkbook) 15 else 0)
}

private data class FontChange(val base: Int, val bold: Boolean?, val color: EditorFontColor?)
private data class StyleChange(val base: Short, val font: FontChange, val center: Boolean, val borders: Borders)

private data class Borders(
    val top: BorderStyle? = null,
    val right: BorderStyle? = null,
    val bottom: BorderStyle? = null,
    val left: BorderStyle? = null,
) {
    fun differenceFrom(style: CellStyle) = Borders(
        top?.takeIf { it != style.borderTop },
        right?.takeIf { it != style.borderRight },
        bottom?.takeIf { it != style.borderBottom },
        left?.takeIf { it != style.borderLeft },
    )

    fun applyTo(style: CellStyle) {
        top?.let { style.borderTop = it }
        right?.let { style.borderRight = it }
        bottom?.let { style.borderBottom = it }
        left?.let { style.borderLeft = it }
    }
}

private fun Workbook.matchesColor(font: Font, color: EditorFontColor): Boolean = when (color) {
    EditorFontColor.AUTO -> if (font is XSSFFont) {
        font.xssfColor?.isAuto != false
    } else {
        font.color == Font.COLOR_NORMAL || (this as HSSFWorkbook).customPalette.getColor(font.color) == null
    }
    EditorFontColor.RED -> cssColor((font as? XSSFFont)?.xssfColor, font.color) == "#ff0000"
}

private fun Workbook.copyFont(source: Font, change: FontChange): Font = createFont().apply {
    if (this is XSSFFont && source is XSSFFont) {
        ctFont.set(source.ctFont)
        change.color?.let {
            setColor(if (it == EditorFontColor.RED) XSSFColor(byteArrayOf(-1, -1, 0, 0)) else null)
        }
    } else {
        fontName = source.fontName
        fontHeight = source.fontHeight
        italic = source.italic
        strikeout = source.strikeout
        typeOffset = source.typeOffset
        underline = source.underline
        charSet = source.charSet
        color = when (change.color) {
            EditorFontColor.AUTO -> Font.COLOR_NORMAL
            EditorFontColor.RED -> (this@copyFont as HSSFWorkbook).redIndex()
            null -> source.color
        }
    }
    bold = change.bold ?: source.bold
}

private fun HSSFWorkbook.redIndex(): Short {
    val palette = customPalette
    return (palette.findColor(-1, 0, 0) ?: try {
        palette.addColor(-1, 0, 0)
    } catch (_: IllegalStateException) {
        throw InvalidWorkbookChangesException("В палитре XLS нет места для красного цвета")
    }).index
}
