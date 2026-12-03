import { z } from 'zod'
import { responseSchema } from './apiSchemas'

const failureEnvelope = z.object({ success: z.literal(false), data: z.null(), error: z.string() })
const successEnvelope = z.object({
  success: z.literal(true),
  data: z.json(),
  error: z.null(),
})

export class ApiError extends Error {
  constructor(
    public status: number,
    public code: string
  ) {
    super(code)
  }
}
export async function request<T>(
  path: string,
  method = 'GET',
  body?: object | URLSearchParams | File
): Promise<T> {
  const response = await fetchApi(path, method, body)
  if (response.status === 204) return undefined as T
  const data: unknown = await response.json().catch(() => undefined)
  const envelope = successEnvelope.safeParse(data)
  const schema = responseSchema(path, method)
  if (!envelope.success || !schema) throw new ApiError(503, 'invalid_response')
  const parsed = schema.safeParse(envelope.data.data)
  if (!parsed.success) throw new ApiError(503, 'invalid_response')
  return parsed.data as T
}

export async function fetchApi(
  path: string,
  method: string,
  body?: object | URLSearchParams | File,
  accept?: string
): Promise<Response> {
  const headers: Record<string, string> = {}
  if (accept) headers.Accept = accept
  if (method !== 'GET') {
    const { token } = await request<{ token: string }>('/api/auth/csrf')
    headers['X-CSRF-TOKEN'] = token
    if (body instanceof File) headers['X-File-Name'] = encodeURIComponent(body.name)
    headers['Content-Type'] =
      body instanceof File
        ? 'application/octet-stream'
        : body instanceof URLSearchParams
          ? 'application/x-www-form-urlencoded'
          : 'application/json'
  }
  let response: Response
  try {
    response = await fetch(path, {
      method,
      headers,
      cache: 'no-store',
      credentials: 'same-origin',
      body:
        body instanceof File || body instanceof URLSearchParams
          ? body
          : body === undefined
            ? undefined
            : JSON.stringify(body),
      signal: AbortSignal.timeout(15000),
    })
  } catch {
    throw new ApiError(503, 'service_unavailable')
  }
  if (!response.ok) {
    const error = failureEnvelope.safeParse(await response.json().catch(() => undefined))
    throw new ApiError(response.status, error.success ? error.data.error : 'request_failed')
  }
  return response
}
export function errorMessage(error: unknown): string {
  if (!(error instanceof ApiError)) return '操作失败，请重试。'
  const messages: Record<string, string> = {
    invalid_fetch_networks: '请输入有效的 IPv4 或 IPv6 CIDR 网段，例如 192.168.10.0/24。',
    invalid_search_settings: '请检查服务商、实例地址和密钥。',
    search_settings_changed: '其他管理员已更新设置，请重新加载。',
    invalid_response: '服务器返回了无法识别的响应，请稍后重试。',
    document_source_required: '本次任务没有成功读取来源正文，未保存新版本。',
    model_failed: '模型调用失败，供应商用量以已记录依据核算，仍可能待核实。',
    local_cancelled: '本地调用已取消，不代表供应商已停止。',
    context_compaction_failed: '上下文摘要未能完成，原始消息保留，请缩短本次要求。',
    context_limit: '上下文仍超出模型容量，请在新会话中明确选择所需资料。',
    context_history_limit: '历史超过本次可处理范围，原始消息保留。',
    context_window_not_configured: '模型上下文容量尚未配置，请联系管理员。',
    model_context_limit: '本次模型输入超出已配置容量。',
    invalid_project: '请填写120字符以内的项目名称，指令不超过4000字符。',
    invalid_agent: '请填写120字符以内的名称、4000字符以内的指令，并选择已授权模型。',
    invalid_document: '请提供有效标题和非空 Markdown 正文。',
    document_too_large: '文档正文不能超过 256 KiB。',
    document_not_generated: '没有取得可保存的文档正文，本次任务未发布成果。',
    document_storage_unavailable: '文档保存或读取失败，已有正式版本保持不变。',
    document_already_prepared: '本次任务已经准备正文，不能重复生成不同文档。',
    sandbox_unavailable: '资料处理服务暂不可用，清理结果以处理状态为准。',
    sandbox_timeout: '资料解析超时，已请求清理处理容器。',
    material_parse_failed: '资料无法解析，请检查是否为有效的 UTF-8 文本。',
    cancelled: '资料处理已取消。',
    manager_restarted: '处理服务重启，未自动重新解析。',
    budget_exhausted: '内部可用额度不足，请联系管理员调整额度。',
    model_input_limit: '输入超出本次模型调用的长度限制。',
    model_attempt_limit: '任务已达到模型调用次数上限，请检查已有结果。',
    model_output_limit: '模型输出超过接收上限，任务已停止。',
    model_timeout: '模型调用超时，已请求停止；供应商用量可能仍待核实。',
    reply_not_resumable: '这条回答已无法继续。',
    material_result_unconfirmed: '上次资料处理没有可确认的结果，本次没有重新处理。',
    task_not_running: '任务已经结束，不能再执行处理或模型调用。',
    task_not_queued: '这条消息已离开待发送队列。',
    invalid_file_name: '文件名无效，请移除路径或控制字符，长度不超过 200 字符。',
    unsupported_material: '仅支持 .txt 和 .md 文件。',
    material_too_large: '每份资料不能超过 2 MiB。',
    incomplete_material: '文件为空或上传不完整，请重新选择。',
    material_storage_unavailable: '原文暂时不可读取或保存，请稍后重试。',
    invalid_task: '请填写模型和不超过 20000 字符的工作要求。',
    execution_unavailable: '任务执行服务尚未就绪，请稍后重试。',
    model_not_authorized: '模型已停用或你没有使用权限，请刷新模型列表。',
    conversation_busy: '当前会话已有任务，请等待结束或取消后再提交。',
    idempotency_conflict: '请求标识已用于不同内容，请先核对已有任务。',
    task_capacity_exceeded: '当前执行容量已满，请稍后重试。',
    execution_failed: '任务执行失败，已保存内容保持不变。',
    process_restarted: '服务重启使任务中断，请明确发起新任务。',
    invalid_model_url: '服务地址须为 HTTPS，不能包含账号、查询参数或片段。',
    invalid_amount: '金额须为非负十进制数，最多 12 位整数和 6 位小数。',
    invalid_currency: '请填写有效的三位币种代码，例如 CNY。',
    currency_locked: '已经建立模型或预算，不能修改实例币种。',
    credential_not_configured: '模型密钥无法使用，请联系管理员。',
    invalid_credentials: '用户名或密码不正确，或账号不可用。连续 5 次失败后请等待 15 分钟。',
    password_change_required: '请先修改临时密码。',
    invalid_password: '密码至少 12 个字符，不得包含汉字。如果密码太长，请缩短后重试。',
    password_unchanged: '新密码必须与当前密码不同。',
    wrong_current_password: '当前密码不正确。',
    username_exists: '用户名已存在，请使用其他用户名。',
    invalid_username: '用户名须为 3–64 位字母、数字、点、下划线或连字符，并以字母或数字开头。',
    invalid_display_name: '请填写不超过 100 个字符的显示名称。',
  }
  return (
    messages[error.code] ||
    {
      401: '登录已失效，请重新登录。',
      403: '无法执行此操作，请刷新页面后重试。',
      404: '资源不存在或你没有访问权限。',
      500: '操作失败，请稍后重试。',
      503: '服务暂不可用，请稍后重试。',
    }[error.status] ||
    '提交内容无效，请检查后重试。'
  )
}
