export function taskBatches(batches, taskId) {
  if (taskId == null) return []
  return batches.filter(b => String(b.taskId) === String(taskId)).sort((a,b) => String(b.startedAt || '').localeCompare(String(a.startedAt || '')) || Number(b.id)-Number(a.id))
}
export function taskCounts(task, batch) {
  if (!batch || task.status === 'PENDING') return {read:null,stored:null}
  return {read:batch.readCount ?? null,stored:batch.storedCount ?? null}
}
export function duration(batch) {
  if (!batch?.finishedAt || !batch?.startedAt) return '—'
  const seconds = Math.max(0,Math.round((new Date(batch.finishedAt)-new Date(batch.startedAt))/1000))
  return Number.isFinite(seconds) ? `${Math.floor(seconds/60)}分${seconds%60}秒` : '—'
}
