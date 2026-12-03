<script setup lang="ts">
import { computed, nextTick, ref, useId, watch, watchPostEffect } from 'vue'

const props = defineProps<{
  text: string
  status: 'streaming' | 'completed' | 'interrupted'
  durationMs?: number
}>()
const live = computed(() => props.status === 'streaming')
const open = ref(false)
const expanded = computed(() => live.value || open.value)
const viewport = ref<HTMLElement>()
const contentId = useId()
const seconds = ref<number>()
watch(
  () => props.durationMs,
  (ms) => {
    if (ms !== undefined) seconds.value = Math.round(ms / 1000)
  },
  { immediate: true }
)
const label = computed(() => {
  if (live.value) return '思考中…'
  if (props.status === 'interrupted') return '思考已中断'
  if (seconds.value === undefined) return '思考过程'
  return seconds.value ? `已思考 ${seconds.value} 秒` : '已思考不到 1 秒'
})
watchPostEffect(() => {
  const el = viewport.value
  if (el && live.value && props.text) el.scrollTop = el.scrollHeight
})
async function toggle() {
  open.value = !open.value
  await nextTick()
  if (open.value && viewport.value) viewport.value.scrollTop = 0
}
</script>

<template>
  <div class="reasoning-part">
    <span v-if="live" class="reasoning-live" role="status">{{ label }}</span>
    <button
      v-else
      type="button"
      class="secondary reasoning-toggle"
      :aria-expanded="expanded"
      :aria-controls="contentId"
      @click="toggle"
    >
      {{ label }} <span aria-hidden="true" class="chevron"></span>
    </button>
    <div
      :id="contentId"
      class="reasoning-fold"
      :class="{ expanded }"
      :inert="expanded ? undefined : true"
    >
      <div class="reasoning-clip">
        <div
          ref="viewport"
          class="reasoning-text"
          :class="{ live }"
          :tabindex="open ? 0 : undefined"
        >
          {{ text }}
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.reasoning-part {
  color: var(--ink);
  font-size: var(--text-ui);
}
.reasoning-toggle,
.reasoning-live {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.reasoning-toggle {
  min-height: 24px;
  padding: 0 4px;
  font: inherit;
}
.chevron {
  width: 6px;
  height: 6px;
  border: solid currentColor;
  border-width: 0 1px 1px 0;
  transform: rotate(45deg);
}
[aria-expanded='true'] .chevron {
  transform: rotate(225deg);
}
.reasoning-fold {
  display: grid;
  grid-template-rows: 0fr;
  opacity: 0;
  visibility: hidden;
}
.reasoning-fold.expanded {
  grid-template-rows: 1fr;
  opacity: 1;
  visibility: visible;
}
.reasoning-clip {
  min-height: 0;
  overflow: hidden;
}
.reasoning-text {
  padding-inline-start: 12px;
  border-inline-start: 1px solid var(--hairline);
  margin-top: 6px;
  max-height: 180px;
  overflow-y: auto;
  overscroll-behavior: contain;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.5;
}
.reasoning-text.live {
  overflow-y: hidden;
}
@media (prefers-reduced-motion: no-preference) {
  .reasoning-fold {
    transition:
      grid-template-rows 320ms cubic-bezier(0.22, 1, 0.36, 1),
      opacity 220ms ease,
      visibility 0s 320ms;
  }
  .reasoning-fold.expanded {
    transition-delay: 0s;
  }
  .chevron {
    transition: transform 280ms cubic-bezier(0.22, 1, 0.36, 1);
  }
  .reasoning-live {
    background: linear-gradient(100deg, var(--ink) 35%, var(--muted) 50%, var(--ink) 65%);
    background-size: 300% 100%;
    background-clip: text;
    color: transparent;
    animation: reasoning-shine 2.25s ease-in-out infinite;
  }
  @keyframes reasoning-shine {
    from {
      background-position: 100% 0;
    }
    to {
      background-position: 0 0;
    }
  }
}
</style>
