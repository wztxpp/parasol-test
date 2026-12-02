<script setup lang="ts">
import { ArrowDown, ArrowDownLeft, ArrowUp, Braces, Cable, GitBranch, Plus, Trash2 } from 'lucide-vue-next'
import { computed, ref, watch } from 'vue'
import type { Endpoint, InputBinding, TestCase, TestNode } from '../types'
import ScriptList from './ScriptList.vue'

const props = defineProps<{ testCase: TestCase; endpoints: Endpoint[] }>()
const activeNodeId = ref('')
const actionError = ref('')

const activeNode = computed(() => props.testCase.nodes.find((node) => node.id === activeNodeId.value))
const previousNodes = computed(() => {
  const activeIndex = props.testCase.nodes.findIndex((node) => node.id === activeNodeId.value)
  return props.testCase.nodes.slice(0, Math.max(activeIndex, 0))
})
const sourceNodes = computed(() => previousNodes.value.filter((node) => node.exports.length > 0))

watch(() => props.testCase.id, () => {
  activeNodeId.value = props.testCase.nodes[0]?.id ?? ''
  actionError.value = ''
}, { immediate: true })

watch(() => props.testCase.nodes, (nodes) => {
  if (!nodes.some((node) => node.id === activeNodeId.value)) {
    activeNodeId.value = nodes[0]?.id ?? ''
  }
})

function addNode() {
  const endpoint = props.endpoints[0]
  if (!endpoint) {
    return
  }
  const newNode: TestNode = {
    id: crypto.randomUUID(),
    name: endpoint.name,
    endpointId: endpoint.id,
    expectedStatus: 200,
    before: [],
    after: [],
    exports: [],
    inputs: [],
  }
  props.testCase.nodes.push(newNode)
  activeNodeId.value = newNode.id
  actionError.value = ''
}

function moveNode(index: number, offset: number) {
  const movedNodes = [...props.testCase.nodes]
  const nextIndex = index + offset
  const node = movedNodes[index]
  const neighbor = movedNodes[nextIndex]
  if (!node || !neighbor) {
    return
  }

  movedNodes[index] = neighbor
  movedNodes[nextIndex] = node
  // 显式连线只能引用已执行的节点，移动不会偷偷删除依赖。
  const positionById = new Map(movedNodes.map((item, position) => [item.id, position]))
  const hasBackwardLink = movedNodes.some((item, position) =>
    item.inputs.some((input) => (positionById.get(input.sourceNodeId) ?? Infinity) >= position),
  )
  if (hasBackwardLink) {
    actionError.value = '移动后会引用尚未执行的节点。请先调整相关参数连接。'
    return
  }

  props.testCase.nodes = movedNodes
  actionError.value = ''
}

function removeNode(node: TestNode) {
  if (props.testCase.nodes.some((candidate) => candidate.inputs.some((input) => input.sourceNodeId === node.id))) {
    actionError.value = '其他节点正在使用这个节点的输出，请先移除这些连接。'
    return
  }

  props.testCase.nodes = props.testCase.nodes.filter((candidate) => candidate.id !== node.id)
  activeNodeId.value = props.testCase.nodes[0]?.id ?? ''
  actionError.value = ''
}

function addInput(node: TestNode) {
  const firstSource = sourceNodes.value[0]
  const firstExport = firstSource?.exports[0]
  if (!firstSource || !firstExport) {
    return
  }

  node.inputs.push({
    sourceNodeId: firstSource.id,
    sourceKey: firstExport.key,
    targetKey: firstExport.key,
  })
}

function changeSource(input: InputBinding, sourceNodeId: string) {
  input.sourceNodeId = sourceNodeId
  input.sourceKey = sourceNodes.value.find((node) => node.id === sourceNodeId)?.exports[0]?.key ?? ''
}

function canRemoveExport(node: TestNode, key: string) {
  return !props.testCase.nodes.some((candidate) =>
    candidate.inputs.some((input) => input.sourceNodeId === node.id && input.sourceKey === key),
  )
}

function renameExport(node: TestNode, exportIndex: number, event: Event) {
  const field = event.target as HTMLInputElement
  const binding = node.exports[exportIndex]
  if (!binding) {
    return
  }
  const newKey = field.value
  const duplicateKey = node.exports.some((output, index) => index !== exportIndex && output.key === newKey)
  if (duplicateKey) {
    field.value = binding.key
    actionError.value = '同一节点的输出名称不能重复。'
    return
  }

  // 已连线的输出改名时，同时修改显式引用，不改调用方自己的变量别名。
  for (const candidate of props.testCase.nodes) {
    for (const input of candidate.inputs) {
      if (input.sourceNodeId === node.id && input.sourceKey === binding.key) {
        input.sourceKey = newKey
      }
    }
  }
  binding.key = newKey
  actionError.value = ''
}
</script>

<template>
  <div class="editor-body">
    <label class="field">用例名称<input v-model="props.testCase.name" placeholder="例如：登录并查询资料" /></label>
    <section class="chain-board" aria-label="调用链顺序">
      <div class="section-heading">
        <div><GitBranch :size="17" /><strong>调用链</strong><span class="count">{{ props.testCase.nodes.length }}</span></div>
        <button type="button" class="button small" :disabled="!props.endpoints.length" @click="addNode">
          <Plus :size="16" />添加节点
        </button>
      </div>
      <p v-if="!props.testCase.nodes.length" class="muted compact-empty">
        {{ props.endpoints.length ? '添加第一个节点，选择它要调用的接口。' : '请先在「接口定义」添加至少一个接口。' }}
      </p>
      <div v-else class="chain-track">
        <div v-for="(node, index) in props.testCase.nodes" :key="node.id" class="chain-segment">
          <div class="chain-card" :class="{ selected: activeNodeId === node.id }">
            <button type="button" class="chain-select" :aria-pressed="activeNodeId === node.id" @click="activeNodeId = node.id; actionError = ''">
              <span class="chain-number">{{ String(index + 1).padStart(2, '0') }}</span>
              <span><strong>{{ node.name || '未命名节点' }}</strong><small>{{ props.endpoints.find((endpoint) => endpoint.id === node.endpointId)?.method ?? '未知接口' }} · {{ node.expectedStatus }}</small></span>
              <span v-if="node.inputs.length" class="chip"><Cable :size="12" />{{ node.inputs.length }} 连接</span>
            </button>
            <div class="chain-tools">
              <button type="button" class="icon-button" :disabled="index === 0" :aria-label="`上移 ${node.name}`" @click="moveNode(index, -1)"><ArrowUp :size="15" /></button>
              <button type="button" class="icon-button" :disabled="index === props.testCase.nodes.length - 1" :aria-label="`下移 ${node.name}`" @click="moveNode(index, 1)"><ArrowDown :size="15" /></button>
            </div>
          </div>
          <div v-if="index !== props.testCase.nodes.length - 1" class="chain-connector"><ArrowDown :size="16" aria-hidden="true" /></div>
        </div>
      </div>
    </section>
    <p v-if="actionError" class="inline-error" role="alert">{{ actionError }}</p>

    <section v-if="activeNode" :key="activeNode.id" class="node-detail">
      <div class="section-heading">
        <div><Braces :size="17" /><strong>节点设置 · {{ activeNode.name }}</strong></div>
        <button type="button" class="button subtle small danger" @click="removeNode(activeNode)"><Trash2 :size="15" />移除节点</button>
      </div>
      <div class="form-grid three">
        <label class="field">节点名称<input v-model="activeNode.name" /></label>
        <label class="field">调用接口
          <select v-model="activeNode.endpointId">
            <option v-for="endpoint in props.endpoints" :key="endpoint.id" :value="endpoint.id">{{ endpoint.method }} · {{ endpoint.name }}</option>
          </select>
        </label>
        <label class="field">预期 HTTP 状态码<input v-model.number="activeNode.expectedStatus" type="number" min="100" max="599" step="1" /></label>
      </div>

      <div class="edit-section">
        <div class="section-heading">
          <div><Cable :size="16" /><strong>输入连接</strong></div>
          <button type="button" class="button subtle small" :disabled="!sourceNodes.length" @click="addInput(activeNode)"><Plus :size="15" />连接参数</button>
        </div>
        <p class="muted">选择前序节点的输出并设置别名。当前节点可通过 <code>${别名}</code> 使用。</p>
        <p v-if="!sourceNodes.length" class="muted compact-empty">前序节点尚无可连接的响应输出。</p>
        <div class="binding-row input-binding" v-for="(input, index) in activeNode.inputs" :key="index">
          <label class="field">来源节点
            <select :value="input.sourceNodeId" @change="changeSource(input, ($event.target as HTMLSelectElement).value)">
              <option v-for="node in sourceNodes" :key="node.id" :value="node.id">{{ node.name }}</option>
            </select>
          </label>
          <label class="field">来源属性
            <select v-model="input.sourceKey">
              <option v-for="output in sourceNodes.find((node) => node.id === input.sourceNodeId)?.exports" :key="output.key" :value="output.key">{{ output.key }}</option>
            </select>
          </label>
          <ArrowDownLeft :size="17" class="binding-arrow" aria-hidden="true" />
          <label class="field">变量别名<input v-model="input.targetKey" placeholder="profileId" spellcheck="false" /></label>
          <button type="button" class="icon-button danger" :aria-label="`移除连接 ${index + 1}`" @click="activeNode.inputs.splice(index, 1)"><Trash2 :size="15" /></button>
        </div>
      </div>

      <div class="edit-section">
        <div class="section-heading">
          <div><Braces :size="16" /><strong>响应输出</strong></div>
          <button type="button" class="button subtle small" @click="activeNode.exports.push({ path: '', key: '' })"><Plus :size="15" />提取属性</button>
        </div>
        <p class="muted">用 JSON Pointer 取值，例如 <code>/data/id</code>。空指针代表整个响应。</p>
        <div class="binding-row" v-for="(output, index) in activeNode.exports" :key="index">
          <label class="field">JSON Pointer<input v-model="output.path" placeholder="/data/id" spellcheck="false" /></label>
          <label class="field">输出名称<input :value="output.key" placeholder="userId" spellcheck="false" @change="renameExport(activeNode, index, $event)" /></label>
          <button type="button" class="icon-button danger" :aria-label="`删除输出 ${index + 1}`" :disabled="!canRemoveExport(activeNode, output.key)" title="已连接的输出须先移除连接" @click="activeNode.exports.splice(index, 1)"><Trash2 :size="15" /></button>
        </div>
      </div>

      <div class="edit-section hooks">
        <div><h3>请求前脚本</h3><ScriptList v-model="activeNode.before" phase="before" /></div>
        <div><h3>响应后脚本</h3><ScriptList v-model="activeNode.after" phase="after" /></div>
      </div>
    </section>
  </div>
</template>
