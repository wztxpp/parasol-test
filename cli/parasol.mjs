#!/usr/bin/env node

import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { parseArgs } from 'node:util';

const usage = `Parasol CLI（需要 Node.js 22+ 和已启动的 Parasol 后端）

  node cli/parasol.mjs project list
  node cli/parasol.mjs project create --name <项目名称>
  node cli/parasol.mjs project delete --project <项目ID>
  node cli/parasol.mjs endpoint list --project <项目ID>
  node cli/parasol.mjs endpoint create --project <项目ID> --file <接口.json|->
  node cli/parasol.mjs endpoint delete --project <项目ID> --id <接口ID>
  node cli/parasol.mjs case list --project <项目ID>
  node cli/parasol.mjs case create --project <项目ID> --file <用例.json|->
  node cli/parasol.mjs case delete --project <项目ID> --id <用例ID>
  node cli/parasol.mjs instance list --project <项目ID>
  node cli/parasol.mjs instance create --project <项目ID> --file <实例.json|-> [--run]
  node cli/parasol.mjs instance delete --project <项目ID> --id <实例ID>
  node cli/parasol.mjs instance run --project <项目ID> --id <实例ID>

  --url <URL>   Parasol 本机地址；默认 PARASOL_URL 或 http://127.0.0.1:18083
  --help       显示帮助；-h 也可以

创建实例默认不运行；--run 仅用于创建实例后提交一次运行。
运行响应中的 QUEUED 表示已提交；最终结果、请求响应和节点传值请在工作台查看。
CLI 只输出标识和状态摘要，不回显运行报告中的头、正文或字段值。
删除项目会删除其配置和运行历史；删除实例保留历史。
JSON 结果写到标准输出。参数有误返回 2，读写失败返回 1，成功返回 0。`;

class UsageError extends Error {}

/**
 * 解析命令及参数；缺必填项或多余参数时在请求前退出。
 * @param {string[]} args 命令行词元
 * @returns {{resource?: string, action?: string, project?: string, file?: string, name?: string, id?: string, run?: boolean, url?: string, help?: boolean}} 已校验的命令及选项
 */
function parseCommand(args) {
  const { positionals, values } = parseArgs({
    args,
    allowPositionals: true,
    options: {
      project: { type: 'string' },
      file: { type: 'string' },
      name: { type: 'string' },
      id: { type: 'string' },
      run: { type: 'boolean' },
      url: { type: 'string' },
      help: { type: 'boolean', short: 'h' },
    },
  });

  // 无参数时显示入口；帮助不需要后端可用。
  if (values.help || args.length === 0) {
    return { help: true };
  }

  const [resource, action] = positionals;
  if (positionals.length !== 2 || !['project', 'endpoint', 'case', 'instance'].includes(resource)) {
    throw new UsageError('请指定 project、endpoint、case 或 instance 及其子命令。');
  }
  if (!['list', 'create', 'delete', 'run'].includes(action) || (action === 'run' && resource !== 'instance')) {
    throw new UsageError('不支持此子命令，可用 --help 查看命令。');
  }

  // 项目创建和列表不选择现有项目，其他命令必须明确项目范围。
  const needsProject = resource !== 'project' || action === 'delete';
  if (needsProject && !values.project?.trim()) {
    throw new UsageError('请使用 --project 指定项目 ID。');
  }
  if (!needsProject && values.project !== undefined) {
    throw new UsageError('此命令不接受 --project。');
  }

  // 只有创建项目使用名称参数，接口、用例和实例沿用 JSON 定义。
  const needsName = resource === 'project' && action === 'create';
  if (needsName && !values.name?.trim()) {
    throw new UsageError('请使用 --name 指定项目名称。');
  }
  if (!needsName && values.name !== undefined) {
    throw new UsageError('只有 project create 接受 --name。');
  }
  const needsFile = resource !== 'project' && action === 'create';
  if (needsFile && !values.file) {
    throw new UsageError('请通过 --file 指定 JSON 文件；使用 - 从标准输入读取。');
  }
  if (!needsFile && values.file !== undefined) {
    throw new UsageError('只有创建接口、用例或实例接受 --file。');
  }

  // 删除单个定义和运行已有实例时必须提供对象 ID，不能作用于整个集合。
  const needsId = resource !== 'project' && (action === 'delete' || action === 'run');
  if (needsId && !values.id?.trim()) {
    throw new UsageError('请使用 --id 指定要删除或运行的对象 ID。');
  }
  if (!needsId && values.id !== undefined) {
    throw new UsageError('此命令不接受 --id。');
  }
  if (values.run !== undefined && (resource !== 'instance' || action !== 'create')) {
    throw new UsageError('只有 instance create 接受 --run。');
  }

  return { resource, action, ...values };
}

/**
 * 验证工作台是本机 HTTP(S) 源，CLI 不直接访问被测接口。
 * @param {string} value 来自 --url、环境变量或默认设置的地址
 * @returns {string} 去掉末尾斜杠的工作台源
 */
function workbenchOrigin(value) {
  let url;
  try {
    url = new URL(value);
  } catch {
    throw new UsageError('工作台地址无效，请填写本机 HTTP(S) 地址。');
  }

  // 项目响应可能包含私有环境变量，不向非回环地址发送或跟随跳转。
  const localHosts = new Set(['127.0.0.1', 'localhost', '[::1]']);
  const http = url.protocol === 'http:' || url.protocol === 'https:';
  if (!http || !localHosts.has(url.hostname)) {
    throw new UsageError('CLI 仅支持本机工作台地址（127.0.0.1、localhost 或 [::1]）。');
  }
  if (url.username || url.password || url.pathname !== '/' || url.search || url.hash) {
    throw new UsageError('工作台地址只能包含协议、主机和端口。');
  }

  return url.origin;
}

/**
 * 读取一份 UTF-8 JSON 对象；不把文件原文或凭据写到终端。
 * @param {string} file --file 的路径，或表示标准输入的 -
 * @returns {object} 接口、调用链或实例定义
 */
function readDefinition(file) {
  let raw;
  try {
    raw = readFileSync(file === '-' ? 0 : file, 'utf8');
  } catch {
    throw new Error('无法读入 JSON 文件，请检查路径或标准输入。');
  }

  // 接受带 BOM 的 Windows UTF-8 文件；不要把数组误当成单条定义。
  let definition;
  try {
    definition = JSON.parse(raw.replace(/^\uFEFF/, ''));
  } catch {
    throw new UsageError('输入不是合法的 UTF-8 JSON。');
  }
  if (!definition || typeof definition !== 'object' || Array.isArray(definition)) {
    throw new UsageError('输入应是一个 JSON 对象，不是数组或空值。');
  }

  return definition;
}

/**
 * 为新建定义补齐 API 所需的空字段和稳定 ID；业务字段由现有后端校验。
 * @param {'endpoint'|'case'|'instance'} resource 定义的种类
 * @param {object} definition 用户提供的 JSON 对象
 * @returns {object} 可追加到项目的接口、用例或实例
 */
function newDefinition(resource, definition) {
  // 输入若指定 ID 会原样保留，便于多个文件用稳定 ID 建立引用。
  const withId = { id: randomUUID(), ...definition };
  if (resource === 'endpoint') {
    return { headers: {}, body: '', ...withId };
  }
  // 实例保存自己的用例引用和运行参数；不因创建配置就触发请求。
  if (resource === 'instance') {
    return { intervalMs: 300, variables: {}, ...withId };
  }

  // 节点有顺序，未指定 ID 时逐节点生成；显式传入的连线不会被重写。
  if (!Array.isArray(withId.nodes) || withId.nodes.length === 0) {
    throw new UsageError('测试用例必须包含至少一个 nodes 节点。');
  }
  const nodes = withId.nodes.map((node) => {
    if (!node || typeof node !== 'object' || Array.isArray(node)) {
      throw new UsageError('nodes 中的每一项都必须是一个对象。');
    }

    const defaults = { id: randomUUID(), before: [], after: [], exports: [], inputs: [], expectedStatus: 200 };
    return { ...defaults, ...node };
  });

  return { ...withId, nodes };
}

/**
 * 请求 Parasol 既有工作台 API。连接异常不会重试写入，避免重复创建。
 * @param {string} origin 已校验的本机服务源
 * @param {string} path 内部生成的工作台 API 路径
 * @param {string} method 工作台 API 的 HTTP 动词
 * @param {object|undefined} document 当前写入的 JSON 文档，无请求体时省略
 * @returns {Promise<object|object[]|undefined>} 服务端 JSON；无内容响应返回 undefined
 */
async function workbenchRequest(origin, path, method = 'GET', document) {
  const headers = { Accept: 'application/json', 'X-Parasol-Client': 'workbench' };
  if (document !== undefined) {
    headers['Content-Type'] = 'application/json; charset=utf-8';
  }

  let response;
  try {
    response = await fetch(origin + path, {
      headers,
      method,
      body: document === undefined ? undefined : JSON.stringify(document),
      redirect: 'error',
      signal: AbortSignal.timeout(10000),
    });
  } catch {
    // 写入断线不能证明事务未提交，先刷新列表而非再次盲写。
    if (method !== 'GET') {
      throw new Error('写入响应未收到，操作可能已完成。请先查看工作台的配置或运行历史确认结果，不要直接重试。');
    }
    throw new Error('无法连接 Parasol。请确认后端已启动、端口正确。');
  }

  // 删除项目成功使用 204，无 JSON 正文。
  if (response.status === 204) {
    return;
  }
  const payload = await response.json().catch(() => null);
  if (response.status === 409 && method === 'PUT') {
    throw new Error('项目版本已改变，未覆盖他人的修改。请重新查看项目后再执行。');
  }
  if (!response.ok) {
    throw new Error(payload?.message || `工作台请求失败（HTTP ${response.status}）。`);
  }
  if (!payload) {
    throw new Error('工作台未返回 JSON；请确认地址，写入时先查看配置或运行历史，不要直接重试。');
  }

  return payload;
}

/**
 * 为现有实例提交一次后台运行，只返回定位运行所需的标识和初始状态。
 * @param {string} origin 已校验的本机工作台源
 * @param {string} projectId 实例所属项目 ID
 * @param {string} instanceId 需要执行的实例 ID
 * @returns {Promise<object>} 已提交运行的标识与状态，非最终执行结果
 */
async function startInstanceRun(origin, projectId, instanceId) {
  // 使用工作台执行入口，CLI 不直接发送被测接口请求。
  const path = `/api/projects/${encodeURIComponent(projectId)}/instances/${encodeURIComponent(instanceId)}/runs`;
  const started = await workbenchRequest(origin, path, 'POST');

  // 运行报告可包含实际请求、响应和节点传值；命令只回显定位运行所需的标识和状态。
  if (!started?.id || !started.status) {
    throw new Error('运行响应缺少标识或状态。请先查看工作台运行历史，不要直接重试。');
  }
  return { projectId, instanceId, id: started.id, status: started.status };
}

/**
 * CLI 入口选择项目、读列表或借助版本控制保存一个新定义。
 * @param {string[]} args process.argv 中去掉程序名后的部分
 */
async function run(args) {
  const command = parseCommand(args);
  if (command.help) {
    console.log(usage);
    return;
  }

  // 先读取本地定义。文件无效时无需接触后端。
  const definition = command.action === 'create' && command.resource !== 'project'
    ? newDefinition(command.resource, readDefinition(command.file))
    : undefined;
  const origin = workbenchOrigin(command.url ?? process.env.PARASOL_URL ?? 'http://127.0.0.1:18083');

  // 创建空项目使用现有 POST 入口，不依赖任何已有项目。
  if (command.resource === 'project' && command.action === 'create') {
    const created = await workbenchRequest(origin, '/api/projects', 'POST', { name: command.name });
    if (!created?.id) {
      throw new Error('工作台未返回新项目标识。请先运行 project list 确认结果，不要直接重试。');
    }
    console.log(JSON.stringify({ id: created.id, name: created.name }, null, 2));
    return;
  }
  const projects = await workbenchRequest(origin, '/api/projects');
  if (!Array.isArray(projects)) {
    throw new Error('工作台未返回项目列表。');
  }

  // 列表只显示定位命令所需的元数据，不输出请求头、正文或上下文值。
  if (command.resource === 'project' && command.action === 'list') {
    console.log(JSON.stringify(projects.map(({ id, name }) => ({ id, name })), null, 2));
    return;
  }

  const project = projects.find(({ id }) => id === command.project);
  if (!project) {
    throw new Error('项目 ID 不存在。请先运行 project list。');
  }
  const projectPath = '/api/projects/' + encodeURIComponent(project.id);

  // 删除项目携带刚读取的版本，服务端同时检查未结束运行并清理历史。
  if (command.resource === 'project' && command.action === 'delete') {
    await workbenchRequest(origin, `${projectPath}?revision=${encodeURIComponent(project.revision)}`, 'DELETE');
    console.log(JSON.stringify({ id: project.id, deleted: true }, null, 2));
    return;
  }

  const collectionKeys = { endpoint: 'endpoints', case: 'testCases', instance: 'instances' };
  const collectionKey = collectionKeys[command.resource];
  if (command.action === 'list') {
    console.log(JSON.stringify(project[collectionKey].map(({ id, name }) => ({ id, name })), null, 2));
    return;
  }

  // 已有实例可单独运行，无需重建或改写配置。
  if (command.action === 'run') {
    const started = await startInstanceRun(origin, project.id, command.id);
    console.log(JSON.stringify(started, null, 2));
    return;
  }

  // 删除只移除目标定义；引用中的接口和用例必须先解除依赖。
  if (command.action === 'delete') {
    const existing = project[collectionKey].find(({ id }) => id === command.id);
    if (!existing) {
      throw new Error('对象 ID 不存在于当前项目。请先查看对应列表。');
    }
    if (command.resource === 'endpoint'
        && project.testCases.some((testCase) => testCase.nodes.some((node) => node.endpointId === command.id))) {
      throw new Error('该接口仍被测试节点引用，请先调整或删除相关用例。');
    }
    if (command.resource === 'case' && project.instances.some((instance) => instance.testCaseId === command.id)) {
      throw new Error('该用例仍被测试实例引用，请先调整或删除相关实例。');
    }

    // 保留项目其他集合和版本；实例历史不包含在配置文档中，因而不会被删除。
    const remaining = project[collectionKey].filter(({ id }) => id !== command.id);
    const updated = { ...project, [collectionKey]: remaining };
    await workbenchRequest(origin, projectPath, 'PUT', updated);
    console.log(JSON.stringify({ projectId: project.id, id: command.id, deleted: true }, null, 2));
    return;
  }

  // 保留项目其他资源和读取时的 revision 交给后端做原子并发校验。
  const updated = { ...project, [collectionKey]: [...project[collectionKey], definition] };
  const saved = await workbenchRequest(origin, projectPath, 'PUT', updated);
  const created = saved[collectionKey]?.find(({ id }) => id === definition.id);
  if (!created) {
    throw new Error('工作台没有返回新定义；请先查看列表确认写入结果。');
  }

  const result = { projectId: saved.id, id: created.id, name: created.name };

  // 配置保存成功后才允许提交运行；失败时保留已创建实例的标识，避免再次创建。
  if (command.run) {
    try {
      const started = await startInstanceRun(origin, saved.id, created.id);
      result.run = { id: started.id, status: started.status };
    } catch (error) {
      console.log(JSON.stringify(result, null, 2));
      throw new Error(`实例已创建（ID：${created.id}），运行提交未确认成功：${error.message}`);
    }
  }

  // 只输出创建后的标识及可选运行状态，不回显配置中的变量或请求内容。
  console.log(JSON.stringify(result, null, 2));
}

try {
  await run(process.argv.slice(2));
} catch (error) {
  console.error(error.message);
  const invalidArguments = error instanceof UsageError || error.code?.startsWith('ERR_PARSE_ARGS_');
  process.exitCode = invalidArguments ? 2 : 1;
}
