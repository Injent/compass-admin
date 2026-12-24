<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import VirtualList from '../components/VirtualList.vue'
import SemesterStartButton from '../components/SemesterStartButton.vue'

const filters = [
  ['all', 'Все'], ['valid', 'Проверенные'], ['invalid', 'С ошибками'], ['deleted', 'Удалённые'],
]
const columns = [
  { key: 'name', label: 'Имя файла' },
  { key: 'modifiedTimeMillis', label: 'Дата изменения' },
  { key: 'createdTimeMillis', label: 'Дата создания' },
]
const fileNameCollator = new Intl.Collator('ru', { numeric: true, sensitivity: 'base' })
const sort = ref({ key: 'createdTimeMillis', ascending: false })
const params = new URLSearchParams(location.search)
const filter = ref(filters.some(([value]) => value === params.get('f')) ? params.get('f') : 'all')
const search = ref('')
const state = ref({ files: [], hasUnreadyFiles: false, canOpenScheduleApproval: false, filter: filter.value })
const loading = ref(true)
const busy = ref(false)
const uploading = ref(false)
const uploadRunning = computed(() => uploading.value || state.value.upload?.running)
const draggingFiles = ref(false)
const error = ref('')
const deleteMode = ref(false)
const canUpload = computed(() => !deleteMode.value && !busy.value && !uploadRunning.value)
const selected = ref(new Set())
const activeFileId = ref(null)
const fileInput = ref()
const approvalDialog = ref()
const showAdvancedApproval = ref(false)
const sendAllFiles = ref(false)
const downloadDialog = ref()
const approval = ref({ status: 'IDLE', progress: 0, message: '' })
const approvalPercent = computed(() => {
  const progress = Number(approval.value.progress ?? 0)
  return Number.isFinite(progress) ? Math.min(100, Math.max(0, progress)) : 0
})
const preview = ref({ groupsToRemove: [], duplicateGroups: [] })
const previewLoading = ref(false)
let previewRequest
let events
let approvalEvents
const showProcessing = ref(false)
let hideProcessingTimer
const validationProgress = computed(() => {
  const total = Number(state.value.validationProgress?.total ?? 0)
  const completed = Number(state.value.validationProgress?.completed ?? 0)
  if (!Number.isFinite(total) || total <= 0 || !Number.isFinite(completed) || completed < 0) {
    return { total: 0, completed: 0 }
  }
  return { total: Math.trunc(total), completed: Math.min(Math.trunc(completed), Math.trunc(total)) }
})
const validationPercent = computed(() => validationProgress.value.total > 0
  ? Math.round(validationProgress.value.completed * 100 / validationProgress.value.total)
  : 0)
const processing = computed(() => Boolean(
  validationProgress.value.completed < validationProgress.value.total ||
  uploadRunning.value || state.value.filesLoaded === false ||
  state.value.files.some(file => file.status === 'PROCESSING')
))
watch(processing, active => {
  clearTimeout(hideProcessingTimer)
  if (active) showProcessing.value = true
  else hideProcessingTimer = setTimeout(() => { showProcessing.value = false }, 1500)
}, { immediate: true })

const files = computed(() => {
  const query = search.value.trim().toLocaleLowerCase('ru')
  const { key, ascending } = sort.value
  const matches = query
    ? state.value.files.filter(file => file.name.toLocaleLowerCase('ru').includes(query))
    : [...state.value.files]
  return matches.sort((first, second) => {
    const order = key === 'name'
      ? fileNameCollator.compare(first.name, second.name)
      : first[key] - second[key]
    return ascending ? order : -order
  })
})
const selectableCount = computed(() => files.value.filter(file => file.status !== 'EMPTY').length)

function sortBy(key) {
  const ascending = key === sort.value.key ? !sort.value.ascending : key === 'name'
  sort.value = { key, ascending }
}

async function load() {
  loading.value = true
  try {
    state.value = await api(`/api/schedule?f=${filter.value}`)
    error.value = state.value.upload?.error || state.value.error || ''
  } catch (cause) {
    error.value = cause.message
  } finally {
    loading.value = false
  }
}
function connectScheduleEvents() {
  events?.close()
  events = new EventSource(`/api/schedule/events?f=${filter.value}`)
  events.addEventListener('schedule', event => {
    state.value = JSON.parse(event.data)
    if (state.value.upload?.error) error.value = state.value.upload.error
    selected.value = new Set([...selected.value].filter(id => state.value.files.some(file => file.fileId === id)))
    if (approvalDialog.value?.open) refreshApprovalPreview()
  })
}
function chooseFilter(value) {
  filter.value = value
  deleteMode.value = false
  selected.value = new Set()
}
function setSelected(id, checked) {
  if (checked) selected.value.add(id)
  else selected.value.delete(id)
}
function onFileDragOver(event) {
  if (!event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  event.dataTransfer.dropEffect = canUpload.value ? 'copy' : 'none'
  draggingFiles.value = true
}
function onFileDragLeave(event) {
  if (!event.currentTarget.contains(event.relatedTarget)) draggingFiles.value = false
}
function onFileDrop(event) {
  draggingFiles.value = false
  if (!event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  uploadFiles(event.dataTransfer.files)
}
function onFileInput(event) {
  uploadFiles(event.target.files)
  event.target.value = ''
}
async function uploadFiles(files) {
  if (!files.length || !canUpload.value) return
  busy.value = true
  uploading.value = true
  error.value = ''
  const body = new FormData()
  for (const file of files) body.append('files', file)
  try {
    const previousState = state.value
    const result = await api(`/api/schedule/upload?f=${filter.value}`, { method: 'POST', body })
    if (state.value === previousState) {
      state.value = result
      error.value = result.upload?.error || result.error || ''
    }
  } catch (cause) {
    error.value = cause.message
  } finally {
    busy.value = false
    uploading.value = false
  }
}
async function removeSelected() {
  if (!selected.value.size) return
  busy.value = true
  try {
    state.value = await api(`/api/schedule/delete?f=${filter.value}`, {
      method: 'POST', body: JSON.stringify({ ids: [...selected.value] }),
    })
    deleteMode.value = false
    selected.value = new Set()
    error.value = state.value.upload?.error || state.value.error || ''
  } catch (cause) {
    error.value = cause.message
  } finally {
    busy.value = false
  }
}
async function restore(fileId) {
  busy.value = true
  try {
    state.value = await api(`/api/schedule/restore/${encodeURIComponent(fileId)}?f=${filter.value}`, { method: 'POST' })
  } catch (cause) {
    error.value = cause.message
  } finally {
    busy.value = false
  }
}
function openFile(file) {
  if (deleteMode.value) {
    if (file.status !== 'EMPTY') setSelected(file.fileId, !selected.value.has(file.fileId))
    return
  }
  activeFileId.value = file.fileId
  if (file.status !== 'EMPTY') window.open(`/schedule/editor/${encodeURIComponent(file.fileId)}`, '_blank', 'noopener')
}
function downloadFile(fileId) {
  location.assign(fileId ? `/schedule/download/${encodeURIComponent(fileId)}` : '/schedule/download')
}
function downloadAll() {
  if (state.value.hasUnreadyFiles) downloadDialog.value.showModal()
  else downloadFile()
}
function openApproval() {
  error.value = ''
  showAdvancedApproval.value = false
  sendAllFiles.value = false
  preview.value = { groupsToRemove: [], duplicateGroups: [] }
  approvalDialog.value.showModal()
  refreshApprovalPreview()
}
async function refreshApprovalPreview() {
  previewRequest?.abort()
  const request = new AbortController()
  previewRequest = request
  previewLoading.value = true
  try {
    const result = await api('/api/schedule/approve/preview', { signal: request.signal })
    if (previewRequest === request) preview.value = result
  } catch (cause) {
    if (!request.signal.aborted) error.value = cause.message
  } finally {
    if (previewRequest === request) previewLoading.value = false
  }
}
async function approveSchedule() {
  approvalDialog.value.close()
  try {
    await api(`/api/schedule/approve?sendAllFiles=${sendAllFiles.value}`, { method: 'POST' })
  } catch (cause) {
    error.value = cause.message
  }
}
watch(filter, async value => {
  const url = value === 'all' ? '/schedule' : `/schedule?f=${value}`
  history.replaceState({}, '', url)
  await load()
  connectScheduleEvents()
})
onMounted(async () => {
  await load()
  connectScheduleEvents()
  approvalEvents = new EventSource('/api/schedule/approve/events')
  approvalEvents.addEventListener('approval', event => {
    approval.value = JSON.parse(event.data)
    if (approval.value.status === 'SUCCESS') setTimeout(() => { approval.value = { status: 'IDLE', progress: 0 } }, 5000)
  })
})
onBeforeUnmount(() => {
  clearTimeout(hideProcessingTimer)
  events?.close()
  approvalEvents?.close()
  previewRequest?.abort()
})
</script>

<template>
  <div
    class="page-shell schedule-page"
    @dragenter="onFileDragOver"
    @dragover="onFileDragOver"
    @dragleave="onFileDragLeave"
    @drop="onFileDrop"
  >
    <div class="schedule-header schedule-page-header">
      <m3e-search-bar id="file-search-bar" clearable @clear="search = ''">
        <m3e-icon name="search" slot="leading" />
        <input v-model="search" slot="input" placeholder="Поиск файлов..." />
      </m3e-search-bar>
      <div class="actions-wrapper">
        <m3e-button href="/guide" target="_blank" rel="noopener noreferrer">
          <m3e-icon slot="icon" name="help" />Помощь
        </m3e-button>
        <m3e-button v-if="deleteMode" @click="deleteMode = false; selected = new Set()">
          <m3e-icon slot="icon" name="close" variant="rounded" />Отмена
        </m3e-button>
        <m3e-button v-else :disabled="!canUpload" @click="fileInput.click()">
          <m3e-circular-progress-indicator v-if="uploadRunning" class="upload-loader" slot="icon" indeterminate />
          <m3e-icon v-else slot="icon" name="upload" />Загрузить новый файл
        </m3e-button>
        <m3e-button @click="downloadAll"><m3e-icon slot="icon" name="download" />Скачать все</m3e-button>
        <m3e-button
          :disabled="filter === 'deleted' || busy || uploadRunning || (deleteMode && !selected.size)"
          @click="deleteMode ? removeSelected() : deleteMode = true"
        >
          <m3e-icon slot="icon" name="delete" />
          {{ deleteMode ? `Удалить ${selected.size}/${selectableCount}` : 'Удалить файлы' }}
        </m3e-button>
        <input ref="fileInput" hidden type="file" accept=".xlsx,.xls" multiple @change="onFileInput" />
      </div>
    </div>

    <m3e-content-pane class="schedule-pane">
      <div class="list-page-content">
        <div class="schedule-filter-row">
          <m3e-filter-chip-set aria-label="Фильтр по статусу" @change="$event.currentTarget.value && chooseFilter($event.currentTarget.value)">
            <m3e-filter-chip
              v-for="([value, label]) in filters" :key="value" :value="value" :selected="filter === value"
              @beforeinput.prevent @click="chooseFilter(value)"
            >{{ label }}</m3e-filter-chip>
          </m3e-filter-chip-set>
          <div class="schedule-approval-actions">
            <SemesterStartButton />
            <div class="approve-wrapper" :title="state.canOpenScheduleApproval ? '' : 'Есть непроверенные или обрабатывающиеся файлы'">
              <m3e-button variant="tonal" :disabled="!state.canOpenScheduleApproval" @click="openApproval">
                Подтвердить расписание
              </m3e-button>
            </div>
          </div>
        </div>

        <div v-if="showProcessing" class="message wait-message" role="status">
          <span>Обработка файлов. Подождите</span>
          <template v-if="validationProgress.total > 0">
            <m3e-linear-progress-indicator :value="validationPercent" aria-label="Проверка файлов" />
            <small>Обработано {{ validationProgress.completed }} из {{ validationProgress.total }} · {{ validationPercent }}%</small>
          </template>
          <m3e-linear-progress-indicator v-else mode="query" aria-label="Обработка файлов" />
        </div>
        <div v-if="error" class="message error-message"><m3e-icon name="error" />{{ error }}</div>
        <div class="table-heading schedule-grid schedule-heading">
          <span />
          <button
            v-for="{ key, label } in columns"
            :key="key"
            class="schedule-sort-button"
            type="button"
            :aria-label="sort.key === key ? `${label}, по ${sort.ascending ? 'возрастанию' : 'убыванию'}` : label"
            @click="sortBy(key)"
          >
            {{ label }}
            <m3e-icon v-if="sort.key === key" :name="sort.ascending ? 'arrow_upward' : 'arrow_downward'" aria-hidden="true" />
          </button>
          <span />
        </div>
        <m3e-divider />
        <div v-if="loading" class="empty-state"><m3e-circular-progress-indicator indeterminate /></div>
        <VirtualList
          v-else-if="files.length"
          aria-label="Файлы расписания"
          :items="files"
          :item-height="48"
          class="page-virtual-list schedule-files"
        >
          <template #default="{ item: file }">
            <m3e-list-action
              class="virtual-action schedule-file-action"
              :selected.attr="(deleteMode ? selected.has(file.fileId) : activeFileId === file.fileId) ? '' : null"
              :aria-current="!deleteMode && activeFileId === file.fileId ? 'true' : null"
              @click="openFile(file)"
            >
              <div class="schedule-grid">
                <m3e-shape class="file-status-badge" :name="file.statusShape" :title="file.statusText">
                  <div class="status-icon"><m3e-icon :name="file.icon" variant="rounded" /></div>
                </m3e-shape>
                <span class="file-name">
                  <span class="file-name-content">{{ file.name }}<small v-if="file.supportingText">{{ file.supportingText }}</small></span>
                  <span v-if="file.hasChanges" class="file-change-dot" role="img" aria-label="Изменён после последнего подтверждения" title="Изменён после последнего подтверждения" />
                </span>
                <span>{{ file.modifiedTime }}</span><span>{{ file.createdTime }}</span>
                <m3e-checkbox
                  v-if="deleteMode && file.status !== 'EMPTY'"
                  :aria-label="`Выбрать: ${file.name}`"
                  :checked.prop="selected.has(file.fileId)"
                  @click.stop
                  @change="setSelected(file.fileId, $event.currentTarget.checked)"
                />
                <m3e-button v-else-if="file.status === 'EMPTY'" variant="text" @click.stop="restore(file.fileId)">Восстановить</m3e-button>
                <m3e-icon-button v-else aria-label="Скачать файл" @click.stop="downloadFile(file.fileId)"><m3e-icon name="download" /></m3e-icon-button>
              </div>
            </m3e-list-action>
            <m3e-divider></m3e-divider>
          </template>
        </VirtualList>
        <div v-else class="empty-state"><m3e-icon name="calendar_today" /><m3e-heading variant="headline" size="small">Файлы не найдены</m3e-heading></div>
      </div>
    </m3e-content-pane>

    <div v-if="draggingFiles && canUpload" class="schedule-drop-overlay" role="status">
      <m3e-icon name="upload" aria-hidden="true" />
      <strong>Отпустите файлы, чтобы добавить их в расписание</strong>
      <span>XLS и XLSX</span>
    </div>

    <dialog ref="downloadDialog" class="app-dialog">
      <h2>Скачать все файлы?</h2>
      <p>В списке есть файлы с ошибками или файлы, которые ещё обрабатываются. Они тоже попадут в архив.</p>
      <div class="dialog-actions"><m3e-button @click="downloadDialog.close()">Отмена</m3e-button><m3e-button variant="filled" @click="downloadFile()">Скачать</m3e-button></div>
    </dialog>

    <dialog ref="approvalDialog" class="app-dialog">
      <h2>Подтвердить расписание?</h2>
      <template v-if="approval.status === 'RUNNING'">
        <m3e-linear-progress-indicator variant="wavy" :value="approvalPercent" />
        <p>Файлы отправляются: {{ approvalPercent }}%. Страницу можно закрыть.</p>
      </template>
      <template v-else>
        <p>На сервер будут отправлены {{ sendAllFiles ? 'все файлы' : 'только новые и изменённые файлы' }}. Удалённые группы будут убраны из расписания.</p>
        <p v-if="preview.groupsToRemove.length" class="warning">Будут удалены группы: {{ preview.groupsToRemove.join(', ') }}</p>
        <p v-if="preview.duplicateGroups.length" class="warning">Дублируются группы: {{ preview.duplicateGroups.join(', ') }}</p>
        <label v-if="showAdvancedApproval" class="approval-all-files">
          <input v-model="sendAllFiles" type="checkbox" />
          Отправить все файлы
        </label>
        <button v-else type="button" class="approval-advanced" @click="showAdvancedApproval = true">Расширенные настройки</button>
      </template>
      <div class="dialog-actions">
        <m3e-button @click="approvalDialog.close()">Закрыть</m3e-button>
        <m3e-button v-if="approval.status !== 'RUNNING'" variant="filled" :disabled="previewLoading || !state.canOpenScheduleApproval || preview.duplicateGroups.length > 0" @click="approveSchedule">Продолжить</m3e-button>
      </div>
    </dialog>

    <div v-if="approval.status !== 'IDLE'" class="snackbar" :class="approval.status.toLowerCase()">
      <m3e-icon-button v-if="approval.status === 'ERROR'" class="snackbar-close" aria-label="Закрыть уведомление об ошибке" @click="approval = { status: 'IDLE', progress: 0 }">
        <m3e-icon name="close" />
      </m3e-icon-button>
      {{ approval.message || (approval.status === 'SUCCESS' ? 'Расписание отправлено' : 'Отправка расписания') }}
    </div>
  </div>
</template>

<style scoped>
.schedule-page { position: relative; }
.schedule-drop-overlay {
  position: absolute;
  z-index: 10;
  inset: 8px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 24px;
  border: 2px dashed var(--md-sys-color-primary);
  border-radius: 24px;
  color: var(--md-sys-color-on-primary-container);
  background: color-mix(in srgb, var(--md-sys-color-primary-container) 94%, transparent);
  text-align: center;
  pointer-events: none;
}
.schedule-drop-overlay strong { font-size: 20px; }
.schedule-drop-overlay m3e-icon { --m3e-icon-size: 40px; }
.schedule-approval-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; }
@media (max-width: 700px) { .schedule-filter-row { flex-wrap: wrap; } }
.approval-advanced {
  padding: 0;
  border: 0;
  background: none;
  color: var(--md-sys-color-primary);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
  text-decoration: underline;
}
.approval-all-files {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
}
</style>
