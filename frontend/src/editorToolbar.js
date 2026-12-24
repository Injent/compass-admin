import '@m3e/web/button-group'
import '@m3e/web/icon'
import '@m3e/web/icon-button'
import '@m3e/web/menu'
import '@m3e/web/theme'

const red = '#ff0000'

export function attachEditorToolbar(onFormat, onToggleMerge) {
  const group = document.querySelector('#editor-format')
  const bold = group.querySelector('#editor-bold')
  const color = group.querySelector('#editor-font-color')
  const center = group.querySelector('#editor-center')
  const merge = group.querySelector('#editor-toggle-merge')
  const menu = document.querySelector('#editor-border-menu')
  const buttons = group.querySelectorAll('m3e-icon-button')
  let fontColor

  bold.addEventListener('change', () => onFormat({ bold: bold.selected }))
  color.addEventListener('click', () => onFormat({ fontColor: fontColor?.toLowerCase() === red ? 'AUTO' : 'RED' }))
  center.addEventListener('click', () => onFormat({ center: true }))
  merge.addEventListener('change', () => onToggleMerge())
  menu.addEventListener('click', event => {
    const option = event.target.closest('[data-border]')
    if (option) onFormat({ border: option.dataset.border })
  })

  return {
    update(enabled, style, canToggleMerge, merged) {
      for (const button of buttons) button.disabled = !enabled
      merge.disabled = !enabled || !canToggleMerge
      merge.selected = merged
      merge.title = merged ? 'Разъединить ячейки' : 'Объединить ячейки'
      bold.selected = Boolean(style?.bold)
      fontColor = style?.fontColor
      color.style.setProperty('--editor-font-color', fontColor || 'currentColor')
      const label = fontColor?.toLowerCase() === red ? 'Цвет текста: авто' : 'Цвет текста: красный'
      color.title = label
      color.setAttribute('aria-label', label)
    },
  }
}
