<script setup lang="ts">
import { Plus, Trash2 } from 'lucide-vue-next'
import type { Script, ScriptOperation } from '../types'

const props = defineProps<{ phase: 'before' | 'after' }>()
const scripts = defineModel<Script[]>({ required: true })

const operationLabels: Record<ScriptOperation, string> = {
  addHeader: '添加请求头',
  removeHeader: '移除请求头',
  addContextEntry: '写入上下文',
  assertEquals: '断言等于',
}

const availableOperations: Record<'before' | 'after', ScriptOperation[]> = {
  before: ['addHeader', 'removeHeader', 'addContextEntry', 'assertEquals'],
  after: ['addContextEntry', 'assertEquals'],
}

function addScript() {
  scripts.value.push({ op: 'addContextEntry', key: '', value: '' })
}
</script>

<template>
  <div class="script-list">
    <div v-if="!scripts.length" class="muted compact-empty">未设置脚本</div>
    <div v-for="(script, index) in scripts" :key="index" class="script-row">
      <select v-model="script.op" :aria-label="`脚本 ${index + 1} 操作`">
        <option v-for="op in availableOperations[props.phase]" :key="op" :value="op">
          {{ operationLabels[op] }}
        </option>
      </select>
      <input v-model="script.key" :aria-label="`脚本 ${index + 1} 键`" placeholder="名称" spellcheck="false" />
      <input
        v-model="script.value"
        :disabled="script.op === 'removeHeader'"
        :aria-label="`脚本 ${index + 1} 值`"
        placeholder="值或 ${attr}"
        spellcheck="false"
      />
      <button type="button" class="icon-button danger" :aria-label="`删除脚本 ${index + 1}`" @click="scripts.splice(index, 1)">
        <Trash2 :size="15" />
      </button>
    </div>
    <button type="button" class="button subtle small" @click="addScript"><Plus :size="15" />添加脚本</button>
  </div>
</template>
