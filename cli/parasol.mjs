#!/usr/bin/env node

import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { parseArgs } from 'node:util';

const usage = `Parasol CLI（需要 Node.js 22+ 和已启动的 Parasol 后端）

  node cli/parasol.mjs project list
  node cli/parasol.mjs endpoint list --project <项目ID>
  node cli/parasol.mjs endpoint create --project <项目ID> --file <接口.json|->
  node cli/parasol.mjs case list --project <项目ID>
  node cli/parasol.mjs case create --project <项目ID> --file <用例.json|->

  --url <URL>   Parasol 本机地址；默认 PARASOL_URL 或 http://127.0.0.1:8080
  --help       显示帮助；-h 也可以

JSON 结果写到标准输出。参数有误返回 2，读写失败返回 1，成功返回 0。`;

class UsageError extends Error {}

/**
 * 解析命令及参数；缺必填项或多余参数时在请求前退出。
 * @param {string[]} args 命令行词元
 * @returns {{resource: string, action: string, project?: string, file?: string, url?: string, help?: boolean}}
 */
function parseCommand(args) {
  const { positionals, values } = parseArgs({
    args,
    allowPositionals: true,
    options: {
      project: { type: 'string' },
      file: { type: 'string' },
      url: { type: 'string' },
      help: { type: 'boolean', short: 'h' },
    },
  });

  // 无参数时显示入口；帮助不需要后端可用。
  if (values.help || args.length === 0) {
    return { help: true };
  }

  const [resource, action] = positionals;
  if (positionals.length !== 2 || !['project', 'endpoint', 'case'].includes(resource)) {
    throw new UsageError('请指定 project、endpoint 或 case 及其子命令。');
  }
  if (!['list', 'create'].includes(action) || (resource === 'project' && action !== 'list')) {
    throw new UsageError('不支持此子命令，可用 --help 查看命令。');
  }

  // project list 不绑定项目；其他操作必须显式选定一个项目 ID。
  if (resource === 'project' && (values.project !== undefined || values.file !== undefined)) {
    throw new UsageError('project list 不接受 --project 或 --file。');
  }
  if (resource !== 'project' && !values.project?.trim()) {
    throw new UsageError('请使用 --project 指定项目 ID。');
  }
  if (action === 'create' && !values.file) {
    throw new UsageError('请通过 --file 指定 JSON 文件；使用 - 从标准输入读取。');
  }
  if (action === 'list' && values.file !== undefined) {
    throw new UsageError('列表命令不接受 --file。');
  }

  return { resource, action, project: values.project, file: values.file, url: values.url };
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
 * @returns {object} 接口或调用链定义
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
 * @param {'endpoint'|'case'} resource 定义的种类
 * @param {object} definition 用户提供的 JSON 对象
 * @returns {object} 可追加到项目的接口或用例
 */
function newDefinition(resource, definition) {
  // 输入若指定 ID 会原样保留，便于多个文件用稳定 ID 建立引用。
  const withId = { id: randomUUID(), ...definition };
  if (resource === 'endpoint') {
    return { headers: {}, body: '', ...withId };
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
 * @param {object|undefined} document PUT 请求的项目全文，省略时是 GET
 * @returns {Promise<object|object[]>} 服务器返回的项目或项目列表
 */
async function workbenchRequest(origin, path, document) {
  const headers = { Accept: 'application/json', 'X-Parasol-Client': 'workbench' };
  if (document !== undefined) {
    headers['Content-Type'] = 'application/json; charset=utf-8';
  }

  let response;
  try {
    response = await fetch(origin + path, {
      headers,
      method: document === undefined ? 'GET' : 'PUT',
      body: document === undefined ? undefined : JSON.stringify(document),
      redirect: 'error',
      signal: AbortSignal.timeout(10000),
    });
  } catch {
    // 写入断线不能证明事务未提交，先刷新列表而非再次盲写。
    if (document !== undefined) {
      throw new Error('保存响应未收到。请先查看列表确认结果，再决定是否重试。');
    }
    throw new Error('无法连接 Parasol。请确认后端已启动、端口正确。');
  }

  const payload = await response.json().catch(() => null);
  if (response.status === 409) {
    throw new Error('项目版本已改变，未覆盖他人的修改。请重新查看项目后再执行。');
  }
  if (!response.ok) {
    throw new Error(payload?.message || `工作台请求失败（HTTP ${response.status}）。`);
  }
  if (!payload) {
    throw new Error('工作台未返回 JSON；请确认地址，写入时先查看列表。');
  }

  return payload;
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
  const definition = command.action === 'create'
    ? newDefinition(command.resource, readDefinition(command.file))
    : undefined;
  const origin = workbenchOrigin(command.url ?? process.env.PARASOL_URL ?? 'http://127.0.0.1:8080');
  const projects = await workbenchRequest(origin, '/api/projects');
  if (!Array.isArray(projects)) {
    throw new Error('工作台未返回项目列表。');
  }

  // 列表只显示定位命令所需的元数据，不输出请求头、正文或上下文值。
  if (command.resource === 'project') {
    console.log(JSON.stringify(projects.map(({ id, name }) => ({ id, name })), null, 2));
    return;
  }

  const project = projects.find(({ id }) => id === command.project);
  if (!project) {
    throw new Error('项目 ID 不存在。请先运行 project list。');
  }
  const collectionKey = command.resource === 'endpoint' ? 'endpoints' : 'testCases';
  if (command.action === 'list') {
    console.log(JSON.stringify(project[collectionKey].map(({ id, name }) => ({ id, name })), null, 2));
    return;
  }

  // 保留项目其他资源和读取时的 revision 交给后端做原子并发校验。
  const updated = { ...project, [collectionKey]: [...project[collectionKey], definition] };
  const saved = await workbenchRequest(origin, '/api/projects/' + encodeURIComponent(project.id), updated);
  const created = saved[collectionKey]?.find(({ id }) => id === definition.id);
  if (!created) {
    throw new Error('工作台没有返回新定义；请先查看列表确认写入结果。');
  }

  // 只输出创建后的 ID 与名称，便于下一条命令引用，不回显秘密。
  console.log(JSON.stringify({ projectId: saved.id, id: created.id, name: created.name }, null, 2));
}

try {
  await run(process.argv.slice(2));
} catch (error) {
  console.error(error.message);
  const invalidArguments = error instanceof UsageError || error.code?.startsWith('ERR_PARSE_ARGS_');
  process.exitCode = invalidArguments ? 2 : 1;
}
