/**
 * SSE 解析与调用封装（不依赖任何第三方库）。
 *
 * 关键点：一个 chunk 可能只切到半个汉字、半个事件，也可能一次带多个事件；
 * 所以必须用 TextDecoder({stream:true}) 累积，再按空行切事件，绝不能逐 chunk JSON.parse。
 */

/** 把字节流解析成 {event, data} 序列。注释心跳（: 开头）直接丢弃。 */
export async function* parseSse(stream) {
  const reader = stream.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''
  try {
    for (;;) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      buffer = buffer.replace(/\r\n/g, '\n')
      let index = buffer.indexOf('\n\n')
      while (index >= 0) {
        const raw = buffer.slice(0, index)
        buffer = buffer.slice(index + 2)
        const parsed = parseBlock(raw)
        if (parsed) yield parsed
        index = buffer.indexOf('\n\n')
      }
    }
    buffer += decoder.decode()
    if (buffer.trim()) {
      const parsed = parseBlock(buffer.replace(/\r\n/g, '\n'))
      if (parsed) yield parsed
    }
  } finally {
    try {
      reader.releaseLock()
    } catch (e) {
      // 已释放
    }
  }
}

function parseBlock(raw) {
  let event = 'message'
  const dataLines = []
  raw.split('\n').forEach((line) => {
    if (!line || line.startsWith(':')) return
    if (line.startsWith('event:')) event = line.slice(6).trim()
    else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart())
  })
  if (!dataLines.length) return null
  const text = dataLines.join('\n')
  try {
    return { event, data: JSON.parse(text) }
  } catch (e) {
    return null
  }
}

/**
 * 发送一条消息并消费 SSE。
 * @returns {Promise<{completed?: object, failed?: object, aborted: boolean}>}
 */
export async function streamAssistant({ sessionId, payload, signal, onEvent }) {
  const response = await fetch(`/api/ai/sessions/${sessionId}/messages/stream`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify(payload),
    signal,
    credentials: 'same-origin'
  })
  if (!response.ok) {
    let message = `HTTP ${response.status}`
    try {
      const body = await response.json()
      message = body?.message || body?.error || message
    } catch (e) {
      // 非 JSON 错误体
    }
    const error = new Error(message)
    error.status = response.status
    throw error
  }
  const result = { completed: null, failed: null, cancelled: null, aborted: false }
  try {
    for await (const item of parseSse(response.body)) {
      if (onEvent) onEvent(item)
      if (item.event === 'completed') {
        result.completed = item.data
        break
      }
      if (item.event === 'cancelled') {
        // 服务端明确告知已取消：不是断线，不再轮询/重试
        result.cancelled = item.data
      }
      if (item.event === 'failed') {
        result.failed = item.data
        break
      }
    }
  } catch (e) {
    if (e?.name === 'AbortError') {
      result.aborted = true
      return result
    }
    throw e
  }
  return result
}
