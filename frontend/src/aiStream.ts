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
  try {
    while (!complete) {
      const { value, done } = await reader.read().catch(() => { throw new StreamDisconnected() })
      if (done) throw new StreamDisconnected()
      buffer += decoder.decode(value, { stream: true })
      let boundary = buffer.indexOf('\n\n')
      while (boundary >= 0) {
        const record = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + 2)
        const lines = record.split('\n')
        const field = (name: string) => lines.filter(line => line.startsWith(name + ':'))
          .map(line => line.slice(name.length + 1).trimStart()).join('\n')
        const event = field('event')
        if (event) {
          onFrame({ id: Number(field('id')), event, data: JSON.parse(field('data')) })
          if (event === 'complete' || event === 'error') { complete = true; break }
        }
        boundary = buffer.indexOf('\n\n')
      }
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}
