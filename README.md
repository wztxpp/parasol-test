# Parasol Test

一个本地运行的 API 测试工作台。Vue 负责项目管理、调用链编排和运行视图；Spring Boot 负责持久化、后台执行和真实 HTTP 请求；MySQL 保留定义及运行历史。

- **项目**：左栏展开项目后可分别进入接口定义列表、测试用例列表和测试实例列表。
- **测试用例**：由有序的测试用例节点组成。每个节点引用接口定义，配置期望状态码、前后置操作和数据连接。
- **测试实例**：选择一个用例，配置目标地址、默认变量和节点间隔。不同实例可以运行同一个用例，但各自上下文独立。
- **运行**：每次点击运行生成独立报告。实例行展示最近一次结果，可展开查看本实例历史；移除配置不会删除已保存的报告。界面跟随节点进度，展示状态码、耗时和输出键。失败后跳过剩余节点，全部成功时点亮整条链。

## Windows 本地启动

### 方案 A：Docker Compose

需要 Docker Desktop 已启动。在项目根目录运行：

```powershell
Copy-Item .env.example .env
notepad .env
docker compose up --build -d
```

启动前，为 `PARASOL_DB_PASSWORD` 和 `PARASOL_DB_ROOT_PASSWORD` 分别填写本地专用密码。打开 **http://127.0.0.1:8080**，点 **创建示例项目**，然后运行 **本地示例**。示例内置在同一个 Spring 服务，不需要真实账号或外部接口。

停止用 `docker compose down`。MySQL 数据保留在卷里；不要加 `-v`，除非确实要清空数据库。MySQL 容器的初始密码只在首次初始化数据卷时生效。

### 方案 B：直接运行，访问宿主机或内网接口更方便

安装 Java 21、Maven 3.9、Node 22.12+ 和 MySQL 8.4。先在 MySQL 建立 `parasol_test` 数据库，使用对该库有迁移与读写权限的账号。生产凭据不要写入 Git。Spring 启动时由 Flyway 创建应用表。

本机复用 VA 的 MySQL，连接信息保存在项目根目录的 `local.yml` 中。从项目根目录或 `backend` 目录启动时会自动读取，无需额外启动参数。该文件已被 Git 忽略，不提交实际连接信息。

没有 `local.yml` 时，可通过以下环境变量指定连接；已配置该文件时，直接执行下方构建和启动命令即可。

```powershell
$env:PARASOL_DB_URL = 'jdbc:mysql://127.0.0.1:3306/parasol_test'
$env:PARASOL_DB_USER = 'parasol'
$env:PARASOL_DB_PASSWORD = '<本地数据库密码>'
$env:PARASOL_ALLOWED_ORIGINS = 'http://127.0.0.1:8080,http://127.0.0.1:9000'

Push-Location frontend
npm ci
npm run build
Pop-Location

mvn -f backend/pom.xml verify
java -jar backend/target/parasol-test-0.1.0-SNAPSHOT.jar
```

`local.yml` 使用标准 Spring 配置项 `spring.datasource.url`、`username`、`password` 与 `parasol.allowed-origins`。如需使用其他私有文件，启动时用 `--spring.config.additional-location=file:./文件名.yml` 指定。不要提交私有文件。

若使用开发模式，先启动 Spring 后端，再在 `frontend` 下运行 `npm run dev`。它用 Vite 将 `/api` 代理到本机 8080。

## 用两步示例理解参数连接

1. **签发示例凭证**：从响应 `/token` 与 `/userId` 提取输出。后置 `addContextEntry` 用实例变量和响应字段组成请求标签。
2. **核对示例资料**：显式连线将上一节点的 `userId` 映射为本节点的 `profileId`；路径使用 `${profileId}`。前置 `addHeader` 加入凭证与标签，`removeHeader` 删除多余头。响应后提取 `/id`，再用 `assertEquals` 比对期待值。

`intervalMs` 是一次运行中两个节点之间的等待毫秒数，不是定时计划。后置脚本只能设置或断言上下文，不能修改已经发出的请求。脚本是声明式操作，不运行任意 JavaScript。完整定义见 [API 契约](docs/api.md)。

## 本地边界

- 这是单机工作台，不提供团队登录和多人数据隔离，不要开放给公网或不可信用户。
- 可运行的请求目标必须列在 `PARASOL_ALLOWED_ORIGINS`。每项是完整的 scheme、host 和可选端口，不填路径。实际请求从 Java 进程发出；在容器内，`127.0.0.1` 指的是应用容器。访问 Windows 宿主机服务时可按网络配置使用 `host.docker.internal` 或直接跑 Java。
- 只对获授权的测试服务运行。默认只允许本地内置示例，禁用重定向，限制单请求体积、超时及并发。改用本机端口时保留或补上该端口对应的示例源。
- 运行记录只保存状态、状态码、耗时、错误类别及输出键，不记录实际头、正文或提取值。实例变量与接口请求头属于项目配置，会存入 MySQL；不要在共享环境存真实令牌。一次运行的上下文不会回写配置。
- 失败或服务重启时不自动重放请求；错误不代表目标系统一定没有处理过请求。

## 代码入口

- `frontend/src/App.vue`：项目、定义、实例和运行视图；`components/ChainEditor.vue` 处理节点编辑及连线。
- `backend/.../web/WorkbenchController.java`：HTTP API；`ProjectValidation.java` 逐项核验引用；`RunService.java` 排队与保存进度。
- `backend/.../runner/RunnerService.java`：按链运行和维护上下文；`RequestTransport.java` 限定 HTTP 请求边界。
- `backend/.../store/WorkbenchStore.java`：参数化 SQL、版本冲突检测和运行历史。

## 验证

升级已有数据库时先停止旧版应用并备份数据库。Flyway V2 会回填运行的实例索引，不修改原报告正文。MySQL 的 DDL 不能与整次回填一起回滚，升级失败时先保留错误和备份，不要直接重复迁移。

默认的 Maven 测试使用 H2（MySQL 兼容模式）和真实 loopback HTTP，避免接触已有数据。CI 使用临时 MySQL 8.4 运行同一套测试。自己复核 MySQL 时，`PARASOL_TEST_DB_URL`、`PARASOL_TEST_DB_USER`、`PARASOL_TEST_DB_PASSWORD` 只能指向专用测试库：测试会迁移并写入该库。

## CLI：用 JSON 创建接口和测试用例

CLI 不需要额外依赖。先启动真实后端，在网页新建一个空项目。在 PowerShell 里从项目根目录运行：

```powershell
node cli/parasol.mjs project list
$projectId = '<上一条命令输出的目标项目 ID>'
node cli/parasol.mjs endpoint create --project $projectId --file cli/examples/session.json
node cli/parasol.mjs endpoint create --project $projectId --file cli/examples/profile.json
node cli/parasol.mjs case create --project $projectId --file cli/examples/login-case.json
node cli/parasol.mjs case list --project $projectId
```

这会写入与网页相同的项目；刷新网页后可以继续编辑或新建实例。用例 JSON 的 `nodes` 按执行顺序排列；节点通过 `endpointId` 绑定接口，通过 `exports`、`inputs` 配置连线，通过 `before`、`after` 配置脚本。示例指向内置测试接口；若要运行，可在网页创建该用例的实例，把基础地址填成当前服务的本机地址。

需要从标准输入读取时用 `--file -`；非默认端口用 `--url http://127.0.0.1:端口` 或环境变量 `PARASOL_URL`。版本冲突会退出，不覆盖他人变更。CLI 不直接发被测接口请求，也不会回显请求头值、正文或上下文变量。
