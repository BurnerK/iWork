<script setup lang="ts">
import { ref, useId } from 'vue'

const props = defineProps<{ text: string; live: boolean }>()
const expanded = ref(props.live)
const contentId = useId()
</script>

<template>
  <div class="reasoning-part">
    <button
      type="button"
      class="secondary"
      :aria-expanded="expanded"
      :aria-controls="contentId"
      @click="expanded = !expanded"
    >
      <span aria-hidden="true">{{ expanded ? '▾' : '▸' }}</span>
      思考过程
    </button>
    <div v-show="expanded" :id="contentId" class="reasoning-text">{{ text }}</div>
  </div>
</template>

<style scoped>
.reasoning-text {
  margin: 6px 0 12px;
  padding-inline-start: 12px;
  border-inline-start: 1px solid var(--hairline);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
</style>
