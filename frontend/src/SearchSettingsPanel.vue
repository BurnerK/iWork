<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, errorMessage, request } from './api'

type Settings = {
  revision: number
  provider: string
  instanceUrl: string
  hasKey: boolean
  internalNetworks?: string
}
const props = defineProps<{ fetchMode?: boolean }>()
const path = props.fetchMode ? '/api/admin/fetch-settings' : '/api/admin/search-settings'
const services = props.fetchMode
  ? ['Firecrawl', 'Serper', 'Tavily', 'Keenable']
  : ['Serper', 'SearXNG', 'Tavily', 'Keenable']
const saved = ref<Settings>()
const provider = ref('')
const instanceUrl = ref('')
const internalNetworks = ref('')
const apiKey = ref('')
const removeKey = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const conflict = ref(false)
const reusable = computed(
  () =>
    saved.value?.hasKey &&
    saved.value.provider === provider.value &&
    (provider.value !== 'searxng' || saved.value.instanceUrl === instanceUrl.value.trim())
)
const requiredKey = computed(() => ['serper', 'tavily', 'firecrawl'].includes(provider.value))
function apply(value: Settings) {
  saved.value = value
  provider.value = value.provider
  internalNetworks.value = (value.internalNetworks ?? '').split(',').join('\n')
  instanceUrl.value = value.instanceUrl
  resetKey()
}
function resetKey() {
  apiKey.value = ''
  removeKey.value = false
  notice.value = ''
}
async function submit(save: boolean) {
  if (busy.value) return
  busy.value = true
  notice.value = ''
  error.value = ''
  try {
    if (save && saved.value) {
      apply(
        await request<Settings>(path, 'PUT', {
          revision: saved.value.revision,
          provider: provider.value,
          instanceUrl: provider.value === 'searxng' ? instanceUrl.value.trim() : '',
          ...(props.fetchMode && provider.value === 'builtin'
            ? { internalNetworks: internalNetworks.value }
            : {}),
          apiKey: removeKey.value ? '' : apiKey.value || null,
        })
      )
      notice.value = '设置已保存，新任务将使用此配置。'
    } else {
      apply(await request<Settings>(path))
      conflict.value = false
    }
  } catch (cause) {
    conflict.value = cause instanceof ApiError && cause.code === 'search_settings_changed'
    error.value = errorMessage(cause)
  } finally {
    busy.value = false
  }
}
onMounted(() => submit(false))
</script>
<template>
  <section class="model-admin" :aria-busy="busy">
    <p v-if="error" role="alert">{{ error }}</p>
    <button
      v-if="!busy && (!saved || conflict)"
      type="button"
      class="secondary"
      @click="submit(false)"
    >
      重新加载设置
    </button>
    <form v-if="saved" @submit.prevent="submit(true)">
      <fieldset class="surface-card" :disabled="busy || conflict">
        <legend>{{ fetchMode ? '网页读取服务配置' : '搜索服务配置' }}</legend>
        <label for="search-provider">服务商</label>
        <select id="search-provider" v-model="provider" @change="resetKey">
          <option value="">{{ fetchMode ? '关闭网页读取' : '关闭联网搜索' }}</option>
          <option v-if="fetchMode" value="builtin">内置</option>
          <option v-for="item in services" :key="item" :value="item.toLowerCase()">
            {{ item }}
          </option>
        </select>
        <template v-if="fetchMode && provider === 'builtin'">
          <label for="fetch-networks">允许访问的内网网段</label>
          <textarea
            id="fetch-networks"
            v-model="internalNetworks"
            rows="3"
            maxlength="4096"
            placeholder="例如：192.168.10.0/24"
            aria-describedby="fetch-networks-help"
          ></textarea>
          <p id="fetch-networks-help" class="hint">
            每行一个 CIDR
            网段，也可用逗号分隔。所有能运行任务的用户都可读取这些网段中的网页。留空表示不按网段放行。
          </p>
        </template>
        <template v-if="provider === 'searxng'">
          <label for="search-url">SearXNG 实例地址</label>
          <input
            id="search-url"
            v-model="instanceUrl"
            type="url"
            required
            maxlength="2048"
            @input="resetKey"
          />
        </template>
        <template v-if="provider && provider !== 'builtin'">
          <label for="search-key">API Key{{ requiredKey ? '' : '（可选）' }}</label>
          <input
            id="search-key"
            v-model="apiKey"
            type="password"
            autocomplete="new-password"
            maxlength="4096"
            :disabled="removeKey"
            :required="requiredKey && !reusable"
            :placeholder="reusable ? '已配置，留空保留当前密钥' : ''"
          />
          <label v-if="reusable && !requiredKey"
            ><input v-model="removeKey" type="checkbox" />清除已保存的密钥</label
          >
        </template>
        <p v-if="saved.hasKey && !reusable" class="hint">保存后将移除原配置的密钥。</p>
        <button type="submit">保存设置</button>
      </fieldset>
    </form>
    <p role="status">{{ busy ? '正在处理…' : notice }}</p>
  </section>
</template>
