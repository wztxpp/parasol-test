import type { Project, Run } from './types'

export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message)
    this.name = 'ApiError'
  }
}

async function request<ResponseBody>(
  path: string,
  method = 'GET',
  body?: unknown,
  signal?: AbortSignal,
): Promise<ResponseBody> {
  const headers: Record<string, string> = { 'X-Parasol-Client': 'workbench' }
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
  }

  const response = await fetch('/api' + path, {
    method,
    signal,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  })

  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as { message?: string } | null
    throw new ApiError(problem?.message || `请求未成功（HTTP ${response.status}）。`, response.status)
  }

  return (await response.json()) as ResponseBody
}

export const api = {
  projects: () => request<Project[]>('/projects'),
  createProject: (name: string) => request<Project>('/projects', 'POST', { name }),
  createDemo: () => request<Project>('/demo', 'POST'),
  saveProject: (project: Project) => request<Project>('/projects/' + project.id, 'PUT', project),
  latestRuns: (projectId: string) => request<Run[]>(`/projects/${projectId}/instances/latest-runs`),
  instanceRuns: (projectId: string, instanceId: string) =>
    request<Run[]>(`/projects/${projectId}/instances/${instanceId}/runs`),
  startRun: (projectId: string, instanceId: string) =>
    request<Run>(`/projects/${projectId}/instances/${instanceId}/runs`, 'POST'),
  run: (projectId: string, runId: string, signal: AbortSignal) =>
    request<Run>(`/projects/${projectId}/runs/${runId}`, 'GET', undefined, signal),
}
