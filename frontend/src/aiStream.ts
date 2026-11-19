import { request } from './api'

export type AiFrame = { id: number; event: string; data: unknown }

export class StreamDisconnected extends Error {
  constructor() { super('连接中断，可按原任务恢复。') }
}

export async function readAiStream(path: string, options: RequestInit, onFrame: (frame: AiFrame) => void) {
  const response = await request(path, options)
  if (!response.body || !response.headers.get('Content-Type')?.startsWith('text/event-stream')) {
    throw new StreamDisconnected()
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let complete = false
  const separator = /\r?\n\r?\n/
  try {
    while (!complete) {
      const { value, done } = await reader.read().catch(() => { throw new StreamDisconnected() })
      if (done) throw new StreamDisconnected()
      buffer += decoder.decode(value, { stream: true })
      let boundary = separator.exec(buffer)
      while (boundary) {
        if (boundary.index > 384 * 1024) throw new StreamDisconnected()
        const record = buffer.slice(0, boundary.index)
        buffer = buffer.slice(boundary.index + boundary[0].length)
        const lines = record.split(/\r?\n/)
        const field = (name: string) => lines.filter(line => line.startsWith(name + ':'))
          .map(line => line.slice(name.length + 1).trimStart()).join('\n')
        const event = field('event')
        if (event) {
          const id = Number(field('id'))
          if (!Number.isSafeInteger(id) || id < 0 || id > 128) throw new StreamDisconnected()
          let data: unknown
          try { data = JSON.parse(field('data')) } catch { throw new StreamDisconnected() }
          onFrame({ id, event, data })
          if (event === 'complete' || event === 'error') { complete = true; break }
        }
        boundary = separator.exec(buffer)
      }
      if (buffer.length > 384 * 1024) throw new StreamDisconnected()
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}
