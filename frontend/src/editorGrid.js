import jspreadsheet from 'jspreadsheet-ce'

export const cellKey = (row, col) => `${row}:${col}`
export const cellAddress = (row, col) => `${jspreadsheet.helpers.getColumnName(col)}${row + 1}`
export const cellIndex = sheet => new Map(sheet.cells.map(cell => [cellKey(cell.row, cell.col), cell]))

export function setAnnotation(element, cell) {
  element.classList.toggle('has-note', Boolean(cell?.note))
  element.classList.toggle('has-error', Boolean(cell?.error))
  const messages = [cell?.note && `Примечание: ${cell.note}`, cell?.error && `Ошибка проверки: ${cell.error}`].filter(Boolean)
  if (messages.length) element.title = messages.join('\n')
  else element.removeAttribute('title')
}

function applyCellStyle(element, style) {
  element.style.color = style?.fontColor || ''
  element.style.backgroundColor = style?.backgroundColor || ''
  element.style.fontWeight = style?.bold ? 'bold' : ''
  element.style.textAlign = style?.horizontalAlign || 'left'
  element.style.verticalAlign = style?.verticalAlign || 'bottom'
  element.style.borderTop = style?.borders?.top || ''
  element.style.borderRight = style?.borders?.right || ''
  element.style.borderBottom = style?.borders?.bottom || ''
  element.style.borderLeft = style?.borders?.left || ''
  element.classList.toggle('wrap-text', Boolean(style?.wrap))
}

function alignInput(input, verticalAlign) {
  const availableHeight = input.clientHeight
  input.style.height = '0px'
  input.style.removeProperty('--input-padding-top')
  const remainingHeight = Math.max(0, availableHeight - input.scrollHeight)
  input.style.height = ''
  const padding = verticalAlign === 'middle' ? remainingHeight / 2 : verticalAlign === 'bottom' ? remainingHeight : 0
  input.style.setProperty('--input-padding-top', `${padding}px`)
}

const textEditor = {
  createCell(element, value) {
    const text = document.createElement('div')
    text.className = 'workbook-cell-text'
    text.textContent = value
    element.replaceChildren(text)
  },
  setValue(element, value) {
    element.firstChild.textContent = value
  },
  openEditor(element, value, col, row, worksheet, options, event) {
    const input = document.createElement('textarea')
    input.setAttribute('aria-label', `Ячейка ${cellAddress(row, col)}`)
    input.wrap = element.classList.contains('wrap-text') ? 'soft' : 'off'
    input.className = 'workbook-cell-input'
    const typed = event?.type === 'keydown' && (event.key.length === 1 || event.key === 'Process')
    input.value = typed ? '' : value
    element.classList.add('workbook-cell-editing')
    element.append(input)
    const align = () => alignInput(input, element.style.verticalAlign)
    align()
    input.focus({ preventScroll: true })
    input.setSelectionRange(input.value.length, input.value.length)
    if (typed && event.key === ' ') input.value = ' '
    input.addEventListener('input', align)
    input.onblur = () => worksheet.closeEditor(element, true)
    input.addEventListener('keydown', keyboardEvent => {
      if (keyboardEvent.isComposing) {
        keyboardEvent.stopPropagation()
        return
      }
      if (keyboardEvent.key === 'Enter' && (keyboardEvent.altKey || keyboardEvent.shiftKey)) {
        keyboardEvent.preventDefault()
        const start = input.selectionStart
        input.setRangeText('\n', start, input.selectionEnd, 'end')
        input.dispatchEvent(new Event('input', { bubbles: true }))
        keyboardEvent.stopPropagation()
      } else if (keyboardEvent.key === 'Enter' || keyboardEvent.key === 'Escape') {
        keyboardEvent.preventDefault()
        keyboardEvent.stopPropagation()
        worksheet.closeEditor(element, keyboardEvent.key === 'Enter')
        element.closest('.editor-grid')?.focus({ preventScroll: true })
      } else if (keyboardEvent.key !== 'Tab') {
        keyboardEvent.stopPropagation()
      }
    })
  },
  closeEditor(element) {
    const input = element.querySelector('.workbook-cell-input')
    if (!input) return element.firstChild.textContent
    input.onblur = null
    input.remove()
    element.classList.remove('workbook-cell-editing')
    return input.value
  },
}

function copyText(worksheet, [left, top, right, bottom]) {
  const lines = []
  for (let row = top; row <= bottom; row++) {
    const line = []
    for (let col = left; col <= right; col++) {
      const text = worksheet.getValueFromCoords(col, row) ?? ''
      line.push(/[\t\r\n"]/.test(text) ? `"${text.replaceAll('"', '""')}"` : text)
    }
    lines.push(line.join('\t'))
  }
  return lines.join('\r\n')
}

export function deactivateGrid(grid) {
  if (grid?.edition) grid.closeEditor(grid.edition[0], true)
  if (grid && jspreadsheet.current === grid) jspreadsheet.current = null
}

export function destroyGrid(host, grid) {
  deactivateGrid(grid)
  jspreadsheet.destroy(host, true)
}

export function mountGrid(host, sheet, cells, drafts, onChange, onSelection) {
  const { columnWidths, rowHeights } = sheet
  const data = rowHeights.map(() => Array(columnWidths.length).fill(''))
  for (const cell of cells.values()) data[cell.row][cell.col] = cell.text
  for (const draft of drafts.values()) data[draft.row][draft.col] = draft.text

  const merges = {}
  const mergeHeights = new Map()
  const covered = new Set()
  for (const { row, col, rowSpan, colSpan } of sheet.merges) {
    merges[cellAddress(row, col)] = [colSpan, rowSpan]
    mergeHeights.set(cellKey(row, col), rowHeights.slice(row, row + rowSpan).reduce((sum, height) => sum + height, 0))
    for (let y = row; y < row + rowSpan; y++) {
      for (let x = col; x < col + colSpan; x++) {
        if (row !== y || col !== x) covered.add(cellKey(y, x))
      }
    }
  }

  const editable = (row, col) => {
    const key = cellKey(row, col)
    return data[row]?.[col] !== undefined && cells.get(key)?.editable !== false && !covered.has(key)
  }
  return new Promise(resolve => {
    jspreadsheet(host, {
      about: false,
      allowExport: false,
      parseHTML: false,
      parseFormulas: false,
      autoCasting: false,
      contextMenu: () => [],
      worksheets: [{
        data,
        columns: columnWidths.map(width => ({ width, type: textEditor })),
        rows: rowHeights.map(height => ({ height: `${height}px` })),
        mergeCells: merges,
        secureFormulas: false,
        allowInsertColumn: false,
        allowManualInsertColumn: false,
        allowInsertRow: false,
        allowManualInsertRow: false,
        allowDeleteColumn: false,
        allowDeleteRow: false,
        allowRenameColumn: false,
        columnDrag: false,
        columnResize: false,
        columnSorting: false,
        rowDrag: false,
        rowResize: false,
        selectionCopy: false,
        tableOverflow: true,
        tableWidth: '100%',
        tableHeight: '100%',
      }],
      oncreatecell(worksheet, element, col, row) {
        const key = cellKey(row, col)
        const cell = cells.get(key)
        element.classList.add('workbook-cell')
        element.classList.toggle('readonly', !editable(row, col))
        element.style.setProperty('--cell-height', `${mergeHeights.get(key) ?? rowHeights[row]}px`)
        applyCellStyle(element, cell?.style)
        setAnnotation(element, cell)
      },
      onafterchanges(worksheet, records) {
        onChange(worksheet, records.filter(record => editable(Number(record.y), Number(record.x))))
      },
      onundo: (worksheet, history) => history?.records && onChange(worksheet,
        history.records.filter(record => editable(Number(record.y), Number(record.x)))),
      onredo: (worksheet, history) => history?.records && onChange(worksheet,
        history.records.filter(record => editable(Number(record.y), Number(record.x)))),
      onselection: (worksheet, col, row) => onSelection(Number(row), Number(col), editable(Number(row), Number(col))),
      oncopy: copyText,
      onbeforepaste(worksheet, rows, col, row) {
        const changes = []
        rows.forEach((values, offsetY) => values.forEach(({ value }, offsetX) => {
          const x = Number(col) + offsetX
          const y = Number(row) + offsetY
          if (editable(y, x)) changes.push({ x, y, value })
        }))
        if (changes.length) worksheet.setValue(changes)
        return false
      },
      onload: spreadsheet => resolve(spreadsheet.worksheets[0]),
    })
  })
}
