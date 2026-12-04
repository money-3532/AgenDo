import { afterEach, expect, it, vi } from 'vitest'
import { getNote, saveNote } from '@/api'
import { parseRuns, renderRuns } from '@/utils/note-runs'

afterEach(() => vi.unstubAllGlobals())

it('勾选备忘清单时保留附件、链接、文字格式及原修订', async () => {
  const body = [
    { type: 'CHECKLIST', items: [{ runs: [{ text: '交稿', marks: ['BOLD'], href: 'https://example.test/' }], checked: false }] },
    { type: 'ATTACHMENT', assetId: '7' },
  ]
  const note = { id: '31', revision: '6', title: '交稿准备', body }
  const fetch = vi.fn(async (url, options) => {
    if (url.endsWith('/session')) return Response.json({ csrfToken: 'test' })
    if (options.method === 'PATCH') {
      expect(JSON.parse(options.body)).toEqual({
        revision: '6', title: note.title,
        body: [{ ...body[0], items: [{ ...body[0].items[0], checked: true }] }, body[1]],
      })
    }
    return Response.json(note)
  })
  vi.stubGlobal('fetch', fetch)
  const draft = await getNote('note:31')
  draft.body[0].items[0].checked = true
  await saveNote('note:31', draft)
  expect(fetch.mock.calls.some(([, options]) => options.method === 'PATCH')).toBe(true)
})

it('按文字片段还原粗体、斜体和链接并丢弃无效链接和脚本', () => {
  const element = document.createElement('div')
  const runs = [
    { text: ' 开始 ' }, { text: '交稿', marks: ['BOLD', 'ITALIC'], href: 'https://example.test/' }, { text: ' 结尾' },
  ]
  renderRuns(element, runs)
  expect(parseRuns(element)).toEqual(runs)
  element.innerHTML = '<a href="javascript:alert(1)">链接文字</a><script>脚本</script>'
  expect(parseRuns(element)).toEqual([{ text: '链接文字' }])
})
