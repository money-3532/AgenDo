export const entryTypeLabel = (type) => {
  if (type === 'event') return '日程'
  if (type === 'todo') return '待办'
  return '备忘'
}
