import jspreadsheet from 'jspreadsheet-ce'

export const cellKey = (row, col) => `${row}:${col}`
export const cellAddress = (row, col) => `${jspreadsheet.helpers.getColumnName(col)}${row + 1}`
export const cellIndex = sheet => new Map(sheet.cells.map(cell => [cellKey(cell.row, cell.col), cell]))

export function setAnnotation(element, cell) {
  if (!element) return
  const note = cell?.note
  const error = cell?.error
  element.classList.toggle('has-note', Boolean(note))
  element.classList.toggle('has-error', Boolean(error))
  const normalize = message => message.normalize().trim()
  const seen = new Set(note?.split(/\r?\n/).map(normalize))
  const messages = [note]
  for (const message of error?.split(/\r?\n/) ?? []) {
    const key = normalize(message)
    if (!key || seen.has(key)) continue
    seen.add(key)
    messages.push(message.trim())
  }
  const annotation = messages.filter(Boolean).join('\n')
  if (annotation) element.dataset.editorAnnotation = annotation
  else delete element.dataset.editorAnnotation
}

export function applyCellStyle(element, style) {
  if (!element) return
  element.style.color = style?.fontColor || ''
  element.style.backgroundColor = style?.backgroundColor || ''
  element.style.fontWeight = style?.bold ? 'bold' : ''
  element.style.fontSize = style?.fontSizePt ? `${style.fontSizePt}pt` : ''
  element.style.fontFamily = style?.fontFamily ? `${CSS.escape(style.fontFamily)}, Carlito, Arial, sans-serif` : ''
  element.style.textAlign = style?.horizontalAlign || 'left'
  element.style.verticalAlign = style?.verticalAlign || 'bottom'
  element.style.borderTop = style?.borders?.top || ''
  element.style.borderRight = style?.borders?.right || ''
  element.style.borderBottom = style?.borders?.bottom || ''
  element.style.borderLeft = style?.borders?.left || ''
  element.classList.toggle('wrap-text', Boolean(style?.wrap))
  element.classList.toggle('rotated-text', Boolean(style?.rotation))
  if (style?.rotation) element.style.setProperty('--cell-rotation', `${style.rotation}deg`)
  const input = element.querySelector('.workbook-cell-input')
  if (input) alignInput(input, element.style.verticalAlign)
}

function metrics(element, width, height) {
  element.style.setProperty('--cell-height', `${height}px`)
  const angle = parseFloat(element.style.getPropertyValue('--cell-rotation')) * Math.PI / 180
  if (!angle) return
  const cosine = Math.abs(Math.cos(angle))
  const sine = Math.abs(Math.sin(angle))
  element.style.setProperty('--rotated-width', `${Math.min(width / cosine, height / sine)}px`)
  element.style.setProperty('--rotated-height', `${Math.min(width / sine, height / cosine)}px`)
}

export function updateGridMetrics(grid, sheet) {
  const { columnWidths, rowHeights } = sheet
  for (const [row, height] of rowHeights.entries()) {
    columnWidths.forEach((width, col) => {
      const element = grid.getCellFromCoords(col, row)
      if (element) metrics(element, width, height)
    })
  }
  for (const { row, col, rowSpan, colSpan } of sheet.merges) {
    const height = rowHeights.slice(row, row + rowSpan).reduce((sum, size) => sum + size, 0)
    const width = columnWidths.slice(col, col + colSpan).reduce((sum, size) => sum + size, 0)
    metrics(grid.getCellFromCoords(col, row), width, height)
  }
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

export function mountGrid(host, sheet, cells, { onChange, onResize, onSelection, onEditEnd }) {
  const { columnWidths, rowHeights } = sheet
  const data = rowHeights.map(() => Array(columnWidths.length).fill(''))
  const merges = {}
  const mergeSizes = new Map()
  const covered = new Set()
  for (const { row, col, rowSpan, colSpan } of sheet.merges) {
    merges[cellAddress(row, col)] = [colSpan, rowSpan]
    mergeSizes.set(cellKey(row, col), [
      columnWidths.slice(col, col + colSpan).reduce((sum, size) => sum + size, 0),
      rowHeights.slice(row, row + rowSpan).reduce((sum, size) => sum + size, 0),
    ])
    for (let y = row; y < row + rowSpan; y++) {
      for (let x = col; x < col + colSpan; x++) {
        if (row !== y || col !== x) covered.add(cellKey(y, x))
      }
    }
  }
  for (const [key, cell] of cells) {
    if (!covered.has(key)) data[cell.row][cell.col] = cell.text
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
      contextMenu: () => false,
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
        columnResize: true,
        columnSorting: false,
        rowDrag: false,
        rowResize: true,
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
        applyCellStyle(element, cell?.style)
        metrics(element, ...(mergeSizes.get(key) ?? [columnWidths[col], rowHeights[row]]))
        setAnnotation(element, cell)
      },
      onafterchanges(worksheet, records) {
        onChange(worksheet, records.filter(record => editable(Number(record.y), Number(record.x))))
      },
      oneditionend: onEditEnd,
      onselection(worksheet, left, top, right, bottom) {
        onSelection({ top: Number(top), left: Number(left), bottom: Number(bottom), right: Number(right) })
      },
      onresizecolumn: (worksheet, col, width) => onResize('COLUMN_WIDTH', col, width),
      onresizerow: (worksheet, row, height) => onResize('ROW_HEIGHT', row, height),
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
      onload(spreadsheet) {
        const worksheet = spreadsheet.worksheets[0]
        worksheet.ignoreHistory = true
        resolve(worksheet)
      },
    })
  })
}
