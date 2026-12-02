<script setup lang="ts">
import { Eye, EyeOff, Plus, Trash2 } from 'lucide-vue-next'
import { ref } from 'vue'
import type { StringMap } from '../types'

const props = withDefaults(defineProps<{
  label: string
  secret?: boolean
}>(), { secret: false })

const entries = defineModel<StringMap>({ required: true })
const newKey = ref('')
const error = ref('')
const isRevealed = ref(false)

function addEntry() {
  const key = newKey.value.trim()
  if (!key) {
    error.value = '请输入名称。'
    return
  }
  if (Object.hasOwn(entries.value, key)) {
    error.value = '该名称已存在。'
    return
  }

  entries.value = { ...entries.value, [key]: '' }
  newKey.value = ''
  error.value = ''
}

function removeEntry(key: string) {
  const remainingEntries = { ...entries.value }
  delete remainingEntries[key]
  entries.value = remainingEntries
}
</script>

<template>
  <div class="record-editor">
    <button
      v-if="props.secret && Object.keys(entries).length"
      type="button"
      class="button subtle small reveal-values"
      :aria-pressed="isRevealed"
      @click="isRevealed = !isRevealed"
    >
      <component :is="isRevealed ? EyeOff : Eye" :size="15" />{{ isRevealed ? '隐藏值' : '显示值' }}
    </button>
    <div class="record-line" v-for="(value, key) in entries" :key="key">
      <code :title="key">{{ key }}</code>
      <input
        :type="props.secret && !isRevealed ? 'password' : 'text'"
        :aria-label="`${props.label} ${key}`"
        :value="value"
        autocomplete="off"
        spellcheck="false"
        @input="entries = { ...entries, [key]: ($event.target as HTMLInputElement).value }"
      />
      <button type="button" class="icon-button danger" :aria-label="`移除 ${key}`" @click="removeEntry(key)">
        <Trash2 :size="15" />
      </button>
    </div>
    <div class="record-line new-record">
      <input v-model="newKey" :aria-label="`新${props.label}名称`" placeholder="新名称" @keydown.enter.prevent="addEntry" />
      <button type="button" class="button subtle small" @click="addEntry"><Plus :size="15" />添加</button>
    </div>
    <p v-if="error" class="inline-error" role="alert">{{ error }}</p>
  </div>
</template>
