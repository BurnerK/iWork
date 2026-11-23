import { shallowRef, watch } from 'vue'
import { toolProgress, type ToolProgress } from './apiSchemas'
import { z } from 'zod'
import { ApiError, fetchApi } from './api'

const taskReceipt = z.object({
  type: z.literal('CUSTOM'),
  name: z.literal('iwork.task'),
  value: z.object({ id: z.string().min(1), requestId: z.string() }),
})

export type RunRequest = {
  baseVersionId?: string
  requestId: string
  modelId?: string
  agentId?: string
  message: string
  materialIds?: string[]
  outputMode?: string
}

export async function submitRun(threadId: string, { requestId, message, ...options }: RunRequest) {
  const response = await fetchApi(
    `/api/conversations/${encodeURIComponent(threadId)}/ag-ui`,
    'POST',
    {
      threadId,
      runId: requestId,
      messages: [{ id: requestId, role: 'user', content: message }],
      state: {},
      tools: [],
      context: [],
      forwardedProps: options,
    },
    'text/event-stream'
  )
  if (!response.headers.get('content-type')?.startsWith('text/event-stream') || !response.body) {
    throw new ApiError(503, 'invalid_response')
  }
  // After the durable receipt, the workbench observes by task ID independently of the submit stream.
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
  let pending = ''
  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      // 网络分块可能切在事件中间，留到收到空行再解析 JSON。
      pending += value
      for (let boundary; (boundary = /\r?\n\r?\n/.exec(pending));) {
        const frame = pending.slice(0, boundary.index)
        pending = pending.slice(boundary.index + boundary[0].length)
        const data = frame
          .split(/\r?\n/)
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.slice(5).replace(/^ /, ''))
          .join('\n')
        if (!data) continue
        const receipt = taskReceipt.safeParse(JSON.parse(data))
        if (receipt.success && receipt.data.value.requestId === requestId) return
      }
      if (pending.length > 65536) break
    }
  } catch {
    throw new ApiError(503, 'invalid_response')
  } finally {
    void reader.cancel().catch(() => undefined)
  }
  throw new ApiError(503, 'invalid_response')
}

export function useRunStream(runningTaskId: () => string | undefined, onFinished: () => void) {
  const liveReply = shallowRef<{ taskId: string; content: string }>()
  const liveTools = shallowRef<{ taskId: string; events: ToolProgress[] }>()

  watch(
    runningTaskId,
    (taskId, _, onCleanup) => {
      if (!taskId || typeof EventSource === 'undefined') return
      const stream = new EventSource(`/api/tasks/${encodeURIComponent(taskId)}/ag-ui`)
      let content = ''
      let events: ToolProgress[] = []
      let closed = false
      const close = () => {
        if (closed) return
        closed = true
        stream.close()
      }
      onCleanup(close)
      stream.addEventListener('message', (event: MessageEvent<string>) => {
        if (closed) return
        let update
        try {
          update = JSON.parse(event.data)
        } catch {
          return
        }
        switch (update?.type) {
          case 'RUN_STARTED':
            content = ''
            events = []
            return
          case 'CUSTOM': {
            if (update.name !== 'iwork.tool') return
            const progress = toolProgress.safeParse(update.value)
            if (!progress.success) return
            events.push(progress.data)
            if (liveTools.value?.taskId !== taskId || events.length > liveTools.value.events.length)
              liveTools.value = { taskId, events: [...events] }
            return
          }
          case 'TEXT_MESSAGE_CONTENT':
            if (typeof update.delta !== 'string') return
            content += update.delta
            break
          case 'MESSAGES_SNAPSHOT':
            if (typeof update.messages?.[0]?.content !== 'string') return
            content = update.messages[0].content
            break
          case 'RUN_FINISHED':
          case 'RUN_ERROR':
            close()
            onFinished()
            return
          default:
            return
        }
        liveReply.value = { taskId, content }
      })
    },
    { immediate: true }
  )
  return { liveReply, liveTools }
}
