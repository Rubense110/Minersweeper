export function isCancelableStatus(status) {
  return status === 'queued' || status === 'running'
}

export function toLocalDate(value) {
  if (!value) return '-'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return date.toLocaleString()
}
