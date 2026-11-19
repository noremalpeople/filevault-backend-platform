import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { setTimeout } from 'node:timers/promises'
import { account, verifyIndex } from './verify-ai-index.mjs'
import { syntheticPdf } from '../frontend/tests/synthetic-pdf.mjs'
import { checkStream, docPilotProbe, mysqlConnectionProbe } from './ai-fault-checks.mjs'

const base = process.env.FILEVAULT_AI_TEST_URL ?? 'http://127.0.0.1:8091'
const java = process.env.FILEVAULT_AI_TEST_JAVA
assert.ok(java, 'Set FILEVAULT_AI_TEST_JAVA to Java 21 and run from the FileVault root.')
let worker
const probe = process.env.FILEVAULT_VERIFY_FAULTS === 'true'
  ? await mysqlConnectionProbe(Number(process.env.FILEVAULT_DB_PORT ?? 3308)) : null
const docPilot = probe ? await docPilotProbe(process.env.FILEVAULT_AI_URL ?? 'http://127.0.0.1:8011') : null

async function start(poll = '1200') {
  worker = spawn(java, ['-Xmx384m', '-Djava.io.tmpdir=.local', '-jar',
    'backend/target/filevault-backend-0.1.0-SNAPSHOT.jar'], {
    windowsHide: true, stdio: 'ignore', env: { ...process.env, FILEVAULT_AI_POLL_MS: poll,
      ...(probe ? { FILEVAULT_DB_PORT: String(probe.port), FILEVAULT_AI_URL: docPilot.url } : {}) },
  })
  let spawnError
  worker.once('error', error => { spawnError = error })
  for (let i = 0; i < 100; i++) {
    if (spawnError) throw spawnError
    assert.equal(worker.exitCode, null, 'Java exited during startup')
    try {
      const response = await fetch(base + '/actuator/health', { signal: AbortSignal.timeout(1000) })
      if (response.ok && (await response.json()).status === 'UP') return
    } catch { /* Startup may not have bound the loopback port yet. */ }
    await setTimeout(350)
  }
  throw new Error('Java did not become healthy')
}

async function stop() {
  if (!worker?.pid || worker.exitCode !== null || worker.signalCode !== null) return
  const finished = once(worker, 'exit')
  worker.kill()
  await finished
}

async function uploaded(call, name, contents, type = 'text/plain') {
  const data = new FormData()
  data.set('file', new Blob([contents], { type }), name)
  return call('/files', 201, 'POST', data)
}

async function finished(call, job) {
  for (let i = 0; i < 35 && ['PENDING', 'RUNNING'].includes(job.state); i++) {
    await setTimeout(700)
    job = await call('/ai/index-jobs/' + job.id, 200)
  }
  return job
}

try {
  await start()
  if (probe) await probe.verify(base)
  await verifyIndex()
  const credentials = { username: 'a6_' + randomBytes(8).toString('hex'), password: randomBytes(16).toString('hex') }
  let session
  const owner = await account(credentials, value => { session = value })
  const malformed = await uploaded(owner, 'no-text.pdf', syntheticPdf(' '), 'application/pdf')
  const failed = await finished(owner, await owner('/ai/documents/' + malformed.id + '/index', 202, 'POST'))
  assert.equal(failed.state, 'FAILED')
  assert.equal(failed.error, 'OCR_UNSUPPORTED')
  await owner('/files/' + malformed.id, 204, 'DELETE')
  const source = await uploaded(owner, 'restart-evidence.txt', 'The synthetic recovery phrase is alder nebula.')
  const indexPath = '/ai/documents/' + source.id + '/index'
  const original = await finished(owner, await owner(indexPath, 202, 'POST'))
  assert.equal(original.state, 'SUCCEEDED')
  assert.deepEqual(await owner(indexPath, 202, 'POST'), original)
  const rebuilding = await owner(indexPath + '?rebuild=true', 202, 'POST')
  assert.equal(rebuilding.id, original.id)
  const saved = await finished(owner, rebuilding)
  assert.equal(saved.state, 'SUCCEEDED')
  assert.equal(saved.indexVersion, original.indexVersion)
  const search = { fileIds: [source.id], query: 'What is the recovery phrase?', topK: 3 }
  const before = await owner('/ai/search', 200, 'POST', search)
  assert.ok(before.evidence[0].text.includes('alder nebula'))
  const docPilotDirectory = process.env.FILEVAULT_AI_TEST_DOCPILOT
  if (docPilotDirectory) {
    const python = process.env.FILEVAULT_AI_TEST_PYTHON
    const foreignOwner = probe ? await account() : null
    const foreign = foreignOwner ? await uploaded(foreignOwner, 'other-recovery.txt',
      'The synthetic recovery phrase is violet cork.') : null
    if (foreign) {
      const job = await foreignOwner('/ai/documents/' + foreign.id + '/index', 202, 'POST')
      assert.equal((await finished(foreignOwner, job)).state, 'SUCCEEDED')
    }
    const { DOCPILOT_INTERNAL_KEY, DOCPILOT_MODEL_API_KEY, FILEVAULT_AI_KEY, FILEVAULT_DB_PASSWORD, ...env } = process.env
    const child = spawn(python, ['-m', 'scripts.verify_mcp_filevault'], {
      cwd: docPilotDirectory, windowsHide: true, stdio: 'inherit',
      env: { ...env, FILEVAULT_MCP_URL: base, FILEVAULT_MCP_SESSION: session,
        FILEVAULT_MCP_TEST_FILE: source.id, ...(foreign ? { FILEVAULT_MCP_FOREIGN_FILE: foreign.id } : {}) },
    })
    assert.equal((await once(child, 'exit'))[0], 0, 'Real MCP integration failed')
    if (foreign) await foreignOwner('/files/' + foreign.id, 204, 'DELETE')
  }
  const thread = await owner('/ai/conversations', 201, 'POST', { fileIds: [source.id] })
  const other = await account()
  await other('/ai/conversations/' + thread.id, 404)
  await stop()
  await start('60000')
  const restored = await account({ ...credentials, returning: true })
  assert.deepEqual(await restored('/ai/index-jobs/' + saved.id, 200), saved)
  const after = await restored('/ai/search', 200, 'POST', search)
  assert.deepEqual(after, before)
  const deferred = await uploaded(restored, 'pending-restart.txt', 'Restart worker processes new durable tasks.')
  const pending = await restored('/ai/documents/' + deferred.id + '/index', 202, 'POST')
  assert.equal((await restored('/ai/index-jobs/' + pending.id, 200)).state, 'PENDING')
  await stop()
  await start()
  const recovered = await account({ ...credentials, returning: true }, value => { session = value })
  const completed = await finished(recovered, await recovered('/ai/index-jobs/' + pending.id, 200))
  assert.equal(completed.state, 'SUCCEEDED')
  if (probe) {
    const outsider = await account()
    await checkStream(base, recovered, outsider, session, thread.id, source.id, docPilot)
  } else {
    await recovered('/files/' + source.id, 204, 'DELETE')
  }
  await recovered('/files/' + deferred.id, 204, 'DELETE')
  console.log('PASS A6: real Java restart restores completed evidence and processes a persisted pending job')
} finally {
  try { await stop() } finally { await Promise.all([probe?.close(), docPilot?.close()]) }
}
