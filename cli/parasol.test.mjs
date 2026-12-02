import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const cliPath = fileURLToPath(new URL('./parasol.mjs', import.meta.url));
const casePath = fileURLToPath(new URL('./examples/login-case.json', import.meta.url));

/**
 * 启动独立 CLI 进程，调用测试用的回环 HTTP 替身。
 * @param {string[]} args 本次命令参数
 * @param {string} input 可选的标准输入
 * @returns {Promise<object>} 进程退出码和两个输出流
 */
async function cli(args, input = '') {
  const child = spawn(process.execPath, [cliPath, ...args]);
  let stdout = '';
  let stderr = '';

  // 分开收集正常 JSON 和错误输出，以便分别验收。
  child.stdout.setEncoding('utf8').on('data', (chunk) => { stdout += chunk; });
  child.stderr.setEncoding('utf8').on('data', (chunk) => { stderr += chunk; });
  child.stdin.end(input);
  const [code] = await once(child, 'close');
  return { code, stdout, stderr };
}

/**
 * 创建仅实现本测试所需路径的 HTTP 替身，不调用外部业务系统。
 * @param {import('node:http').RequestListener} listener 当前场景的响应逻辑
 * @returns {Promise<object>} 回环服务和它的源地址
 */
async function fixture(listener) {
  const server = createServer(listener);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return { server, origin: `http://127.0.0.1:${server.address().port}` };
}

/**
 * 读取回环替身收到的 JSON，以核对 CLI 实际提交的配置。
 * @param {import('node:http').IncomingMessage} request 当前测试请求
 * @returns {Promise<object>} 完整请求对象
 */
async function requestDocument(request) {
  // 请求体可能分块到达，收齐后再解析业务文档。
  let body = '';
  for await (const chunk of request) {
    body += chunk;
  }

  // 测试只在有 JSON 请求体的分支调用此方法。
  return JSON.parse(body);
}

test('CLI 追加接口和调用链时保留项目其他配置，不在输出泄露请求头', async (context) => {
  let project = {
    id: 'project-one',
    revision: 3,
    name: '第一个项目',
    endpoints: [{ id: 'cli-profile', name: '现成接口', headers: { Authorization: 'secret-value' } }],
    testCases: [],
    instances: [{ id: 'keep-me' }],
  };

  // 替身记录命令写入的版本和内容，不代替真实 Spring 持久化集成检查。
  const requests = [];
  const { server, origin } = await fixture(async (request, response) => {
    response.setHeader('Content-Type', 'application/json');
    requests.push([request.method, request.url, request.headers['x-parasol-client']]);
    if (request.method === 'GET' && request.url === '/api/projects') {
      response.end(JSON.stringify([project, { id: 'other-project', name: '另一个项目' }]));
      return;
    }

    let body = '';
    for await (const chunk of request) {
      body += chunk;
    }
    const updated = JSON.parse(body);
    assert.equal(updated.revision, project.revision);
    project = { ...updated, revision: updated.revision + 1 };
    response.end(JSON.stringify(project));
  });
  context.after(() => server.close());

  // 标准输入支持 Windows BOM，接口去向只能是选中的项目。
  const endpoint = await cli(['endpoint', 'create', '--project', 'project-one', '--file', '-', '--url', origin],
    '\uFEFF{"id":"cli-session","name":"签发凭证","method":"POST","path":"/api/demo/session"}');
  assert.equal(endpoint.code, 0);
  assert.equal(JSON.parse(endpoint.stdout).id, 'cli-session');
  assert.equal(project.endpoints[1].body, '');
  assert.deepEqual(project.instances, [{ id: 'keep-me' }]);

  // 从文件创建测试用例，保留上游节点连线和脚本操作。
  const createdCase = await cli(['case', 'create', '--project', 'project-one', '--file', casePath, '--url', origin]);
  assert.equal(createdCase.code, 0);
  assert.equal(project.revision, 5);
  assert.equal(project.testCases[0].nodes[1].inputs[0].sourceNodeId, 'issue');
  assert.equal(project.testCases[0].nodes[1].before[2].op, 'removeHeader');
  assert.deepEqual(requests.filter(([method]) => method === 'PUT'), [
    ['PUT', '/api/projects/project-one', 'workbench'],
    ['PUT', '/api/projects/project-one', 'workbench'],
  ]);

  // CLI 的成功响应与列表只需要资源标识，不回显请求配置。
  const listed = await cli(['endpoint', 'list', '--project', 'project-one', '--url', origin]);
  assert.equal(listed.code, 0);
  assert.equal(JSON.parse(listed.stdout).length, 2);
  assert.doesNotMatch(listed.stdout + endpoint.stdout, /secret-value/);
});

test('CLI 收到版本冲突时明确退出，只发一次写请求', async (context) => {
  let writes = 0;

  // 返回服务端 409，验证客户端不自行重试可能冲突的写入。
  const { server, origin } = await fixture((request, response) => {
    response.setHeader('Content-Type', 'application/json');
    if (request.method === 'GET') {
      response.end('[{"id":"p","name":"项目","revision":0,"endpoints":[]}]');
      return;
    }

    writes += 1;
    request.resume();
    response.statusCode = 409;
    response.end('{"message":"项目已被更新"}');
  });
  context.after(() => server.close());

  const result = await cli(['endpoint', 'create', '--project', 'p', '--file', '-', '--url', origin],
    '{"name":"健康检查","method":"GET","path":"/health"}');
  assert.equal(result.code, 1);
  assert.equal(result.stdout, '');
  assert.match(result.stderr, /版本已改变/);
  assert.equal(writes, 1);
});

test('CLI 拒绝无项目和非回环地址，不发送请求', async () => {
  const missingProject = await cli(['endpoint', 'list']);
  assert.equal(missingProject.code, 2);
  assert.match(missingProject.stderr, /--project/);

  const outsideLocalEnvironment = await cli(['project', 'list', '--url', 'https://example.invalid']);
  assert.equal(outsideLocalEnvironment.code, 2);
  assert.match(outsideLocalEnvironment.stderr, /仅支持本机/);
});

test('CLI 创建和查询项目，并按读取版本删除项目，接受 204 响应', async (context) => {
  let project = null;
  const writes = [];

  // 替身只接收当前项目的创建和删除，验证真实命令的 HTTP 契约。
  const { server, origin } = await fixture(async (request, response) => {
    assert.equal(request.headers['x-parasol-client'], 'workbench');
    response.setHeader('Content-Type', 'application/json');
    if (request.method === 'GET' && request.url === '/api/projects') {
      response.end(JSON.stringify(project ? [project] : []));
      return;
    }

    // 服务端生成项目 ID 和版本，CLI 不应拼装或提前创建其他定义。
    writes.push([request.method, request.url]);
    if (request.method === 'POST' && request.url === '/api/projects') {
      const document = await requestDocument(request);
      assert.deepEqual(document, { name: 'CLI 项目' });
      project = { id: 'created-project', revision: 0, ...document, endpoints: [], testCases: [], instances: [] };
      response.statusCode = 201;
      response.end(JSON.stringify(project));
      return;
    }

    // 删除请求必须携带刚读到的版本；成功响应没有 JSON 正文。
    if (request.method === 'DELETE' && request.url === '/api/projects/created-project?revision=7') {
      project = null;
      response.statusCode = 204;
      response.end();
      return;
    }

    response.statusCode = 404;
    response.end('{"message":"测试未定义此请求"}');
  });
  context.after(() => server.close());

  // 先通过 CLI 建项目，再验证列表返回服务端分配的标识。
  const created = await cli(['project', 'create', '--name', 'CLI 项目', '--url', origin]);
  assert.equal(created.code, 0, created.stderr);
  assert.deepEqual(JSON.parse(created.stdout), { id: 'created-project', name: 'CLI 项目' });
  const listed = await cli(['project', 'list', '--url', origin]);
  assert.deepEqual(JSON.parse(listed.stdout), [{ id: 'created-project', name: 'CLI 项目' }]);

  // 模拟其他编辑已经保存，删除应使用最新版本而非创建时的版本。
  project.revision = 7;
  const removed = await cli(['project', 'delete', '--project', 'created-project', '--url', origin]);
  assert.equal(removed.code, 0, removed.stderr);
  assert.deepEqual(JSON.parse(removed.stdout), { id: 'created-project', deleted: true });
  assert.equal(project, null);
  assert.deepEqual(writes, [
    ['POST', '/api/projects'],
    ['DELETE', '/api/projects/created-project?revision=7'],
  ]);
});

test('CLI 实例默认只创建，可选运行或单独运行，并按依赖顺序删除配置', async (context) => {
  const retainedEndpoint = { id: 'retained-endpoint', name: '保留接口', headers: {}, body: '', method: 'GET', path: '/other' };
  const retainedCase = { id: 'retained-case', name: '保留用例', nodes: [] };
  let project = {
    id: 'workflow-project',
    revision: 4,
    name: '实例流程',
    endpoints: [
      { id: 'endpoint-one', name: '目标接口', headers: { Authorization: 'header-secret' }, body: '', method: 'GET', path: '/item' },
      retainedEndpoint,
    ],
    testCases: [
      { id: 'case-one', name: '目标用例', nodes: [{ id: 'node-one', endpointId: 'endpoint-one' }] },
      retainedCase,
    ],
    instances: [],
  };
  const runs = [];
  let saves = 0;

  // 替身保存整份项目并记录运行提交，验证创建配置与运行是两个独立动作。
  const { server, origin } = await fixture(async (request, response) => {
    response.setHeader('Content-Type', 'application/json');
    if (request.method === 'GET' && request.url === '/api/projects') {
      response.end(JSON.stringify([project]));
      return;
    }

    // 每次配置变化必须保留读取版本，由后端递增版本。
    if (request.method === 'PUT' && request.url === '/api/projects/workflow-project') {
      const document = await requestDocument(request);
      assert.equal(document.revision, project.revision);
      saves += 1;
      project = { ...document, revision: document.revision + 1 };
      response.end(JSON.stringify(project));
      return;
    }

    // 只返回排队快照，不执行任何被测服务，也不伪造运行成功。
    const runRoute = request.url.match(/^\/api\/projects\/workflow-project\/instances\/([^/]+)\/runs$/);
    if (request.method === 'POST' && runRoute) {
      assert.ok(project.instances.some(({ id }) => id === runRoute[1]));
      const run = { id: 'run-' + (runs.length + 1), projectId: project.id, instanceId: runRoute[1], status: 'QUEUED' };
      runs.push(run);
      response.statusCode = 202;
      response.end(JSON.stringify(run));
      return;
    }

    response.statusCode = 404;
    response.end('{"message":"测试未定义此请求"}');
  });
  context.after(() => server.close());

  // 未传 --run 时只保存实例，省略的间隔和变量使用现有默认值。
  const definition = { id: 'instance-one', name: '先创建', testCaseId: 'case-one', baseUrl: 'http://127.0.0.1:9000' };
  const created = await cli(['instance', 'create', '--project', project.id, '--file', '-', '--url', origin],
    JSON.stringify(definition));
  assert.equal(created.code, 0, created.stderr);
  assert.deepEqual(JSON.parse(created.stdout), { projectId: project.id, id: definition.id, name: definition.name });
  assert.deepEqual(project.instances[0], { ...definition, intervalMs: 300, variables: {} });
  assert.equal(runs.length, 0);

  // 查询与单独运行使用同一个实例标识，返回 QUEUED 而非宣称测试已通过。
  const listed = await cli(['instance', 'list', '--project', project.id, '--url', origin]);
  assert.equal(listed.code, 0, listed.stderr);
  assert.equal(JSON.parse(listed.stdout)[0].id, definition.id);
  const started = await cli(['instance', 'run', '--project', project.id, '--id', definition.id, '--url', origin]);
  assert.equal(started.code, 0, started.stderr);
  assert.deepEqual(JSON.parse(started.stdout), {
    projectId: project.id, instanceId: definition.id, id: 'run-1', status: 'QUEUED',
  });
  assert.equal(saves, 1);

  // 显式配置的零间隔与变量保留到数据库，但不出现在标准输出中。
  const immediateDefinition = {
    ...definition, id: 'instance-two', name: '创建后运行', intervalMs: 0, variables: { token: 'variable-secret' },
  };
  const immediate = await cli(['instance', 'create', '--project', project.id, '--file', '-', '--run', '--url', origin],
    JSON.stringify(immediateDefinition));
  assert.equal(immediate.code, 0, immediate.stderr);
  assert.deepEqual(JSON.parse(immediate.stdout), {
    projectId: project.id, id: immediateDefinition.id, name: immediateDefinition.name,
    run: { id: 'run-2', status: 'QUEUED' },
  });
  assert.deepEqual(project.instances[1], immediateDefinition);
  assert.doesNotMatch(created.stdout + listed.stdout + started.stdout + immediate.stdout, /header-secret|variable-secret/);

  // 仍被用例或实例引用的配置不能删除，更不能隐式级联移除引用者。
  for (const [resource, id] of [['endpoint', 'endpoint-one'], ['case', 'case-one']]) {
    const rejected = await cli([resource, 'delete', '--project', project.id, '--id', id, '--url', origin]);
    assert.equal(rejected.code, 1, rejected.stderr);
    assert.equal(rejected.stdout, '');
  }
  assert.equal(saves, 2);
  assert.equal(project.instances.length, 2);
  assert.equal(project.testCases.length, 2);
  assert.equal(project.endpoints.length, 2);

  // 逆向按实例、用例、接口移除，不删除同项目其他配置和运行记录。
  const removals = [
    ['instance', 'instance-one'], ['instance', 'instance-two'],
    ['case', 'case-one'], ['endpoint', 'endpoint-one'],
  ];
  for (const [resource, id] of removals) {
    const removed = await cli([resource, 'delete', '--project', project.id, '--id', id, '--url', origin]);
    assert.equal(removed.code, 0, removed.stderr);
    assert.deepEqual(JSON.parse(removed.stdout), { projectId: project.id, id, deleted: true });
  }
  assert.deepEqual(project.instances, []);
  assert.deepEqual(project.testCases, [retainedCase]);
  assert.deepEqual(project.endpoints, [retainedEndpoint]);
  assert.equal(runs.length, 2);

  // 删除不存在的对象应明确失败，不能成功保存一份没有变化的项目。
  const missing = await cli(['instance', 'delete', '--project', project.id, '--id', 'missing', '--url', origin]);
  assert.equal(missing.code, 1);
  assert.equal(saves, 6);
  const remainingCases = await cli(['case', 'list', '--project', project.id, '--url', origin]);
  assert.deepEqual(JSON.parse(remainingCases.stdout), [{ id: retainedCase.id, name: retainedCase.name }]);
});

test('CLI 收到包含传输快照的运行响应时只回显运行摘要', async (context) => {
  let project = {
    id: 'report-project', revision: 0, name: '报告摘要', endpoints: [], testCases: [],
    instances: [{ id: 'existing-instance', name: '已有实例' }],
  };

  // 回环替身在运行响应中提供完整快照，专门验证 CLI 不透传额外的报告内容。
  const { server, origin } = await fixture(async (request, response) => {
    response.setHeader('Content-Type', 'application/json');
    if (request.method === 'GET') {
      response.end(JSON.stringify([project]));
      return;
    }
    if (request.method === 'PUT') {
      const document = await requestDocument(request);
      project = { ...document, revision: document.revision + 1 };
      response.end(JSON.stringify(project));
      return;
    }

    // 状态来自替身，与新增请求、响应、输入和输出字段一起返回给真实 CLI 进程。
    response.statusCode = 202;
    response.end(JSON.stringify({
      id: 'snapshot-run', status: 'SUCCEEDED', steps: [{
        nodeId: 'target', name: '目标节点', status: 'SUCCEEDED', httpStatus: 200,
        expectedStatus: 200, durationMs: 12, error: null, exports: ['token'],
        request: {
          method: 'POST', url: origin + '/target',
          headers: { Authorization: ['request-header-value'] }, body: 'request-body-value',
        },
        response: {
          headers: { 'set-cookie': ['response-header-value'] }, body: 'response-body-value', bodyEncoding: 'text',
        },
        inputs: [{ sourceNodeId: 'source', sourceKey: 'token', targetKey: 'credential', value: 'input-field-value' }],
        outputs: { token: 'output-field-value' },
      }],
    }));
  });
  context.after(() => server.close());

  // 单独运行已有实例只输出运行标识和状态，不复制完整 Step。
  const started = await cli(['instance', 'run', '--project', project.id, '--id', 'existing-instance', '--url', origin]);
  assert.equal(started.code, 0, started.stderr);
  assert.deepEqual(JSON.parse(started.stdout), {
    projectId: project.id, instanceId: 'existing-instance', id: 'snapshot-run', status: 'SUCCEEDED',
  });

  // 创建后立即运行使用同一摘要边界，新增传输字段不能进入嵌套的 run 结果。
  const created = await cli(['instance', 'create', '--project', project.id, '--file', '-', '--run', '--url', origin],
    '{"id":"new-instance","name":"新建实例","testCaseId":"case-one","baseUrl":"http://127.0.0.1:9000"}');
  assert.equal(created.code, 0, created.stderr);
  assert.deepEqual(JSON.parse(created.stdout), {
    projectId: project.id, id: 'new-instance', name: '新建实例',
    run: { id: 'snapshot-run', status: 'SUCCEEDED' },
  });
  assert.doesNotMatch(started.stdout + started.stderr + created.stdout + created.stderr, /header-value|body-value|field-value/);
});

test('CLI 创建实例后运行失败仍报告已创建的实例，不重试创建或运行', async (context) => {
  let project = { id: 'partial-project', revision: 0, name: '部分成功', endpoints: [], testCases: [], instances: [] };
  let saves = 0;
  let starts = 0;

  // 保存成功后模拟运行入口不可用，不能把两次独立请求描述成整体回滚。
  const { server, origin } = await fixture(async (request, response) => {
    response.setHeader('Content-Type', 'application/json');
    if (request.method === 'GET') {
      response.end(JSON.stringify([project]));
      return;
    }
    if (request.method === 'PUT') {
      const document = await requestDocument(request);
      saves += 1;
      project = { ...document, revision: document.revision + 1 };
      response.end(JSON.stringify(project));
      return;
    }

    starts += 1;
    response.statusCode = 503;
    response.end('{"message":"运行服务暂不可用"}');
  });
  context.after(() => server.close());

  const result = await cli(['instance', 'create', '--project', project.id, '--file', '-', '--run', '--url', origin],
    '{"id":"created-before-failure","name":"已保存实例","testCaseId":"case-one","baseUrl":"http://127.0.0.1:9000"}');
  assert.equal(result.code, 1);
  assert.deepEqual(JSON.parse(result.stdout), {
    projectId: project.id, id: 'created-before-failure', name: '已保存实例',
  });
  assert.match(result.stderr, /已创建/);
  assert.match(result.stderr, /created-before-failure/);
  assert.equal(project.instances[0].id, 'created-before-failure');
  assert.equal(saves, 1);
  assert.equal(starts, 1);
});

test('CLI 删除项目被拒绝时保留服务端原因且不重试', async (context) => {
  let deletes = 0;

  // 409 既可能是旧版本，也可能是项目仍在运行，不能统一误报为版本冲突。
  const { server, origin } = await fixture((request, response) => {
    response.setHeader('Content-Type', 'application/json');
    if (request.method === 'GET') {
      response.end('[{"id":"busy-project","revision":3,"name":"运行中的项目"}]');
      return;
    }
    assert.equal(request.method, 'DELETE');
    assert.equal(request.url, '/api/projects/busy-project?revision=3');
    deletes += 1;
    response.statusCode = 409;
    response.end('{"message":"项目存在未完成运行，暂不能删除"}');
  });
  context.after(() => server.close());

  const result = await cli(['project', 'delete', '--project', 'busy-project', '--url', origin]);
  assert.equal(result.code, 1);
  assert.equal(result.stdout, '');
  assert.match(result.stderr, /未完成运行/);
  assert.equal(deletes, 1);
});

test('CLI 拒绝缺少必填项和不适用参数，不发出任何请求', async (context) => {
  let requests = 0;
  const { server, origin } = await fixture((request, response) => {
    requests += 1;
    request.resume();
    response.statusCode = 500;
    response.end();
  });
  context.after(() => server.close());

  // 禁止静默忽略参数，避免把用户要求的创建运行降级成其他动作。
  const invalidCommands = [
    ['project', 'create'],
    ['project', 'create', '--name', ' '],
    ['project', 'create', '--name', '项目', '--run'],
    ['project', 'delete'],
    ['project', 'delete', '--project', 'p', '--id', 'i'],
    ['endpoint', 'list', '--project', 'p', '--file', '-'],
    ['case', 'create', '--project', 'p', '--file', '-', '--run'],
    ['instance', 'create', '--project', 'p'],
    ['instance', 'create', '--project', 'p', '--file', '-', '--id', 'i'],
    ['instance', 'run', '--project', 'p'],
    ['instance', 'run', '--project', 'p', '--id', 'i', '--file', '-'],
    ['instance', 'delete', '--project', 'p', '--id', ' '],
    ['instance', 'stop', '--project', 'p', '--id', 'i'],
  ];
  for (const command of invalidCommands) {
    const result = await cli([...command, '--url', origin], '{}');
    assert.equal(result.code, 2, command.join(' ') + ': ' + result.stderr);
    assert.equal(result.stdout, '');
  }
  assert.equal(requests, 0);
});
