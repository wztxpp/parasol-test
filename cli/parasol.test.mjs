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
