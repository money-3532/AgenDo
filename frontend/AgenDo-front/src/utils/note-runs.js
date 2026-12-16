export function noteLink(value) {
  const hasControl = [...(value || '')].some(character => {
    const code = character.charCodeAt(0)
    return code <= 31 || code === 127
  })
  if (!value || value.length > 2048 || value !== value.trim() || hasControl) return undefined
  try {
    const url = new URL(value)
    if (['http:', 'https:'].includes(url.protocol) && !url.username && !url.password) return value
  } catch {
    return undefined
  }
}

export function renderRuns(element, runs) {
  element.replaceChildren()
  for (const run of runs) {
    let node = document.createTextNode(run.text)
    const wrap = tag => {
      const wrapper = document.createElement(tag)
      wrapper.append(node)
      node = wrapper
    }
    if (run.marks?.includes('BOLD')) wrap('strong')
    if (run.marks?.includes('ITALIC')) wrap('em')
    const href = noteLink(run.href)
    if (href) {
      wrap('a')
      node.href = href
    }
    element.append(node)
  }
}

export function parseRuns(element) {
  const runs = []
  function append(text, bold, italic, href) {
    if (!text) return
    const marks = [...(bold ? ['BOLD'] : []), ...(italic ? ['ITALIC'] : [])]
    const previous = runs.at(-1)
    if (previous && previous.href === href && JSON.stringify(previous.marks ?? []) === JSON.stringify(marks)) {
      previous.text += text
    } else runs.push({ text, ...(marks.length ? { marks } : {}), ...(href ? { href } : {}) })
  }
  function visit(node, bold = false, italic = false, href) {
    if (node.nodeType === Node.TEXT_NODE) return append(node.textContent, bold, italic, href)
    if (node.nodeType !== Node.ELEMENT_NODE || ['SCRIPT', 'STYLE'].includes(node.tagName)) return
    if (node.tagName === 'BR') {
      if (node !== element.firstChild || element.childNodes.length > 1) append('\n', bold, italic, href)
      return
    }
    if (['DIV', 'P'].includes(node.tagName) && runs.length && !runs.at(-1).text.endsWith('\n')) append('\n', bold, italic, href)
    const weight = node.style?.fontWeight
    const slant = node.style?.fontStyle
    const isBold = weight
      ? weight === 'bold' || Number(weight) >= 600
      : bold || ['B', 'STRONG'].includes(node.tagName)
    const isItalic = slant ? slant === 'italic' : italic || ['I', 'EM'].includes(node.tagName)
    const link = node.tagName === 'A' ? noteLink(node.getAttribute('href')) : href
    for (const child of node.childNodes) visit(child, isBold, isItalic, link)
  }
  for (const child of element.childNodes) visit(child)
  return runs
}
