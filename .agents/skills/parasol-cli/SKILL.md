---
name: parasol-cli
description: 在任意项目中通过本机 Parasol CLI 管理测试项目、接口、用例、实例并按需运行；用户要求增强 Parasol 能力时，定位到 parasol-test 仓库修改 CLI 或工作台实现，不用于修改被测项目的业务代码。
---

# Parasol CLI

本机 Parasol 仓库位于 `D:\work_space\parasol-test`。无论当前工作在哪个项目，都用绝对路径调用同一个 CLI，先核对当前参数：

```powershell
node 'D:\work_space\parasol-test\cli\parasol.mjs' --help
```

下方命令表的子命令接在这个入口之后。`--file` 使用定义文件的绝对路径，或用 `--file -` 从标准输入读取；定义可来自当前业务项目，无需复制 CLI 或切换项目。当前代码仓库与 Parasol 内的测试项目是不同概念，使用 `--project` 选择工作台中的项目 ID。

## 本地服务与端口

| 服务 | 默认地址 | 用途 |
| --- | --- | --- |
| 前端 | `http://127.0.0.1:5183` | 浏览器访问开发模式工作台，`/api` 代理到后端 18083 |
| 后端 | `http://127.0.0.1:18083` | CLI 和工作台 API |

只使用 CLI 时需要后端启动，前端可以不启动。`--url` 或 `PARASOL_URL` 指定的是后端地址；实例的 `baseUrl` 则是被测服务地址。打包模式由后端 18083 同时提供页面。

启动前检查 5183、18083 的监听进程及归属：已是本项目服务时复用，其他项目占用时说明冲突，不擅自停止对方进程或改其端口。前端配置在 `frontend/vite.config.ts`，后端默认端口在 `backend/src/main/resources/application.yml`；实际启动参数或私有配置可能覆盖默认值。Vite 遇到占用可能自动换端口，应核对终端输出，不能仍按 5183 宣称已启动成功。

CLI 提示无法连接、连接被拒绝或超时时，先核对后端地址、18083 的监听进程和启动日志。确认后端未运行时，明确说明“本地 Parasol 后端尚未启动或启动失败”，按 [本地部署指引](D:/work_space/parasol-test/deploy-guide.md) 处理。HTTP 参数错误、版本冲突和测试运行 `FAILED` 应按实际错误处理，不能一概解释为服务未启动；写入请求失败后的核对规则见下方“结果与删除边界”。

## 按需求组织操作

- 项目是配置容器；接口是请求定义；用例是引用接口的有序调用链；实例是绑定用例、基础地址、变量和节点间隔的可运行配置；运行是一次执行记录。
- 用户已有项目或对象时，先使用对应 `list` 命令定位 ID，复用已存在的配置。不要为执行已有实例重复创建项目、用例或实例。
- 创建实例默认只保存配置。只有用户要求执行时，才对新实例加 `--run`，或对已有实例调用 `instance run`。不用启动浏览器就能完成 CLI 操作。
- 按用户指定范围修改。删除依赖中的接口或用例被拒绝时，说明仍被引用的关系；不要擅自删除依赖项来绕过校验。用户要求整条配置清理时，按实例、用例、接口的顺序删除。

## 命令与输入

| 对象 | 查询 | 创建 | 删除或运行 |
| --- | --- | --- | --- |
| 项目 | `project list` | `project create --name "名称"` | `project delete --project ID` |
| 接口 | `endpoint list --project ID` | `endpoint create --project ID --file 接口.json` | `endpoint delete --project ID --id 接口ID` |
| 用例 | `case list --project ID` | `case create --project ID --file 用例.json` | `case delete --project ID --id 用例ID` |
| 实例 | `instance list --project ID` | `instance create --project ID --file 实例.json [--run]` | `instance delete --project ID --id 实例ID`；`instance run --project ID --id 实例ID` |

接口、用例、实例的定义使用 UTF-8 JSON。字段按 [API 契约](D:/work_space/parasol-test/docs/api.md) 构造，优先参考仓库 [接口示例](D:/work_space/parasol-test/cli/examples/session.json)、[用例示例](D:/work_space/parasol-test/cli/examples/login-case.json)、[实例示例](D:/work_space/parasol-test/cli/examples/instance.json)。完整 PowerShell 创建与清理示例在 [README](D:/work_space/parasol-test/README.md#cli管理项目接口用例和实例)。

实例需要 `name`、`testCaseId`、`baseUrl`；`id` 可省略，`intervalMs` 默认 300，`variables` 默认 `{}`。`baseUrl` 是被测服务源，与 CLI 的 `--url` 含义不同。可运行目标由后端 `parasol.allowed-origins` 限定；不因创建或运行实例而擅自修改允许列表。

## 结果与删除边界

- 标准输出是 JSON，沿用返回 ID 串联后续命令。CLI 的创建、查询与运行命令仅回显标识和必要摘要，不回显配置或运行报告中的请求头、正文、变量、传递字段值及私有数据库信息。
- 退出码 0 表示命令成功，1 表示读写失败，2 表示参数错误。每步检查退出码后再继续依赖操作。写入失败或版本冲突时不自动重试，先核对当前状态。
- 实例创建成功但可选运行失败时，保留已创建实例标识并报告部分成功；不要重新执行创建命令。`QUEUED` 仅表示已提交，最终状态通过网页或既有运行查询 API 核对，不声称测试已经成功。
- 网页运行详情展示最终成功或失败，以及执行时保存的实际请求、响应、节点间传递字段和值，可用于截图核对。HTTP 200 不代表节点校验成功；旧历史缺少的传输内容标注未记录，不从当前配置推算。
- 删除实例保留历史，也不停止已提交的运行。删除项目会移除其全部配置和历史；存在排队或运行任务时拒绝删除。没有停止运行命令；删除配置或历史不会撤销被测服务已收到的请求。

## 功能增强入口

用户要求增强 CLI 或测试工作台功能时，到 `D:\work_space\parasol-test` 项目修改。先读取该项目的 [AGENTS.md](D:/work_space/parasol-test/AGENTS.md) 和现有实现；CLI 入口为 [cli/parasol.mjs](D:/work_space/parasol-test/cli/parasol.mjs)，需要配套 API、运行逻辑或页面能力时，按需求修改同仓库的 `backend`、`frontend`。增强实现在这个仓库统一维护，其他项目继续调用这里的 CLI。

完成后按项目规则验证，同步更新 CLI、本 Skill、受影响的契约文档、测试及示例。仅要求使用已有功能时，执行对应操作即可，不自动扩展功能。

## 全局使用与同项目维护

本机全局入口 `C:\Users\wangzhetong\.codex\skills\parasol-cli` 链接到仓库内的 `.agents/skills/parasol-cli`，其他项目也可使用。唯一维护源仍在 Parasol 仓库，修改源文件即更新全局入口，不另存一份内容副本。仓库移动后同步调整全局链接及本 Skill 中的路径。

相关功能、参数或契约变化时，同步更新 [CLI 实现](D:/work_space/parasol-test/cli/parasol.mjs)、[CLI 测试](D:/work_space/parasol-test/cli/parasol.test.mjs)、本 Skill 及受影响的文档和示例；先核对实际 `--help` 与执行行为，再描述支持范围。维护 Parasol 代码时按其 [AGENTS.md](D:/work_space/parasol-test/AGENTS.md) 验证；从其他项目调用 CLI 不需要执行 Parasol 的构建流程。
