export type StringMap = Record<string, string>

export type Endpoint = {
  id: string
  name: string
  method: string
  path: string
  headers: StringMap
  body: string
}

export type ScriptOperation = 'addHeader' | 'removeHeader' | 'addContextEntry' | 'assertEquals'

export type Script = {
  op: ScriptOperation
  key: string
  value: string
}

export type InputBinding = { sourceNodeId: string; sourceKey: string; targetKey: string }
export type OutputBinding = { path: string; key: string }

export type TestNode = {
  id: string
  name: string
  endpointId: string
  before: Script[]
  after: Script[]
  exports: OutputBinding[]
  inputs: InputBinding[]
  expectedStatus: number
}

export type TestCase = { id: string; name: string; nodes: TestNode[] }

export type TestInstance = {
  id: string
  name: string
  testCaseId: string
  baseUrl: string
  intervalMs: number
  variables: StringMap
}

export type Project = {
  id: string
  revision: number
  name: string
  endpoints: Endpoint[]
  testCases: TestCase[]
  instances: TestInstance[]
}

export type Status = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'SKIPPED'

export type RequestSnapshot = {
  method: string
  url: string
  headers: Record<string, string[]>
  body: string
}

export type ResponseSnapshot = {
  headers: Record<string, string[]>
  body: string
  bodyEncoding: 'text' | 'base64'
}

export type InputValue = InputBinding & { value: string }

export type Step = {
  nodeId: string
  name: string
  status: Status
  httpStatus: number | null
  durationMs: number | null
  error: string | null
  exports: string[]
  // 旧运行没有传输快照，不能用当前接口配置补成当时的请求。
  expectedStatus?: number | null
  request?: RequestSnapshot | null
  response?: ResponseSnapshot | null
  inputs?: InputValue[] | null
  outputs?: StringMap | null
}

export type Run = {
  id: string
  projectId: string
  instanceId: string
  instanceName: string
  status: Status
  startedAt: string
  finishedAt: string | null
  steps: Step[]
  error: string | null
}

export const statusLabel: Record<Status, string> = {
  QUEUED: '等待',
  RUNNING: '运行中',
  SUCCEEDED: '成功',
  FAILED: '失败',
  SKIPPED: '跳过',
}

export type WorkspaceTab = 'endpoints' | 'testCases' | 'instances'

const runTimeFormatter = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'medium' })

export function formatRunTime(timestamp: string) {
  return runTimeFormatter.format(new Date(timestamp))
}
