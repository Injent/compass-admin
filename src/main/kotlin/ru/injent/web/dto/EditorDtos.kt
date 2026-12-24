package ru.injent.web.dto

import kotlinx.serialization.Serializable

@Serializable
data class EditorWorkbook(val revision: String, val sheets: List<EditorSheet>, val undoCount: Int = 0)

@Serializable
data class EditorSheet(
    val name: String,
    val rowHeights: List<Int>,
    val columnWidths: List<Int>,
    val merges: List<EditorMerge>,
    val cells: List<EditorCell>,
)

@Serializable
data class EditorMerge(val row: Int, val col: Int, val rowSpan: Int, val colSpan: Int)

@Serializable
data class EditorCell(
    val row: Int,
    val col: Int,
    val text: String,
    val editable: Boolean = true,
    val note: String? = null,
    val error: String? = null,
    val style: EditorCellStyle? = null,
)

@Serializable
data class EditorCellStyle(
    val fontColor: String? = null,
    val backgroundColor: String? = null,
    val bold: Boolean = false,
    val fontSizePt: Double? = null,
    val fontFamily: String? = null,
    val rotation: Int = 0,
    val wrap: Boolean = false,
    val horizontalAlign: String? = null,
    val verticalAlign: String? = null,
    val borders: EditorBorders? = null,
)

@Serializable
data class EditorBorders(
    val top: String? = null,
    val right: String? = null,
    val bottom: String? = null,
    val left: String? = null,
)

@Serializable
data class EditorUpdateRequest(
    val revision: String,
    val changes: List<EditorCellChange> = emptyList(),
    val layoutChanges: List<EditorLayoutChange> = emptyList(),
    val formatChanges: List<EditorFormatChange> = emptyList(),
    val undo: Boolean = false,
    val mergeChange: EditorMergeChange? = null,
)

@Serializable
data class EditorCellChange(val sheet: Int, val row: Int, val col: Int, val text: String)

@Serializable
data class EditorMergeChange(val top: Int, val left: Int, val bottom: Int, val right: Int, val type: EditorMergeChangeType)

@Serializable
enum class EditorMergeChangeType { MERGE, UNMERGE }

@Serializable
data class EditorFormatChange(
    val top: Int,
    val left: Int,
    val bottom: Int,
    val right: Int,
    val bold: Boolean? = null,
    val fontColor: EditorFontColor? = null,
    val center: Boolean = false,
    val border: EditorBorderPreset? = null,
    val clear: Boolean = false,
)

@Serializable
enum class EditorFontColor { AUTO, RED }

@Serializable
enum class EditorBorderPreset { BOTTOM, TOP, LEFT, RIGHT, NONE, ALL, OUTER, THICK_OUTER }

@Serializable
data class EditorLayoutChange(val type: EditorLayoutChangeType, val index: Int, val pixels: Int? = null)

@Serializable
enum class EditorLayoutChangeType { ROW_HEIGHT, COLUMN_WIDTH, DELETE_ROW, DELETE_COLUMN }
