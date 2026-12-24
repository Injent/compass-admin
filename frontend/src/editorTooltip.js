const gap = 6
const margin = 4
const clamp = (value, min, max) => Math.min(Math.max(value, min), max)

export function attachCellTooltip(host, tooltip) {
  const content = tooltip.firstElementChild
  let activeCell

  function hide() {
    activeCell = null
    tooltip.hidden = true
  }

  function show(cell) {
    const annotation = cell?.dataset.editorAnnotation
    if (!annotation) return hide()
    if (cell === activeCell && annotation === content.textContent) return

    const { clientWidth: viewportWidth, clientHeight: viewportHeight } = document.documentElement
    const { left, right, top, bottom } = cell.getBoundingClientRect()
    const width = viewportWidth - margin * 2
    const height = viewportHeight - margin * 2
    const positions = [
      { side: 'top', width, height: top - margin - gap },
      { side: 'bottom', width, height: viewportHeight - bottom - margin - gap },
      { side: 'right', width: viewportWidth - right - margin - gap, height },
      { side: 'left', width: left - margin - gap, height },
    ].filter(position => position.width > 20 && position.height > 12)
    if (!positions.length) return hide()

    content.textContent = annotation
    tooltip.hidden = false
    tooltip.style.removeProperty('--tooltip-width')
    content.style.removeProperty('max-height')
    const naturalWidth = tooltip.getBoundingClientRect().width
    let position = positions.find(available => {
      if (available.width < Math.min(naturalWidth, 160)) return false
      tooltip.style.setProperty('--tooltip-width', `${available.width}px`)
      return tooltip.getBoundingClientRect().height <= available.height
    })
    if (!position) {
      position = positions.reduce((best, candidate) =>
        Math.min(candidate.width, naturalWidth) * candidate.height > Math.min(best.width, naturalWidth) * best.height
          ? candidate
          : best)
      tooltip.style.setProperty('--tooltip-width', `${position.width}px`)
      content.style.maxHeight = `${position.height - 12}px`
    }

    const { width: panelWidth, height: panelHeight } = tooltip.getBoundingClientRect()
    const centerX = (Math.max(0, left) + Math.min(viewportWidth, right)) / 2
    const centerY = (Math.max(0, top) + Math.min(viewportHeight, bottom)) / 2
    const vertical = position.side === 'top' || position.side === 'bottom'
    const x = vertical
      ? clamp(centerX - panelWidth / 2, margin, viewportWidth - margin - panelWidth)
      : (position.side === 'right' ? right + gap : left - gap - panelWidth)
    const y = vertical
      ? (position.side === 'top' ? top - gap - panelHeight : bottom + gap)
      : clamp(centerY - panelHeight / 2, margin, viewportHeight - margin - panelHeight)
    const arrow = vertical ? centerX - x : centerY - y
    const edgeLength = vertical ? panelWidth : panelHeight

    tooltip.dataset.side = position.side
    tooltip.style.left = `${x}px`
    tooltip.style.top = `${y}px`
    tooltip.style.setProperty('--tooltip-arrow', `${clamp(arrow, 8, edgeLength - 8)}px`)
    activeCell = cell
  }

  host.addEventListener('pointermove', event => show(event.target.closest('.workbook-cell')))
  host.addEventListener('pointerleave', hide)
  host.addEventListener('scroll', hide, true)
  window.addEventListener('resize', hide)

  return { hide, refresh: () => show(activeCell) }
}
