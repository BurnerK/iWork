<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { request } from './api'
import type { AdminModel, AvailableModel } from './apiSchemas'
type Budget = {
  currency: string
  limit: string
  spent: string
  reserved: string
  available: string
}
const props = defineProps<{ admin: boolean }>()
const emit = defineEmits<{ failure: [cause: unknown] }>()
const models = ref<AdminModel[]>([]),
  availableModels = ref<AvailableModel[]>([]),
  budget = ref<Budget | null>(null),
  loading = ref(false)
const users = ref<{ id: string; username: string }[]>([]),
  userPage = ref(0),
  hasMore = ref(false)
const selectedUser = ref(''),
  grants = ref<string[]>([]),
  limit = ref('0.000000'),
  userBudget = ref<Budget | null>(null)
const currency = ref('CNY'),
  currencyLocked = ref(false),
  busy = ref(false),
  notice = ref(''),
  editing = ref('')
const emptyModel = () => ({
  name: '',
  baseUrl: '',
  modelName: '',
  publicReasoning: 'AUTO',
  apiKey: '',
  inputPrice: '0.000000',
  outputPrice: '0.000000',
  enabled: true,
  contextWindow: null as number | null,
})
const sections = ['模型目录', '用户授权与额度', '实例币种'] as const
const section = ref<(typeof sections)[number]>('模型目录')
const editorOpen = ref(false)
const addButton = ref<HTMLButtonElement>()
const draft = ref(emptyModel())
async function loadUsers(nextPage = userPage.value) {
  const result = await request<{ items: typeof users.value; hasMore: boolean }>(
    `/api/admin/users?page=${nextPage}`
  )
  users.value = result.items
  hasMore.value = result.hasMore
  userPage.value = nextPage
}
async function act(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  notice.value = ''
  try {
    await action()
  } catch (cause) {
    emit('failure', cause)
  } finally {
    busy.value = false
  }
}
function saveModel() {
  return act(async () => {
    await request(
      editing.value ? `/api/admin/models/${editing.value}` : '/api/admin/models',
      editing.value ? 'PUT' : 'POST',
      draft.value
    )
    closeEditor()
    await load()
    notice.value = '模型已保存。'
  })
}
function edit(model: AdminModel) {
  editing.value = model.id
  const { id: _id, apiKeyConfigured: _configured, ...configuration } = model
  draft.value = { ...configuration, contextWindow: model.contextWindow ?? null, apiKey: '' }
  openEditor()
}
function openEditor() {
  editorOpen.value = true
  nextTick(() => document.getElementById('model-name')?.focus())
}
function closeEditor() {
  editorOpen.value = false
  nextTick(() => addButton.value?.focus())
  editing.value = ''
  draft.value = emptyModel()
}
function loadUser() {
  return act(async () => {
    userBudget.value = null
    grants.value = []
    const [access, current] = await Promise.all([
      request<string[]>(`/api/admin/users/${selectedUser.value}/model-access`),
      request<Budget>(`/api/admin/users/${selectedUser.value}/budget`),
    ])
    grants.value = access
    userBudget.value = current
    limit.value = current.limit
  })
}
function saveAccess() {
  return act(async () => {
    await request(`/api/admin/users/${selectedUser.value}/model-access`, 'PUT', {
      modelIds: grants.value,
    })
    notice.value = '模型授权已保存。'
  })
}
function saveBudget() {
  return act(async () => {
    userBudget.value = await request<Budget>(
      `/api/admin/users/${selectedUser.value}/budget`,
      'PUT',
      { limit: limit.value }
    )
    currencyLocked.value = true
    notice.value = '个人额度已保存。'
  })
}
function saveCurrency() {
  return act(async () => {
    await request('/api/admin/model-settings', 'PUT', { currency: currency.value })
    notice.value = '币种已保存。'
  })
}
function paginate(delta: number) {
  return act(async () => {
    await loadUsers(userPage.value + delta)
    selectedUser.value = ''
    changeUser()
  })
}
function changeUser() {
  userBudget.value = null
  grants.value = []
  notice.value = ''
}
async function load() {
  loading.value = true
  try {
    if (props.admin) {
      const [items, settings] = await Promise.all([
        request<AdminModel[]>('/api/admin/models'),
        request<{ currency: string; locked: boolean }>('/api/admin/model-settings'),
        loadUsers(),
      ])
      models.value = items
      currency.value = settings.currency
      currencyLocked.value = settings.locked
    } else
      [availableModels.value, budget.value] = await Promise.all([
        request<AvailableModel[]>('/api/models'),
        request<Budget>('/api/budget'),
      ])
  } catch (cause) {
    emit('failure', cause)
  } finally {
    loading.value = false
  }
}
onMounted(load)
</script>
<template>
  <section :class="{ 'model-admin': admin }" :aria-busy="loading">
    <h1 v-if="!admin" tabindex="-1">模型与额度</h1>
    <p v-if="notice" role="status">{{ notice }}</p>
    <template v-if="admin">
      <nav class="model-nav" aria-label="模型管理设置">
        <button
          v-for="item in sections"
          :key="item"
          type="button"
          class="secondary"
          :aria-current="item === section ? 'page' : undefined"
          :disabled="busy"
          @click="section = item"
        >
          {{ item }}
        </button>
      </nav>
      <section v-if="section === '模型目录' && !editorOpen" class="catalog">
        <div class="catalog-heading">
          <div>
            <h2>模型目录</h2>
            <p>{{ loading ? '正在加载…' : `共 ${models.length} 个模型` }}</p>
          </div>
          <div class="actions">
            <button type="button" class="secondary" :disabled="busy || loading" @click="load">
              刷新
            </button>
            <button ref="addButton" type="button" :disabled="busy" @click="openEditor">
              添加模型
            </button>
          </div>
        </div>
        <ul v-if="models.length" class="catalog-list">
          <li v-for="model in models" :key="model.id">
            <div>
              <strong>{{ model.name }}</strong><small>{{ model.modelName }}</small>
              <small v-if="model.apiKeyConfigured">API Key 已设置</small>
            </div>
            <div>
              <span>{{ model.enabled ? '已启用' : '已停用' }}</span><small
                >{{ model.contextWindow?.toLocaleString() ?? '未配置' }} · 上下文窗口</small
              >
            </div>
            <div class="model-prices">
              <span>输入 {{ model.inputPrice }}</span>
              <span>输出 {{ model.outputPrice }}</span>
              <small>{{ currency }} / 百万 Token</small>
            </div>
            <button
              type="button"
              class="secondary"
              :aria-label="`编辑 ${model.name}`"
              :disabled="busy"
              @click="edit(model)"
            >
              编辑
            </button>
          </li>
        </ul>
        <div v-else-if="!loading" class="catalog-empty">
          <img src="/assets/icons/bot.svg" width="32" height="32" alt="" />
          <p>尚未添加模型</p>
        </div>
      </section>
      <form
        v-if="section === '实例币种'"
        class="surface-card"
        method="post"
        action="/api/admin/model-settings"
        aria-label="实例币种"
        @submit.prevent="saveCurrency"
      >
        <h2>实例币种</h2>
        <label for="currency">实例币种（必填，ISO 代码）</label
        ><input
          id="currency"
          v-model="currency"
          name="currency"
          required
          pattern="[A-Z]{3}"
          maxlength="3"
          :disabled="busy || currencyLocked"
        />
        <p class="hint">
          建立模型或预算后，币种锁定。所有价格为每百万 Token 的金额，最多 6 位小数。
        </p>
        <button type="submit" :disabled="busy || currencyLocked">保存币种</button>
      </form>

      <form
        v-if="section === '模型目录' && editorOpen"
        class="surface-card model-editor"
        method="post"
        action="/api/admin/models"
        aria-label="模型配置"
        @submit.prevent="saveModel"
      >
        <h2>{{ editing ? '编辑模型' : '添加模型' }}</h2>
        <label for="model-name">显示名称（必填）</label
        ><input
          id="model-name"
          v-model="draft.name"
          name="name"
          required
          maxlength="100"
          :disabled="busy"
        />
        <label for="model-url">服务地址（必填，HTTPS）</label
        ><input
          id="model-url"
          v-model="draft.baseUrl"
          @input="draft.publicReasoning = 'AUTO'"
          name="baseUrl"
          type="url"
          required
          maxlength="1000"
          autocorrect="off"
          autocapitalize="none"
          :spellcheck="false"
          :disabled="busy"
        />
        <label for="model-upstream">上游模型标识（必填）</label
        ><input
          id="model-upstream"
          v-model="draft.modelName"
          @input="draft.publicReasoning = 'AUTO'"
          name="modelName"
          required
          maxlength="200"
          autocorrect="off"
          autocapitalize="none"
          :spellcheck="false"
          :disabled="busy"
        />
        <label for="model-window">获准上下文窗口（必填，Token）</label
        ><input
          id="model-window"
          v-model.number="draft.contextWindow"
          name="contextWindow"
          type="number"
          min="8192"
          max="131072"
          step="1"
          required
          aria-describedby="window-help"
          :disabled="busy"
        />
        <p id="window-help" class="hint">
          按供应商确认的模型窗口填写；首版最多使用 131072 Token。未配置时不能执行任务。
        </p>
        <label for="public-reasoning">可展示的思考</label>
        <select
          id="public-reasoning"
          v-model="draft.publicReasoning"
          :disabled="busy"
          aria-describedby="reasoning-help"
        >
          <option value="AUTO">使用已验证的模型默认设置</option>
          <option value="NONE">关闭</option>
          <option value="SUMMARY">仅供应商标记为公开的摘要</option>
          <option value="CONTENT">供应商确认可公开的 reasoning_content</option>
        </select>
        <p id="reasoning-help" class="hint">
          请按当前端点和模型的供应商说明选择。公开内容将随会话保存。
        </p>
        <label for="model-credential">供应商 API Key{{ editing ? '' : '（必填）' }}</label
        ><input
          id="model-credential"
          v-model="draft.apiKey"
          name="apiKey"
          type="password"
          autocomplete="new-password"
          :required="!editing"
          maxlength="4096"
          aria-describedby="credential-help"
          autocorrect="off"
          autocapitalize="none"
          :spellcheck="false"
          :disabled="busy"
        />
        <p id="credential-help" class="hint">
          {{
            editing ? '已设置。留空沿用现有 Key，填写新 Key 即可替换。' : '保存后仅显示「已设置」。'
          }}
        </p>
        <label for="input-price">输入价格（必填，{{ currency }}/百万 Token）</label
        ><input
          id="input-price"
          v-model="draft.inputPrice"
          name="inputPrice"
          inputmode="decimal"
          required
          pattern="[0-9]+(\.[0-9]{1,6})?"
          :disabled="busy"
        />
        <label for="output-price">输出价格（必填，{{ currency }}/百万 Token）</label
        ><input
          id="output-price"
          v-model="draft.outputPrice"
          name="outputPrice"
          inputmode="decimal"
          required
          pattern="[0-9]+(\.[0-9]{1,6})?"
          :disabled="busy"
        />
        <div class="check-row">
          <input
            id="model-enabled"
            v-model="draft.enabled"
            name="enabled"
            type="checkbox"
            :disabled="busy"
          /><label for="model-enabled">启用模型</label>
        </div>
        <button type="submit" :disabled="busy">保存模型</button>
        <button type="button" class="secondary" :disabled="busy" @click="closeEditor">
          {{ editing ? '取消编辑' : '取消添加' }}
        </button>
      </form>
      <section v-if="section === '用户授权与额度'" class="surface-card">
        <h2>用户授权与额度</h2>
        <form
          method="get"
          action="/api/admin/users"
          aria-label="选择用户"
          @submit.prevent="loadUser"
        >
          <label for="model-user">用户（必选）</label
          ><select
            id="model-user"
            v-model="selectedUser"
            name="userId"
            required
            :disabled="busy"
            @change="changeUser"
          >
            <option value="">请选择用户</option>
            <option v-for="target in users" :key="target.id" :value="target.id">
              {{ target.username }}
            </option>
          </select>
          <div class="actions">
            <button
              type="button"
              class="secondary"
              :disabled="busy || userPage === 0"
              @click="paginate(-1)"
            >
              上一页用户</button
            ><button
              type="button"
              class="secondary"
              :disabled="busy || !hasMore"
              @click="paginate(1)"
            >
              下一页用户
            </button>
          </div>
          <button type="submit" :disabled="busy">查看授权与额度</button>
        </form>
        <template v-if="userBudget">
          <form
            method="post"
            :action="`/api/admin/users/${selectedUser}/model-access`"
            aria-label="模型授权"
            @submit.prevent="saveAccess"
          >
            <fieldset :disabled="busy">
              <legend>允许使用的模型</legend>
              <div v-for="model in models" :key="model.id" class="check-row">
                <input
                  :id="`grant-${model.id}`"
                  v-model="grants"
                  name="modelIds"
                  type="checkbox"
                  :value="model.id"
                /><label :for="`grant-${model.id}`"
                  >{{ model.name }}{{ model.enabled ? '' : '（已停用）' }}</label
                >
              </div>
            </fieldset>
            <button type="submit" :disabled="busy">保存模型授权</button>
          </form>
          <form
            method="post"
            :action="`/api/admin/users/${selectedUser}/budget`"
            aria-label="个人额度"
            @submit.prevent="saveBudget"
          >
            <p>
              已用 {{ userBudget.spent }} · 预占 {{ userBudget.reserved }}
              {{ userBudget.currency }}
            </p>
            <label for="budget-limit">总额度（必填，{{ userBudget.currency }}）</label
            ><input
              id="budget-limit"
              v-model="limit"
              name="limit"
              inputmode="decimal"
              required
              pattern="[0-9]+(\.[0-9]{1,6})?"
              :disabled="busy"
            />
            <p class="hint">这是累计预算上限，修改不会清零已用金额。</p>
            <button type="submit" :disabled="busy">保存个人额度</button>
          </form>
        </template>
      </section>
    </template>
    <p v-if="budget">
      可用 {{ budget.available }} {{ budget.currency }} · 总额度 {{ budget.limit }} · 已用
      {{ budget.spent }} · 预占 {{ budget.reserved }}
    </p>
    <p v-if="!admin && !loading && !availableModels.length">暂无可用模型，请联系管理员授权。</p>
    <ul v-if="!admin" class="rows">
      <li v-for="model in availableModels" :key="model.id">
        <div>
          {{ model.name
          }}<small
            >每百万 Token：输入 {{ model.inputPrice }}，输出 {{ model.outputPrice }}
            {{ budget?.currency || currency }}</small
          >
        </div>
      </li>
    </ul>
    <button v-if="!admin" type="button" class="secondary" :disabled="loading" @click="load">
      刷新
    </button>
  </section>
</template>

<style scoped>
.model-admin {
  width: min(100%, 72rem);
  margin-inline: auto;
}
.model-nav {
  gap: 8px;
  border-bottom: 1px solid var(--hairline);
  margin-bottom: 40px;
}
.model-nav button {
  border: 0;
  border-radius: 0;
  background: transparent;
  padding: 12px 8px;
  border-bottom: 2px solid transparent;
}
.model-nav button[aria-current] {
  border-bottom-color: var(--ink);
  font-weight: 500;
}
.model-nav button:hover:enabled {
  background: var(--border-subtle);
}
.catalog {
  border: 1px solid var(--hairline);
  border-radius: var(--radius-card);
}
.catalog-heading,
.catalog-list li {
  padding: 24px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}
.catalog-heading h2 {
  margin-bottom: 6px;
}
.catalog-heading p,
.catalog-empty p {
  margin: 0;
}
.catalog-heading p,
.catalog-list small {
  font-size: var(--text-ui);
}
.catalog-heading .actions {
  gap: 8px;
}
.catalog-list {
  list-style: none;
  margin: 0;
  padding: 0;
}
.catalog-list li {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr) minmax(0, 1.4fr) auto;
  border-top: 1px solid var(--border-light);
  overflow-wrap: anywhere;
}
.model-prices {
  display: flex;
  flex-wrap: wrap;
  gap: 0 12px;
}
.model-prices small {
  flex-basis: 100%;
}
.catalog-list strong {
  font-weight: 500;
}
.model-admin button {
  min-height: 44px;
}
.catalog-empty {
  display: grid;
  place-items: center;
  align-content: center;
  gap: 12px;
  min-height: 12rem;
  background: var(--snow);
  border-top: 1px solid var(--border-light);
  border-radius: 0 0 var(--radius-card) var(--radius-card);
}
.model-admin .surface-card {
  max-width: 48rem;
  margin-block: 0;
}
.model-admin .surface-card label {
  font-size: var(--text-ui);
}
.model-admin .surface-card h2 {
  margin-bottom: 16px;
}
@media (max-width: 768px) {
  .catalog-list li {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .catalog-list button {
    grid-column: 2;
    grid-row: 1;
    justify-self: end;
  }
  .catalog-list li > div:not(:first-child) {
    grid-column: 1 / -1;
  }
  .catalog-list li > div:nth-child(2) {
    display: flex;
    flex-wrap: wrap;
    gap: 0 12px;
    align-items: baseline;
  }
  .catalog-list li > div:nth-child(2) small {
    margin: 0;
  }
  .model-nav {
    gap: 0;
  }
}
</style>
