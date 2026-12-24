import assert from 'node:assert/strict'
import test from 'node:test'
import { setAnnotation } from '../src/editorGrid.js'

test('shows duplicate cell annotations once even when Unicode differs', () => {
  const element = { classList: { toggle() {} }, dataset: {} }
  const note = 'Такая группа уже есть в файле Расписание учебных занятий ММ ТБ ТД МЛП 4 курс'
  const otherError = 'Укажите преподавателя'
  setAnnotation(element, { note, error: `${note.normalize('NFD')}\n${otherError}\n${otherError}` })
  assert.equal(element.dataset.editorAnnotation, `${note}\n${otherError}`)
})
