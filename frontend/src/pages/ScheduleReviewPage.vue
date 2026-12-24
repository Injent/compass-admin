<script setup>
import { computed, ref } from 'vue'
import { api } from '../api'
import VirtualList from '../components/VirtualList.vue'

const props = defineProps({
  reviewFiles: Array,
  connectionError: Boolean,
})

const columns = [
  { key: 'name', label: 'Имя файла' },
  { key: 'createdTimeMillis', label: 'Дата создания' },
]
const fileNameCollator = new Intl.Collator('ru', { numeric: true, sensitivity: 'base' })
const sort = ref({ key: 'createdTimeMillis', ascending: false })
const search = ref('')
const error = ref('')
const busy = ref(false)
const rejectDialog = ref()
const fileToReject = ref(null)
const files = computed(() => {
  const query = search.value.trim().toLocaleLowerCase('ru')
  const { key, ascending } = sort.value
  return (props.reviewFiles ?? [])
    .filter(file => file.name.toLocaleLowerCase('ru').includes(query))
    .sort((first, second) => {
      const order = key === 'name'
        ? fileNameCollator.compare(first.name, second.name)
        : first.createdTimeMillis - second.createdTimeMillis
      return ascending ? order : -order
    })
})

function sortBy(key) {
  const ascending = key === sort.value.key ? !sort.value.ascending : key === 'name'
  sort.value = { key, ascending }
}

async function updateQueue(action) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await api(`/api/schedule/review/${action}`, { method: 'POST' })
  } catch (cause) {
    error.value = cause.message
  } finally {
    busy.value = false
  }
}

function confirmReject(file) {
  fileToReject.value = file
  rejectDialog.value.showModal()
}

function rejectFile() {
  rejectDialog.value.close()
  updateQueue(`${fileToReject.value.id}/reject`)
}
</script>

<template>
  <div class="page-shell">
    <div class="schedule-header">
      <m3e-search-bar id="file-search-bar" clearable @clear="search = ''">
        <m3e-icon name="search" slot="leading" />
        <input v-model="search" slot="input" placeholder="Поиск файлов..." />
      </m3e-search-bar>
    </div>

    <m3e-content-pane class="schedule-pane">
      <div class="list-page-content">
        <div class="schedule-filter-row review-toolbar">
          <m3e-button variant="tonal" :disabled="busy || !reviewFiles?.length" @click="updateQueue('accept-all')">
            Принять все
          </m3e-button>
        </div>
        <div v-if="error || connectionError" class="message error-message" role="alert">
          <m3e-icon name="error" />{{ error || 'Не удалось обновить список файлов' }}
        </div>
        <div class="table-heading schedule-heading review-grid">
          <span />
          <button
            v-for="{ key, label } in columns"
            :key="key"
            class="schedule-sort-button"
            :class="{ 'review-date-sort': key === 'createdTimeMillis' }"
            type="button"
            :aria-label="sort.key === key ? `${label}, по ${sort.ascending ? 'возрастанию' : 'убыванию'}` : label"
            @click="sortBy(key)"
          >
            {{ label }}
            <m3e-icon v-if="sort.key === key" :name="sort.ascending ? 'arrow_upward' : 'arrow_downward'" aria-hidden="true" />
          </button>
        </div>
        <m3e-divider />
        <div v-if="!reviewFiles && !connectionError" class="empty-state">
          <m3e-circular-progress-indicator indeterminate aria-label="Загрузка файлов" />
        </div>
        <VirtualList
          v-else-if="files.length"
          aria-label="Файлы на рассмотрении"
          :items="files"
          :item-height="48"
          class="page-virtual-list schedule-files"
        >
          <template #default="{ item: file }">
            <m3e-list-item class="virtual-action schedule-file-action">
              <div class="review-grid">
                <m3e-shape class="file-status-badge review-file-icon" name="circle" aria-hidden="true">
                  <div class="status-icon"><m3e-icon name="description" variant="rounded" /></div>
                </m3e-shape>
                <span class="file-name" :title="file.name">{{ file.name }}</span>
                <span class="review-file-date">{{ file.createdTime }}</span>
                <div class="review-file-actions">
                  <m3e-icon-button :aria-label="`Скачать «${file.name}»`" :href="`/api/schedule/review/${file.id}/download`">
                    <m3e-icon name="download" />
                  </m3e-icon-button>
                  <m3e-icon-button :aria-label="`Отклонить «${file.name}»`" :disabled="busy" @click="confirmReject(file)">
                    <m3e-icon name="close" />
                  </m3e-icon-button>
                  <m3e-icon-button :aria-label="`Принять «${file.name}»`" :disabled="busy" @click="updateQueue(`${file.id}/accept`)">
                    <m3e-icon name="check" />
                  </m3e-icon-button>
                </div>
              </div>
            </m3e-list-item>
            <m3e-divider />
          </template>
        </VirtualList>
        <div v-else-if="reviewFiles" class="empty-state">
          <m3e-icon name="folder_open" />
          <m3e-heading variant="headline" size="small">Файлы не найдены</m3e-heading>
        </div>
      </div>
    </m3e-content-pane>

    <dialog ref="rejectDialog" class="app-dialog" aria-labelledby="reject-schedule-title">
      <h2 id="reject-schedule-title">Отклонить расписание?</h2>
      <p>Файл «{{ fileToReject?.name }}» будет удалён из списка на рассмотрении.</p>
      <div class="dialog-actions">
        <m3e-button @click="rejectDialog.close()">Отмена</m3e-button>
        <m3e-button variant="filled" @click="rejectFile">Отклонить</m3e-button>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.review-toolbar { justify-content: flex-end; }
.review-grid {
  display: grid;
  grid-template-columns: 38px minmax(0, 1fr) 160px 128px;
  align-items: center;
  gap: 12px;
  width: 100%;
  min-width: 0;
}
.review-grid .file-name { display: block; grid-column: 2; }
.review-file-actions { display: flex; align-items: center; justify-content: flex-start; }
@container (max-width: 600px) {
  .review-grid { grid-template-columns: 30px minmax(0, 1fr) 120px; gap: 0 8px; }
  .review-file-icon { grid-row: 1 / 3; }
  .review-file-date, .review-date-sort { grid-area: 2 / 2; font-size: 12px; }
  .review-file-actions { grid-area: 1 / 3 / 3; }
}
</style>
