# 本地部署指引

适用于 Windows PowerShell，项目目录为 `D:\work_space\parasol-test`。更换目录时调整下方命令中的路径。

## 日常开发启动

已有根目录 `local.yml` 且 MySQL 正常运行时，开两个终端分别启动。

后端：

```powershell
cd D:\work_space\parasol-test
mvn -f backend/pom.xml spring-boot:run
```

前端：

```powershell
cd D:\work_space\parasol-test\frontend
npm run dev
```

首次运行或依赖发生变化时，先在 `frontend` 目录执行 `npm ci`。

| 服务 | 默认地址 | 用途 |
| --- | --- | --- |
| 前端 | http://127.0.0.1:5183 | 浏览器访问工作台 |
| 后端 | http://127.0.0.1:18083 | Spring Boot API |

前端端口在 `frontend/vite.config.ts` 中配置，`/api` 由 Vite 代理到后端 18083。启动后以终端实际输出的地址为准；端口被占用时，Vite 可能选择下一个可用端口。

## 停止服务

在前端和后端各自的终端按 `Ctrl+C`。如果通过 IDEA 启动后端，使用对应运行窗口的停止按钮。停止项目不需要关闭共用的 MySQL。

## 首次准备

安装 Java 21、Maven 3.9、Node.js 22.12+ 和 MySQL 8.4，确保 `java`、`mvn`、`node`、`npm` 命令可用。若提示找不到 `mvn`，将 Maven 的 `bin` 目录加入 PATH 后重新打开终端，也可以使用 IDEA 的 Maven 运行配置执行 `spring-boot:run`。

本机当前终端未配置 `mvn` 命令，已验证可用的 Java 21 和 IDEA 自带 Maven 路径如下。在项目根目录执行即可启动后端，`JAVA_HOME` 仅对当前终端生效；IDEA 升级或迁移后需核对路径：

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\corretto-21.0.5"
& 'C:\Program Files\JetBrains\IntelliJ IDEA 2024.3.2\plugins\maven\lib\maven3\bin\mvn.cmd' -f backend/pom.xml spring-boot:run
```

本机复用已有 VA MySQL，使用 `parasol_test` 数据库。数据库需要预先存在，连接账号需有该库的迁移和读写权限；应用表由 Spring Boot 启动时的 Flyway 迁移创建。

连接信息维护在项目根目录的 `local.yml`。已有文件直接复用，不要用示例覆盖。首次配置的结构如下，按实际连接填写：

```yaml
spring:
  datasource:
    url: jdbc:mysql://127.0.0.1:3306/parasol_test
    username: <本地数据库账号>
    password: <本地数据库密码>
parasol:
  allowed-origins: http://127.0.0.1:18083,http://127.0.0.1:9000
```

从项目根目录或 `backend` 目录启动时会自动读取根目录 `local.yml`，无需额外参数。该文件已被 Git 忽略，实际连接信息不要写入本指引或提交到仓库。

`allowed-origins` 配置的是测试执行器允许访问的被测服务地址，包含协议、主机及端口，不带路径；多个地址用逗号分隔。18083 对应内置示例，9000 仅为本地被测服务示例，按实际目标调整。前端改为 5183 不需要将其加入这个列表。

## 本地打包运行

需要由后端统一提供页面时，从项目根目录依次执行；每一步成功后再继续下一步：

```powershell
cd D:\work_space\parasol-test
Push-Location frontend
npm ci
npm run build
Pop-Location
mvn -f backend/pom.xml verify
java -jar backend/target/parasol-test-0.1.0-SNAPSHOT.jar
```

前端构建结果会打入 JAR。此模式打开 http://127.0.0.1:18083，无需另开 `npm run dev`。切换运行方式前，先停止原后端，避免占用同一个端口。

默认后端验证使用临时 H2 数据库；`PARASOL_TEST_DB_*` 仅用于专用测试库。已有数据库升级前先停止旧应用并备份，详情见 [README 的验证说明](README.md#验证)。

## 启动后使用

日常流程为：创建项目 → 新建接口 → 新建测试用例并添加接口节点 → 新建测试实例、选择用例并填写基础地址 → 保存项目 → 运行实例。

用例本身是调用链定义，实例保存用例、目标地址、变量和节点间隔。网页上在“测试实例”中创建配置并运行，用例列表没有直接创建并启动实例的快捷入口。

CLI 也支持创建、查询和删除项目、接口、用例、实例，实例创建默认不运行，可加 `--run` 或之后单独运行。完整命令示例见 [README 的 CLI 说明](README.md#cli管理项目接口用例和实例)。Codex 使用 [parasol-cli Skill](.agents/skills/parasol-cli/SKILL.md) 操作；其全局入口通过目录链接指向本仓库源，可在其他项目调用。功能和参数变化时同步维护仓库中的 CLI、Skill 及示例。

可用“创建示例项目”检查基本运行流程，选择“本地示例”实例运行后查看节点结果和运行历史。内置示例使用同一个后端服务。

Docker Compose 启动方式继续参见 [README](README.md#方案-adocker-compose)。
