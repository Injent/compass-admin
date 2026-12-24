<script setup>
import { onMounted, ref } from 'vue'
import { api } from '../api'

const endpoint = new URL('/mcp', location.origin).href
const config = JSON.stringify({
  mcpServers: {
    'compass-admin': {
      type: 'http',
      url: endpoint,
      headers: { Authorization: 'Bearer ВАШ_КЛЮЧ' },
    },
  },
}, null, 2)

const hasKey = ref(null)
const newKey = ref('')
const error = ref('')
const notice = ref('')
const issuing = ref(false)
const loadingAudit = ref(false)
const audit = ref([])
const hasOlder = ref(false)

async function loadSettings() {
  try {
    hasKey.value = (await api('/api/mcp/settings')).hasKey
  } catch (cause) {
    error.value = cause.message
  }
}

async function loadAudit(older = false) {
  if (loadingAudit.value) return
  loadingAudit.value = true
  const before = older ? audit.value.at(-1)?.id : null
  try {
    const page = await api('/api/mcp/audit' + (before ? `?before=${before}` : ''))
    audit.value = older ? [...audit.value, ...page] : page
    hasOlder.value = page.length === 30
  } catch (cause) {
    error.value = cause.message
  } finally {
    loadingAudit.value = false
  }
}

async function issueKey() {
  if (issuing.value || hasKey.value === null) return
  if (hasKey.value && !window.confirm('Перегенерировать ключ? Подключения со старым ключом сразу перестанут работать.')) return
  issuing.value = true
  error.value = ''
  notice.value = ''
  try {
    newKey.value = (await api('/api/mcp/key', { method: 'POST', body: '{}' })).key
    hasKey.value = true
    await loadAudit()
  } catch (cause) {
    error.value = cause.message
  } finally {
    issuing.value = false
  }
}

async function copy(value, label) {
  try {
    await navigator.clipboard.writeText(value)
    notice.value = label
    error.value = ''
  } catch {
    error.value = 'Не удалось скопировать. Выделите текст и скопируйте вручную.'
  }
}

function details(value) {
  try { return JSON.stringify(JSON.parse(value), null, 2) }
  catch { return value }
}

function time(value) {
  return new Date(value).toLocaleString('ru-RU')
}

onMounted(() => {
  loadSettings()
  loadAudit()
})
</script>

<template>
  <div class="page-shell">
    <m3e-content-pane class="schedule-pane">
      <div class="mcp-content">
        <m3e-heading class="desktop-title" variant="headline" size="small">MCP</m3e-heading>
        <div v-if="error" class="message error-message" role="alert"><m3e-icon name="error" />{{ error }}</div>
        <div v-if="notice" class="message success-message" role="status"><m3e-icon name="check_circle" />{{ notice }}</div>

        <section>
          <div class="section-header">
            <m3e-heading variant="title" size="medium">Ключ доступа</m3e-heading>
            <m3e-button variant="filled" :disabled="issuing || hasKey === null" @click="issueKey">
              <m3e-icon slot="icon" :name="hasKey ? 'refresh' : 'key'" />
              {{ hasKey ? 'Перегенерировать ключ' : 'Создать ключ' }}
            </m3e-button>
          </div>
          <p v-if="hasKey !== null">{{ hasKey ? 'Ключ активен.' : 'Создайте ключ, чтобы подключить агента.' }} Ключ виден только сразу после выпуска.</p>
          <div v-if="newKey" class="copy-row">
            <m3e-form-field variant="outlined">
              <label slot="label" for="mcp-key">Новый ключ</label>
              <input id="mcp-key" :value="newKey" readonly autocomplete="off" spellcheck="false" />
            </m3e-form-field>
            <m3e-icon-button aria-label="Скопировать ключ" @click="copy(newKey, 'Ключ скопирован')"><m3e-icon name="content_copy" /></m3e-icon-button>
          </div>
        </section>

        <section>
          <m3e-heading variant="title" size="medium">Подключение агента</m3e-heading>
          <p>Добавьте сервер в MCP-клиент. Выберите транспорт Streamable HTTP, укажите адрес и передайте ключ в заголовке <code>Authorization</code> в формате <code>Bearer ВАШ_КЛЮЧ</code>.</p>
          <div class="copy-row">
            <m3e-form-field variant="outlined">
              <label slot="label" for="mcp-endpoint">Адрес сервера</label>
              <input id="mcp-endpoint" :value="endpoint" readonly />
            </m3e-form-field>
            <m3e-icon-button aria-label="Скопировать адрес" @click="copy(endpoint, 'Адрес скопирован')"><m3e-icon name="content_copy" /></m3e-icon-button>
          </div>
          <details>
            <summary>Пример конфигурации JSON</summary>
            <pre>{{ config }}</pre>
            <m3e-button variant="text" @click="copy(config, 'Конфигурация скопирована')"><m3e-icon slot="icon" name="content_copy" />Скопировать пример</m3e-button>
          </details>
          <p>Агент сможет читать ошибки и править расписание, искать преподавателей и убирать дубли групп. Публикация изменений выполняется при подтверждении расписания.</p>
        </section>

        <section>
          <div class="section-header">
            <m3e-heading variant="title" size="medium">Журнал действий</m3e-heading>
            <m3e-button variant="outlined" :disabled="loadingAudit" @click="loadAudit()"><m3e-icon slot="icon" name="refresh" />Обновить</m3e-button>
          </div>
          <p v-if="!audit.length">{{ loadingAudit ? 'Загрузка…' : 'Действий пока нет.' }}</p>
          <details v-for="entry in audit" :key="entry.id" class="audit-entry" lang="en">
            <summary><span>{{ entry.action }}</span><span class="audit-status">{{ entry.status }} · {{ time(entry.timestamp) }}</span></summary>
            <pre>{{ details(entry.details) }}</pre>
          </details>
          <m3e-button v-if="hasOlder" variant="text" :disabled="loadingAudit" @click="loadAudit(true)">Показать более ранние</m3e-button>
        </section>
      </div>
    </m3e-content-pane>
  </div>
</template>

<style scoped>
.mcp-content { display: grid; align-content: start; gap: 20px; box-sizing: border-box; height: 100%; max-width: 860px; overflow: auto; padding: 24px; }
section { display: grid; gap: 12px; padding: 16px; border-radius: 16px; background: var(--md-sys-color-surface-container-low); }
p { margin: 0; line-height: 1.5; color: var(--md-sys-color-on-surface-variant); }
.section-header, .copy-row { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
.copy-row m3e-form-field { flex: 1 1 180px; min-width: 0; }
details { min-width: 0; }
summary { cursor: pointer; overflow-wrap: anywhere; }
pre { margin: 8px 0 0; padding: 12px; border-radius: 8px; overflow: auto; max-height: 360px; white-space: pre-wrap; overflow-wrap: anywhere; background: var(--md-sys-color-surface); }
.audit-entry { padding: 8px 0; border-top: 1px solid var(--md-sys-color-outline-variant); }
.audit-status { display: inline-block; margin-inline-start: 8px; color: var(--md-sys-color-on-surface-variant); font-size: .85rem; }
@media (max-width: 700px) {
  .desktop-title { display: none; }
  .mcp-content { padding: 12px; gap: 12px; }
}
</style>
