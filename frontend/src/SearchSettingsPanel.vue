<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, errorMessage, request } from './api'

type Settings = { revision: number; provider: string; instanceUrl: string; hasKey: boolean }
const path = '/api/admin/search-settings'
const saved = ref<Settings>()
const provider = ref('')
const instanceUrl = ref('')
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
const requiredKey = computed(() => ['serper', 'tavily'].includes(provider.value))
function apply(value: Settings) {
  saved.value = value
  provider.value = value.provider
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
        <legend>搜索服务配置</legend>
        <label for="search-provider">服务商</label>
        <select id="search-provider" v-model="provider" @change="resetKey">
          <option value="">关闭联网搜索</option>
          <option
            v-for="item in ['Serper', 'SearXNG', 'Tavily', 'Keenable']"
            :key="item"
            :value="item.toLowerCase()"
          >
            {{ item }}
          </option>
        </select>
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
        <template v-if="provider">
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
