<script setup lang="ts">
import { computed, ref } from 'vue'

const props = defineProps<{
  id: string
  name: string
  label: string
  autocomplete: 'current-password' | 'new-password'
  enterkeyhint: 'next' | 'go'
  describedBy?: string
  disabled: boolean
}>()
const password = defineModel<string>({ required: true })
const visible = ref(false)
const toggleLabel = computed(() => `${visible.value ? '隐藏' : '显示'}${props.label}`)
</script>

<template>
  <div class="auth-field">
    <label :for="id">{{ label }}</label>
    <div class="password-input">
      <input
        :id="id"
        v-model="password"
        :name="name"
        :type="visible ? 'text' : 'password'"
        :autocomplete="autocomplete"
        autocapitalize="none"
        autocorrect="off"
        :spellcheck="false"
        :enterkeyhint="enterkeyhint"
        :aria-describedby="describedBy"
        required
        :disabled="disabled"
      />
      <button
        type="button"
        class="secondary password-toggle"
        :aria-label="toggleLabel"
        :title="toggleLabel"
        :aria-controls="id"
        :disabled="disabled"
        @click="visible = !visible"
      >
        <img
          :src="visible ? '/assets/icons/eye-off.svg' : '/assets/icons/eye.svg'"
          alt=""
          width="20"
          height="20"
        />
      </button>
    </div>
    <slot></slot>
  </div>
</template>
