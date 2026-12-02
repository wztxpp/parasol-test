<script setup lang="ts">
import { Activity, Cable, ChevronDown, GitBranch, Layers3, Pencil, Play, Plus, RefreshCw, Search, X } from 'lucide-vue-next'
import { computed, ref, watch } from 'vue'
import type { Project, Run, TestInstance, WorkspaceTab } from '../types'
import { formatRunTime, statusLabel } from '../types'

const props = defineProps<{
  project: Project
  tab: WorkspaceTab
  latestRuns: Run[]
  latestLoading: boolean
  editable: boolean
  runnable: boolean
  launchingInstanceId: string
}>()

const emit = defineEmits<{
  add: []
  edit: [id: string]
  run: [instance: TestInstance]
  history: [instanceId: string]
  details: [run: Run]
  refresh: []
}>()

const titles: Record<WorkspaceTab, { title: string; singular: string; summary: string; empty: string }> = {
  endpoints: {
    title: '接口定义列表',
    singular: '接口',
    summary: '管理本项目可供多个测试用例复用的请求定义。',
    empty: '定义第一个请求，再将它加入调用链。',
  },
  testCases: {
    title: '测试用例列表',
    singular: '用例',
    summary: '每个测试用例是一条可被多个实例引用的调用链。',
    empty: '创建用例，在链路中添加、连接和排序测试节点。',
  },
  instances: {
    title: '测试实例列表',
    singular: '实例',
    summary: '在实例上运行调用链，查看最近结果或展开历次运行。',
    empty: '创建实例，将一个用例绑定到基础地址、节点间隔和上下文变量。',
  },
}

const projectIcons = { endpoints: Cable, testCases: GitBranch, instances: Layers3 }
const search = ref('')
const entityTitle = computed(() => titles[props.tab])
const searchText = computed(() => search.value.trim().toLowerCase())
const hasTestCases = computed(() => props.project.testCases.length > 0)
const emptyMessage = computed(() => {
  if (searchText.value) {
    return '换个关键词，或者清空搜索看全部。'
  }
  if (props.tab === 'instances' && !hasTestCases.value) {
    return '请先到「测试用例」创建一条调用链。'
  }
  return entityTitle.value.empty
})
const canAdd = computed(() => props.editable && (props.tab !== 'instances' || hasTestCases.value))

watch([() => props.project.id, () => props.tab], () => {
  search.value = ''
})

function matchesSearch(...fields: string[]) {
  return !searchText.value || fields.some((field) => field.toLowerCase().includes(searchText.value))
}

const endpoints = computed(() => props.project.endpoints.filter((endpoint) =>
  matchesSearch(endpoint.name, endpoint.method, endpoint.path),
))

const testCases = computed(() => props.project.testCases.filter((testCase) => matchesSearch(testCase.name)))
const testCaseById = computed(() => new Map(props.project.testCases.map((testCase) => [testCase.id, testCase])))
const instances = computed(() => props.project.instances.filter((instance) =>
  matchesSearch(instance.name, instance.baseUrl, testCaseById.value.get(instance.testCaseId)?.name ?? ''),
))

const recentByInstance = computed(() => new Map(props.latestRuns.map((run) => [run.instanceId, run])))
const instanceRows = computed(() => instances.value.map((instance) => ({
  instance,
  latestRun: recentByInstance.value.get(instance.id),
})))
const removedInstances = computed(() => {
  const activeIds = new Set(props.project.instances.map((instance) => instance.id))
  return props.latestRuns.filter((run) => !activeIds.has(run.instanceId))
})

const resultCount = computed(() => {
  if (props.tab === 'endpoints') {
    return endpoints.value.length
  }
  if (props.tab === 'testCases') {
    return testCases.value.length
  }
  return instances.value.length
})

// 引用数只取本项目已载入的调用链与实例，不向服务端发额外查询。
const endpointUsage = computed(() => {
  const references = new Map<string, number>()
  for (const testCase of props.project.testCases) {
    for (const node of testCase.nodes) {
      references.set(node.endpointId, (references.get(node.endpointId) ?? 0) + 1)
    }
  }
  return references
})

const caseUsage = computed(() => {
  const references = new Map<string, number>()
  for (const instance of props.project.instances) {
    references.set(instance.testCaseId, (references.get(instance.testCaseId) ?? 0) + 1)
  }
  return references
})
</script>

<template>
  <section class="panel entry-panel" :aria-label="entityTitle.title">
    <div class="panel-heading entry-heading">
      <div class="entry-title">
        <span class="entry-icon"><component :is="projectIcons[props.tab]" :size="19" /></span>
        <div><h2>{{ entityTitle.title }}</h2><p>{{ entityTitle.summary }}</p></div>
      </div>
      <button type="button" class="button primary small" :disabled="!canAdd" @click="emit('add')">
        <Plus :size="16" />新建{{ entityTitle.singular }}
      </button>
    </div>

    <div class="entry-toolbar">
      <label class="entry-search">
        <Search :size="16" aria-hidden="true" />
        <input v-model="search" type="search" :aria-label="'搜索' + entityTitle.singular" :placeholder="'搜索' + entityTitle.singular" />
        <button v-if="search" type="button" class="icon-button" aria-label="清空搜索" @click="search = ''"><X :size="14" /></button>
      </label>
      <span class="muted">显示 {{ resultCount }} / {{ props.project[props.tab].length }} 条</span>
      <button
        v-if="props.tab === 'instances'"
        type="button"
        class="button subtle small refresh-instances"
        :disabled="props.latestLoading"
        @click="emit('refresh')"
      ><RefreshCw :size="15" />{{ props.latestLoading ? '读取中' : '刷新状态' }}</button>
    </div>

    <div v-if="!resultCount" class="empty-panel entry-empty">
      <component :is="projectIcons[props.tab]" :size="27" />
      <h3>{{ searchText ? '没有匹配结果' : '还没有' + entityTitle.singular }}</h3>
      <p class="muted">{{ emptyMessage }}</p>
    </div>

    <div v-else class="entry-tables">
      <table v-if="props.tab === 'endpoints'" class="entry-table">
        <caption class="sr-only">项目接口定义</caption>
        <thead><tr><th scope="col">接口名称</th><th scope="col">方法 / 路径</th><th scope="col">引用节点</th><th scope="col">操作</th></tr></thead>
        <tbody>
          <tr v-for="endpoint in endpoints" :key="endpoint.id">
            <th scope="row">{{ endpoint.name || '未命名接口' }}</th>
            <td><span class="method" :class="endpoint.method.toLowerCase()">{{ endpoint.method }}</span> <code>{{ endpoint.path }}</code></td>
            <td>{{ endpointUsage.get(endpoint.id) ?? 0 }} 个</td>
            <td class="entry-actions"><button type="button" class="button subtle small" :disabled="!props.editable" @click="emit('edit', endpoint.id)"><Pencil :size="14" />编辑</button></td>
          </tr>
        </tbody>
      </table>

      <table v-else-if="props.tab === 'testCases'" class="entry-table">
        <caption class="sr-only">项目测试用例</caption>
        <thead><tr><th scope="col">用例名称</th><th scope="col">节点</th><th scope="col">关联实例</th><th scope="col">操作</th></tr></thead>
        <tbody>
          <tr v-for="testCase in testCases" :key="testCase.id">
            <th scope="row">{{ testCase.name || '未命名用例' }}</th>
            <td>{{ testCase.nodes.length }} 个</td>
            <td>{{ caseUsage.get(testCase.id) ?? 0 }} 个</td>
            <td class="entry-actions"><button type="button" class="button subtle small" :disabled="!props.editable" @click="emit('edit', testCase.id)"><Pencil :size="14" />编辑调用链</button></td>
          </tr>
        </tbody>
      </table>

      <table v-else class="entry-table instance-table">
        <caption class="sr-only">项目测试实例及最近运行</caption>
        <thead><tr><th scope="col">实例名称</th><th scope="col">测试用例 / 基础地址</th><th scope="col">节点间隔</th><th scope="col">最近运行</th><th scope="col">操作</th></tr></thead>
        <tbody>
          <tr v-for="{ instance, latestRun } in instanceRows" :key="instance.id">
            <th scope="row">{{ instance.name || '未命名实例' }}</th>
            <td>
              <span>{{ testCaseById.get(instance.testCaseId)?.name ?? '关联用例不存在' }}</span>
              <code class="entry-secondary">{{ instance.baseUrl || '未填写地址' }}</code>
            </td>
            <td>{{ instance.intervalMs }} ms</td>
            <td>
              <button
                v-if="latestRun"
                type="button"
                class="latest-run-link"
                :aria-label="`查看 ${instance.name} 最近运行：${statusLabel[latestRun.status]}，${formatRunTime(latestRun.startedAt)}`"
                @click="emit('details', latestRun)"
              >
                <span class="status-pill" :class="latestRun.status.toLowerCase()">{{ statusLabel[latestRun.status] }}</span>
                <small>{{ formatRunTime(latestRun.startedAt) }}</small>
              </button>
              <span v-else class="muted">{{ props.latestLoading ? '读取中…' : '暂无运行' }}</span>
            </td>
            <td>
              <div class="entry-actions">
                <button type="button" class="button primary small" :disabled="!props.runnable" :aria-label="`运行 ${instance.name}`" @click="emit('run', instance)">
                  <Play :size="14" />{{ props.launchingInstanceId === instance.id ? '启动中' : '运行' }}
                </button>
                <button type="button" class="button subtle small" :aria-label="`查看 ${instance.name} 历史`" @click="emit('history', instance.id)"><Activity :size="14" />历史</button>
                <button type="button" class="button subtle small" :disabled="!props.editable" :aria-label="`编辑 ${instance.name}`" @click="emit('edit', instance.id)"><Pencil :size="14" />编辑</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <details v-if="props.tab === 'instances' && removedInstances.length" class="removed-instances">
      <summary><ChevronDown :size="15" />已移除实例的历史（{{ removedInstances.length }}）</summary>
      <div v-for="run in removedInstances" :key="run.instanceId" class="removed-instance">
        <span><strong>{{ run.instanceName }}</strong><small>{{ formatRunTime(run.startedAt) }}</small></span>
        <button type="button" class="button subtle small" @click="emit('history', run.instanceId)">查看历史</button>
      </div>
    </details>
  </section>
</template>
