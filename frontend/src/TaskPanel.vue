<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import ContextUsageButton from './ContextUsageButton.vue'
import ReasoningPart from './ReasoningPart.vue'
import MarkdownContent from './MarkdownContent.vue'
import DocumentPanel from './DocumentPanel.vue'
import { ApiError, errorMessage, request } from './api'
import { submitRun, useRunStream, type RunRequest } from './agUi'
import type { ContextUsage, ToolProgress, ReplyPartsSnapshot } from './apiSchemas'
const props = defineProps<{
  conversationId?: string
  ownerId: string
  projectId?: string | null
  initialVersionId?: string
}>()
const emit = defineEmits<{
  failure: [cause: unknown]
  sent: [id: string]
  refreshConversations: []
}>()
type Task = {
  agentName?: string
  outputMode?: string
  id: string
  publishedVersion?: PublishedVersion | null
  partsSnapshot?: ReplyPartsSnapshot | null
  toolProgress?: ToolProgress[]
  requestId: string
  replyTaskId?: string | null
  status: string
  executionState: string
  errorCode: string | null
}
type PublishedVersion = { versionId: string; title: string; versionNumber: number }
type Message = {
  id: number
  taskId: string
  role: string
  content: string
  partsSnapshot?: ReplyPartsSnapshot | null
  publishedVersion?: PublishedVersion | null
}
type Page<T> = { items: T[]; hasMore: boolean }
type TaskPage = Page<Task> & { previousParts?: Record<string, ReplyPartsSnapshot> }
const contextUsage = ref<ContextUsage | null>(null)
function acceptUsage(next: ContextUsage) {
  const previous = contextUsage.value
  if (previous) {
    const order =
      next.sentMicros - previous.sentMicros ||
      next.callId.localeCompare(previous.callId) ||
      next.updatedMicros - previous.updatedMicros
    if (order < 0) return
  }
  contextUsage.value = next
}
const previousParts = reactive(new Map<string, ReplyPartsSnapshot['parts']>())
type QueuedItem = { id: string; summary: string }
const models = ref<{ id: string; name: string }[]>([]),
  modelId = ref(''),
  message = ref(''),
  outputMode = ref('TEXT')
type Agent = { id: string; name: string; modelId: string }
const agents = ref<Agent[]>([]),
  agentId = ref(''),
  agentPage = ref(0),
  moreAgents = ref(false),
  loadingAgents = ref(false)
const target = computed({
  get: () => (agentId.value ? `agent:${agentId.value}` : modelId.value),
  set: (value: string) => {
    if (value.startsWith('agent:')) {
      agentId.value = value.slice('agent:'.length)
    } else {
      agentId.value = ''
      modelId.value = value
    }
  },
})
async function loadAgents(next = 0) {
  loadingAgents.value = true
  try {
    const result = await request<Page<Agent>>(`/api/agents?page=${next}`)
    if (disposed) return
    agents.value = next
      ? [
          ...agents.value,
          ...result.items.filter((item) => !agents.value.some((old) => old.id === item.id)),
        ]
      : result.items
    agentPage.value = next
    moreAgents.value = result.hasMore
    if (agentId.value && !agents.value.some((item) => item.id === agentId.value))
      agents.value.push(await request<Agent>(`/api/agents/${agentId.value}`))
  } catch (cause) {
    await failure(cause)
  } finally {
    loadingAgents.value = false
  }
}
const tasks = ref<Task[]>([]),
  messages = ref<Message[]>([]),
  busy = ref(false),
  loading = ref(false),
  error = ref('')
const materialIds = ref<string[]>([]),
  materialBusy = ref(false)
const materialNames = reactive(new Map<string, string>())
const selectedMaterials = computed(() =>
  materialIds.value.map((id) => ({ id, name: materialNames.get(id) }))
)
function rememberMaterialNames(items: { id: string; name?: string }[]) {
  for (const { id, name } of items) {
    if (name !== undefined) materialNames.set(id, name)
  }
}
const baseVersion = ref<{ versionId: string; title: string; versionNumber: number }>()
function selectVersion(version: { versionId: string; title: string; versionNumber: number }) {
  if (busy.value || pending.value) return
  baseVersion.value = version
  outputMode.value = 'DOCUMENT'
  document.getElementById('task-message')?.focus()
}
const pending = ref<RunRequest | null>(null)
const conversationId = ref(props.conversationId)
const creationUnconfirmed = ref(false)
const thread = ref<HTMLElement>()
const showLatest = ref(false)
const materialsToggle = ref<HTMLButtonElement>()
const fileInput = ref<HTMLInputElement>()
async function uploadFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || materialBusy.value || busy.value || pending.value || materialIds.value.length >= 5)
    return
  materialBusy.value = true
  error.value = ''
  try {
    if (!file.size) throw new ApiError(400, 'incomplete_material')
    if (file.size > 2 * 1024 * 1024) throw new ApiError(413, 'material_too_large')
    if (!/^.+\.(txt|md)$/i.test(file.name)) throw new ApiError(415, 'unsupported_material')
    const saved = await request<{ id: string; name: string }>('/api/materials', 'POST', file)
    rememberMaterialNames([saved])
    materialIds.value.push(saved.id)
  } catch (cause) {
    await failure(cause)
  } finally {
    materialBusy.value = false
  }
}
function trackScroll() {
  const el = thread.value
  if (el) showLatest.value = el.scrollHeight - el.scrollTop - el.clientHeight > 32
}
function scrollLatest() {
  if (thread.value) thread.value.scrollTop = thread.value.scrollHeight
  trackScroll()
}
function keepFollowing() {
  if (!showLatest.value) scrollLatest()
}
function returnToLatest() {
  scrollLatest()
  thread.value?.focus({ preventScroll: true })
}
const runningTask = computed(() => tasks.value.find((task) => task.status === 'RUNNING'))
const { liveReply, liveTools, liveParts } = useRunStream(
  () => runningTask.value?.id,
  load,
  acceptUsage
)
watch([liveReply, liveTools, liveParts], keepFollowing, { flush: 'post' })
const storageKey = computed(() => `iwork-pending:${props.ownerId}:${conversationId.value}`)
const draftKey = computed(() => `iwork-first-send:${props.ownerId}`)
function acceptPending() {
  clearPending()
  error.value = ''
  message.value = ''
  baseVersion.value = undefined
  materialIds.value = []
  if (!disposed && !props.conversationId && conversationId.value) emit('sent', conversationId.value)
}
function clearPending() {
  localStorage.removeItem(storageKey.value)
  pending.value = null
}
const taskPage = ref(0),
  moreTasks = ref(false),
  moreMessages = ref(false)
const showPause = computed(() => !!runningTask.value && !pending.value && !message.value.trim())
const queuedItems = ref<QueuedItem[]>([]),
  queuePaused = ref(false),
  queuePauseVersion = ref(0),
  removingQueued = ref(false),
  queueError = ref(''),
  queueResumeButton = ref<HTMLButtonElement>(),
  queueSummary = ref<HTMLElement>(),
  messageInput = ref<HTMLTextAreaElement>()
const restoreQueueFocus = ref(false)
watch(
  [restoreQueueFocus, busy],
  () => {
    if (!restoreQueueFocus.value || busy.value) return
    restoreQueueFocus.value = false
    if (document.activeElement !== document.body) return
    const target = [materialsToggle.value, messageInput.value].find((el) => el && !el.disabled)
    const focusTarget = target ?? thread.value
    focusTarget?.focus()
  },
  { flush: 'post' }
)
let queueRevision = 0
const labels: Record<string, string> = {
  FAILED: '失败',
  CANCELLED: '已取消',
  PAUSED: '已暂停',
  INTERRUPTED: '已中断',
}
function toolLabel(tool: ToolProgress, taskStatus: string) {
  const status = tool.status === 'RUNNING' && taskStatus !== 'RUNNING' ? 'STOPPED' : tool.status
  const summary = tool.summary && tool.status === 'COMPLETED' ? ` · ${tool.summary}` : ''
  if (tool.name === 'web_fetch') {
    return (
      {
        RUNNING: '正在读取网页',
        COMPLETED: '网页读取完成',
        FAILED: '网页读取失败',
        STOPPED: '网页读取已中止',
      }[status] + (tool.status === 'FAILED' && tool.summary ? ` · ${tool.summary}` : '')
    )
  }
  if (tool.name === 'web_search') {
    return {
      RUNNING: '正在联网搜索',
      COMPLETED: '联网搜索完成',
      FAILED: '联网搜索失败',
      STOPPED: '联网搜索已中止',
    }[status]
  }
  if (tool.name === 'prepare_document') {
    return (
      {
        RUNNING: '正在准备文档正文',
        COMPLETED: '文档正文已准备',
        FAILED: '文档正文准备失败',
        STOPPED: '文档正文准备已中止',
      }[status] + summary
    )
  }
  const source =
    tool.materialLabel || (tool.name === 'read_document_version' ? '来源文档版本' : '资料')
  const action = {
    RUNNING: '正在读取',
    COMPLETED: '读取完成',
    FAILED: '读取失败',
    STOPPED: '读取已中止',
  }[status]
  return `${source} · ${action}${summary}`
}
const replyId = (task: Task) => task.replyTaskId ?? task.id
const latestPrompt = computed(() => messages.value.filter((item) => item.role === 'user').at(-1))
const latestTask = computed(() =>
  latestPrompt.value
    ? tasks.value.find((task) => replyId(task) === latestPrompt.value?.taskId)
    : tasks.value[0]
)
const pausedTask = computed(() =>
  !runningTask.value && latestTask.value?.status === 'PAUSED' ? latestTask.value : undefined
)
const showContinue = computed(() => !!pausedTask.value && !pending.value && !message.value.trim())
const composerAction = computed(() =>
  showPause.value ? '暂停回答' : showContinue.value ? '继续回答' : '提交任务'
)
const turns = computed(() => {
  const groups = new Map<
    string,
    {
      prompt?: Message
      reply?: Message
      task?: Task
      parts?: ReplyPartsSnapshot['parts']
      tools?: ToolProgress[]
      publishedVersion?: PublishedVersion | null
    }
  >()
  for (const message of messages.value) {
    const group = groups.get(message.taskId) ?? {}
    if (message.partsSnapshot) group.parts = message.partsSnapshot.parts
    if (message.role === 'user') group.prompt = message
    else {
      group.reply = message
      group.publishedVersion = message.publishedVersion
    }
    groups.set(message.taskId, group)
  }
  for (const task of [...tasks.value].reverse()) {
    const key = replyId(task)
    const group = groups.get(key) ?? {}
    group.task = task
    const observed = liveParts.value
    const snapshot =
      observed?.taskId === task.id && task.status === 'RUNNING' ? observed : task.partsSnapshot
    const previous = previousParts.get(key) ?? []
    if (snapshot) group.parts = [...previous, ...snapshot.parts]
    else if (!group.parts?.length && previous.length) group.parts = previous
    group.publishedVersion =
      task.status === 'COMPLETED' ? (group.publishedVersion ?? task.publishedVersion) : null
    const saved = task.toolProgress ?? []
    const live = liveTools.value?.taskId === task.id ? liveTools.value.events : []
    group.tools = [
      ...new Map(
        (live.length > saved.length ? live : saved).map((tool) => [tool.id, tool])
      ).values(),
    ]
    groups.set(key, group)
  }
  return groups
})
let executionRevision = 0
const retryError = ref<{ taskId: string; message: string }>()
let timer: ReturnType<typeof setTimeout> | undefined,
  disposed = false
async function failure(cause: unknown) {
  if (disposed) return
  error.value = errorMessage(cause)
  if (cause instanceof ApiError && cause.status === 401) emit('failure', cause)
}
async function load() {
  if (!conversationId.value || loading.value || disposed) return
  loading.value = true
  const revision = queueRevision
  const taskRevision = executionRevision
  try {
    const pendingQuery = pending.value
      ? `?requestId=${encodeURIComponent(pending.value.requestId)}`
      : ''
    const recent = await request<
      TaskPage & {
        queuedItems: QueuedItem[]
        queuePaused: boolean
        queuePauseVersion: number
        contextUsage?: ContextUsage | null
        confirmedRequestId: string | null
      }
    >(`/api/conversations/${conversationId.value}/tasks${pendingQuery}`)
    // Terminal status and its saved reply commit together; read the reply after the status.
    const incoming = await request<Page<Message>>(
      `/api/conversations/${conversationId.value}/messages?after=${messages.value.at(-1)?.id || 0}`
    )
    if (disposed) return
    if (recent.contextUsage) acceptUsage(recent.contextUsage)
    if (taskRevision === executionRevision) {
      for (const [id, history] of Object.entries(recent.previousParts ?? {}))
        previousParts.set(id, history.parts)
      const recentReplies = new Set(recent.items.map(replyId))
      tasks.value = [
        ...recent.items,
        ...tasks.value.filter(
          (task) => task.status !== 'RUNNING' && !recentReplies.has(replyId(task))
        ),
      ]
    }
    if (revision === queueRevision) {
      if (
        document.activeElement === queueResumeButton.value &&
        (!recent.queuePaused || !recent.queuedItems.length)
      ) {
        restoreQueueFocus.value = true
      }
      queuedItems.value = recent.queuedItems
      queuePaused.value = recent.queuePaused
      queuePauseVersion.value = recent.queuePauseVersion
    }
    if (taskPage.value === 0) moreTasks.value = recent.hasMore
    const follow = !showLatest.value
    const updatedReplies = new Set(
      incoming.items.filter((item) => item.role === 'assistant').map((item) => item.taskId)
    )
    messages.value = [
      ...messages.value.filter(
        (item) => item.role !== 'assistant' || !updatedReplies.has(item.taskId)
      ),
      ...incoming.items,
    ]
    if (follow) void nextTick(keepFollowing)
    moreMessages.value = incoming.hasMore
    if (
      !busy.value &&
      pending.value &&
      (recent.confirmedRequestId === pending.value.requestId ||
        recent.items.some((task) => task.requestId === pending.value?.requestId))
    ) {
      acceptPending()
    }
  } catch (cause) {
    await failure(cause)
  } finally {
    loading.value = false
  }
}
async function removeQueued(item: QueuedItem, event: MouseEvent) {
  if (removingQueued.value) return
  const button = event.currentTarget
  removingQueued.value = true
  queueError.value = ''
  try {
    await request(`/api/conversations/${conversationId.value}/tasks/queue/${item.id}`, 'DELETE')
    if (disposed) return
    // A poll started before the removal can still contain the old queue.
    queueRevision++
    queuedItems.value = queuedItems.value.filter(({ id }) => id !== item.id)
    if (document.activeElement === button) {
      if (queuedItems.value.length) queueSummary.value?.focus()
      else messageInput.value?.focus()
    }
  } catch (cause) {
    if (disposed) return
    if (cause instanceof ApiError && cause.status === 401) await failure(cause)
    else queueError.value = errorMessage(cause)
  } finally {
    removingQueued.value = false
  }
  await load()
}
async function resumeQueue() {
  if (busy.value || !queuePaused.value) return
  busy.value = true
  queueError.value = ''
  try {
    await request(
      `/api/conversations/${conversationId.value}/tasks/queue/resume?pauseVersion=${queuePauseVersion.value}`,
      'POST'
    )
    await load()
  } catch (cause) {
    if (disposed) return
    if (cause instanceof ApiError && cause.status === 401) await failure(cause)
    else queueError.value = errorMessage(cause)
  } finally {
    busy.value = false
  }
}
async function poll() {
  if (disposed) return
  if (!document.hidden) await load()
  if (!disposed) timer = setTimeout(poll, 2000)
}
function sendOnEnter(event: KeyboardEvent) {
  if (event.shiftKey || event.ctrlKey || event.metaKey || event.altKey) return
  if (window.matchMedia('(pointer: coarse)').matches) return
  // Safari can report the IME confirmation after compositionend.
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  if (!event.repeat && !showPause.value && !showContinue.value)
    (event.currentTarget as HTMLTextAreaElement).form?.requestSubmit()
}
async function submit() {
  if (busy.value || creationUnconfirmed.value || materialBusy.value) return
  if (!pending.value && (!message.value.trim() || (!agentId.value && !modelId.value))) return
  busy.value = true
  error.value = ''
  try {
    if (!conversationId.value) {
      try {
        const title = message.value
          .trim()
          .slice(0, 200)
          .replace(/[\uD800-\uDBFF]$/, '')
        const created = await request<{ id: string }>('/api/conversations', 'POST', { title })
        if (disposed) return
        conversationId.value = created.id
      } catch (cause) {
        if (!(cause instanceof ApiError && cause.status >= 400 && cause.status < 500)) {
          creationUnconfirmed.value = true
          error.value = '未确认会话是否创建成功。请先核对会话列表。'
          emit('refreshConversations')
        } else await failure(cause)
        return
      }
    }
    // 收不到回执时，服务端可能已经接收任务。重试沿用原请求 ID 和原内容，避免重复入队。
    pending.value ||= {
      requestId: crypto.randomUUID(),
      ...(agentId.value ? { agentId: agentId.value } : { modelId: modelId.value }),
      message: message.value,
      outputMode: outputMode.value,
      baseVersionId: baseVersion.value?.versionId,
      materialIds: [...materialIds.value],
    }
    localStorage.setItem(
      storageKey.value,
      JSON.stringify({ ...pending.value, selectedMaterials: selectedMaterials.value })
    )
    if (!props.conversationId) sessionStorage.setItem(draftKey.value, conversationId.value)
    await submitRun(conversationId.value, pending.value)
    acceptPending()
    await load()
  } catch (cause) {
    if (
      cause instanceof ApiError &&
      ((cause.status >= 400 && cause.status < 500) || cause.code === 'execution_unavailable')
    )
      clearPending()
    await failure(cause)
  } finally {
    busy.value = false
  }
}
async function actOnReply(task: Task, action: 'pause' | 'continue') {
  if (busy.value || (action === 'continue' && task.executionState === 'STOP_REQUESTED')) return
  busy.value = true
  error.value = ''
  retryError.value = undefined
  try {
    const updated = await request<Task>(
      `/api/tasks/${encodeURIComponent(task.id)}/${action}`,
      'POST'
    )
    if (disposed) return
    executionRevision++
    if (action === 'continue') {
      const key = replyId(task)
      const saved = turns.value.get(key)?.parts
      if (saved && updated.id !== task.id) previousParts.set(key, saved)
      tasks.value = tasks.value.map((item) => (item.id === task.id ? updated : item))
    }
    await load()
  } catch (cause) {
    if (
      action === 'continue' &&
      task.status === 'FAILED' &&
      !(cause instanceof ApiError && cause.status === 401)
    )
      retryError.value = { taskId: task.id, message: errorMessage(cause) }
    else await failure(cause)
  } finally {
    busy.value = false
  }
}
async function earlierTasks() {
  if (busy.value) return
  busy.value = true
  try {
    const result = await request<TaskPage>(
      `/api/conversations/${conversationId.value}/tasks?page=${taskPage.value + 1}`
    )
    for (const [id, history] of Object.entries(result.previousParts ?? {}))
      previousParts.set(id, history.parts)
    taskPage.value++
    moreTasks.value = result.hasMore
    tasks.value.push(
      ...result.items.filter((item) => !tasks.value.some((task) => task.id === item.id))
    )
  } catch (cause) {
    await failure(cause)
  } finally {
    busy.value = false
  }
}
onMounted(async () => {
  const firstConversation = sessionStorage.getItem(draftKey.value)
  if (!conversationId.value && firstConversation) {
    emit('sent', firstConversation)
    return
  }
  if (firstConversation && conversationId.value === firstConversation)
    sessionStorage.removeItem(draftKey.value)
  try {
    const stored = conversationId.value && localStorage.getItem(storageKey.value)
    if (stored) {
      const { selectedMaterials: storedMaterials, ...restored } = JSON.parse(stored)
      if (
        typeof restored.requestId === 'string' &&
        (typeof restored.modelId === 'string' || typeof restored.agentId === 'string') &&
        typeof restored.message === 'string'
      ) {
        pending.value = restored
        outputMode.value = restored.outputMode || 'TEXT'
        modelId.value = restored.modelId || ''
        agentId.value = restored.agentId || ''
        message.value = restored.message
        materialIds.value = Array.isArray(restored.materialIds) ? restored.materialIds : []
        if (Array.isArray(storedMaterials)) rememberMaterialNames(storedMaterials)
        if (typeof restored.baseVersionId === 'string')
          baseVersion.value = await request(`/api/document-versions/${restored.baseVersionId}`)
      } else localStorage.removeItem(storageKey.value)
    }
  } catch (cause) {
    await failure(cause)
  }
  if (!pending.value && props.initialVersionId) {
    try {
      baseVersion.value = await request(
        `/api/document-versions/${encodeURIComponent(props.initialVersionId)}`
      )
      outputMode.value = 'DOCUMENT'
    } catch (cause) {
      await failure(cause)
    }
  }
  try {
    models.value = await request('/api/models')
  } catch (cause) {
    await failure(cause)
  }
  await loadAgents()
  await poll()
})
onUnmounted(() => {
  disposed = true
  clearTimeout(timer)
})
</script>
<template>
  <section class="task-workspace" aria-label="会话消息与后台任务">
    <div
      ref="thread"
      class="task-thread"
      tabindex="0"
      aria-label="会话消息"
      @scroll.passive="trackScroll"
    >
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="conversationId && !messages.length && !loading">暂时没有消息。</p>
      <button v-if="moreMessages" type="button" class="secondary" :disabled="loading" @click="load">
        继续加载消息
      </button>
      <DocumentPanel
        v-if="conversationId"
        :conversation-id="conversationId"
        conversation-preview
        :disabled="busy || !!pending"
        @select-version="selectVersion"
        :revision="tasks.map((task) => task.id + task.status).join(',')"
        v-slot="{ preview, previewing, previewError }"
      >
        <div v-for="[taskId, turn] in turns" :key="taskId" class="task-turn">
          <ol class="messages">
            <li v-if="turn.prompt" class="user-message" aria-label="你的消息">
              <p>{{ turn.prompt.content }}</p>
            </li>
            <li
              v-if="
                turn.task?.status === 'RUNNING' ||
                turn.publishedVersion ||
                turn.parts?.length ||
                turn.tools?.length ||
                turn.reply ||
                turn.task?.status === 'FAILED' ||
                turn.task?.status === 'PAUSED' ||
                (turn.task?.status === 'COMPLETED' && liveReply?.taskId === turn.task.id)
              "
              aria-label="助手"
            >
              <div aria-live="polite" aria-relevant="additions text">
                <template v-if="turn.parts && turn.task">
                  <span
                    v-for="part in turn.parts.filter((part) => part.tool)"
                    :key="part.id"
                    class="tool-announcement"
                  >
                    {{ toolLabel(part.tool!, turn.task.status) }}
                  </span>
                </template>
                <ul
                  v-if="turn.task && turn.tools?.length && !turn.parts"
                  class="tool-progress"
                  aria-label="工具进度"
                >
                  <li v-for="tool in turn.tools" :key="tool.id">
                    {{ toolLabel(tool, turn.task.status) }}
                  </li>
                </ul>
              </div>
              <template v-if="turn.parts?.length">
                <template v-for="part in turn.parts" :key="part.id">
                  <ReasoningPart
                    v-if="part.kind === 'reasoning' && (part.text || part.status === 'streaming')"
                    :text="part.text"
                    :status="
                      part.status === 'streaming' && turn.task?.status !== 'RUNNING'
                        ? 'interrupted'
                        : part.status
                    "
                    :duration-ms="part.durationMs"
                  />
                  <MarkdownContent v-else-if="part.kind === 'text'" :content="part.text" />
                  <p v-else-if="part.tool" class="tool-card">
                    {{
                      toolLabel(
                        part.tool,
                        part.status === 'interrupted' ? 'STOPPED' : (turn.task?.status ?? '')
                      )
                    }}
                  </p>
                  <p v-if="part.truncated" class="hint">此段内容已截断</p>
                </template>
              </template>
              <MarkdownContent
                v-else-if="
                  liveReply?.content &&
                  liveReply.taskId === turn.task?.id &&
                  (turn.task.status === 'RUNNING' || !turn.reply)
                "
                :content="liveReply.content"
              />
              <MarkdownContent v-else-if="turn.reply" :content="turn.reply.content" />
              <p v-if="turn.task?.status === 'PAUSED'" class="hint" role="status">已暂停</p>
              <template v-if="turn.task?.status === 'FAILED'">
                <p role="alert">
                  {{ errorMessage(new ApiError(400, turn.task.errorCode || 'execution_failed')) }}
                </p>
                <button
                  v-if="turn.task.id === latestTask?.id"
                  type="button"
                  class="secondary"
                  :disabled="
                    busy ||
                    !!runningTask ||
                    turn.task.executionState === 'STOP_REQUESTED' ||
                    turn.task.executionState === 'RUNNING'
                  "
                  @click="actOnReply(turn.task, 'continue')"
                >
                  重试回答
                </button>
                <p v-if="retryError?.taskId === turn.task.id" role="alert">
                  {{ retryError.message }}
                </p>
              </template>
              <button
                v-if="turn.publishedVersion"
                type="button"
                class="artifact-card"
                aria-haspopup="dialog"
                :aria-disabled="previewing"
                @click="preview(turn.publishedVersion, true)"
              >
                <img src="/assets/icons/file-text.svg" alt="" />
                {{ turn.publishedVersion.title }} · 版本
                {{ turn.publishedVersion.versionNumber }}
              </button>
              <p
                v-if="previewError && previewError.versionId === turn.publishedVersion?.versionId"
                role="alert"
              >
                {{ previewError.message }}
              </p>
            </li>
          </ol>
          <div v-if="turn.task" class="task-status" aria-label="任务状态">
            <div>
              <span
                v-if="!['RUNNING', 'PAUSED', 'FAILED', 'COMPLETED'].includes(turn.task.status)"
                role="status"
                >{{
                  turn.task.errorCode === 'process_restarted'
                    ? '重启中断'
                    : labels[turn.task.status] || turn.task.status
                }}</span><small v-if="turn.task.agentName"
                >智能体：{{ turn.task.agentName }}（提交时配置）</small
              ><small v-if="turn.task.executionState === 'STOP_REQUESTED'"
                >已请求停止，执行结束尚待确认。</small
              ><small
                v-if="turn.task.status === 'CANCELLED' && turn.task.executionState === 'STOPPED'"
                >本地执行已结束，不代表供应商已停止。</small
              ><small v-if="turn.task.executionState === 'UNKNOWN'">执行状态未知。</small
              ><small v-if="turn.task.errorCode && turn.task.status !== 'FAILED'">{{
                errorMessage(new ApiError(400, turn.task.errorCode))
              }}</small>
            </div>
          </div>
        </div>
      </DocumentPanel>
      <button
        v-if="moreTasks"
        type="button"
        class="secondary"
        :disabled="busy"
        @click="earlierTasks"
      >
        较早的任务
      </button>
    </div>
    <Transition name="latest-fade">
      <div v-if="showLatest" class="latest-overlay">
        <button
          type="button"
          class="latest-message"
          aria-label="回到最新消息"
          title="回到最新消息"
          @click="returnToLatest"
        />
      </div>
    </Transition>
    <div class="task-composer">
      <div v-if="queuedItems.length" class="composer-queue">
        <div v-if="queuePaused" class="queue-paused">
          <p class="hint" role="status">队列已暂停</p>
          <button
            ref="queueResumeButton"
            type="button"
            class="secondary"
            aria-label="继续发送队列"
            title="继续发送队列"
            :aria-disabled="busy"
            @click="resumeQueue"
          >
            <svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true">
              <path
                d="M4 6h9M4 12h7M4 18h9m3-10 5 4-5 4z"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
                stroke-linecap="round"
                stroke-linejoin="round"
              />
            </svg>
          </button>
        </div>
        <details>
          <summary ref="queueSummary">
            <span>{{ queuedItems.length }} 条待发送 · </span>
            {{ queuedItems[0]?.summary }}
          </summary>
          <ol role="list" aria-label="待发送消息">
            <li v-for="(item, index) in queuedItems" :key="item.id">
              <span>{{ item.summary }}</span>
              <button
                type="button"
                class="secondary"
                :aria-disabled="removingQueued"
                :aria-label="`移除第 ${index + 1} 条待发送消息：${item.summary}`"
                @click="removeQueued(item, $event)"
              >
                <span class="queue-remove-icon" aria-hidden="true"></span>
              </button>
            </li>
          </ol>
        </details>
      </div>
      <p v-if="queueError" class="error hint" role="alert">{{ queueError }}</p>
      <form method="post" aria-label="提交任务" @submit.prevent="submit">
        <label for="task-message">工作要求（必填）</label
        ><textarea
          id="task-message"
          ref="messageInput"
          v-model="message"
          name="message"
          placeholder="描述你的任务，或继续追问…"
          required
          maxlength="20000"
          rows="2"
          enterkeyhint="enter"
          :disabled="busy || !!pending"
          @keydown.enter="sendOnEnter"
        ></textarea>
        <ul
          v-if="selectedMaterials.length"
          class="composer-selection"
          role="list"
          aria-label="已选资料"
        >
          <li v-for="item in selectedMaterials" :key="item.id">
            {{ item.name ?? '文件名暂不可用' }}
            <button
              type="button"
              class="secondary"
              :disabled="busy || !!pending"
              :aria-label="'移除 ' + item.name"
              @click="materialIds = materialIds.filter((id) => id !== item.id)"
            >
              ×
            </button>
          </li>
        </ul>
        <p v-if="baseVersion" class="hint" role="status">
          基于《{{ baseVersion.title }}》版本 {{ baseVersion.versionNumber }} 修改。<button
            type="button"
            class="secondary"
            :disabled="busy || !!pending"
            @click="baseVersion = undefined"
          >
            清除来源版本
          </button>
        </p>
        <p v-else-if="outputMode === 'DOCUMENT'" class="hint">成果形式为 Markdown 文档</p>
        <div class="composer-toolbar">
          <input
            ref="fileInput"
            type="file"
            accept=".txt,.md"
            aria-label="选择文件"
            hidden
            @change="uploadFile"
          />
          <button
            ref="materialsToggle"
            type="button"
            class="composer-material-toggle"
            :disabled="busy || !!pending || materialBusy || materialIds.length >= 5"
            title="支持 UTF-8 TXT 或 Markdown，每份最多 2 MiB，每次最多 5 份"
            @click="fileInput?.click()"
          >
            {{ materialBusy ? '上传中…' : '上传文件' }}
          </button>
          <ContextUsageButton :usage="contextUsage" />
          <label class="composer-label" for="task-model">模型或智能体（必选）</label>
          <select
            id="task-model"
            v-model="target"
            name="target"
            required
            :aria-describedby="agentId ? 'composer-agent-model' : undefined"
            :disabled="busy || !!pending"
          >
            <option value="" disabled>选择模型或智能体</option>
            <optgroup v-if="models.length" label="模型">
              <option v-for="model in models" :key="model.id" :value="model.id">
                {{ model.name }}
              </option>
            </optgroup>
            <optgroup v-if="agents.length" label="智能体">
              <option v-for="agent in agents" :key="agent.id" :value="`agent:${agent.id}`">
                {{ agent.name }}
              </option>
            </optgroup>
          </select>
          <button
            :type="showPause || showContinue ? 'button' : 'submit'"
            :class="{ 'composer-send': !pending }"
            :aria-label="pending ? undefined : composerAction"
            :title="pending ? undefined : composerAction"
            :disabled="
              busy ||
              (showContinue && pausedTask?.executionState === 'STOP_REQUESTED') ||
              (!showPause &&
                !showContinue &&
                (materialBusy || creationUnconfirmed || (!pending && !message.trim())))
            "
            @click="
              showPause && runningTask
                ? actOnReply(runningTask, 'pause')
                : showContinue && pausedTask && actOnReply(pausedTask, 'continue')
            "
          >
            <template v-if="pending">重试确认</template>
            <svg
              v-else-if="showPause || showContinue"
              width="24"
              height="24"
              viewBox="0 0 24 24"
              aria-hidden="true"
            >
              <path
                :d="showPause ? 'M9 6v12m6-12v12' : 'M9 6l9 6-9 6z'"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
                stroke-linecap="round"
              />
            </svg>
            <img v-else src="/assets/icons/arrow-up.svg" width="24" height="24" alt="" />
          </button>
        </div>
        <p v-if="agentId" id="composer-agent-model" class="hint">
          智能体模型：{{
            models.find(
              (model) => model.id === agents.find((agent) => agent.id === agentId)?.modelId
            )?.name || '当前不可用，请检查授权'
          }}。
        </p>
        <button
          v-if="moreAgents"
          type="button"
          class="secondary"
          :disabled="loadingAgents || busy || !!pending"
          @click="loadAgents(agentPage + 1)"
        >
          加载更多智能体
        </button>
        <button
          v-if="creationUnconfirmed"
          type="button"
          class="secondary"
          @click="creationUnconfirmed = false"
        >
          已核对，允许重新提交
        </button>
        <p v-if="pending" class="hint">尚未确认受理结果。重试使用同一请求，不会重复执行。</p>
      </form>
    </div>
  </section>
</template>

<style scoped>
.tool-announcement {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
}
</style>
