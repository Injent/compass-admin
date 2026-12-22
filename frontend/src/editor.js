import 'jsuites/dist/jsuites.css'
import 'jspreadsheet-ce/dist/jspreadsheet.css'
import './editor.css'
import { api } from './api'
import { cellAddress, cellIndex, cellKey, deactivateGrid, destroyGrid, mountGrid, setAnnotation } from './editorGrid'

const editor = document.querySelector('#editor')
const host = document.querySelector('#editor-grid')
const sheetList = document.querySelector('#editor-sheets')
const editButton = document.querySelector('#editor-edit')
const saveButton = document.querySelector('#editor-save')
const reloadButton = document.querySelector('#editor-reload')
const progress = document.querySelector('#editor-progress')
const error = document.querySelector('#editor-error')
const annotation = document.querySelector('#editor-annotation')
const annotationCell = document.querySelector('#editor-annotation-cell')
const note = document.querySelector('#editor-note')
const validationError = document.querySelector('#editor-validation-error')
const status = document.querySelector('#editor-snackbar .m3-snackbar')
const statusText = status.querySelector('.m3-snackbar-text')
const fileId = encodeURIComponent(editor.dataset.fileId)
const endpoint = `/api/schedule/editor/${fileId}`

let workbook
let cells
let grid
let selected
let activeSheet = 0
let busy = false
let conflicted = false
let annotationsPending = false
let annotationsLoading = false
const drafts = new Map()

function showError(message) {
  error.textContent = message
  error.hidden = !message
}

function showProgress(message = '') {
  progress.textContent = message
  progress.hidden = !message
}

function showAnnotation() {
  const cell = selected && cells[activeSheet].get(cellKey(selected.row, selected.col))
  annotation.hidden = !cell?.note && !cell?.error
  if (annotation.hidden) return
  annotationCell.textContent = cellAddress(selected.row, selected.col)
  note.hidden = !cell.note
  note.textContent = cell.note ? `Примечание: ${cell.note}` : ''
  validationError.hidden = !cell.error
  validationError.textContent = cell.error ? `Ошибка проверки: ${cell.error}` : ''
}

function hasDrafts() {
  return [...drafts.values()].some(sheet => sheet.size > 0)
}

function updateControls() {
  host.inert = busy
  host.setAttribute('aria-busy', String(busy))
  editButton.disabled = busy || !selected?.editable
  const activeInput = host.querySelector('.workbook-cell-input')
  const activeChange = activeInput && activeInput.value !== activeInput.previousElementSibling.textContent
  saveButton.disabled = busy || conflicted || (!hasDrafts() && !activeChange)
  reloadButton.disabled = busy
  for (const button of sheetList.children) button.disabled = busy
}

function recordChanges(worksheet, records) {
  const baseline = cells[activeSheet]
  const changes = drafts.get(activeSheet)
  for (const record of records) {
    const row = Number(record.y)
    const col = Number(record.x)
    const key = cellKey(row, col)
    const text = worksheet.getValueFromCoords(col, row) ?? ''
    if (text === (baseline.get(key)?.text ?? '')) changes.delete(key)
    else changes.set(key, { sheet: activeSheet, row, col, text })
  }
  if (!busy) showProgress(hasDrafts() ? 'Есть несохранённые изменения' : '')
  updateControls()
}

function showSelection(row, col, editable) {
  selected = { row, col, editable }
  showAnnotation()
  updateControls()
}

function renderSheetList() {
  sheetList.replaceChildren(...workbook.sheets.map((sheet, index) => {
    const button = document.createElement('button')
    button.type = 'button'
    button.textContent = sheet.name
    button.setAttribute('aria-pressed', String(index === activeSheet))
    button.addEventListener('click', () => switchSheet(index))
    return button
  }))
  sheetList.hidden = workbook.sheets.length < 2
}

async function renderSheet(restoreSelection = false) {
  const previous = restoreSelection && selected
  const scroll = restoreSelection && grid ? [grid.content.scrollLeft, grid.content.scrollTop] : null
  destroyGrid(host, grid)
  grid = null
  selected = null
  showAnnotation()
  const sheet = workbook.sheets[activeSheet]
  if (!drafts.has(activeSheet)) drafts.set(activeSheet, new Map())
  grid = await mountGrid(host, sheet, cells[activeSheet], drafts.get(activeSheet), recordChanges, showSelection)
  if (previous && previous.row < sheet.rowHeights.length && previous.col < sheet.columnWidths.length) {
    grid.updateSelectionFromCoords(previous.col, previous.row, previous.col, previous.row)
    deactivateGrid(grid)
  }
  if (scroll) grid.content.scrollTo(...scroll)
}

async function switchSheet(index) {
  if (index === activeSheet || busy) return
  busy = true
  updateControls()
  try {
    deactivateGrid(grid)
    activeSheet = index
    for (const [sheetIndex, button] of [...sheetList.children].entries()) {
      button.setAttribute('aria-pressed', String(sheetIndex === activeSheet))
    }
    await renderSheet()
  } finally {
    finishOperation()
  }
}

async function installWorkbook(snapshot, restoreSelection) {
  workbook = snapshot
  cells = snapshot.sheets.map(cellIndex)
  activeSheet = Math.min(activeSheet, workbook.sheets.length - 1)
  conflicted = false
  reloadButton.hidden = true
  await renderSheet(restoreSelection)
  renderSheetList()
}

function finishOperation() {
  busy = false
  updateControls()
  if (annotationsPending) refreshAnnotations()
}

async function load() {
  if (busy) return
  if (hasDrafts() && !confirm('Загрузить файл заново и удалить несохранённые изменения?')) return
  busy = true
  deactivateGrid(grid)
  updateControls()
  showProgress('Загрузка файла…')
  showError('')
  try {
    const snapshot = await api(endpoint, { cache: 'no-store' })
    drafts.clear()
    await installWorkbook(snapshot, Boolean(grid))
    showProgress()
  } catch (cause) {
    showProgress(hasDrafts() ? 'Есть несохранённые изменения' : '')
    showError(cause.message)
    reloadButton.hidden = false
  } finally {
    finishOperation()
  }
}

async function save() {
  if (busy || conflicted) return
  deactivateGrid(grid)
  if (!hasDrafts()) return
  const changes = [...drafts.values()].flatMap(sheet => [...sheet.values()])
  busy = true
  updateControls()
  showProgress('Сохранение…')
  showError('')
  try {
    const snapshot = await api(endpoint, {
      method: 'PUT',
      body: JSON.stringify({ revision: workbook.revision, changes }),
    })
    drafts.clear()
    await installWorkbook(snapshot, true)
    showProgress('Изменения сохранены')
  } catch (cause) {
    showProgress('Есть несохранённые изменения')
    if (cause.status === 409) {
      conflicted = true
      reloadButton.hidden = false
      showError('Файл изменился после загрузки. Скопируйте свои правки перед повторной загрузкой.')
    } else {
      showError(cause.message)
    }
  } finally {
    finishOperation()
  }
}

async function refreshAnnotations() {
  if (!workbook || busy || annotationsLoading) return
  annotationsPending = false
  annotationsLoading = true
  const revision = workbook.revision
  try {
    const snapshot = await api(endpoint, { cache: 'no-store' })
    if (busy || workbook.revision !== revision || snapshot.revision !== revision) return
    const previous = cells[activeSheet]
    const next = snapshot.sheets.map(cellIndex)
    for (const [key, cell] of previous) {
      if ((cell.note || cell.error) && !next[activeSheet].has(key)) {
        setAnnotation(grid.getCellFromCoords(cell.col, cell.row))
      }
    }
    for (const [key, cell] of next[activeSheet]) {
      const old = previous.get(key)
      if (cell.note !== old?.note || cell.error !== old?.error) {
        setAnnotation(grid.getCellFromCoords(cell.col, cell.row), cell)
      }
    }
    cells = next
    showAnnotation()
  } catch {
    // Status changes and the next save can refresh the annotations again.
  } finally {
    annotationsLoading = false
    if (annotationsPending) refreshAnnotations()
  }
}

host.addEventListener('focus', () => {
  if (!grid || busy) return
  const row = selected?.row ?? 0
  const col = selected?.col ?? 0
  grid.updateSelectionFromCoords(col, row, col, row)
})
host.addEventListener('input', updateControls)
document.addEventListener('focusin', event => {
  if (!host.contains(event.target)) deactivateGrid(grid)
  updateControls()
})
editButton.addEventListener('click', () => {
  if (!grid || !selected?.editable) return
  host.focus({ preventScroll: true })
  grid.openEditor(grid.getCellFromCoords(selected.col, selected.row))
})
saveButton.addEventListener('click', save)
reloadButton.addEventListener('click', load)
document.addEventListener('keydown', event => {
  if (!(event.ctrlKey || event.metaKey) || event.key.toLowerCase() !== 's') return
  event.preventDefault()
  event.stopImmediatePropagation()
  save()
}, true)
window.addEventListener('beforeunload', event => {
  if (hasDrafts() || grid?.edition) event.preventDefault()
})

const statusEvents = new EventSource(`/schedule/status/sse/${fileId}`)
statusEvents.addEventListener('StatusUpdate', event => {
  const fragment = new DOMParser().parseFromString(event.data, 'text/html')
  const nextStatus = fragment.querySelector('.m3-snackbar')
  if (!nextStatus) return
  status.classList.toggle('success', nextStatus.classList.contains('success'))
  status.classList.toggle('error', nextStatus.classList.contains('error'))
  statusText.textContent = nextStatus.querySelector('.m3-snackbar-text')?.textContent ?? ''
  annotationsPending = true
  refreshAnnotations()
})

load()
