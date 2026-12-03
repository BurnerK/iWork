<script setup lang="ts">
import { computed, ref, useId } from 'vue'
import type { ContextUsage } from './apiSchemas'

const props = defineProps<{ usage: ContextUsage | null }>()
const panelId = useId()
const open = ref(false)
const labels = {
  system: '系统提示词',
  definitions: '工具定义',
  conversation: '对话消息',
  tools: '工具调用与结果',
  summary: '历史摘要',
}
const input = computed(() => {
  const usage = props.usage
  return usage?.inputTokens ?? (usage?.breakdown ? classifiedInput.value : null)
})
const total = computed(() =>
  input.value !== null && props.usage ? input.value + props.usage.outputTokens : null
)
const percent = computed(() =>
  props.usage?.window && total.value !== null
    ? Math.round((total.value / props.usage.window) * 100)
    : null
)
const classifiedInput = computed(() =>
  Object.values(props.usage?.breakdown ?? {}).reduce((a, b) => a + b, 0)
)
const format = (n: number) => n.toLocaleString('zh-CN')
</script>

<template>
  <div v-if="usage && percent !== null" class="context-usage">
    <button
      type="button"
      class="secondary context-trigger"
      :popovertarget="panelId"
      :aria-expanded="open"
      :aria-label="'查看上下文用量，已用 ' + percent + '%'"
      title="查看上下文用量"
    >
      <svg width="20" height="20" viewBox="0 0 20 20" fill="none" aria-hidden="true">
        <circle cx="10" cy="10" r="7.5" stroke="var(--hairline)" stroke-width="2" />
        <circle
          v-if="percent"
          cx="10"
          cy="10"
          r="7.5"
          stroke="currentColor"
          stroke-width="2"
          pathLength="100"
          :stroke-dasharray="Math.min(percent, 100) + ' 100'"
          transform="rotate(-90 10 10)"
        />
      </svg>
    </button>
    <section
      :id="panelId"
      popover="auto"
      class="context-details"
      aria-label="上下文用量"
      @toggle="open = ($event as ToggleEvent).newState === 'open'"
    >
      <h2>上下文用量</h2>
      <div class="capacity">
        <strong>{{ percent }}%</strong>
        <p v-if="total !== null && usage.window" class="usage-total">
          已用 {{ usage.inputTokens === null || usage.outputEstimated ? '约 ' : ''
          }}{{ format(total) }} / {{ format(usage.window) }} token
        </p>
        <div class="capacity-track" aria-hidden="true">
          <div
            v-if="usage.window && total"
            class="capacity-used"
            :style="{ width: Math.min((total / usage.window) * 100, 100) + '%' }"
          >
            <div
              v-if="usage.breakdown && classifiedInput"
              class="capacity-input"
              :style="{ width: ((input ?? 0) / total) * 100 + '%' }"
            >
              <i
                v-for="(_, key) in labels"
                :key="key"
                :data-category="key"
                :style="{ flexGrow: usage.breakdown[key] }"
              />
            </div>
          </div>
        </div>
      </div>

      <dl v-if="usage.breakdown" class="breakdown" aria-label="各类输入的估算 token 数">
        <div v-for="(label, key) in labels" :key="key" class="breakdown-row">
          <dt><i class="category-dot" :data-category="key" aria-hidden="true" />{{ label }}</dt>
          <dd>{{ format(usage.breakdown[key]) }}</dd>
        </div>
      </dl>
      <p v-else class="missing-detail">这次调用未记录分类用量</p>
    </section>
  </div>
</template>

<style scoped>
.context-usage {
  flex: none;
  margin-inline-start: auto;
}
.context-trigger {
  anchor-name: --context-trigger;
  display: grid;
  place-items: center;
  width: 40px;
  height: 40px;
  padding: 0;
  border: 0;
  background: transparent;
}
.context-details {
  position: fixed;
  position-anchor: --context-trigger;
  inset: auto;
  bottom: calc(anchor(top) + 8px);
  right: clamp(8px, anchor(right), max(8px, calc(100vw - 344px)));
  width: min(336px, calc(100vw - 16px));
  max-height: min(72dvh, 440px);
  overflow: auto;
  margin: 0;
  padding: 20px;
  border: 1px solid var(--hairline);
  border-radius: var(--radius-control);
  background: var(--canvas);
  color: var(--ink);
  font-size: var(--text-ui);
  overflow-wrap: anywhere;
}
@supports not (position-anchor: --context-trigger) {
  .context-details {
    inset: auto 8px 80px auto;
  }
}
.context-details :is(h2, p, dl, dd) {
  margin: 0;
}
.context-details h2 {
  font-size: var(--text-body);
  font-weight: 500;
  line-height: 1.4;
}
.context-details {
  font-variant-numeric: tabular-nums;
  line-height: 1.4;
}
.usage-total,
.missing-detail {
  color: var(--primary-hover);
}
.capacity {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  align-items: baseline;
  gap: 6px 8px;
  margin: 16px 0 20px;
}
.capacity strong {
  font-size: var(--text-title);
  font-weight: 500;
  line-height: 1.2;
}
.capacity-track {
  grid-column: 1/-1;
  height: 8px;
  border-radius: var(--radius-pill);
  overflow: hidden;
  background: var(--border-subtle);
}
.capacity-used {
  height: 100%;
  background: var(--muted);
}
.capacity-input {
  display: flex;
  height: 100%;
}
[data-category='system'] {
  --category-color: #6366f1;
}
[data-category='definitions'] {
  --category-color: #10b981;
}
[data-category='conversation'] {
  --category-color: #f59e0b;
}
[data-category='tools'] {
  --category-color: #8b5cf6;
}
[data-category='summary'] {
  --category-color: #ec4899;
}
.capacity-input i,
.category-dot {
  background: var(--category-color);
}
.breakdown-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}
.context-details .breakdown {
  padding: 6px 0;
}
.breakdown-row {
  align-items: center;
  min-height: 28px;
}
.breakdown-row dt {
  display: flex;
  align-items: center;
  gap: 10px;
}
.category-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex: none;
}
.breakdown-row dd {
  text-align: right;
}
</style>
