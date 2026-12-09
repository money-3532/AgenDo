import { displayEntry, entryPath } from './entries'
import { readPages, request } from './http'

export const getNote = id => request(entryPath(id))
export const saveNote = (id, { revision, title, body, keepalive = false }) => request(entryPath(id), {
  method: 'PATCH', body: { revision, title, body }, keepalive,
})

export async function getNotes() {
  const resources = await readPages('/notes')
  const entries = resources.map((note) => {
    const entry = displayEntry('note', note)
    entry.detail.content_text = (note.body || []).flatMap(node => node.runs
      ? [node.runs.map(run => run.text).join('')]
      : (node.items || []).map(item => item.runs.map(run => run.text).join(''))).join('\n')
    return entry
  })
  return { entries }
}
