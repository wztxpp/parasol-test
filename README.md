# Parasol Test

一个本地运行的 API 测试工作台。Vue 负责项目管理、调用链编排和运行视图；Spring Boot 负责持久化、后台执行和真实 HTTP 请求；MySQL 保留定义及运行历史。

- **项目**：左栏展开项目后可分别进入接口定义列表、测试用例列表和测试实例列表。
- **测试用例**：由有序的测试用例节点组成。每个节点引用接口定义，配置期望状态码、前后置操作和数据连接。
- **测试实例**：选择一个用例，配置目标地址、默认变量和节点间隔。不同实例可以运行同一个用例，但各自上下文独立。
- **运行**：每次点击运行生成独立报告。实例行展示最近一次结果，可展开查看本实例历史；移除实例配置不会删除已保存的报告。界面跟随节点进度，展示最终成功或失败、状态码、节点耗时、实际请求与响应，以及节点间传递的字段和值。失败后跳过剩余节点，全部成功时点亮整条链。

## 执行结果展示要求

无论后续如何修改功能、界面或实现，都必须保证测试实例的最终执行结果便于截图，能够在截图中一目了然地看出执行成功或失败，并清楚展示本次执行的传输信息。

传输信息包括实际请求的方法、地址、应用请求头和正文，响应头和正文，以及节点间传递的来源字段、目标字段和值。页面以运行记录为准；历史中没有保存的内容明确标注未记录，不用当前配置推算。HTTP 状态码与节点结果分别展示，收到 HTTP 200 仍可能因后置断言失败而判为失败。

## Windows 本地启动

日常开发的前后端启动、停止及本地配置见 [本地部署指引](deploy-guide.md)。

### 方案 A：Docker Compose

需要 Docker Desktop 已启动。在项目根目录运行：

```powershell
Copy-Item .env.example .env
notepad .env
docker compose up --build -d
```

启动前，为 `PARASOL_DB_PASSWORD` 和 `PARASOL_DB_ROOT_PASSWORD` 分别填写本地专用密码。打开 **http://127.0.0.1:18083**，点 **创建示例项目**，然后运行 **本地示例**。示例内置在同一个 Spring 服务，不需要真实账号或外部接口。

停止用 `docker compose down`。MySQL 数据保留在卷里；不要加 `-v`，除非确实要清空数据库。MySQL 容器的初始密码只在首次初始化数据卷时生效。

### 方案 B：直接运行，访问宿主机或内网接口更方便

安装 Java 21、Maven 3.9、Node 22.12+ 和 MySQL 8.4。先在 MySQL 建立 `parasol_test` 数据库，使用对该库有迁移与读写权限的账号。生产凭据不要写入 Git。Spring 启动时由 Flyway 创建应用表。

本机复用 VA 的 MySQL，连接信息保存在项目根目录的 `local.yml` 中。从项目根目录或 `backend` 目录启动时会自动读取，无需额外启动参数。该文件已被 Git 忽略，不提交实际连接信息。

没有 `local.yml` 时，可通过以下环境变量指定连接；已配置该文件时，直接执行下方构建和启动命令即可。

```powershell
$env:PARASOL_DB_URL = 'jdbc:mysql://127.0.0.1:3306/parasol_test'
$env:PARASOL_DB_USER = 'parasol'
$env:PARASOL_DB_PASSWORD = '<本地数据库密码>'
$env:PARASOL_ALLOWED_ORIGINS = 'http://127.0.0.1:18083,http://127.0.0.1:9000'

Push-Location frontend
npm ci
npm run build
Pop-Location

mvn -f backend/pom.xml verify
java -jar backend/target/parasol-test-0.1.0-SNAPSHOT.jar
```

`local.yml` 使用标准 Spring 配置项 `spring.datasource.url`、`username`、`password` 与 `parasol.allowed-origins`。如需使用其他私有文件，启动时用 `--spring.config.additional-location=file:./文件名.yml` 指定。不要提交私有文件。

若使用开发模式，先启动 Spring 后端，再在 `frontend` 下运行 `npm run dev`，打开 **http://127.0.0.1:5183**。它用 Vite 将 `/api` 代理到本机 18083。

## 用两步示例理解参数连接

1. **签发示例凭证**：从响应 `/token` 与 `/userId` 提取输出。后置 `addContextEntry` 用实例变量和响应字段组成请求标签。
2. **核对示例资料**：显式连线将上一节点的 `userId` 映射为本节点的 `profileId`；路径使用 `${profileId}`。前置 `addHeader` 加入凭证与标签，`removeHeader` 删除多余头。响应后提取 `/id`，再用 `assertEquals` 比对期待值。

`intervalMs` 是一次运行中两个节点之间的等待毫秒数，不是定时计划。后置脚本只能设置或断言上下文，不能修改已经发出的请求。脚本是声明式操作，不运行任意 JavaScript。完整定义见 [API 契约](docs/api.md)。

## 本地边界

- 这是单机工作台，不提供团队登录和多人数据隔离，不要开放给公网或不可信用户。
- 可运行的请求目标必须列在 `PARASOL_ALLOWED_ORIGINS`。每项是完整的 scheme、host 和可选端口，不填路径。实际请求从 Java 进程发出；在容器内，`127.0.0.1` 指的是应用容器。访问 Windows 宿主机服务时可按网络配置使用 `host.docker.internal` 或直接跑 Java。
- 只对获授权的测试服务运行。默认只允许本地内置示例，禁用重定向，限制单请求体积、超时及并发。改用本机端口时保留或补上该端口对应的示例源。
- 运行记录保存状态、状态码、节点耗时、错误和执行时取得的请求、响应、连线输入及提取输出，保留实际头、正文与字段值，供结果页核对和截图。实例变量与接口请求头也属于已保存的项目配置；不要在共享环境存真实令牌。一次运行的上下文不会回写配置。
- 失败或服务重启时不自动重放请求；错误不代表目标系统一定没有处理过请求。

## 代码入口

- `frontend/src/App.vue`：项目、定义、实例和运行视图；`components/ChainEditor.vue` 处理节点编辑及连线。
- `backend/.../web/WorkbenchController.java`：HTTP API；`ProjectValidation.java` 逐项核验引用；`RunService.java` 排队与保存进度。
- `backend/.../runner/RunnerService.java`：按链运行和维护上下文；`RequestTransport.java` 限定 HTTP 请求边界。
- `backend/.../store/WorkbenchStore.java`：参数化 SQL、版本冲突检测和运行历史。

## 验证

升级已有数据库时先停止旧版应用并备份数据库。Flyway V2 会回填运行的实例索引，不修改原报告正文。MySQL 的 DDL 不能与整次回填一起回滚，升级失败时先保留错误和备份，不要直接重复迁移。

默认的 Maven 测试使用 H2（MySQL 兼容模式）和真实 loopback HTTP，避免接触已有数据。CI 使用临时 MySQL 8.4 运行同一套测试。自己复核 MySQL 时，`PARASOL_TEST_DB_URL`、`PARASOL_TEST_DB_USER`、`PARASOL_TEST_DB_PASSWORD` 只能指向专用测试库：测试会迁移并写入该库。

## CLI：管理项目、接口、用例和实例

CLI 使用 Node.js，不需要额外安装依赖。先按 [本地部署指引](deploy-guide.md) 启动后端，以下示例从本仓库根目录执行。Codex 的操作流程维护在仓库内 [parasol-cli Skill](.agents/skills/parasol-cli/SKILL.md)，与 CLI 一起更新；全局入口 `C:/Users/wangzhetong/.codex/skills/parasol-cli` 通过目录链接指向同一份源文件，可在其他项目使用。

从其他项目调用时，使用 `node D:/work_space/parasol-test/cli/parasol.mjs ...`，`--file` 传入对应项目 JSON 文件的绝对路径。工作目录无需切换到 Parasol 仓库，也不需要复制 Skill 或 CLI。

下面逐步创建项目、两个接口、一个用例和一个实例；每条命令成功后再执行下一条：

```powershell
$project = node cli/parasol.mjs project create --name 'CLI 示例项目' | ConvertFrom-Json
$projectId = $project.id
node cli/parasol.mjs endpoint create --project $projectId --file cli/examples/session.json
node cli/parasol.mjs endpoint create --project $projectId --file cli/examples/profile.json
node cli/parasol.mjs case create --project $projectId --file cli/examples/login-case.json
node cli/parasol.mjs instance create --project $projectId --file cli/examples/instance.json
```

创建实例默认不运行。需要执行已有实例时：

```powershell
node cli/parasol.mjs instance run --project $projectId --id cli-local-instance
```

也可以在**创建新实例**的命令末尾加 `--run`，保存成功后立即提交一次运行；已有实例使用 `instance run`，不要重复创建。CLI 只返回运行标识和状态摘要，`QUEUED` 表示已提交；最终结果、实际请求与响应、节点间传递的字段和值在网页运行详情中查看。若实例创建成功、后续运行请求失败，CLI 会保留并输出实例标识，同时返回非零退出码，不自动重试。

四类资源均可查询，删除时指定已有 ID：

```powershell
node cli/parasol.mjs project list
node cli/parasol.mjs endpoint list --project $projectId
node cli/parasol.mjs case list --project $projectId
node cli/parasol.mjs instance list --project $projectId
```

需要移除上述示例配置时，按引用关系逆序删除：

```powershell
node cli/parasol.mjs instance delete --project $projectId --id cli-local-instance
node cli/parasol.mjs case delete --project $projectId --id cli-login-case
node cli/parasol.mjs endpoint delete --project $projectId --id cli-profile
node cli/parasol.mjs endpoint delete --project $projectId --id cli-session
node cli/parasol.mjs project delete --project $projectId
```

被用例引用的接口、被实例引用的用例不能直接删除，也不会自动级联删除依赖。删除实例只移除配置，保留历史且不停止已经提交的运行。删除项目会一并删除项目内全部配置和运行历史；存在排队或运行中的任务时拒绝删除，等运行结束后再执行。

接口、用例和实例均通过 JSON 创建，用 `--file -` 可从标准输入读取。用例 `nodes` 按顺序执行，节点通过 `endpointId` 绑定接口，并通过 `exports`、`inputs` 连接参数；实例通过 `testCaseId` 选择用例，填写 `name`、`baseUrl`，可选 `id`、`intervalMs`、`variables`。未填的节点间隔默认 300 ms、变量默认空对象。完整字段见 [API 契约](docs/api.md)，示例实例指向本机 18083 的内置测试接口。

非默认后端端口用 `--url http://127.0.0.1:端口` 或环境变量 `PARASOL_URL`；它不修改实例的被测服务地址。写入沿用项目版本校验，发生冲突时退出，不覆盖他人修改。CLI 调用后端执行测试，不直接发被测请求，不回显请求头值、正文或变量。`--help` 显示完整命令；退出码 0 表示命令成功，1 表示读写失败，2 表示参数错误。CLI 测试命令为 `node --test cli/parasol.test.mjs`。
