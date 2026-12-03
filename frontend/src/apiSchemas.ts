import { z } from 'zod'

const text = z.string()
const number = z.number()
const flag = z.boolean()
const nullableText = text.nullable()
const id = z.object({ id: text })
const named = id.extend({ name: text })
const user = id.extend({
  username: text.optional(),
  displayName: text,
  role: z.enum(['ADMIN', 'USER']),
  enabled: flag.optional(),
  mustChangePassword: flag,
})
const conversation = id.extend({ title: text, updatedAt: text, projectId: nullableText.optional() })
const project = named.extend({ instructions: text.optional() })
const agent = named.extend({ instructions: text, modelId: text })
const material = named.extend({ byteSize: number })
const publishedVersion = z.object({ versionId: text, title: text, versionNumber: number })
export const toolProgress = z.object({
  id: text,
  callId: nullableText.optional(),
  name: z.enum([
    'web_fetch',
    'web_search',
    'read_task_material',
    'prepare_document',
    'read_document_version',
  ]),
  materialLabel: nullableText.optional(),
  summary: nullableText.optional(),
  status: z.enum(['RUNNING', 'COMPLETED', 'FAILED']),
})
export type ToolProgress = z.infer<typeof toolProgress>
export const replyPartsSnapshot = z.object({
  taskId: text,
  revision: number,
  parts: z.array(
    z.object({
      id: text,
      kind: z.enum(['text', 'reasoning', 'tool']),
      tool: toolProgress.nullish(),
      status: z.enum(['streaming', 'completed', 'interrupted']),
      text,
      truncated: flag,
      durationMs: number.nonnegative().optional(),
    })
  ),
})
export type ReplyPartsSnapshot = z.infer<typeof replyPartsSnapshot>
const version = publishedVersion.extend({
  id: text,
  taskId: text,
  byteSize: number,
  baseVersionId: nullableText.optional(),
})
const task = id.extend({
  replyTaskId: nullableText.optional(),
  requestId: text,
  outputMode: text.optional(),
  status: text,
  executionState: text,
  agentName: nullableText.optional(),
  errorCode: nullableText.optional(),
  publishedVersion: publishedVersion.nullable().optional(),
  partsSnapshot: replyPartsSnapshot.nullish(),
  toolProgress: z.array(toolProgress).optional(),
})
const message = z.object({
  id: number,
  taskId: text,
  role: text,
  content: text,
  partsSnapshot: replyPartsSnapshot.nullish(),
  publishedVersion: publishedVersion.nullable().optional(),
})
const budget = z.object({
  currency: text,
  limit: text,
  spent: text,
  reserved: text,
  available: text,
})
const settings = z.object({ currency: text, locked: flag })
const model = named.extend({
  inputPrice: text.optional(),
  outputPrice: text.optional(),
})
export type AvailableModel = z.infer<typeof model>
const adminModel = model.extend({
  inputPrice: text,
  outputPrice: text,
  baseUrl: text,
  modelName: text,
  publicReasoning: z.enum(['AUTO', 'NONE', 'CONTENT', 'SUMMARY']).default('AUTO'),
  apiKeyConfigured: z.boolean(),
  enabled: flag,
  contextWindow: number.nullable().optional(),
})
export type AdminModel = z.infer<typeof adminModel>
const parse = named.extend({
  status: text,
  cleanup: text,
  characters: number.nullable(),
  errorCode: nullableText,
})
const call = id.extend({
  purpose: text,
  status: text,
  source: text,
  inputTokens: number.nullable(),
  outputTokens: number.nullable(),
  charged: text,
  reservation: text,
  currency: text,
  startedAt: text,
  inputEstimate: number,
  observedOutputBytes: number,
  providerResponseId: nullableText,
})
const diagnosticTask = id.extend({
  ownerId: text,
  conversationId: text,
  modelId: text,
  status: text,
  executionState: text,
  errorCode: nullableText,
  createdAt: text,
  updatedAt: text,
  contextState: text,
  contextAt: nullableText,
  summaryState: text,
  summaryAt: nullableText,
})
const diagnostic = z.object({
  task: diagnosticTask,
  calls: z.array(
    call.omit({ inputEstimate: true, observedOutputBytes: true, providerResponseId: true }).extend({
      errorCode: nullableText,
      providerState: text,
      sentAt: nullableText,
      usageAt: nullableText,
      endedAt: nullableText,
    })
  ),
  parses: z.array(
    id.extend({
      sandboxJobId: text,
      materialId: text,
      status: text,
      cleanup: text,
      errorCode: nullableText,
      createdAt: text,
      updatedAt: text,
      cleanupAttempts: number,
      cleanupAttemptedAt: nullableText,
      cleanupConfirmedAt: nullableText,
    })
  ),
  versions: z.array(
    z.object({ versionId: text, documentId: text, versionNumber: number, createdAt: text })
  ),
})
const page = <T extends z.ZodType>(item: T) => z.object({ items: z.array(item), hasMore: flag })
const tokenCount = number.int().nonnegative()
export const contextUsageSchema = z.object({
  callId: text,
  model: nullableText,
  window: number.int().positive().nullable(),
  inputTokens: tokenCount.nullable(),
  outputTokens: tokenCount,
  outputEstimated: flag,
  sentMicros: tokenCount,
  updatedMicros: tokenCount,
  breakdown: z
    .object({
      system: tokenCount,
      definitions: tokenCount,
      conversation: tokenCount,
      tools: tokenCount,
      summary: tokenCount,
    })
    .nullable(),
})
export type ContextUsage = z.infer<typeof contextUsageSchema>
const taskPage = page(task).extend({
  contextUsage: contextUsageSchema.nullish(),
  previousParts: z.record(text, replyPartsSnapshot).optional(),
  queuedCount: number.int().nonnegative(),
  queuePaused: flag,
  queuePauseVersion: number.int().nonnegative(),
  queuedItems: z.array(id.extend({ summary: text })),
  confirmedRequestId: nullableText,
})
const credentials = z.object({ temporaryPassword: text })
const routes: [RegExp, z.ZodType, z.ZodType?][] = [
  [/^auth\/csrf$/, z.object({ token: text })],
  [/^auth\/(me|login)$/, user],
  [/^admin\/users$/, page(user), credentials.extend({ user })],
  [/^admin\/users\/[^/]+\/reset-password$/, credentials],
  [/^admin\/users\/[^/]+\/status$/, user],
  [/^admin\/users\/[^/]+\/model-access$/, z.array(text)],
  [/^(admin\/users\/[^/]+\/)?budget$/, budget],
  [/^models$/, z.array(model)],
  [/^admin\/models$/, z.array(adminModel), adminModel],
  [/^admin\/models\/[^/]+$/, adminModel],
  [
    /^admin\/(search|fetch)-settings$/,
    z.object({
      revision: number.int().nonnegative(),
      provider: z.enum(['', 'serper', 'tavily', 'searxng', 'builtin', 'firecrawl', 'keenable']),
      instanceUrl: text,
      hasKey: flag,
      internalNetworks: text.optional(),
    }),
  ],
  [/^admin\/model-settings$/, settings],
  [/^agents$/, page(agent), agent],
  [/^agents\/[^/]+$/, agent],
  [/^projects$/, page(project), project],
  [/^projects\/[^/]+$/, project],
  [/^projects\/[^/]+\/conversations$/, page(conversation)],
  [/^conversations$/, page(conversation), id],
  [/^conversations\/[^/]+$/, conversation],
  [/^conversations\/[^/]+\/tasks$/, taskPage],
  [/^conversations\/[^/]+\/messages$/, page(message)],
  [/^tasks\/[^/]+\/(cancel|pause|continue)$/, task],
  [/^tasks\/[^/]+\/calls$/, z.array(call)],
  [/^tasks\/[^/]+\/parses$/, z.array(parse)],
  [/^tasks\/[^/]+\/parses\/[^/]+$/, z.object({ text, nextOffset: number, hasMore: flag })],
  [/^admin\/tasks$/, page(diagnosticTask)],
  [/^(admin\/)?tasks\/[^/]+\/diagnostics$/, diagnostic],
  [/^materials$/, page(material), material],
  [/^projects\/[^/]+\/materials$/, page(material)],
  [/^(conversations|projects)\/[^/]+\/documents$/, page(version)],
  [/^document-versions$/, page(version)],
  [/^document-versions\/[^/]+$/, version.extend({ markdown: text })],
]

export function responseSchema(path: string, method: string): z.ZodType | undefined {
  const route = path.split('?')[0]?.slice('/api/'.length) ?? ''
  const match = routes.find(([pattern]) => pattern.test(route))
  return method === 'POST' ? (match?.[2] ?? match?.[1]) : match?.[1]
}
