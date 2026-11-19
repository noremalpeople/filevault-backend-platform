import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { setTimeout } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { syntheticPdf } from '../frontend/tests/synthetic-pdf.mjs'

const api = (process.env.FILEVAULT_AI_TEST_URL ?? 'http://127.0.0.1:8091') + '/api/v1'
export async function account(credentials, authenticated = () => {}) {
  let cookie
  let csrf
  async function call(path, status, method = 'GET', body = undefined) {
    const headers = new Headers()
    if (cookie) headers.set('Cookie', cookie)
    if (csrf && method !== 'GET') headers.set(csrf.headerName, csrf.token)
    if (body && !(body instanceof URLSearchParams) && !(body instanceof FormData)) {
      headers.set('Content-Type', 'application/json')
      body = JSON.stringify(body)
    }
    const response = await fetch(api + path, { method, headers, body, signal: AbortSignal.timeout(65_000) })
    const set = response.headers.getSetCookie().find(e => e.startsWith('JSESSIONID='))
    if (set) cookie = set.split(';')[0]
    const data = await response.text()
    assert.equal(response.status, status, method + ' ' + path + ' ' + data.slice(0, 220))
    return data ? JSON.parse(data) : null
  }
  const username = credentials?.username ?? 'a2_' + randomBytes(8).toString('hex')
  const password = credentials?.password ?? randomBytes(16).toString('hex')
  csrf = await call('/auth/csrf', 200)
  if (!credentials?.returning) await call('/auth/register', 201, 'POST', { username, password })
  await call('/auth/login', 204, 'POST', new URLSearchParams({ username, password }))
  csrf = await call('/auth/csrf', 200)
  authenticated(cookie?.split('=')[1])
  return call
}

export async function verifyIndex() {
  const alice = await account()
  const bob = await account()
  const fixtures = [
    ['network.pdf', 'application/pdf', syntheticPdf('Quartz gateway listens on TCP port 7319.')],
    ['retention.md', 'text/markdown', Buffer.from('# Policy\nOrbits are retained for 93 days.')],
    ['region.txt', 'text/plain', Buffer.from('Falcon uses the Cedar region.')],
    ['limits.csv', 'text/csv', Buffer.from('name,limit\nAtlas direct upload,9 MiB\n')],
  ]
  for (const [name, media, contents] of fixtures) {
    const form = new FormData()
    form.set('file', new Blob([contents], { type: media }), name)
    const file = await alice('/files', 201, 'POST', form)
    const path = '/ai/documents/' + file.id + '/index'
    await bob(path, 404, 'POST')
    const previous = await alice(path, 202, 'POST')
    assert.equal((await alice(path, 202, 'POST')).id, previous.id)
    await bob('/ai/index-jobs/' + previous.id, 404)
    let job = previous
    for (let i = 0; i < 35 && ['PENDING', 'RUNNING'].includes(job.state); i++) {
      await setTimeout(700)
      job = await alice('/ai/index-jobs/' + job.id, 200)
    }
    assert.equal(job.state, 'SUCCEEDED', JSON.stringify(job))
    const query = { fileIds: [file.id], query: contents === fixtures[0][2] ? 'What port does Quartz listen on?' : contents.toString(), topK: 3 }
    const search = await alice('/ai/search', 200, 'POST', query)
    assert.ok(search.evidence.length)
    assert.equal(search.evidence[0].fileName, name)
    if (name.endsWith('.pdf')) assert.equal(search.evidence[0].page, 1)
    else assert.ok(search.evidence[0].lineStart >= 1)
    await bob('/ai/search', 404, 'POST', query)
    await alice('/files/' + file.id, 204, 'DELETE')
    await alice('/ai/search', 404, 'POST', query)
  }
  console.log('PASS A2: real PDF/Markdown/TXT/CSV uploads, E5, citations, idempotence, cross-user denial, deletion')
}

if (process.argv[1] === fileURLToPath(import.meta.url)) await verifyIndex()
