import { afterEach, expect, it, vi } from 'vitest'
import { readAiStream, StreamDisconnected } from './aiStream'

function response(text: string, widths: number[]) {
  const bytes = new TextEncoder().encode(text)
  let offset = 0
  return new Response(new ReadableStream({
    pull(controller) {
      if (offset >= bytes.length) {
        controller.close()
        return
      }
      const width = widths.shift() ?? 11
      controller.enqueue(bytes.slice(offset, offset += width))
    },
  }), { headers: { 'Content-Type': 'text/event-stream;charset=UTF-8' } })
}

afterEach(() => vi.unstubAllGlobals())

it('decodes chunked CRLF frames and Unicode and ignores comments', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response(
    ': keepalive\r\n\r\nid: 3\r\nevent: answer\r\ndata: {"title":"来源"}\r\n\r\nid: 4\nevent: complete\ndata: {}\n\n',
    Array.from({ length: 54 }, () => 1),
  )))
  const frames = vi.fn()
  await readAiStream('/ai/stream/a/b?after=2', {}, frames)
  expect(frames.mock.calls).toEqual([
    [{ id: 3, event: 'answer', data: { title: '来源' } }],
    [{ id: 4, event: 'complete', data: {} }],
  ])
})

it('recognizes incomplete transport without treating it as completed', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('id: 1\nevent: queued\ndata: {}\n\n', [4])))
  const frames = vi.fn()
  await expect(readAiStream('/ai/stream/a/b', {}, frames)).rejects.toBeInstanceOf(StreamDisconnected)
  expect(frames).toHaveBeenCalledExactlyOnceWith({ id: 1, event: 'queued', data: {} })
})

it('reports unnumbered authorization failures as terminal', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('event: error\ndata: {"code":"AI_RESOURCE_NOT_FOUND"}\n\n', [12])))
  const frames = vi.fn()
  await readAiStream('/ai/stream/a/b', {}, frames)
  expect(frames).toHaveBeenCalledExactlyOnceWith({ id: 0, event: 'error', data: { code: 'AI_RESOURCE_NOT_FOUND' } })
})
