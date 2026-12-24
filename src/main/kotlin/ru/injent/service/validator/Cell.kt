package ru.injent.service.validator

import kotlinx.serialization.Serializable

@Serializable
data class CellError(val rowIdx: Int, val colIdx: Int, val comment: String)

data class Cell(
    val rowIdx: Int,
    val colIdx: Int,
    val endRowIdx: Int = rowIdx,
    val endColIdx: Int = colIdx,
    private val rawValue: String? = null,
    val isRedText: Boolean = false,
    val isBoldText: Boolean = false,
    val borders: Borders? = null,
) {
    val value: String? = rawValue?.normalizeCellValue()
    val isMerged: Boolean = rowIdx != endRowIdx || colIdx != endColIdx

    fun isEmpty() = value.isNullOrBlank() && borders == null

    data class Borders(
        val top: Boolean,
        val left: Boolean,
        val right: Boolean,
        val bottom: Boolean
    ) {
        val isTopOnly: Boolean
            get() = top && !left && !right && !bottom
    }

    override fun toString(): String {
        return "Cell($rowIdx:$colIdx${if (isMerged) "$endRowIdx:$endColIdx" else ""} '$value')"
    }
}

@Serializable
internal data class GroupHeaderCell(val name: String, val row: Int, val column: Int, val lastColumn: Int = column)

private fun String.normalizeCellValue(): String =
    replace(LINE_BREAKS_REGEX, " ")
        .replace(INVISIBLE_CHARS_REGEX, "")
        .replace(SPACES_REGEX, " ")
        .trim()

private val LINE_BREAKS_REGEX = Regex("[\\r\\n\\t]+")
private val INVISIBLE_CHARS_REGEX = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u00AD\\u034F\\u061C\\u115F\\u1160\\u17B4\\u17B5\\u180E\\u200B-\\u200F\\u2028\\u2029\\u202A-\\u202E\\u2060-\\u206F\\uFEFF]")
private val SPACES_REGEX = Regex("[\\s\\u00A0]{2,}")
