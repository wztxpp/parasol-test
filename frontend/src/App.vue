<script setup lang="ts">
import {
  Activity, ArrowLeft, ArrowRight, Cable, Check, ChevronDown, CircleAlert, FlaskConical,
  FolderKanban, GitBranch, Layers3, Pencil, Play, Plus, Radio, RefreshCw, Save, Trash2, Workflow, X,
} from 'lucide-vue-next'
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ApiError, api } from './api'
import ChainEditor from './components/ChainEditor.vue'
import RecordEditor from './components/RecordEditor.vue'
import RunTimeline from './components/RunTimeline.vue'
import type { Endpoint, Project, Run, TestCase, TestInstance } from './types'
import { statusLabel } from './types'

type WorkspaceTab = 'endpoints' | 'testCases' | 'instances' | 'runs'

const tabs = [
  { id: 'endpoints', label: '接口定义', icon: Cable },
  { id: 'testCases', label: '测试用例', icon: GitBranch },
  { id: 'instances', label: '测试实例', icon: Layers3 },
  { id: 'runs', label: '运行记录', icon: Activity },
] as const
const methods = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS']

const projects = ref<Project[]>([])
const draft = ref<Project>()
const selectedTab = ref<WorkspaceTab>('endpoints')
const selectedItemId = ref('')
const selectedRun = ref<Run>()
const history = ref<Run[]>([])
const isLoading = ref(true)
const isWriting = ref(false)
const isCreating = ref(false)
const isRenaming = ref(false)
const proposedName = ref('')
const isRunning = ref(false)
const isHistoryLoading = ref(false)
const createName = ref('')
const createDialog = ref<HTMLDialogElement>()
const error = ref('')
const pollError = ref('')
const notice = ref('')
let activePoll: AbortController | undefined
let pollTimer: number | undefined
let historyRequest = 0

const savedProject = computed(() => projects.value.find((project) => project.id === draft.value?.id))
const dirty = computed(() => JSON.stringify(draft.value) !== JSON.stringify(savedProject.value))
const mayRun = computed(() => !dirty.value && !isRunning.value && !isWriting.value)
const activeEndpoint = computed(() => draft.value?.endpoints.find((endpoint) => endpoint.id === selectedItemId.value))
const activeCase = computed(() => draft.value?.testCases.find((testCase) => testCase.id === selectedItemId.value))
const activeInstance = computed(() => draft.value?.instances.find((instance) => instance.id === selectedItemId.value))
const currentItems = computed(() => {
  if (!draft.value || selectedTab.value === 'runs') {
    return []
  }
  return draft.value[selectedTab.value]
})

function explainFailure(failure: unknown) {
  if (failure instanceof ApiError && failure.status === 409) {
    return '这份项目已被其他页面更新。当前修改未覆盖服务器数据，请先保留要合并的内容后再重新加载。'
  }
  if (failure instanceof ApiError) {
    return failure.message
  }
  return '无法连接测试服务。请确认 Spring Boot 已启动后重试。'
}

async function loadProjects() {
  isLoading.value = true
  error.value = ''
  try {
    projects.value = await api.projects()
    const firstProject = projects.value[0]
    if (firstProject && !draft.value) {
      selectProject(firstProject)
    }
  } catch (failure) {
    error.value = explainFailure(failure)
  } finally {
    isLoading.value = false
  }
}

function stopPolling() {
  if (pollTimer !== undefined) {
    window.clearTimeout(pollTimer)
    pollTimer = undefined
  }
  activePoll?.abort()
  activePoll = undefined
}

function selectProject(project: Project, tab: WorkspaceTab = 'endpoints') {
  if (dirty.value) {
    error.value = '请先保存或放弃当前修改，再切换项目。'
    return
  }

  // 项目配置与编辑草稿分开，只有保存成功才替换快照。
  stopPolling()
  selectedRun.value = undefined
  history.value = []
  pollError.value = ''
  error.value = ''
  notice.value = ''
  isRenaming.value = false
  draft.value = JSON.parse(JSON.stringify(project)) as Project
  selectTab(tab)
}

function selectTab(tab: WorkspaceTab) {
  selectedTab.value = tab
  selectedItemId.value = currentItems.value[0]?.id ?? ''
}

async function createProject(demo = false) {
  if (dirty.value) {
    error.value = '请先保存或放弃当前修改，再新建项目。'
    return
  }
  const name = createName.value.trim()
  if (!demo && !name) {
    error.value = '请输入项目名称。'
    return
  }

  isWriting.value = true
  error.value = ''
  try {
    const project = await (demo ? api.createDemo() : api.createProject(name))
    projects.value.unshift(project)
    selectProject(project, demo ? 'instances' : 'endpoints')
    isCreating.value = false
    createName.value = ''
    notice.value = demo ? '示例项目已创建。选择实例即可运行示例调用链。' : '项目已创建。'
  } catch (failure) {
    error.value = explainFailure(failure)
  } finally {
    isWriting.value = false
  }
}

async function saveProject() {
  if (!draft.value || !dirty.value) {
    return
  }

  error.value = ''
  notice.value = ''
  isWriting.value = true
  try {
    const saved = await api.saveProject(draft.value)
    projects.value = projects.value.map((project) => project.id === saved.id ? saved : project)
    draft.value = structuredClone(saved)
    notice.value = '项目已保存。'
  } catch (failure) {
    error.value = explainFailure(failure)
  } finally {
    isWriting.value = false
  }
}

function beginRename() {
  if (!draft.value) {
    return
  }
  proposedName.value = draft.value.name
  isRenaming.value = true
}

function applyRename() {
  const project = draft.value
  const name = proposedName.value.trim()
  if (!project || !name) {
    return
  }

  project.name = name
  isRenaming.value = false
}

function discardChanges() {
  if (!savedProject.value) {
    return
  }
  const saved: Project = JSON.parse(JSON.stringify(savedProject.value))
  // 放弃修改不触碰服务器，也不丢弃已经启动的运行任务。
  draft.value = saved
  selectedItemId.value = currentItems.value[0]?.id ?? ''
  error.value = ''
  notice.value = '未保存的修改已放弃。'
}

function addItem() {
  const project = draft.value
  if (!project) {
    return
  }

  const id = crypto.randomUUID()
  if (selectedTab.value === 'endpoints') {
    const endpoint: Endpoint = { id, name: '新接口', method: 'GET', path: '/', headers: {}, body: '' }
    project.endpoints.push(endpoint)
  } else if (selectedTab.value === 'testCases') {
    const testCase: TestCase = { id, name: '新测试用例', nodes: [] }
    project.testCases.push(testCase)
  } else if (selectedTab.value === 'instances') {
    const testCase = project.testCases[0]
    if (!testCase) {
      error.value = '请先创建一个测试用例。'
      return
    }
    const instance: TestInstance = {
      id,
      name: '新测试实例',
      testCaseId: testCase.id,
      baseUrl: '',
      intervalMs: 500,
      variables: {},
    }
    project.instances.push(instance)
  } else {
    return
  }

  error.value = ''
  selectedItemId.value = id
}

function removeItem() {
  const project = draft.value
  if (!project || selectedTab.value === 'runs') {
    return
  }
  const id = selectedItemId.value
  if (selectedTab.value === 'endpoints') {
    if (project.testCases.some((testCase) => testCase.nodes.some((node) => node.endpointId === id))) {
      error.value = '该接口仍被测试节点引用，请先修改这些节点。'
      return
    }
    project.endpoints = project.endpoints.filter((endpoint) => endpoint.id !== id)
  } else if (selectedTab.value === 'testCases') {
    if (project.instances.some((instance) => instance.testCaseId === id)) {
      error.value = '该用例仍被测试实例引用，请先调整实例配置。'
      return
    }
    project.testCases = project.testCases.filter((testCase) => testCase.id !== id)
  } else {
    project.instances = project.instances.filter((instance) => instance.id !== id)
  }

  error.value = ''
  selectedItemId.value = currentItems.value[0]?.id ?? ''
}

async function loadHistory() {
  const projectId = draft.value?.id
  if (!projectId) {
    return
  }

  const requestId = ++historyRequest
  isHistoryLoading.value = true
  try {
    const runs = await api.runs(projectId)
    if (draft.value?.id === projectId && requestId === historyRequest) {
      history.value = runs
    }
  } catch (failure) {
    if (draft.value?.id === projectId && requestId === historyRequest) {
      error.value = explainFailure(failure)
    }
  } finally {
    if (requestId === historyRequest) {
      isHistoryLoading.value = false
    }
  }
}

function watchRun(run: Run) {
  stopPolling()
  selectedRun.value = run
  pollError.value = ''
  if (run.status !== 'QUEUED' && run.status !== 'RUNNING') {
    return
  }

  const pollController = new AbortController()
  activePoll = pollController
  async function refresh() {
    try {
      const latest = await api.run(run.projectId, run.id, pollController.signal)
      if (pollController.signal.aborted) {
        return
      }
      selectedRun.value = latest
      if (latest.status === 'QUEUED' || latest.status === 'RUNNING') {
        // 响应结束后再约下一次轮询，避免慢响应被更老的状态覆盖。
        pollTimer = window.setTimeout(refresh, 300)
      } else {
        void loadHistory()
      }
    } catch (failure) {
      if (!pollController.signal.aborted) {
        pollError.value = explainFailure(failure)
      }
    }
  }

  void refresh()
}

async function startRun(instance: TestInstance) {
  if (!draft.value || !mayRun.value) {
    return
  }
  const projectId = draft.value.id
  isRunning.value = true
  error.value = ''
  try {
    const run = await api.startRun(projectId, instance.id)
    // 切换项目不会取消服务器任务；不把另一项目的运行详情带到当前页。
    if (draft.value?.id === projectId) {
      selectTab('runs')
      watchRun(run)
    }
  } catch (failure) {
    if (draft.value?.id === projectId) {
      error.value = explainFailure(failure)
    }
  } finally {
    isRunning.value = false
  }
}

function selectHistoryRun(run: Run) {
  watchRun(run)
}

function closeRun() {
  stopPolling()
  selectedRun.value = undefined
  pollError.value = ''
  void loadHistory()
}

function selectProjectFromMenu(event: Event) {
  const select = event.target as HTMLSelectElement
  const project = projects.value.find((item) => item.id === select.value)
  if (project) {
    selectProject(project)
  }
  select.value = draft.value?.id ?? ''
}

function formatTime(timestamp: string) {
  return new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'medium' }).format(new Date(timestamp))
}

watch(selectedTab, (tab) => {
  if (tab === 'runs') {
    void loadHistory()
  }
})

watch(isCreating, async (open) => {
  if (!open) {
    createDialog.value?.close()
    return
  }

  // 原生模态框让键盘焦点留在表单，并在关闭后返回触发按钮。
  await nextTick()
  if (isCreating.value && createDialog.value && !createDialog.value.open) {
    createDialog.value.showModal()
  }
})

function protectUnsavedDraft(event: BeforeUnloadEvent) {
  if (dirty.value) {
    event.preventDefault()
    event.returnValue = ''
  }
}

onMounted(() => {
  window.addEventListener('beforeunload', protectUnsavedDraft)
  void loadProjects()
})
onUnmounted(() => {
  stopPolling()
  window.removeEventListener('beforeunload', protectUnsavedDraft)
})
</script>

<template>
  <div class="app-shell">
    <aside class="sidebar">
      <a class="brand" href="/" aria-label="Parasol 首页">
        <span class="brand-mark"><Workflow :size="22" :stroke-width="2.4" /></span>
        <span><strong>Parasol</strong><small>API TEST STUDIO</small></span>
      </a>
      <div class="sidebar-projects">
        <div class="sidebar-label"><span>我的项目</span><button class="icon-button" type="button" title="新建项目" aria-label="新建项目" :disabled="isWriting" @click="isCreating = true"><Plus :size="18" /></button></div>
        <button
          v-for="project in projects"
          :key="project.id"
          type="button"
          class="sidebar-project"
          :class="{ active: draft?.id === project.id }"
          :disabled="isWriting"
          @click="project.id !== draft?.id && selectProject(project)"
        >
          <FolderKanban :size="17" /><span>{{ project.name }}</span>
        </button>
        <p v-if="!projects.length" class="sidebar-placeholder">还没有项目</p>
      </div>
      <div class="sidebar-footer">
        <button type="button" class="button demo-button" :disabled="isWriting || isLoading" @click="createProject(true)">
          <FlaskConical :size="16" />创建示例项目
        </button>
        <div class="local-badge"><span></span>本地测试工作台</div>
      </div>
    </aside>

    <main class="workspace">
      <header class="topbar">
        <div class="breadcrumbs"><span>工作台</span><span aria-hidden="true">/</span><strong>{{ savedProject?.name ?? '项目' }}</strong></div>
        <button type="button" class="mobile-new icon-button" title="新建项目" aria-label="新建项目" :disabled="isWriting" @click="isCreating = true"><Plus :size="18" /></button>
        <div v-if="draft" class="topbar-actions">
          <span v-if="dirty" class="unsaved"><i></i>未保存</span>
          <button v-if="dirty" type="button" class="button subtle small" :disabled="isWriting" @click="discardChanges">放弃修改</button>
          <button type="button" class="button primary small" :disabled="!dirty || isWriting" @click="saveProject"><Save :size="16" />保存项目</button>
        </div>
      </header>

      <div class="workspace-content">
        <div v-if="projects.length" class="mobile-projects">
          <FolderKanban :size="16" />
          <select aria-label="当前项目" :value="draft?.id" :disabled="isWriting" @change="selectProjectFromMenu">
            <option v-for="project in projects" :key="project.id" :value="project.id">{{ project.name }}</option>
          </select>
          <ChevronDown :size="14" aria-hidden="true" />
          <button type="button" class="icon-button" aria-label="创建示例项目" title="创建示例项目" :disabled="isWriting || isLoading" @click="createProject(true)"><FlaskConical :size="16" /></button>
        </div>
        <div v-if="error" class="notice error" role="alert">
          <CircleAlert :size="19" /><span>{{ error }}</span>
          <button type="button" class="icon-button" aria-label="关闭错误" @click="error = ''"><X :size="16" /></button>
        </div>
        <div v-if="notice" class="notice success" role="status">
          <Check :size="18" /><span>{{ notice }}</span>
          <button type="button" class="icon-button" aria-label="关闭提示" @click="notice = ''"><X :size="16" /></button>
        </div>

        <div v-if="isLoading" class="empty-panel"><Radio :size="30" /><h1>正在连接测试服务</h1></div>
        <section v-else-if="!draft" class="welcome">
          <div class="welcome-art" aria-hidden="true"><span></span><Workflow :size="77" :stroke-width="1.25" /></div>
          <p class="eyebrow">PARASOL · API TEST STUDIO</p>
          <h1>把接口连成测试链。</h1>
          <p>定义接口、编排节点并连接变量，在一个本地工作台验证整条业务流程。</p>
          <div class="welcome-actions">
            <button type="button" class="button primary" :disabled="isWriting" @click="isCreating = true"><Plus :size="17" />新建项目</button>
            <button type="button" class="button" :disabled="isWriting" @click="createProject(true)"><FlaskConical :size="17" />创建示例</button>
            <button v-if="error" type="button" class="button" @click="loadProjects"><RefreshCw :size="17" />重连服务</button>
          </div>
        </section>

        <template v-else>
          <section class="project-hero">
            <div>
              <p class="eyebrow"><span></span> PROJECT WORKSPACE</p>
              <form v-if="isRenaming" class="rename-project" @submit.prevent="applyRename" @keydown.escape="isRenaming = false">
                <input v-model="proposedName" aria-label="新的项目名称" required />
                <button type="submit" class="icon-button" aria-label="确认修改项目名称" :disabled="isWriting || !proposedName.trim()"><Check :size="17" /></button>
                <button type="button" class="icon-button" aria-label="取消修改项目名称" @click="isRenaming = false"><X :size="16" /></button>
              </form>
              <div v-else class="project-name">
                <h1>{{ draft.name || '未命名项目' }}</h1>
                <button type="button" class="icon-button" aria-label="重命名项目" title="重命名项目" :disabled="isWriting" @click="beginRename"><Pencil :size="16" /></button>
              </div>
              <p>设计接口、连接参数，按实例验证整条调用链。</p>
            </div>
            <div class="hero-stats">
              <div><strong>{{ draft.endpoints.length }}</strong><small>接口</small></div>
              <div><strong>{{ draft.testCases.length }}</strong><small>用例</small></div>
              <div><strong>{{ draft.instances.length }}</strong><small>实例</small></div>
            </div>
          </section>

          <nav class="workspace-nav" aria-label="项目功能">
            <button
              v-for="tab in tabs"
              :key="tab.id"
              type="button"
              :class="{ current: selectedTab === tab.id }"
              :aria-current="selectedTab === tab.id ? 'page' : undefined"
              @click="selectTab(tab.id)"
            ><component :is="tab.icon" :size="17" />{{ tab.label }}</button>
          </nav>

          <template v-if="selectedTab === 'runs'">
            <div v-if="selectedRun" class="panel run-detail-panel">
              <div class="panel-heading">
                <button type="button" class="button subtle small" @click="closeRun"><ArrowLeft :size="16" />返回运行记录</button>
                <span class="mono muted">{{ selectedRun.id.slice(0, 8) }}</span>
              </div>
              <div v-if="pollError" class="notice error" role="alert">
                <CircleAlert :size="18" /><span>{{ pollError }}</span>
                <button type="button" class="button small" @click="watchRun(selectedRun)">恢复更新</button>
              </div>
              <RunTimeline :run="selectedRun" />
            </div>
            <section v-else class="panel">
              <div class="panel-heading">
                <h2>运行记录</h2>
                <button type="button" class="button subtle small" :disabled="isHistoryLoading" @click="loadHistory"><RefreshCw :size="17" />刷新</button>
              </div>
              <p v-if="!history.length" class="muted compact-empty">{{ isHistoryLoading ? '正在加载记录…' : '尚无运行记录。可从「测试实例」发起第一次运行。' }}</p>
              <button v-for="run in history" :key="run.id" type="button" class="history-row" @click="selectHistoryRun(run)">
                <span class="history-icon"><Activity :size="18" /></span>
                <span><strong>{{ run.instanceName }}</strong><small>{{ formatTime(run.startedAt) }}</small></span>
                <span class="status-pill" :class="run.status.toLowerCase()">{{ statusLabel[run.status] }}</span>
                <ArrowRight :size="17" />
              </button>
            </section>
          </template>

          <fieldset v-else class="panel studio" :disabled="isWriting">
            <aside class="item-list">
              <div class="panel-heading">
                <h2>{{ tabs.find((tab) => tab.id === selectedTab)?.label }}</h2>
                <button type="button" class="icon-button add-item" aria-label="添加" @click="addItem"><Plus :size="18" /></button>
              </div>
              <button
                v-for="item in currentItems"
                :key="item.id"
                type="button"
                :class="{ active: selectedItemId === item.id }"
                :aria-pressed="selectedItemId === item.id"
                class="item-button"
                @click="selectedItemId = item.id; error = ''"
              >
                <span v-if="'method' in item" class="method" :class="item.method.toLowerCase()">{{ item.method }}</span>
                <GitBranch v-else-if="'nodes' in item" :size="16" />
                <Layers3 v-else :size="16" />
                <strong>{{ item.name || '未命名' }}</strong>
              </button>
              <p v-if="!currentItems.length" class="muted compact-empty">暂无条目</p>
            </aside>
            <div class="detail">
              <template v-if="activeEndpoint && selectedTab === 'endpoints'">
                <div class="panel-heading">
                  <h2>接口定义</h2><button type="button" class="button subtle small danger" @click="removeItem"><Trash2 :size="16" />移除</button>
                </div>
                <div :key="activeEndpoint.id" class="editor-body">
                  <label class="field">接口名称<input v-model="activeEndpoint.name" placeholder="获取用户资料" /></label>
                  <div class="form-grid request-line">
                    <label class="field">请求方法<select v-model="activeEndpoint.method">
                      <option v-for="method in methods" :key="method">{{ method }}</option>
                    </select></label>
                    <label class="field">路径<input v-model="activeEndpoint.path" class="mono" placeholder="/api/profile/${id}" spellcheck="false" /></label>
                  </div>
                  <section class="edit-section">
                    <h3>默认请求头</h3>
                    <RecordEditor v-model="activeEndpoint.headers" label="请求头" :secret="true" />
                  </section>
                  <label class="field edit-section">请求体
                    <textarea v-model="activeEndpoint.body" class="mono" rows="6" placeholder="留空，或输入 JSON / 文本" spellcheck="false"></textarea>
                  </label>
                  <p class="muted">在路径、请求头的值和请求体中使用 <code>${变量名}</code>。基础地址在测试实例中设置。</p>
                </div>
              </template>
              <template v-else-if="activeCase && selectedTab === 'testCases'">
                <div class="panel-heading">
                  <h2>测试用例</h2><button type="button" class="button subtle small danger" @click="removeItem"><Trash2 :size="16" />移除</button>
                </div>
                <ChainEditor :test-case="activeCase" :endpoints="draft.endpoints" />
              </template>
              <template v-else-if="activeInstance && selectedTab === 'instances'">
                <div class="panel-heading">
                  <h2>测试实例</h2><button type="button" class="button subtle small danger" @click="removeItem"><Trash2 :size="16" />移除</button>
                </div>
                <div :key="activeInstance.id" class="editor-body">
                  <label class="field">实例名称<input v-model="activeInstance.name" placeholder="开发环境回归" /></label>
                  <label class="field">依赖测试用例<select v-model="activeInstance.testCaseId">
                    <option v-for="testCase in draft.testCases" :key="testCase.id" :value="testCase.id">{{ testCase.name }} · {{ testCase.nodes.length }} 个节点</option>
                  </select></label>
                  <div class="form-grid instance-line">
                    <label class="field">基础地址<input v-model="activeInstance.baseUrl" class="mono" placeholder="http://127.0.0.1:9000" spellcheck="false" /></label>
                    <label class="field">节点间隔（ms）<input v-model.number="activeInstance.intervalMs" type="number" min="0" max="60000" step="1" /></label>
                  </div>
                  <section class="edit-section">
                    <h3>初始上下文变量</h3>
                    <p class="muted">变量在本次运行开始时写入上下文，可用 <code>${变量名}</code> 引用。</p>
                    <RecordEditor v-model="activeInstance.variables" label="变量" :secret="true" />
                  </section>
                  <div class="instance-run">
                    <div><strong>开始一次测试</strong><p class="muted">{{ dirty ? '保存项目后即可运行当前配置。' : '按用例定义的顺序运行，实时查看每个节点的状态。' }}</p></div>
                    <button type="button" class="button primary" :disabled="!mayRun" @click="startRun(activeInstance)"><Play :size="17" />{{ isRunning ? '正在启动…' : '运行实例' }}</button>
                  </div>
                </div>
              </template>
              <div v-else class="empty-panel">
                <component :is="tabs.find((tab) => tab.id === selectedTab)?.icon" :size="30" />
                <h2>添加第一项</h2>
                <p class="muted">{{ selectedTab === 'instances' && !draft.testCases.length ? '先到「测试用例」定义调用链，再创建实例。' : '从左侧添加或选择现有条目。' }}</p>
                <button type="button" class="button" @click="addItem"><Plus :size="17" />添加</button>
              </div>
            </div>
          </fieldset>
        </template>
      </div>
    </main>

    <dialog ref="createDialog" class="dialog panel" aria-labelledby="new-project-title" @cancel.prevent="isCreating = false">
      <form @submit.prevent="createProject()">
        <div class="panel-heading"><h2 id="new-project-title">新建项目</h2><button class="icon-button" type="button" aria-label="关闭" @click="isCreating = false"><X :size="19" /></button></div>
        <div class="editor-body">
          <label class="field">项目名称<input v-model="createName" placeholder="例如：订单 API" required autofocus /></label>
          <p v-if="error" class="inline-error" role="alert">{{ error }}</p>
          <div class="dialog-actions"><button type="button" class="button subtle" @click="isCreating = false">取消</button><button type="submit" class="button primary" :disabled="isWriting">创建项目</button></div>
        </div>
      </form>
    </dialog>
  </div>
</template>
