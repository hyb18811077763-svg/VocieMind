import { test } from 'node:test'
import assert from 'node:assert/strict'
import { parseSse } from '../src/api/aiStream.js'

/** 把字符串切成任意小片，模拟网络分包（含中文跨 chunk）。 */
function streamOf(chunks) {
  const encoder = new TextEncoder()
  return new ReadableStream({
    start(controller) {
      chunks.forEach((chunk) => controller.enqueue(encoder.encode(chunk)))
      controller.close()
    }
  })
}

async function collect(stream) {
  const out = []
  for await (const item of parseSse(stream)) out.push(item)
  return out
}

test('一个 chunk 多个事件 + CRLF + 注释心跳', async () => {
  const events = await collect(streamOf([
    ': keepalive\r\n\r\n',
    'event: started\r\ndata: {"seq":1}\r\n\r\n',
    'event: completed\r\ndata: {"seq":2,"answer":{}}\r\n\r\n'
  ]))
  assert.deepEqual(events.map((e) => e.event), ['started', 'completed'])
  assert.equal(events[1].data.seq, 2)
})

test('中文与事件被拆到多个 chunk 仍能还原', async () => {
  const events = await collect(streamOf([
    'event: tool_started\ndata: {"toolName":"get_',
    'sku_status","arguments":{"sku":"精华',
    'A"}}\n\n'
  ]))
  assert.equal(events.length, 1)
  assert.equal(events[0].data.arguments.sku, '精华A')
})

test('多行 data 合并为一条 JSON', async () => {
  const events = await collect(streamOf(['event: x\ndata: {"a":1,\ndata: "b":2}\n\n']))
  assert.deepEqual(events[0].data, { a: 1, b: 2 })
})

test('坏 JSON 被丢弃而不是抛错', async () => {
  const events = await collect(streamOf(['event: x\ndata: not-json\n\n', 'event: y\ndata: {"ok":true}\n\n']))
  assert.equal(events.length, 1)
  assert.equal(events[0].event, 'y')
})

test('cancelled event is a terminal event, not a failure', async () => {
  const originalFetch = globalThis.fetch
  const encoder = new TextEncoder()
  globalThis.fetch = async () => ({
    ok: true,
    body: new ReadableStream({
      start(controller) {
        controller.enqueue(encoder.encode('event:started\ndata:{"seq":1}\n\n'))
        controller.enqueue(encoder.encode('event:tool_started\ndata:{"seq":2,"toolName":"get_overview"}\n\n'))
        controller.enqueue(encoder.encode('event:cancelled\ndata:{"seq":3,"code":"CANCELLED"}\n\n'))
        controller.close()
      }
    })
  })
  try {
    const seen = []
    const { streamAssistant } = await import('../src/api/aiStream.js')
    const result = await streamAssistant({
      sessionId: 's1',
      payload: { text: 'x', requestId: 'r1' },
      onEvent: (item) => seen.push(item.event)
    })
    assert.deepEqual(seen, ['started', 'tool_started', 'cancelled'])
    assert.equal(result.cancelled.code, 'CANCELLED')
    assert.equal(result.completed, null, '取消不得产生 completed')
    assert.equal(result.failed, null)
  } finally {
    globalThis.fetch = originalFetch
  }
})
