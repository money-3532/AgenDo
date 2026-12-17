import { readPages, request } from './http'
import { readEntry } from './entries'

const asset = id => '/assets/' + encodeURIComponent(id)

export const listLibrary = q => readPages('/library', { q: q || undefined })
export const listAssets = () => readPages('/assets')
export const getAsset = id => request(asset(id))
export const getAssetReferences = id => readPages(asset(id) + '/references')
export const assetContent = (id, download = false) => '/api/v1' + asset(id) + '/content' + (download ? '?download=true' : '')
export const assetPreviewUrl = id => '/api/v1' + asset(id) + '/preview'
export const DOCX_MEDIA_TYPE = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'
export const updateAsset = (id, body) => request(asset(id), { method: 'PATCH', body })
export const recycleAsset = ({ id, revision }) => request(asset(id), { method: 'DELETE', query: { revision } })
export const createAssetRelation = (id, target) => request('/relations', {
  method: 'POST', body: { left: { type: 'ASSET', id }, right: target },
})
export const removeAttachment = (noteId, assetId, revision) => request(
  '/notes/' + encodeURIComponent(noteId) + '/attachments/' + encodeURIComponent(assetId),
  { method: 'DELETE', query: { revision } },
)

export function removeAssetReference(id, reference) {
  if (reference.kind === 'NOTE_ATTACHMENT') return removeAttachment(reference.ref.id, id, reference.revision)
  return request('/relations/' + encodeURIComponent(reference.relationId), { method: 'DELETE' })
}

export async function saveFile(intent, inLibrary) {
  if (!intent.uploadId) {
    const body = new FormData()
    body.set('file', intent.file)
    const staged = await request('/uploads', { method: 'POST', body })
    intent.uploadId = staged.id
  }
  intent.key ??= crypto.randomUUID()
  try {
    return await request('/assets', {
      method: 'POST', headers: { 'Idempotency-Key': intent.key },
      body: { uploadId: intent.uploadId, inLibrary },
    })
  } catch (error) {
    if (error.code === 'UPLOAD_EXPIRED') {
      intent.uploadId = undefined
      intent.key = undefined
    }
    throw error
  }
}

export const resourceTypes = [
  ['TODO', '待办'], ['CALENDAR_EVENT', '普通日程'], ['CALENDAR_SERIES', '重复日程'], ['NOTE', '备忘'], ['ASSET', '文件'],
]
export const resourceLabel = type => resourceTypes.find(([key]) => key === type)?.[1] ?? '条目'
export const listRecycle = type => readPages('/recycle-bin', { type })
export const getRelations = ref => readPages('/relations', ref)

export function changeRecycle(item, operation) {
  return request('/recycle-bin/' + item.target.type + '/' + encodeURIComponent(item.id) + '/' + operation, {
    method: 'POST', body: { revision: item.revision, ...(operation === 'purge' ? { confirmed: true } : {}) },
  })
}

export async function getReferenceTitle(ref, fallback) {
  const kinds = { TODO: 'todo', NOTE: 'note', CALENDAR_EVENT: 'event' }
  try {
    if (ref.type === 'ASSET') return (await getAsset(ref.id)).displayName
    if (kinds[ref.type]) return (await readEntry(kinds[ref.type] + ':' + ref.id)).title
  } catch (error) {
    if (error.status !== 404) throw error
  }
  return fallback || resourceLabel(ref.type) + ' #' + ref.id
}
