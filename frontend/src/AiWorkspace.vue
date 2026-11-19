<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api, ApiError, json } from './api'
import { readAiStream, StreamDisconnected, type AiFrame } from './aiStream'

type Job = { id: string; state: string; attempts: number; error?: string; chunks?: number; indexVersion?: string }
type Document = { fileId: string; name: string; size: number; supported: boolean; job: Job | null }
type Citation = { chunkId: string; fileId: string; version: string; fileName: string; text: string; page: number; lineStart: number; lineEnd: number; score: number | null }
type Turn = { requestId: string; question: string; answer: string; mode: 'retrieval' | 'model'; kind: string;
  evidenceStatus?: 'INSUFFICIENT' | 'SUPPORTED' | 'CONFLICTING' | 'SCREENED' | 'EXCERPTS';
  evidence: Citation[]; tools: { tool: string; durationMs: number }[] }
type History = { turns: Turn[]; progress: string; pendingRequestId: string | null }
type Thread = { id: string; createdAt: string; title: string }

const props = defineProps<{ username: string }>()
const labels: Record<string, string> = {
  PENDING: '等待索引', RUNNING: '正在索引', SUCCEEDED: '可检索', FAILED: '索引失败', CANCELLED: '已失效',
  WAITING: '等待任务', RETRIEVING: '正在检索或调用工具', READING: '正在读取证据',
  GENERATING: '模型生成中', COMPOSING: '正在整理证据', DONE: '已完成',
}
const failures: Record<string, string> = {
  OCR_UNSUPPORTED: 'PDF 无可提取文本，扫描件需要 OCR。',
  INVALID_PDF: 'PDF 无法解析。', AI_UNAVAILABLE: 'DocPilot 当前不可用。', AI_TIMEOUT: '服务处理超时。',
  EMBEDDING_UNAVAILABLE: '本地模型不可用，请先准备模型文件。',
  INDEX_REQUIRED: '文档尚未完成索引，或索引版本已失效。',
  AI_RESOURCE_NOT_FOUND: '文档或会话已删除，或当前账号无权访问。',
  TURN_IN_PROGRESS: '上一次任务未完成，请刷新状态后恢复。',
  TURN_CANCELLED: '任务已取消。可以恢复上一次任务。',
  TURN_TIMEOUT: '任务执行超时，可恢复上一次任务。',
  AI_STORAGE_UNAVAILABLE: '本地索引或会话存储暂时不可用，请稍后重试。',
  AI_OPERATION_TIMEOUT: '本地存储响应超时，请稍后重试。',
  STREAM_NOT_FOUND: '事件已过期或服务重启，请刷新会话后恢复任务。',
  STREAM_EXPIRED: '事件回放已过期。已完成的结果可在历史中查看。',
  RUN_INTERRUPTED: '服务中断了这一轮。若已有检查点，可恢复上一次任务。',
}
const docs = ref<Document[]>([])
const historyList = ref<Thread[]>([])
const history = ref<History>({ turns: [], progress: 'WAITING', pendingRequestId: null })
const selected = ref<string[]>([])
const thread = ref('')
const question = ref('')
const error = ref('')
const busy = ref(false)
const available = ref(false)
const searched = ref(false)
const matches = ref<Citation[]>([])
const allowExternal = ref(false)
const pendingModelVerification = ref(false)
const externalConsent = ref(false)
const kind = ref<'chat' | 'summarize' | 'compare'>('chat')
const page = ref(0)
const threadPage = ref(0)
const progress = ref('')
const active = ref('')
const indexed = computed(() => docs.value.filter(item => item.job?.state === 'SUCCEEDED').length)
let poll: ReturnType<typeof setInterval> | undefined
let abort: AbortController | undefined
let polling = false
let alive = true

function describe(failure: unknown) {
  if (failure instanceof ApiError) return failures[failure.code ?? ''] ?? failure.message
  return failure instanceof Error ? failure.message : '请求失败。'
}

const cacheKey = 'filevault:ai-thread:' + props.username
const replayKey = 'filevault:ai-run:' + props.username
type Replay = { threadId: string; runId: string; after: number }
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i

function savedReplay(): Replay | undefined {
  try {
    const item = JSON.parse(sessionStorage.getItem(replayKey) ?? 'null') as Replay | null
    if (item && uuid.test(item.threadId) && uuid.test(item.runId) &&
        Number.isInteger(item.after) && item.after >= 0 && item.after <= 128) return item
  } catch { /* A malformed cursor can be discarded without touching the conversation. */ }
}

async function loadDocs(index = page.value) {
  const value = await api<Document[]>('/ai/documents?page=' + index)
  if (!alive) return
  docs.value = value
  page.value = index
}

async function loadHistory(id: string) {
  const result = await api<History>('/ai/conversations/' + id)
  if (thread.value === id && alive) history.value = result
}

async function loadThreads(index = 0) {
  historyList.value = await api<Thread[]>('/ai/conversations?page=' + index)
  threadPage.value = index
}

async function openThread(id: string) {
  thread.value = id
  localStorage.setItem(cacheKey, id)
  history.value = { turns: [], progress: 'WAITING', pendingRequestId: null }
  error.value = ''
  try { await loadHistory(id) } catch (failure) { error.value = describe(failure) }
}

function newThread() {
  thread.value = ''
  history.value = { turns: [], progress: 'WAITING', pendingRequestId: null }
  localStorage.removeItem(cacheKey)
  searched.value = false
  matches.value = []
  error.value = ''
}

async function searchDocuments() {
  if (busy.value || !question.value.trim()) return
  busy.value = true
  searched.value = false
  matches.value = []
  error.value = ''
  try {
    const response = await api<{ evidence: Citation[] }>('/ai/search',
      json('POST', { fileIds: selected.value, query: question.value.trim(), topK: 5 }))
    matches.value = response.evidence
    searched.value = true
  } catch (failure) { error.value = describe(failure) }
  finally { busy.value = false }
}

function sourceUrl(source: Citation) {
  return '/files/' + encodeURIComponent(source.fileId)
}

async function openCitation(source: Citation) {
  try {
    const file = await api<{ sha256: string }>(sourceUrl(source))
    if (source.version !== file.sha256) throw new Error('原文件版本已变更。')
    window.location.assign('/api/v1' + sourceUrl(source) + '/download')
  } catch {
    error.value = '来源文件当前不可访问，已清除该文件的引用。'
    matches.value = matches.value.filter(item => item.fileId !== source.fileId)
    history.value.turns = history.value.turns.filter(turn => !turn.evidence.some(item => item.fileId === source.fileId))
  }
}

async function indexDocument(item: Document) {
  error.value = ''
  try {
    const path = '/ai/documents/' + item.fileId + '/index'
    const rebuild = item.job?.state === 'SUCCEEDED'
    item.job = await api<Job>(rebuild ? path + '?rebuild=true' : path, { method: 'POST' })
    await loadDocs()
  } catch (failure) { error.value = describe(failure) }
}

async function send(resume = false) {
  if (busy.value || (!resume && kind.value === 'chat' && !question.value.trim())) return
  busy.value = true
  error.value = ''
  searched.value = false
  matches.value = []
  const requestAbort = new AbortController()
  abort = requestAbort
  const prompt = resume ? '恢复任务' : question.value.trim() || (kind.value === 'compare' ? '对比已选文档' : '摘要已选文档')
  try {
    if (!thread.value) {
      const required = kind.value === 'compare' ? 2 : kind.value === 'summarize' ? 1 : 0
      if (required && selected.value.length !== required) throw new Error('请选择 ' + required + ' 份可检索的文档。')
      const opened = await api<{ id: string }>('/ai/conversations',
        json('POST', { fileIds: selected.value, title: prompt.slice(0, 100) }))
      await openThread(opened.id)
      await loadThreads()
    }
    const requestId = resume ? history.value.pendingRequestId : crypto.randomUUID()
    if (!requestId) return
    const id = thread.value
    const runId = resume ? crypto.randomUUID() : requestId
    const cursor = { threadId: id, runId, after: 0 }
    sessionStorage.setItem(replayKey, JSON.stringify(cursor))
    await subscribe(cursor, requestAbort.signal, json('POST',
      { threadId: id, requestId, runId, query: prompt, resume, externalConsent: externalConsent.value }))
    question.value = ''
    await loadHistory(id)
  } catch (failure) {
    if (alive && !requestAbort.signal.aborted) {
      error.value = describe(failure)
      if (thread.value) await loadHistory(thread.value).catch(() => {
        history.value = { turns: [], progress: 'WAITING', pendingRequestId: null }
      })
    }
  } finally {
    busy.value = false
    abort = undefined
    active.value = ''
    progress.value = ''
  }
}

async function subscribe(cursor: Replay, signal: AbortSignal, launch?: RequestInit) {
  active.value = '/ai/stream/' + cursor.threadId + '/' + cursor.runId
  const onFrame = ({ id, event, data }: AiFrame) => {
    if (id && id <= cursor.after) return
    if (id) {
      cursor.after = id
      sessionStorage.setItem(replayKey, JSON.stringify(cursor))
    }
    const messages: Record<string, string> = {
      queued: '等待执行', started: '执行中', retrieval_started: '检索中',
      retrieval_finished: '检索完成', evidence_check: '验证证据中', composing: '整理回答中', complete: '已完成',
    }
    if (messages[event]) progress.value = messages[event]
    if (event === 'answer') {
      const turn = data as Turn
      if (!history.value.turns.some(item => item.requestId === turn.requestId)) history.value.turns.push(turn)
    }
    if (event === 'error') {
      const code = (data as { code: string }).code
      if (id || ['AI_RESOURCE_NOT_FOUND', 'UNAUTHENTICATED', 'INDEX_REQUIRED'].includes(code)) {
        sessionStorage.removeItem(replayKey)
      }
      throw new ApiError(409, '任务执行失败。', code)
    }
  }
  const replay = () => readAiStream(active.value + '?after=' + cursor.after, { signal }, onFrame)
  try {
    if (launch) await readAiStream('/ai/stream/' + kind.value, { ...launch, signal }, onFrame)
    else await replay()
  } catch (failure) {
    if (signal.aborted || !(failure instanceof TypeError || failure instanceof StreamDisconnected)) {
      if (failure instanceof ApiError && [401, 403, 404, 410].includes(failure.status)) {
        sessionStorage.removeItem(replayKey)
      }
      throw failure
    }
    progress.value = '正在恢复事件连接'
    await replay()
  }
  sessionStorage.removeItem(replayKey)
}

async function restoreReplay(cursor: Replay) {
  busy.value = true
  const controller = new AbortController()
  abort = controller
  try {
    await subscribe(cursor, controller.signal)
    await loadHistory(cursor.threadId)
  } catch (failure) {
    if (alive) {
      error.value = describe(failure)
      await loadHistory(cursor.threadId).catch(() => {
        history.value = { turns: [], progress: 'WAITING', pendingRequestId: null }
      })
    }
  } finally {
    busy.value = false
    active.value = ''
    progress.value = ''
    abort = undefined
  }
}

async function cancelTurn() {
  if (!active.value) return
  try {
    await api(active.value, { method: 'DELETE' })
    if (busy.value) progress.value = '正在取消'
  } catch (failure) { error.value = describe(failure) }
}

async function deleteThread() {
  if (!thread.value) return
  try {
    await api('/ai/conversations/' + thread.value, { method: 'DELETE' })
    newThread()
    await loadThreads()
  } catch (failure) { error.value = describe(failure) }
}

function sourceLocation(citation: Citation) {
  return citation.page ? '第 ' + citation.page + ' 页' : '第 ' + citation.lineStart + '–' + citation.lineEnd + ' 行'
}

async function tick() {
  if (polling || !alive) return
  polling = true
  try {
    if (docs.value.some(d => d.job && ['PENDING', 'RUNNING'].includes(d.job.state))) await loadDocs()
  } catch {
    // The next refresh can recover once the two local services become available again.
  } finally { polling = false }
}

onMounted(async () => {
  try {
    const status = await api<{ status: string; externalEnabled: boolean; modelState?: string }>('/ai/status')
    available.value = status.status === 'UP'
    allowExternal.value = status.externalEnabled
    pendingModelVerification.value = status.modelState === 'unverified'
    await Promise.all([loadDocs(), loadThreads()])
    const previous = localStorage.getItem(cacheKey)
    if (previous) await openThread(previous)
    const replay = savedReplay()
    if (alive && replay?.threadId === thread.value) void restoreReplay(replay)
    if (alive) poll = setInterval(tick, 1600)
  } catch (failure) { error.value = describe(failure) }
})
onUnmounted(() => {
  alive = false
  if (poll) clearInterval(poll)
  abort?.abort()
})
</script>

<template>
  <main class="workspace" aria-labelledby="ai-title">
    <div class="page-heading"><h1 id="ai-title">AI 知识库</h1></div>
    <p v-if="error" role="alert" class="alert alert-error">{{ error }}</p>
    <p v-if="!available">AI 服务就绪后，可通过当前账号检索已索引的文档。</p>
    <div v-else class="ai-grid">
      <section class="card ai-panel">
        <h2>选择索引文档</h2>
        <p class="muted">本页 {{ indexed }} 份可检索。未选择文档时，问答检索当前账号最近的可用索引。</p>
        <ul class="ai-list">
          <li v-for="item in docs" :key="item.fileId">
            <label class="ai-document">
              <input v-model="selected" type="checkbox" :value="item.fileId"
                :disabled="busy || !!thread || item.job?.state !== 'SUCCEEDED' || (selected.length >= 10 && !selected.includes(item.fileId))" />
              <span>{{ item.name }}</span>
            </label>
            <div class="actions">
              <span class="muted">{{ item.job ? labels[item.job.state] : item.supported ? '未索引' : '不支持索引' }}</span>
              <span v-if="item.job?.state === 'SUCCEEDED'" class="muted">{{ item.job.chunks }} 片</span>
              <button v-if="item.supported && (!item.job || ['FAILED', 'SUCCEEDED'].includes(item.job.state))"
                type="button" class="quiet" :disabled="busy" @click="indexDocument(item)">{{
                  item.job?.state === 'SUCCEEDED' ? '重建索引' : item.job ? '重试索引' : '创建索引'
                }}</button>
            </div>
            <p v-if="item.job?.error" class="muted">{{ failures[item.job.error] ?? item.job.error }}</p>
          </li>
        </ul>
        <div class="actions">
          <button type="button" :disabled="page === 0" @click="loadDocs(page - 1).catch(e => error = describe(e))">上一页</button>
          <button type="button" :disabled="docs.length < 30" @click="loadDocs(page + 1).catch(e => error = describe(e))">下一页</button>
          <button type="button" @click="loadDocs().catch(e => error = describe(e))">刷新索引</button>
        </div>
      </section>
      <section class="card ai-panel">
        <div class="ai-head"><h2>文档助手</h2><button type="button" :disabled="busy" @click="newThread">新会话</button></div>
        <p v-if="!allowExternal" class="muted">本地检索模式 · 展示证据和来源。</p>
        <p v-if="pendingModelVerification" class="muted">外部模型已配置，尚未通过授权调用验证。</p>
        <p v-if="thread" class="muted">当前会话使用创建时选择的文档。要更换范围，请新建会话。</p>
        <details v-if="historyList.length || threadPage">
          <summary>历史会话（{{ historyList.length }}）</summary>
          <ul class="ai-list">
            <li v-for="item in historyList" :key="item.id">
              <button type="button" class="quiet" :disabled="busy" @click="openThread(item.id)">{{ item.title }} · {{ item.createdAt }}</button>
            </li>
          </ul>
          <div class="actions">
            <button type="button" :disabled="busy || !threadPage" @click="loadThreads(threadPage - 1).catch(e => error = describe(e))">较新会话</button>
            <button type="button" :disabled="busy || historyList.length < 30" @click="loadThreads(threadPage + 1).catch(e => error = describe(e))">更早会话</button>
          </div>
        </details>
        <article v-for="turn in history.turns" :key="turn.requestId" class="ai-turn">
          <strong>{{ turn.question }}</strong>
          <p class="muted">{{ turn.evidenceStatus === 'CONFLICTING' ? '来源存在冲突'
            : turn.kind === 'question' && turn.evidenceStatus === 'INSUFFICIENT'
              ? '授权文档证据不足' : turn.mode === 'model' ? '模型回答' : '本地检索结果' }}</p>
          <p class="ai-answer">{{ turn.answer }}</p>
          <details v-if="turn.evidence.length" open>
            <summary>来源引用</summary>
            <ol class="ai-sources">
              <li v-for="citation in turn.evidence" :key="citation.chunkId">
                <a :href="'/api/v1' + sourceUrl(citation) + '/download'" @click.prevent="openCitation(citation)">{{ citation.fileName }}</a> · {{ sourceLocation(citation) }}
                <blockquote>{{ citation.text }}</blockquote>
              </li>
            </ol>
          </details>
          <details>
            <summary>执行步骤</summary>
            <ul><li v-for="tool in turn.tools" :key="tool.tool">{{ tool.tool }} · {{ tool.durationMs }} ms</li></ul>
          </details>
        </article>
        <section v-if="searched" aria-label="原文搜索结果">
          <h3>原文搜索结果</h3>
          <p v-if="!matches.length">没有匹配的授权文档。</p>
          <ol v-else class="ai-sources">
            <li v-for="citation in matches" :key="citation.chunkId">
              <a :href="'/api/v1' + sourceUrl(citation) + '/download'" @click.prevent="openCitation(citation)">{{ citation.fileName }}</a> · {{ sourceLocation(citation) }}
              <blockquote>{{ citation.text }}</blockquote>
            </li>
          </ol>
        </section>
        <form class="ai-form" @submit.prevent="send()">
          <label for="ai-kind">任务</label>
          <select id="ai-kind" v-model="kind" :disabled="busy">
            <option value="chat">文档问答</option><option value="summarize">文档摘要</option><option value="compare">多文档比较</option>
          </select>
          <label for="ai-query">问题或关注点</label>
          <textarea id="ai-query" v-model="question" maxlength="2000" rows="3" :disabled="busy"></textarea>
          <label v-if="allowExternal" class="ai-document"><input v-model="externalConsent" type="checkbox" :disabled="busy" />
            同意本次将问题和授权文档片段发送给配置的模型服务
          </label>
          <p role="status" class="muted">{{ progress || (labels[history.progress] ?? history.progress) }}</p>
          <div class="actions">
            <button class="primary" type="submit" :disabled="busy || (kind === 'chat' && !question.trim())">执行任务</button>
            <button type="button" :disabled="busy || !question.trim()" @click="searchDocuments">查找原文</button>
            <button v-if="busy" type="button" :disabled="!active" @click="cancelTurn">取消任务</button>
            <button v-if="history.pendingRequestId && !busy" type="button" @click="send(true)">恢复上一次任务</button>
            <button v-if="thread && !busy" type="button" @click="openThread(thread)">刷新会话</button>
            <button v-if="thread && !busy" type="button" class="quiet" @click="deleteThread">删除会话</button>
          </div>
        </form>
      </section>
    </div>
  </main>
</template>

<style scoped>
.ai-grid { display: grid; grid-template-columns: minmax(250px, .85fr) minmax(340px, 1.6fr); gap: 18px; align-items: start; }
.ai-panel { padding: 20px; min-width: 0; }
.ai-head, .ai-document { display: flex; gap: 10px; align-items: center; }
.ai-head { justify-content: space-between; }
.ai-document { overflow-wrap: anywhere; }
.ai-list { list-style: none; padding: 0; margin: 14px 0; }
.ai-list li, .ai-turn { border-bottom: 1px solid #e2e6eb; padding: 12px 0; }
.ai-turn h3 { margin: 10px 0 4px; font-size: 15px; }
.ai-form { display: grid; gap: 8px; margin-top: 15px; }
.ai-form select, .ai-form textarea { font: inherit; color: inherit; border: 1px solid #d6dce4; border-radius: 8px; padding: 8px; }
.ai-sources { padding-left: 22px; }
.ai-sources blockquote, .ai-answer { white-space: pre-wrap; overflow-wrap: anywhere; }
.ai-sources blockquote { margin: 5px 0 12px; padding-left: 12px; border-left: 2px solid #c9d6e4; }
@media (max-width: 740px) { .ai-grid { grid-template-columns: 1fr; } }
</style>
