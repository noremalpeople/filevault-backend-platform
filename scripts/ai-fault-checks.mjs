import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { writeFile } from 'node:fs/promises'
import { createServer as createHttpServer, request as httpRequest } from 'node:http'
import { createConnection, createServer } from 'node:net'
import { setTimeout } from 'node:timers/promises'

export async function mysqlConnectionProbe(targetPort) {
  assert.ok(Number.isInteger(targetPort) && targetPort >= 1024 && targetPort <= 65535)
  const sockets = new Set()
  let offline = false
  const server = createServer(incoming => {
    if (offline) { incoming.destroy(); return }
    const upstream = createConnection({ host: '127.0.0.1', port: targetPort })
    sockets.add(incoming).add(upstream)
    incoming.pipe(upstream).pipe(incoming)
    for (const [socket, other] of [[incoming, upstream], [upstream, incoming]]) {
      socket.on('error', () => socket.destroy())
      socket.once('close', () => { sockets.delete(socket); other.destroy() })
    }
  })
  await once(server.listen(0, '127.0.0.1'), 'listening')
  return {
    port: server.address().port,
    async verify(base) {
      offline = true
      for (const socket of sockets) socket.destroy()
      try {
        for (let attempt = 0; attempt < 6; attempt++) {
          const response = await fetch(base + '/actuator/health', { signal: AbortSignal.timeout(8000) })
          if (response.status === 503) break
          assert.notEqual(attempt, 5, 'Health failed to report unavailable datasource.')
          await setTimeout(150)
        }
      } finally { offline = false }
      for (let attempt = 0; attempt < 12; attempt++) {
        const response = await fetch(base + '/actuator/health', { signal: AbortSignal.timeout(8000) })
        if (response.ok && (await response.json()).status === 'UP') {
          console.log('PASS A12: isolated JDBC interruption returned 503 and recovered against real MySQL')
          return
        }
        await setTimeout(350)
      }
      throw new Error('Isolated JDBC connection did not recover')
    },
    close() {
      for (const socket of sockets) socket.destroy()
      return new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
    },
  }
}

export async function docPilotProbe(target) {
  const origin = new URL(target)
  assert.equal(origin.protocol, 'http:')
  assert.equal(origin.hostname, '127.0.0.1')
  const holds = new Map()
  const server = createHttpServer((incoming, output) => {
    const upstream = httpRequest(new URL(incoming.url, origin), {
      method: incoming.method, agent: false, headers: { ...incoming.headers, connection: 'close' },
    }, async response => {
      output.writeHead(response.statusCode, {
        'Content-Type': response.headers['content-type'] ?? 'application/octet-stream',
        Connection: 'close',
      })
      if (incoming.url !== '/internal/stream/start') {
        response.pipe(output)
        return
      }
      try {
        response.setEncoding('utf8')
        let buffered = ''
        for await (const chunk of response) {
          buffered += chunk
          for (let line; (line = buffered.indexOf('\n')) >= 0;) {
            const text = buffered.slice(0, line)
            buffered = buffered.slice(line + 1)
            const event = JSON.parse(text)
            const hold = event.event === 'answer' && holds.get(event.data.requestId)
            if (hold) {
              hold.reached()
              await hold.released
            }
            output.write(text + '\n')
          }
        }
        output.end(buffered)
      } catch (error) {
        output.destroy(error)
      }
    })
    upstream.on('error', () => output.destroy())
    incoming.pipe(upstream)
  })
  await once(server.listen(0, '127.0.0.1'), 'listening')
  return {
    url: 'http://127.0.0.1:' + server.address().port,
    hold(id) {
      const reached = Promise.withResolvers()
      const release = Promise.withResolvers()
      holds.set(id, { reached: reached.resolve, released: release.promise })
      return { reached: reached.promise, release: () => { holds.delete(id); release.resolve() } }
    },
    close() { return new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve())) },
  }
}

export async function checkStream(base, owner, other, session, threadId, fileId, docPilot) {
  const headers = { Cookie: 'JSESSIONID=' + session }
  const csrf = await owner('/auth/csrf', 200)
  const requestId = randomUUID()
  const path = '/ai/stream/' + threadId + '/' + requestId
  const body = id => JSON.stringify({ threadId, requestId: id, query: 'What is the synthetic recovery phrase?',
    externalConsent: false, resume: false })
  const url = base + '/api/v1'
  const xhr = (config, id = requestId) => fetch(url + '/ai/stream/chat', {
    method: 'POST', headers: { ...headers, 'Content-Type': 'application/json', ...config }, body: body(id),
    signal: AbortSignal.timeout(12000),
  })
  assert.equal((await xhr({})).status, 403)
  assert.equal((await xhr({ [csrf.headerName]: 'invalid' })).status, 403)
  const started = performance.now()
  const startedResponse = await xhr({ [csrf.headerName]: csrf.token })
  assert.equal(startedResponse.status, 200, startedResponse.ok ? '' : await startedResponse.text())
  assert.ok(startedResponse.headers.get('Content-Type').startsWith('text/event-stream'))
  const reader = startedResponse.body.getReader()
  const decoder = new TextDecoder()
  let prefix = ''
  while (!prefix.includes('\n\n')) {
    const packet = await reader.read()
    assert.equal(packet.done, false)
    prefix += decoder.decode(packet.value, { stream: true })
  }
  const firstEventMs = Math.round((performance.now() - started) * 100) / 100
  assert.ok(prefix.startsWith('id: 1\nevent: queued'))
  await reader.cancel()
  const fetched = await fetch(url + path + '?after=1', { headers, signal: AbortSignal.timeout(12000) })
  assert.equal(fetched.status, 200)
  const replay = await fetched.text()
  assert.ok(replay.includes('event: retrieval_started') && replay.includes('event: evidence_check'))
  assert.ok(replay.includes('event: complete') && replay.includes('alder nebula'))
  assert.ok(!replay.includes('id: 1\n'))
  assert.equal((await owner('/ai/conversations/' + threadId, 200)).turns.length, 1)
  await other(path, 404)
  await owner('/ai/stream/' + randomUUID() + '/' + requestId, 404)
  const search = () => fetch(url + '/ai/search', {
    method: 'POST', headers: { ...headers, [csrf.headerName]: csrf.token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileIds: [fileId], query: 'synthetic recovery phrase', topK: 3 }),
  })
  const secondId = randomUUID()
  const hold = docPilot.hold(secondId)
  let inFlight
  try {
    const pendingStream = xhr({ [csrf.headerName]: csrf.token }, secondId)
    await Promise.race([hold.reached, setTimeout(9500, null, { ref: false }).then(() => {
      throw new Error('The upstream evidence frame did not reach the controlled boundary')
    })])
    const [queryResponse] = await Promise.all([search(), owner('/files/' + fileId, 204, 'DELETE')])
    inFlight = queryResponse
    assert.ok([200, 404].includes(inFlight.status))
    hold.release()
    const rejected = await (await pendingStream).text()
    assert.ok(rejected.includes('AI_RESOURCE_NOT_FOUND') && !rejected.includes('event: answer'))
  } finally {
    hold.release()
  }
  assert.equal((await search()).status, 404)
  await owner(path, 404)
  const result = { firstEventMs, samples: 1, connection: 'Node fetch to local Java SSE',
    simultaneousDeleteSearch: inFlight.status, authorityChangedBeforeAnswer: 'DENIED' }
  if (process.env.FILEVAULT_AI_SSE_RESULTS) {
    await writeFile(process.env.FILEVAULT_AI_SSE_RESULTS, JSON.stringify(result, null, 2) + '\n')
  }
  console.log('PASS A12: real SSE disconnect/replay, CSRF, foreign thread, concurrent delete and denied stale replay',
    JSON.stringify(result))
}
