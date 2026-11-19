import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { mkdtemp, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { setTimeout } from 'node:timers/promises'
import { account } from './verify-ai-index.mjs'

const base = new URL(process.env.FILEVAULT_AI_TEST_URL)
const upstream = new URL(process.env.FILEVAULT_AI_URL)
assert.equal(base.hostname, '127.0.0.1')
assert.equal(upstream.hostname, '127.0.0.1')
const storage = await mkdtemp(resolve('.local', 'a17-docpilot-'))
let java, python

async function boot() {
  python = spawn(process.env.FILEVAULT_AI_TEST_PYTHON,
    ['-m', 'uvicorn', 'app.main:app', '--host', '127.0.0.1', '--port', upstream.port, '--no-access-log'],
    { cwd: process.env.FILEVAULT_AI_TEST_DOCPILOT, windowsHide: true, stdio: 'ignore',
      env: { ...process.env, DOCPILOT_DATA_DIR: storage, DOCPILOT_EXTERNAL_ENABLED: 'false' } })
  await health(new URL('/health/ready', upstream), python)
  java = spawn(process.env.FILEVAULT_AI_TEST_JAVA,
    ['-Xmx384m', '-Djava.io.tmpdir=.local', '-jar', 'backend/target/filevault-backend-0.1.0-SNAPSHOT.jar'],
    { windowsHide: true, stdio: 'ignore' })
  await health(new URL('/actuator/health', base), java)
}

async function health(url, child) {
  let failure
  child.once('error', error => { failure = error })
  for (let i = 0; i < 120; i++) {
    if (failure) throw failure
    assert.equal(child.exitCode, null, 'Service exited before becoming ready')
    const response = await fetch(url, { signal: AbortSignal.timeout(750) }).catch(() => null)
    if (response?.ok && (await response.json()).status === 'UP') return
    await setTimeout(350)
  }
  throw new Error('Service did not report readiness')
}

async function stop(child) {
  if (child?.pid && child.exitCode === null && child.signalCode === null) {
    const exited = once(child, 'exit')
    child.kill()
    await exited
  }
}

const requests = path => new URL('/api/v1' + path, base)
const frames = text => text.split('\n\n').filter(frame => frame.startsWith('id: '))
try {
  await boot()
  const credentials = { username: 'a17_' + randomUUID().replaceAll('-', '').slice(0, 12), password: randomUUID() }
  let cookie
  const owner = await account(credentials, value => { cookie = 'JSESSIONID=' + value })
  const form = new FormData()
  form.append('file', new Blob(['The specimen task fallback code is moss lantern.'], { type: 'text/plain' }), 'fixture.txt')
  const file = await owner('/files', 201, 'POST', form)
  const job = await owner('/ai/documents/' + file.id + '/index', 202, 'POST')
  let state = job
  for (let i = 0; i < 45 && ['PENDING', 'RUNNING'].includes(state.state); i++) {
    await setTimeout(600)
    state = await owner('/ai/index-jobs/' + job.id, 200)
  }
  assert.equal(state.state, 'SUCCEEDED')
  const thread = await owner('/ai/conversations', 201, 'POST', { fileIds: [file.id] })
  const id = randomUUID()
  const path = '/ai/stream/' + thread.id + '/' + id
  const csrf = await owner('/auth/csrf', 200)
  const body = JSON.stringify({ threadId: thread.id, requestId: id, query: 'What is the specimen task fallback code?',
    externalConsent: false, resume: false })
  const submit = () => fetch(requests('/ai/stream/chat'), {
    method: 'POST', body,
    headers: { Cookie: cookie, 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    signal: AbortSignal.timeout(18000),
  })
  const start = performance.now()
  const [first, second] = await Promise.all([submit(), submit()])
  const firstHeadersMs = Math.round((performance.now() - start) * 100) / 100
  assert.equal(first.status, 200)
  assert.equal(second.status, 200)
  const [initial, parallel] = await Promise.all([first.text().then(frames), second.text().then(frames)])
  const completedMs = Math.round((performance.now() - start) * 100) / 100
  assert.deepEqual(parallel, initial)
  assert.ok(initial.some(frame => frame.includes('event: answer') && frame.includes('moss lantern')))
  assert.ok(initial.at(-1).includes('event: complete'))
  const status = await owner(path + '/status', 200)
  assert.equal(status.status, 'COMPLETED')
  assert.equal(status.lastSequence, initial.length)
  assert.equal((await owner('/ai/conversations/' + thread.id, 200)).turns.length, 1)
  await stop(java)
  await stop(python)
  await boot()
  const returned = await account({ ...credentials, returning: true }, value => { cookie = 'JSESSIONID=' + value })
  assert.deepEqual(await returned(path + '/status', 200), status)
  const read = after => fetch(requests(path + '?after=' + after), {
    headers: { Cookie: cookie }, signal: AbortSignal.timeout(10000),
  })
  const replay = await read(1)
  assert.equal(replay.status, 200)
  assert.deepEqual(frames(await replay.text()), initial.slice(1))
  const again = await read(1)
  assert.deepEqual(frames(await again.text()), initial.slice(1))
  assert.equal((await returned('/ai/conversations/' + thread.id, 200)).turns.length, 1)
  const outsider = await account()
  await outsider(path + '/status', 404)
  await returned('/files/' + file.id, 204, 'DELETE')
  assert.equal((await read(0)).status, 404)
  const result = { events: initial.length, bothSubscriberHeadersMs: firstHeadersMs,
    bothSubscribersCompleteMs: completedMs, samples: 1 }
  if (process.env.FILEVAULT_JOURNAL_RESULTS) {
    await writeFile(process.env.FILEVAULT_JOURNAL_RESULTS, JSON.stringify(result, null, 2) + '\n')
  }
  console.log('PASS A17 durable Java/Python restart replay, dual subscribers, cursor, isolation and revocation',
    JSON.stringify(result))
} finally {
  await stop(java)
  await stop(python)
}
