package ru.injent.web.dto

import kotlinx.serialization.Serializable

@Serializable
data class EditorWorkbook(val revision: String, val sheets: List<EditorSheet>)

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
data class EditorUpdateRequest(val revision: String, val changes: List<EditorCellChange>)

@Serializable
data class EditorCellChange(val sheet: Int, val row: Int, val col: Int, val text: String)
