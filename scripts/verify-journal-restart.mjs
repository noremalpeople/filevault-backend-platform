import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { access, mkdtemp, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { setTimeout } from 'node:timers/promises'
import { account } from './verify-ai-index.mjs'

const base = new URL(process.env.FILEVAULT_AI_TEST_URL)
const upstream = new URL(process.env.FILEVAULT_AI_URL)
assert.equal(base.hostname, '127.0.0.1')
assert.equal(upstream.hostname, '127.0.0.1')
const mode = process.argv[2]
assert.ok(process.argv.length <= 3 && [undefined, '--in-flight', '--checkpoint-windows'].includes(mode),
  'Expected no argument, --in-flight, or --checkpoint-windows')
const storage = await mkdtemp(resolve('.local', 'a17-docpilot-'))
const javaGate = resolve(storage, 'java-gate')
const pythonGate = resolve(storage, 'python-gate')
const beforeGate = resolve(storage, 'before-checkpoint')
let java, python

async function bootPython(gate, gateMode = 'verify') {
  const args = gate ? [resolve('scripts/hold-docpilot-checkpoint.py'), upstream.port]
    : ['-m', 'uvicorn', 'app.main:app', '--host', '127.0.0.1', '--port', upstream.port, '--no-access-log']
  python = spawn(process.env.FILEVAULT_AI_TEST_PYTHON, args,
    { cwd: process.env.FILEVAULT_AI_TEST_DOCPILOT, windowsHide: true, stdio: 'ignore',
      env: { ...process.env, DOCPILOT_DATA_DIR: storage, DOCPILOT_EXTERNAL_ENABLED: 'false',
        ...(gate ? { PYTHONPATH: process.env.FILEVAULT_AI_TEST_DOCPILOT, FILEVAULT_TEST_CHECKPOINT_GATE: gate,
          FILEVAULT_TEST_CHECKPOINT_MODE: gateMode } : {}) } })
  await health(new URL('/health/ready', upstream), python)
}

async function bootJava() {
  java = spawn(process.env.FILEVAULT_AI_TEST_JAVA,
    ['-Xmx384m', '-Djava.io.tmpdir=.local', '-jar', 'backend/target/filevault-backend-0.1.0-SNAPSHOT.jar'],
    { windowsHide: true, stdio: 'ignore' })
  await health(new URL('/actuator/health', base), java)
}

async function boot(gate, gateMode) {
  await bootPython(gate, gateMode)
  await bootJava()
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

async function stop(child, signal) {
  if (child?.pid && child.exitCode === null && child.signalCode === null) {
    const exited = once(child, 'exit')
    child.kill(signal)
    await exited
  }
}

const requests = path => new URL('/api/v1' + path, base)
const frames = text => text.split('\n\n').filter(frame => frame.startsWith('id: '))
const proof = 'moss lantern'

async function publishResult(message, result) {
  if (process.env.FILEVAULT_JOURNAL_RESULTS) {
    await writeFile(process.env.FILEVAULT_JOURNAL_RESULTS, JSON.stringify(result, null, 2) + '\n')
  }
  console.log(message, JSON.stringify(result))
}

async function until(probe, message) {
  for (let i = 0; i < 80; i++) {
    if (await probe()) return
    await setTimeout(125)
  }
  throw new Error(message)
}

const exists = file => access(file).then(() => true, () => false)

async function verifyCheckpointWindows(credentials, signedIn, initialCookie, file) {
  let owner = signedIn
  let cookie = initialCookie
  const thread = await owner('/ai/conversations', 201, 'POST', { fileIds: [file.id] })
  const history = () => owner('/ai/conversations/' + thread.id, 200)
  const path = runId => '/ai/stream/' + thread.id + '/' + runId
  const status = runId => owner(path(runId) + '/status', 200)
  const timed = () => AbortSignal.timeout(30000)
  async function submit(requestId, options = {}) {
    const csrf = await owner('/auth/csrf', 200)
    return fetch(requests('/ai/stream/chat'), { method: 'POST', signal: timed(),
      headers: { Cookie: cookie, 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      body: JSON.stringify({ threadId: thread.id, requestId, query: 'What is the specimen task fallback code?',
        externalConsent: false, resume: false, ...options }) })
  }
  async function subscribe(runId, cursor = 0) {
    return fetch(requests(path(runId) + '?after=' + cursor), { headers: { Cookie: cookie }, signal: timed() })
  }
  async function responseText(response) {
    const text = await response.text()
    assert.equal(response.status, 200, response.ok ? '' : text.slice(0, 240))
    return text
  }
  const terminal = text => frames(text).map(frame => frame.match(/\nevent: (\w+)/)[1])
  const requestBeforeCrash = randomUUID()
  const firstTurnStream = await responseText(await submit(requestBeforeCrash))
  assert.ok(firstTurnStream.includes(proof) && firstTurnStream.includes('event: complete'))
  const firstHistory = await history()
  assert.deepEqual(firstHistory.turns.map(turn => turn.requestId), [requestBeforeCrash])

  const unwritten = randomUUID()
  await writeFile(beforeGate + '.armed', '')
  const firstInterrupted = submit(unwritten).then(responseText).then(text => ({ text }), error => ({ error }))
  await until(() => exists(beforeGate + '.ready'), 'DocPilot did not reach SQLite before-write gate')
  assert.deepEqual(await history(), firstHistory)
  const beforeStatus = await status(unwritten)
  assert.equal(beforeStatus.status, 'ACTIVE')
  assert.ok(beforeStatus.lastSequence <= 2, 'No tools may start before the first checkpoint is durable')
  await stop(python, 'SIGKILL')
  const dropped = await firstInterrupted
  if (dropped.error) throw dropped.error
  assert.ok(dropped.text.includes('RUN_INTERRUPTED') && !dropped.text.includes('event: tool_started'))
  assert.equal((await status(unwritten)).status, 'FAILED')

  const afterGate = resolve(storage, 'after-checkpoint')
  await bootPython(afterGate, 'after-write')
  assert.deepEqual(await history(), firstHistory)
  assert.deepEqual(frames(await responseText(await subscribe(requestBeforeCrash))), frames(firstTurnStream))
  const duplicate = await responseText(await submit(unwritten))
  assert.ok(duplicate.includes('RUN_INTERRUPTED') && !duplicate.includes('event: tool_started'))
  assert.deepEqual(await history(), firstHistory)

  const written = randomUUID()
  await writeFile(afterGate + '.armed', '')
  const unfinishedPublication = submit(written).then(responseText).then(text => ({ text }), error => ({ error }))
  await until(() => exists(afterGate + '.ready'), 'DocPilot did not reach the post-commit, pre-publication gate')
  const beforeBoth = await history()
  assert.deepEqual(beforeBoth.turns.map(turn => turn.requestId), [requestBeforeCrash, written])
  assert.equal(beforeBoth.pendingRequestId, null)
  const crashStatus = await status(written)
  assert.equal(crashStatus.status, 'ACTIVE')
  assert.ok(crashStatus.lastSequence > 2)
  await Promise.all([stop(java, 'SIGKILL'), stop(python, 'SIGKILL')])
  const lost = await unfinishedPublication
  assert.ok(lost.error || !lost.text.includes('event: answer'), 'Answer must not have reached Java before the crash')

  const watch = resolve(storage, 'recovery-watch')
  await boot(watch, 'watch')
  owner = await account({ ...credentials, returning: true }, value => { cookie = 'JSESSIONID=' + value })
  const outsider = await account()
  await outsider(path(written) + '/status', 404)
  const restored = await responseText(await subscribe(written, crashStatus.lastSequence))
  assert.deepEqual(terminal(restored).slice(-2), ['answer', 'complete'])
  assert.ok(restored.includes(proof))
  assert.deepEqual(frames(await responseText(await subscribe(written, crashStatus.lastSequence))), frames(restored))
  assert.deepEqual(frames(await responseText(await submit(written))), frames(await responseText(await subscribe(written))))
  assert.deepEqual(await history(), beforeBoth)
  assert.deepEqual(frames(await responseText(await subscribe(requestBeforeCrash))), frames(firstTurnStream))
  assert.ok(!await exists(watch + '.invoked'), 'Read-only recovery must not call Agent.run')
  await owner('/files/' + file.id, 204, 'DELETE')
  assert.equal((await subscribe(written)).status, 404)
  await publishResult('PASS checkpoint write boundary and simultaneous process crash', {
    beforeFirstWrite: { cursorAtCrash: beforeStatus.lastSequence, terminal: 'RUN_INTERRUPTED',
      duplicateExecutedTools: false, preservedTurns: firstHistory.turns.length },
    simultaneousAfterCommit: { cursorAtCrash: crashStatus.lastSequence, restoredEvents: terminal(restored),
      preservedTurns: beforeBoth.turns.length, calledAgentRunAfterRestart: false },
    crossOwnerDenied: true, deletedSourceDenied: true,
  })
}

async function verifyInterrupted(credentials, signedIn, currentCookie, file) {
  let owner = signedIn
  let cookie = currentCookie
  const launch = async (threadId, requestId, options = {}) => {
    const csrf = await owner('/auth/csrf', 200)
    return fetch(requests('/ai/stream/chat'), {
      method: 'POST', headers: { Cookie: cookie, 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      body: JSON.stringify({ threadId, requestId, query: 'What is the specimen task fallback code?',
        externalConsent: false, resume: false, ...options }),
      signal: AbortSignal.timeout(45000),
    })
  }
  const replay = (path, cursor) => fetch(requests(path + '?after=' + cursor), {
    headers: { Cookie: cookie }, signal: AbortSignal.timeout(20000),
  })
  async function paused(gate) {
    const threadId = (await owner('/ai/conversations', 201, 'POST', { fileIds: [file.id] })).id
    const requestId = randomUUID()
    const path = '/ai/stream/' + threadId + '/' + requestId
    const body = launch(threadId, requestId).then(async response => {
      assert.equal(response.status, 200, response.ok ? '' : (await response.text()).slice(0, 240))
      return response.text()
    }).then(text => ({ text }), error => ({ error }))
    await until(() => access(gate + '.ready').then(() => true, () => false), 'Graph did not reach the checkpoint gate')
    const history = await owner('/ai/conversations/' + threadId, 200)
    assert.equal(history.pendingRequestId, requestId)
    assert.equal(history.turns.length, 0)
    const status = await owner(path + '/status', 200)
    assert.equal(status.status, 'ACTIVE')
    assert.ok(status.lastSequence > 0)
    return { threadId, requestId, path, cursor: status.lastSequence, body }
  }

  const javaRun = await paused(javaGate)
  console.log('Checkpoint pending before abrupt Java termination')
  await stop(java, 'SIGKILL')
  assert.ok((await javaRun.body).error, 'The original subscriber did not observe a dropped connection')
  assert.equal(python.exitCode, null)
  await bootJava()
  owner = await account({ ...credentials, returning: true }, value => { cookie = 'JSESSIONID=' + value })
  const outsider = await account()
  await outsider(javaRun.path + '/status', 404)
  const reconnect = replay(javaRun.path, javaRun.cursor).then(response => ({ response }), error => ({ error }))
  await until(() => access(javaGate + '.attached').then(() => true, () => false),
    'Restarted Java did not attach to the still-running Python stream')
  await writeFile(javaGate + '.release', '')
  const attached = await reconnect
  if (attached.error) throw attached.error
  assert.equal(attached.response.status, 200)
  const suffix = frames(await attached.response.text())
  assert.ok(suffix[0].startsWith('id: ' + (javaRun.cursor + 1) + '\n'))
  assert.ok(suffix.some(frame => frame.includes('event: answer') && frame.includes(proof)))
  assert.ok(suffix.at(-1).includes('event: complete'))
  const afterJava = await owner('/ai/conversations/' + javaRun.threadId, 200)
  assert.deepEqual(afterJava.turns.map(turn => turn.requestId), [javaRun.requestId])

  await stop(python)
  await bootPython(pythonGate)
  const pythonRun = await paused(pythonGate)
  console.log('Checkpoint pending before abrupt Python termination')
  await stop(python, 'SIGKILL')
  const interrupted = await pythonRun.body
  assert.ok(interrupted.text?.includes('RUN_INTERRUPTED') && !interrupted.text.includes('event: answer'))
  assert.equal((await owner(pythonRun.path + '/status', 200)).status, 'FAILED')
  await bootPython()
  const afterPython = await owner('/ai/conversations/' + pythonRun.threadId, 200)
  assert.equal(afterPython.pendingRequestId, pythonRun.requestId)
  assert.equal(afterPython.turns.length, 0)
  assert.ok((await (await replay(pythonRun.path, 0)).text()).includes('RUN_INTERRUPTED'))
  const runId = randomUUID()
  const resumed = await launch(pythonRun.threadId, pythonRun.requestId, { resume: true, runId, query: '恢复任务' })
  assert.equal(resumed.status, 200, resumed.ok ? '' : (await resumed.text()).slice(0, 240))
  const restored = await resumed.text()
  assert.ok(restored.includes('event: answer') && restored.includes(proof) && restored.includes('event: complete'))
  const recoveryPath = '/ai/stream/' + pythonRun.threadId + '/' + runId
  assert.equal((await owner(recoveryPath + '/status', 200)).status, 'COMPLETED')
  await outsider(recoveryPath + '/status', 404)
  const completed = await owner('/ai/conversations/' + pythonRun.threadId, 200)
  assert.deepEqual(completed.turns.map(turn => turn.requestId), [pythonRun.requestId])
  assert.equal(completed.pendingRequestId, null)
  await owner('/files/' + file.id, 204, 'DELETE')
  assert.equal((await replay(recoveryPath, 0)).status, 404)
  await publishResult('PASS in-flight Java and Python process interruption', {
    java: { cursorAtCrash: javaRun.cursor, replayedEvents: suffix.length, turns: afterJava.turns.length },
    python: { cursorAtCrash: pythonRun.cursor, failedCode: 'RUN_INTERRUPTED', checkpointResumed: true,
      turns: completed.turns.length }, crossOwnerDenied: true, deletedSourceDenied: true,
  })
}

async function verifyCompleted(credentials, owner, initialCookie, file) {
  let cookie = initialCookie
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
  await publishResult('PASS A17 durable Java/Python restart replay, dual subscribers, cursor, isolation and revocation',
    { events: initial.length, bothSubscriberHeadersMs: firstHeadersMs, bothSubscribersCompleteMs: completedMs, samples: 1 })
}

try {
  if (mode === '--checkpoint-windows') await boot(beforeGate, 'before-write')
  else await boot(mode === '--in-flight' ? javaGate : undefined)
  const credentials = { username: 'a17_' + randomUUID().replaceAll('-', '').slice(0, 12), password: randomUUID() }
  let cookie
  const owner = await account(credentials, value => { cookie = 'JSESSIONID=' + value })
  const form = new FormData()
  form.append('file', new Blob(['The specimen task fallback code is ' + proof + '.'], { type: 'text/plain' }), 'fixture.txt')
  const file = await owner('/files', 201, 'POST', form)
  const job = await owner('/ai/documents/' + file.id + '/index', 202, 'POST')
  let state = job
  for (let i = 0; i < 45 && ['PENDING', 'RUNNING'].includes(state.state); i++) {
    await setTimeout(600)
    state = await owner('/ai/index-jobs/' + job.id, 200)
  }
  assert.equal(state.state, 'SUCCEEDED')
  if (mode === '--checkpoint-windows') {
    await verifyCheckpointWindows(credentials, owner, cookie, file)
  } else if (mode === '--in-flight') {
    await verifyInterrupted(credentials, owner, cookie, file)
  } else {
    await verifyCompleted(credentials, owner, cookie, file)
  }
} finally {
  await stop(java)
  await stop(python)
}
