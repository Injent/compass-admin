import 'jsuites/dist/jsuites.css'
import 'jspreadsheet-ce/dist/jspreadsheet.css'
import '@m3e/web/shape'
import './editor.css'
import { api } from './api'
import { applyCellStyle, cellIndex, cellKey, deactivateGrid, destroyGrid, mountGrid, setAnnotation, updateGridMetrics } from './editorGrid'
import { attachCellTooltip } from './editorTooltip'
import { attachEditorToolbar } from './editorToolbar'

const editor = document.querySelector('#editor')
const host = document.querySelector('#editor-grid')
const feedback = document.querySelector('#editor-feedback')
const progress = document.querySelector('#editor-progress')
const error = document.querySelector('#editor-error')
const retry = document.querySelector('#editor-retry')
const reload = document.querySelector('#editor-reload')
const tooltip = attachCellTooltip(host, document.querySelector('#editor-tooltip'))
const status = document.querySelector('#editor-status')
const toolbar = attachEditorToolbar(formatSelection, toggleMergeSelection)
const contextMenu = document.querySelector('#editor-context-menu')
const contextAnchor = document.querySelector('#editor-context-anchor')
const merge = document.querySelector('#editor-merge')
const unmerge = document.querySelector('#editor-unmerge')
const deleteRow = document.querySelector('#editor-delete-row')
const deleteCell = document.querySelector('#editor-delete-cell')
const clearCells = document.querySelector('#editor-clear-cells')
const deleteColumn = document.querySelector('#editor-delete-column')
const fileId = encodeURIComponent(editor.dataset.fileId)
const endpoint = `/api/schedule/editor/${fileId}`

const pendingEdits = []
let repairGrid = false
let selection
let context
let workbook
let cells
let grid
let loading = false
let saving = false
let failed = false
let conflicted = false
let refreshPending = false
let refreshing = false
let fileDeleted = false

function report(progressText = '', errorText = '') {
  progress.textContent = progressText
  progress.hidden = !progressText
  error.textContent = errorText
  error.hidden = !errorText
  retry.hidden = !(failed && !conflicted && workbook)
  reload.hidden = !conflicted && (workbook || !errorText)
  feedback.hidden = progress.hidden && error.hidden
  updateToolbar()
}

function syncAnnotations(snapshot, syncStyles = false) {
  const previous = cells
  const next = cellIndex(snapshot.sheets[0])
  for (const [key, cell] of previous) {
    if (next.has(key)) continue
    const element = grid.getCellFromCoords(cell.col, cell.row)
    if (cell.note || cell.error) setAnnotation(element)
    if (syncStyles && cell.style) applyCellStyle(element)
  }
  for (const [key, cell] of next) {
    const old = previous.get(key)
    if (cell.note !== old?.note || cell.error !== old?.error) setAnnotation(grid.getCellFromCoords(cell.col, cell.row), cell)
    if (syncStyles && JSON.stringify(cell.style) !== JSON.stringify(old?.style)) {
      applyCellStyle(grid.getCellFromCoords(cell.col, cell.row), cell.style)
    }
  }
  cells = next
  tooltip.refresh()
}

function isMergedRange(range) {
  return Boolean(range && workbook?.sheets[0].merges.some(({ row, col, rowSpan, colSpan }) =>
    row <= range.top && row + rowSpan > range.bottom &&
    col <= range.left && col + colSpan > range.right))
}

function isMultiCellRange(range) {
  return Boolean(range && (range.top < range.bottom || range.left < range.right))
}

function updateToolbar() {
  const enabled = Boolean(grid && selection && !loading && !host.inert && !failed)
  let style
  if (selection && cells) {
    const { top, left } = selection
    style = { ...cells.get(cellKey(top, left))?.style }
    for (const { formatChanges } of pendingEdits) {
      for (const change of formatChanges ?? []) {
        if (top < change.top || top > change.bottom || left < change.left || left > change.right) continue
        if (change.bold != null) style.bold = change.bold
        if (change.fontColor) style.fontColor = change.fontColor === 'RED' ? '#ff0000' : null
      }
    }
  }
  const merged = isMergedRange(selection)
  toolbar.update(enabled, style, merged || isMultiCellRange(selection), merged)
  return style
}

function formatSelection(format) {
  if (!grid || !selection || loading || host.inert || failed) return
  if (grid.edition) grid.closeEditor(grid.edition[0], true)
  enqueueEdit({ formatChanges: [{ ...selection, ...format }] })
}

function toggleMergeSelection() {
  if (!grid || !selection || loading || host.inert || failed) return
  const range = selection
  const merged = isMergedRange(range)
  if (!merged && !isMultiCellRange(range)) return
  if (grid.edition) grid.closeEditor(grid.edition[0], true)
  enqueueEdit({ mergeChange: { ...range, type: merged ? 'UNMERGE' : 'MERGE' } })
}

async function render(snapshot) {
  context = null
  if (contextMenu.isOpen) contextMenu.hide()
  tooltip.hide()
  const scroll = grid ? [grid.content.scrollLeft, grid.content.scrollTop] : null
  destroyGrid(host, grid)
  selection = null
  workbook = snapshot
  const sheet = snapshot.sheets[0]
  cells = cellIndex(sheet)
  grid = await mountGrid(host, sheet, cells, {
    onChange: recordChanges,
    onResize: resize,
    onEditEnd() {
      if (refreshPending) queueMicrotask(refreshWorkbook)
    },
    onSelection(range) {
      selection = range.top >= 0 && range.left >= 0 ? range : null
      updateToolbar()
    },
  })
  if (scroll) grid.content.scrollTo(...scroll)
}

function recordChanges(worksheet, records) {
  const changes = new Map()
  for (const record of records) {
    const row = Number(record.y)
    const col = Number(record.x)
    const text = worksheet.getValueFromCoords(col, row) ?? ''
    if (text !== (record.oldValue ?? '')) changes.set(cellKey(row, col), { sheet: 0, row, col, text })
  }
  if (changes.size) enqueueEdit({ changes: [...changes.values()] })
}

function resize(type, indices, sizes) {
  tooltip.hide()
  const layoutChanges = []
  const entries = Array.isArray(indices) ? indices : [indices]
  entries.forEach((value, offset) => {
    const index = Number(value)
    const size = parseInt(Array.isArray(sizes) ? sizes[offset] : sizes, 10)
    if (!Number.isInteger(index) || !Number.isInteger(size)) return
    const pixels = Math.max(1, Math.min(type === 'ROW_HEIGHT' ? 546 : 1785, size))
    layoutChanges.push({ type, index, pixels })
  })
  if (layoutChanges.length) {
    enqueueEdit({ layoutChanges })
    previewSizes()
  }
}

function previewSizes() {
  const { rowHeights, columnWidths, merges } = workbook.sheets[0]
  const geometry = { rowHeights: [...rowHeights], columnWidths: [...columnWidths], merges }
  for (const { layoutChanges } of pendingEdits) {
    for (const { type, index, pixels } of layoutChanges ?? []) {
      if (pixels != null) geometry[type === 'ROW_HEIGHT' ? 'rowHeights' : 'columnWidths'][index] = pixels
    }
  }
  updateGridMetrics(grid, geometry)
}

function rebuildsGrid(edit) {
  return edit.undo || Boolean(edit.mergeChange) || edit.formatChanges?.some(({ clear }) => clear) ||
    edit.layoutChanges?.some(({ type }) => type === 'DELETE_ROW' || type === 'DELETE_COLUMN')
}

function enqueueEdit(edit) {
  pendingEdits.push(edit)
  if (rebuildsGrid(edit)) {
    host.inert = true
    tooltip.hide()
  }
  updateToolbar()
  queueMicrotask(save)
}

async function save() {
  if (loading || saving || failed || !workbook || (!pendingEdits.length && !repairGrid)) return
  while (pendingEdits[0]?.undo && !workbook.undoCount) pendingEdits.shift()
  const edit = pendingEdits[0]
  if (!edit && !repairGrid) {
    host.inert = false
    updateToolbar()
    if (refreshPending) refreshWorkbook()
    return
  }
  saving = true
  report(edit?.undo ? 'Отмена изменения…' : 'Сохранение…')

  try {
    const snapshot = edit ? await api(endpoint, {
      method: 'PUT',
      body: JSON.stringify({ revision: workbook.revision, ...edit }),
    }) : workbook
    if (edit) pendingEdits.shift()
    if ((edit && rebuildsGrid(edit)) || (repairGrid && !pendingEdits.length)) {
      await render(snapshot)
      if (edit?.mergeChange) {
        const { left, top, right, bottom } = edit.mergeChange
        grid.updateSelectionFromCoords(left, top, right, bottom)
      }
      repairGrid = false
    } else {
      syncAnnotations(snapshot, Boolean(edit?.formatChanges))
      workbook = snapshot
      if (edit?.layoutChanges) previewSizes()
    }
    report()
  } catch (cause) {
    failed = true
    conflicted = cause.status === 409
    if (edit && pendingEdits[0] === edit && (cause.status === 400 || cause.status === 413)) {
      pendingEdits.shift()
      // An undo queued behind a rejected action must not undo an earlier saved edit.
      for (let index = pendingEdits.length - 1; index >= 0; index--) {
        if (pendingEdits[index].undo) pendingEdits.splice(index, 1)
      }
      deactivateGrid(grid)
      repairGrid = true
      if (!pendingEdits.length) {
        host.inert = true
        try {
          await render(workbook)
          repairGrid = false
          failed = false
        } catch {
          // Keep the reload and retry controls available if the grid could not be rebuilt.
        }
      }
    } else if (pendingEdits[0] !== edit) {
      repairGrid = true
    }
    report('', conflicted
      ? 'Файл изменился на сервере. Скопируйте свои правки перед повторной загрузкой.'
      : (cause.message || (edit?.undo ? 'Не удалось отменить изменение' : 'Не удалось сохранить изменения')))
  } finally {
    saving = false
    host.inert = !conflicted && (repairGrid || pendingEdits.some(rebuildsGrid))
    updateToolbar()
    if (!failed) queueMicrotask(save)
    if (refreshPending) refreshWorkbook()
  }
}

async function load() {
  if (loading || saving) return
  if (pendingEdits.length &&
      !confirm('Загрузить файл заново и удалить несохранённые изменения?')) return
  loading = true
  host.inert = true
  report('Загрузка файла…')
  try {
    await render(await api(endpoint, { cache: 'no-store' }))
    pendingEdits.length = 0
    repairGrid = false
    failed = false
    conflicted = false
    report()
  } catch (cause) {
    report('', cause.message || 'Не удалось загрузить файл')
  } finally {
    loading = false
    host.inert = false
    updateToolbar()
    if (refreshPending) refreshWorkbook()
  }
}

function hasLocalEdits() {
  return pendingEdits.length > 0 || Boolean(host.querySelector('.workbook-cell-input'))
}

async function refreshWorkbook() {
  if (!refreshPending || refreshing || loading || saving) return
  if (fileDeleted) {
    refreshPending = false
    failed = true
    conflicted = true
    host.inert = !hasLocalEdits()
    report('', hasLocalEdits()
      ? 'Файл удалён из расписания. Скопируйте свои незавершённые правки.'
      : 'Файл удалён из расписания.')
    return
  }
  if (hasLocalEdits() || failed || repairGrid) return
  if (!workbook) {
    refreshPending = false
    await load()
    return
  }

  refreshPending = false
  refreshing = true
  const previous = workbook
  try {
    const snapshot = await api(endpoint, { cache: 'no-store' })
    if (fileDeleted || loading || saving || workbook !== previous || hasLocalEdits() || failed) {
      refreshPending = true
      return
    }
    if (snapshot.revision === previous.revision) {
      syncAnnotations(snapshot)
    } else {
      loading = true
      host.inert = true
      try {
        await render(snapshot)
        report()
      } finally {
        loading = false
        host.inert = false
        updateToolbar()
      }
    }
  } catch {
    // A later event or reconnection retries the refresh.
  } finally {
    refreshing = false
    if (refreshPending) refreshWorkbook()
  }
}

host.addEventListener('click', event => {
  if (!grid || host.inert || event.button !== 0 || event.target.closest('textarea')) return
  const cell = event.target.closest('.workbook-cell')
  if (cell && !cell.classList.contains('readonly') && !cell.classList.contains('workbook-cell-editing')) {
    grid.openEditor(cell)
  }
})

host.addEventListener('contextmenu', event => {
  event.preventDefault()
  event.stopPropagation()
  if (!grid || loading || host.inert || failed) return

  const cell = event.target.closest('.workbook-cell')
  const rowHeader = event.target.closest('.jss_row')
  const columnHeader = event.target.closest('.jss_worksheet thead [data-x]')
  if (!cell && !rowHeader && !columnHeader) return

  if (contextMenu.isOpen) contextMenu.hide()
  if (grid.edition) grid.closeEditor(grid.edition[0], true)
  const row = Number((cell ?? rowHeader)?.dataset.y)
  const col = Number((cell ?? columnHeader)?.dataset.x)
  const { merges, rowHeights, columnWidths } = workbook.sheets[0]
  let range
  let intersections = []
  if (cell) {
    const [selectedLeft, selectedTop, selectedRight, selectedBottom] = grid.selectedCell ? grid.selectedContainer : []
    if (selectedLeft == null || col < selectedLeft || col > selectedRight || row < selectedTop || row > selectedBottom) {
      grid.updateSelectionFromCoords(col, row)
    }
    const [left, top, right, bottom] = grid.selectedContainer
    range = { top, left, bottom, right }
    intersections = merges.filter(merge => merge.row <= bottom && merge.row + merge.rowSpan > top &&
      merge.col <= right && merge.col + merge.colSpan > left)
  }
  context = { row, col, range }
  merge.hidden = !isMultiCellRange(range) || isMergedRange(range)
  merge.disabled = merge.hidden
  unmerge.disabled = !intersections.length
  deleteRow.hidden = Boolean(columnHeader)
  deleteRow.disabled = deleteRow.hidden || rowHeights.length < 2
  deleteCell.hidden = !cell
  deleteCell.disabled = !cell || cell.classList.contains('readonly')
  clearCells.hidden = !range
  clearCells.disabled = clearCells.hidden
  deleteColumn.hidden = !columnHeader
  deleteColumn.disabled = deleteColumn.hidden || columnWidths.length < 2
  tooltip.hide()
  host.focus({ preventScroll: true })
  const bounds = event.target.getBoundingClientRect()
  const keyboard = event.clientX === 0 && event.clientY === 0
  contextAnchor.style.left = `${keyboard ? bounds.left : event.clientX}px`
  contextAnchor.style.top = `${keyboard ? bounds.bottom : event.clientY}px`
  contextMenu.show(contextAnchor)
})

contextAnchor.addEventListener('focus', () => host.focus({ preventScroll: true }))
contextMenu.addEventListener('mousedown', event => event.stopPropagation())
contextMenu.addEventListener('keydown', event => event.stopPropagation())
contextMenu.addEventListener('click', event => {
  const item = event.target.closest('m3e-menu-item')
  if (!item || item.disabled || !context || !grid || host.inert || failed) return
  const { row, col, range } = context
  if (item === merge || item === unmerge) {
    enqueueEdit({ mergeChange: { ...range, type: item === merge ? 'MERGE' : 'UNMERGE' } })
  } else if (item === deleteCell) {
    grid.setValueFromCoords(col, row, '')
  } else if (item === clearCells) {
    enqueueEdit({ formatChanges: [{ ...range, clear: true }] })
  } else if (item === deleteRow) {
    enqueueEdit({ layoutChanges: [{ type: 'DELETE_ROW', index: row }] })
  } else if (item === deleteColumn) {
    enqueueEdit({ layoutChanges: [{ type: 'DELETE_COLUMN', index: col }] })
  }
})

retry.addEventListener('click', () => {
  failed = false
  report()
  save()
})
reload.addEventListener('click', load)
document.addEventListener('keydown', event => {
  if (!(event.ctrlKey || event.metaKey)) return
  const key = event.key.toLowerCase()
  if ((key === 'z' || event.code === 'KeyZ') && !event.shiftKey && !event.altKey && !event.isComposing) {
    const target = event.target
    if (target instanceof HTMLElement && (target.isContentEditable || target.closest('input, textarea, select'))) return
    if (!workbook || loading || failed || (!workbook.undoCount && !pendingEdits.length)) return
    event.preventDefault()
    event.stopImmediatePropagation()
    enqueueEdit({ undo: true })
    return
  }
  if (key === 'b' && selection && host.contains(event.target)) {
    event.preventDefault()
    event.stopImmediatePropagation()
    formatSelection({ bold: !updateToolbar()?.bold })
    return
  }
  if (key !== 's') return
  event.preventDefault()
  event.stopImmediatePropagation()
  deactivateGrid(grid)
  save()
}, true)
window.addEventListener('beforeunload', event => {
  const input = host.querySelector('.workbook-cell-input')
  if (saving || pendingEdits.length ||
      (input && input.value !== input.previousElementSibling.textContent)) {
    event.preventDefault()
  }
})

const statusEvents = new EventSource(`/schedule/status/sse/${fileId}`)
statusEvents.addEventListener('StatusUpdate', event => {
  const fragment = new DOMParser().parseFromString(event.data, 'text/html')
  const nextStatus = fragment.querySelector('.editor-document-status')
  if (!nextStatus) return
  if (status.firstElementChild.dataset.state !== nextStatus.dataset.state) {
    status.replaceChildren(nextStatus)
  }
  const wasDeleted = fileDeleted
  fileDeleted = nextStatus.dataset.state === 'EMPTY'
  if (wasDeleted && !fileDeleted && !hasLocalEdits()) {
    failed = false
    conflicted = false
    host.inert = false
    report()
  }
  refreshPending = true
  refreshWorkbook()
})

load()
