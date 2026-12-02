package dev.parasol;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.parasol.model.RunModels.Run;
import dev.parasol.model.RunModels.InputValue;
import dev.parasol.model.RunModels.RequestSnapshot;
import dev.parasol.model.RunModels.ResponseSnapshot;
import dev.parasol.model.RunModels.Step;
import dev.parasol.model.RunModels.Status;
import dev.parasol.store.WorkbenchStore;
import dev.parasol.web.RunService;
import jakarta.annotation.Resource;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 从 HTTP 入口验证 Spring、SQL 持久层、后台执行器及真实 loopback 请求的衔接。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class WorkbenchIntegrationTest {

    private static final int TEST_PORT = freePort();

    @Resource
    private TestRestTemplate testRestTemplate;

    @Resource
    private WorkbenchStore workbenchStore;

    @Resource
    private ObjectMapper objectMapper;

    @Resource
    private JdbcClient jdbcClient;

    @Resource
    private RunService runService;

    /**
     * 将本测试的 HTTP 端口、允许的目标和临时数据库设置为同一隔离环境。
     * @param registry Spring 测试容器的动态属性注册器
     */
    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        // 只访问临时库和应用自带的示例，不使用真实业务数据库。
        registry.add("server.port", () -> TEST_PORT);
        registry.add("parasol.allowed-origins", () -> "http://127.0.0.1:" + TEST_PORT);
        // CI 提供抛弃型 MySQL；常规本机测试不需要准备服务。
        Map<String, String> environment = System.getenv();
        registry.add("spring.datasource.url", () ->
            environment.getOrDefault("PARASOL_TEST_DB_URL", "jdbc:h2:mem:workbench;MODE=MySQL;DB_CLOSE_DELAY=-1"));
        registry.add("spring.datasource.username", () -> environment.getOrDefault("PARASOL_TEST_DB_USER", "sa"));
        registry.add("spring.datasource.password", () -> environment.getOrDefault("PARASOL_TEST_DB_PASSWORD", ""));
    }

    /**
     * 示例通过真实 HTTP 传递凭证和属性，历史接口保留当次请求、响应和节点传值。
     * @throws InterruptedException 等待后台任务时测试线程被中断
     */
    @Test
    void demoRunsThroughHttpAndStoresTransferHistory() throws InterruptedException {
        // 用工作台入口生成和持久化示例项目。
        ResponseEntity<JsonNode> created = request(HttpMethod.POST, "/api/demo", null);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String projectId = created.getBody().get("id").asText();
        String projectPath = "/api/projects/" + projectId;

        // 真实发起运行；初始报告只代表入队。
        ResponseEntity<JsonNode> queued = request(HttpMethod.POST, projectPath + "/instances/demo-local/runs", null);
        assertThat(queued.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String runPath = projectPath + "/runs/" + queued.getBody().get("id").asText();

        // 从和 UI 一样的轮询入口读终态。
        Instant deadline = Instant.now().plus(Duration.ofSeconds(12));
        JsonNode run = null;
        while (Instant.now().isBefore(deadline)) {
            run = request(HttpMethod.GET, runPath, null).getBody();
            String status = run.get("status").asText();
            if (status.equals("FAILED") || status.equals("SUCCEEDED")) {
                break;
            }
            Thread.sleep(60);
        }

        // 第二个真实示例接口校验路径、增加的两个请求头和被移除的头。
        assertThat(run).isNotNull();
        assertThat(run.get("status").asText()).as(run.toString()).isEqualTo("SUCCEEDED");
        assertThat(run.get("steps").get(1).get("httpStatus").asInt()).isEqualTo(200);
        JsonNode firstStep = run.get("steps").get(0);
        JsonNode secondStep = run.get("steps").get(1);
        assertThat(firstStep.get("expectedStatus").asInt()).isEqualTo(200);
        assertThat(firstStep.get("outputs").get("userId").asText()).isEqualTo("demo-42");
        assertThat(firstStep.get("response").get("body").asText()).contains("parasol-demo-token");
        assertThat(secondStep.get("request").get("url").asText()).endsWith("/api/demo/profile/demo-42");
        assertThat(secondStep.get("request").get("headers").get("Authorization").get(0).asText())
            .isEqualTo("Bearer parasol-demo-token");
        assertThat(secondStep.get("inputs").get(0).get("sourceNodeId").asText()).isEqualTo("issue-token");
        assertThat(secondStep.get("inputs").get(0).get("targetKey").asText()).isEqualTo("profileId");
        assertThat(secondStep.get("inputs").get(0).get("value").asText()).isEqualTo("demo-42");

        // 查询历史从数据库读到同一运行，而不是客户端临时合成状态。
        JsonNode history = request(HttpMethod.GET, projectPath + "/runs", null).getBody();
        assertThat(history.get(0).get("id")).isEqualTo(run.get("id"));
        assertThat(history.get(0).get("steps")).isEqualTo(run.get("steps"));
    }

    /**
     * 旧 JSON 记录不含新传输字段时仍可读取，不从当前配置补造历史内容。
     */
    @Test
    void readsLegacyHistoryWithoutInventingTransferValues() {
        // 直接写入旧版 JSON 形状，避免先经新模型序列化而掩盖缺字段场景。
        String projectId = request(HttpMethod.POST, "/api/projects", Map.of("name", "旧版报告"))
            .getBody().get("id").asText();
        String runId = UUID.randomUUID().toString();
        String startedAt = "2026-12-01T00:00:00Z";
        String document = """
            {"id":"%s","projectId":"%s","instanceId":"removed","instanceName":"旧实例",
             "status":"SUCCEEDED","startedAt":"%s","finishedAt":"%s","error":null,
             "steps":[{"nodeId":"old","name":"旧节点","status":"SUCCEEDED","httpStatus":200,
                       "durationMs":8,"error":null,"exports":["userId"]}]}
            """.formatted(runId, projectId, startedAt, startedAt);
        jdbcClient.sql("INSERT INTO parasol_run (id, project_id, instance_id, started_at, status, document)"
                + " VALUES (?, ?, ?, ?, ?, ?)")
            .params(runId, projectId, "removed", startedAt, "SUCCEEDED", document).update();

        // 通过真实查询入口读取，保留旧状态及输出键，缺少的值明确保持 null。
        JsonNode run = request(HttpMethod.GET, "/api/projects/" + projectId + "/runs/" + runId, null).getBody();
        JsonNode step = run.get("steps").get(0);
        assertThat(step.get("httpStatus").asInt()).isEqualTo(200);
        assertThat(step.get("exports").get(0).asText()).isEqualTo("userId");
        for (String field : List.of("expectedStatus", "request", "response", "inputs", "outputs")) {
            assertThat(step.get(field).isNull()).as(field).isTrue();
        }
    }

    /**
     * 停机恢复只结束未完成状态，不清空此前持久化的请求、响应及传值证据。
     */
    @Test
    void preservesTransferSnapshotsWhenClosingInterruptedRun() {
        // 插入确定的执行中快照，不实际发送请求，也不依赖进程被杀死的时机。
        String projectId = request(HttpMethod.POST, "/api/projects", Map.of("name", "中止报告"))
            .getBody().get("id").asText();
        Step step = new Step("node", "已有响应", Status.RUNNING, 200, null, null, List.of("id"), 200,
            new RequestSnapshot("POST", "http://127.0.0.1/example", Map.of(), "request"),
            new ResponseSnapshot(Map.of(), "response", "text"),
            List.of(new InputValue("before", "id", "linked", "value")), Map.of("id", "value"));
        Run active = new Run(UUID.randomUUID().toString(), projectId, "instance", "中止实例", Status.RUNNING,
            "2026-12-01T00:00:00Z", null, List.of(step), null);
        assertThat(workbenchStore.insertRun(active)).isTrue();

        // 使用正式恢复入口和存储读取路径核对字段，避免仅验证对象构造。
        runService.closeInterruptedRuns();
        Run recovered = workbenchStore.run(projectId, active.id()).orElseThrow();
        Step recoveredStep = recovered.steps().getFirst();
        assertThat(recovered.status()).isEqualTo(Status.FAILED);
        assertThat(recoveredStep.status()).isEqualTo(Status.FAILED);
        assertThat(recoveredStep.httpStatus()).isEqualTo(200);
        assertThat(recoveredStep.request()).isEqualTo(step.request());
        assertThat(recoveredStep.response()).isEqualTo(step.response());
        assertThat(recoveredStep.inputs()).isEqualTo(step.inputs());
        assertThat(recoveredStep.outputs()).isEqualTo(step.outputs());
    }

    /**
     * 实例历史按项目隔离，最新摘要每个实例一条，并保留移除的实例历史。
     */
    @Test
    void historiesGroupByProjectAndInstance() {
        // 创建两个真实项目；相同实例 ID 在不同项目里允许复用。
        String firstId = request(HttpMethod.POST, "/api/projects", Map.of("name", "实例历史甲"))
            .getBody().get("id").asText();
        String otherId = request(HttpMethod.POST, "/api/projects", Map.of("name", "实例历史乙"))
            .getBody().get("id").asText();

        // 直接注入已保存快照，以确定时间顺序并覆盖已移除配置的情况。
        Run old = savedRun(firstId, "shared", "2026-11-01T00:00:00.000Z");
        Run newest = savedRun(firstId, "shared", "2026-11-03T00:00:00.000Z");
        Run removed = savedRun(firstId, "removed", "2026-11-02T00:00:00.000Z");
        savedRun(otherId, "shared", "2026-11-04T00:00:00.000Z");

        // 验证首页摘要不返回同实例的较老记录，也不泄露别的项目。
        String root = "/api/projects/" + firstId + "/instances";
        JsonNode latest = request(HttpMethod.GET, root + "/latest-runs", null).getBody();
        assertThat(latest.size()).isEqualTo(2);
        assertThat(latest.get(0).get("id").asText()).isEqualTo(newest.id());
        assertThat(latest.get(1).get("id").asText()).isEqualTo(removed.id());

        // 同一实例历史只列本实例；已移除的配置仍可查看其报告。
        JsonNode ownRuns = request(HttpMethod.GET, root + "/shared/runs", null).getBody();
        assertThat(ownRuns.size()).isEqualTo(2);
        assertThat(ownRuns.get(1).get("id").asText()).isEqualTo(old.id());
        JsonNode removedRuns = request(HttpMethod.GET, root + "/removed/runs", null).getBody();
        assertThat(removedRuns.get(0).get("id").asText()).isEqualTo(removed.id());
    }

    /**
     * 为实例列表测试插入真实数据库记录，不执行任何 HTTP 目标。
     * @param projectId 通过项目接口创建的项目
     * @param instanceId 用于验证分组的稳定 ID
     * @param startedAt 测试指定的开始时间
     * @return 可与列表结果比较的已保存记录
     */
    private Run savedRun(String projectId, String instanceId, String startedAt) {
        // 不依赖当前实例仍存在，记录保留运行当时的名称。
        Run run = new Run(UUID.randomUUID().toString(), projectId, instanceId, instanceId,
            Status.SUCCEEDED, startedAt, startedAt, List.of(), null);
        workbenchStore.insertRun(run);
        return run;
    }

    /**
     * 两次使用同一旧版本保存时，只有第一次允许更新数据库。
     */
    @Test
    void staleSaveIsRejected() {
        // 从新建响应保存一个空的合法项目。
        JsonNode project = request(HttpMethod.POST, "/api/projects", Map.of("name", "并发编辑用例")).getBody();
        String path = "/api/projects/" + project.get("id").asText();
        ResponseEntity<JsonNode> accepted = request(HttpMethod.PUT, path, project);
        assertThat(accepted.getBody().get("revision").asInt()).isEqualTo(1);

        // 原快照已过期，不得悄悄覆盖第一次保存。
        ResponseEntity<JsonNode> rejected = request(HttpMethod.PUT, path, project);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    /**
     * 项目删除通过真实 HTTP 清理本项目历史，其他项目和已删除项目的入队边界保持正确。
     */
    @Test
    void projectDeletionRemovesOwnHistoryAndRejectsLateRun() {
        // 创建两个独立项目及已结束的历史，验证删除范围。
        String deletedId = request(HttpMethod.POST, "/api/projects", Map.of("name", "待删除项目"))
            .getBody().get("id").asText();
        String retainedId = request(HttpMethod.POST, "/api/projects", Map.of("name", "保留项目"))
            .getBody().get("id").asText();
        Run deletedRun = savedRun(deletedId, "local", "2026-12-01T00:00:00.000Z");
        Run retainedRun = savedRun(retainedId, "local", "2026-12-01T00:00:00.000Z");

        // 删除成功后配置与历史共同消失，不影响另一个项目。
        String deletePath = "/api/projects/" + deletedId + "?revision=0";
        assertThat(request(HttpMethod.DELETE, deletePath, null).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(workbenchStore.project(deletedId)).isEmpty();
        assertThat(workbenchStore.recentRuns(deletedId)).isEmpty();
        assertThat(workbenchStore.project(retainedId)).isPresent();
        assertThat(workbenchStore.run(retainedId, retainedRun.id())).isPresent();

        // 已删除项目不能再次删除，也不能凭旧快照插入运行记录。
        assertThat(request(HttpMethod.DELETE, deletePath, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(workbenchStore.insertRun(deletedRun)).isFalse();
        assertThat(workbenchStore.recentRuns(deletedId)).isEmpty();
    }

    /**
     * 删除必须携带有效且最新的版本，排队及执行中的记录会阻止删除并保留全部数据。
     */
    @Test
    void projectDeletionRejectsInvalidRevisionAndUnfinishedRuns() {
        // 先保存一次使版本递增，随后使用旧版本删除必须失败。
        JsonNode project = request(HttpMethod.POST, "/api/projects", Map.of("name", "删除边界")).getBody();
        String projectId = project.get("id").asText();
        String projectPath = "/api/projects/" + projectId;
        request(HttpMethod.PUT, projectPath, project);
        Run history = savedRun(projectId, "history", "2026-12-01T00:00:00.000Z");
        assertThat(request(HttpMethod.DELETE, projectPath + "?revision=0", null).getStatusCode())
            .isEqualTo(HttpStatus.CONFLICT);

        // 缺失、负数、非数字及溢出的版本均在入口拒绝，不能清理历史。
        for (String query : List.of("", "?revision=-1", "?revision=invalid", "?revision=9223372036854775808")) {
            assertThat(request(HttpMethod.DELETE, projectPath + query, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(workbenchStore.project(projectId)).isPresent();
            assertThat(workbenchStore.run(projectId, history.id())).isPresent();
        }

        // 插入确定的未完成快照，不依赖远程接口速度触发并发窗口。
        for (Status status : List.of(Status.QUEUED, Status.RUNNING)) {
            Run active = new Run(UUID.randomUUID().toString(), projectId, "active", "未结束实例", status,
                "2026-12-02T00:00:00.000Z", null, List.of(), null);
            assertThat(workbenchStore.insertRun(active)).isTrue();
            ResponseEntity<JsonNode> rejected = request(HttpMethod.DELETE, projectPath + "?revision=1", null);
            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(rejected.getBody().get("message").asText()).contains("未完成");
            assertThat(workbenchStore.project(projectId)).isPresent();
            assertThat(workbenchStore.run(projectId, active.id())).contains(active);

            // 只结束测试插入的记录，验证所有运行结束后同一版本允许删除。
            Run finished = new Run(active.id(), projectId, active.instanceId(), active.instanceName(),
                Status.SUCCEEDED, active.startedAt(), "2026-12-02T00:00:01.000Z", List.of(), null);
            workbenchStore.updateRun(finished);
        }
        assertThat(request(HttpMethod.DELETE, projectPath + "?revision=1", null).getStatusCode())
            .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(workbenchStore.recentRuns(projectId)).isEmpty();
    }

    /**
     * 通过真实 CLI 进程创建完整调用链、按需运行并逆序删除，验证命令与 Spring 契约一致。
     * @throws IOException CLI 进程或 JSON 读写失败
     * @throws InterruptedException 等待 CLI 或后台运行时被中断
     */
    @Test
    void cliManagesCompleteLifecycleThroughRealBackend() throws IOException, InterruptedException {
        // CLI 从空项目开始创建接口和用例，所有写入都经过真实 HTTP 校验与持久化。
        JsonNode project = cli(null, "project", "create", "--name", "CLI 全流程");
        String projectId = project.get("id").asText();
        String projectPath = "/api/projects/" + projectId;
        cli(null, "endpoint", "create", "--project", projectId, "--file", "cli/examples/session.json");
        cli(null, "endpoint", "create", "--project", projectId, "--file", "cli/examples/profile.json");
        cli(null, "case", "create", "--project", projectId, "--file", "cli/examples/login-case.json");

        // 默认创建实例只保存配置，动态测试端口保证请求不会触碰用户服务。
        ObjectNode definition = (ObjectNode) objectMapper.readTree(Path.of("../cli/examples/instance.json").toFile());
        definition.put("id", "cli-first");
        definition.put("baseUrl", "http://127.0.0.1:" + TEST_PORT);
        JsonNode first = cli(definition, "instance", "create", "--project", projectId, "--file", "-");
        assertThat(first.get("id").asText()).isEqualTo("cli-first");
        assertThat(request(HttpMethod.GET, projectPath + "/runs", null).getBody().size()).isZero();

        // 单独运行已有实例并等待真实两步示例成功，排队响应不能替代最终断言。
        JsonNode queued = cli(null, "instance", "run", "--project", projectId, "--id", "cli-first");
        assertThat(queued.get("status").asText()).isEqualTo("QUEUED");
        awaitSuccessfulRun(projectId, queued.get("id").asText());

        // 创建另一个实例时显式加 --run，既产生配置也产生独立运行记录。
        ObjectNode immediate = definition.deepCopy();
        immediate.put("id", "cli-second");
        immediate.put("name", "立即运行");
        JsonNode second = cli(immediate, "instance", "create", "--project", projectId, "--file", "-", "--run");
        assertThat(second.get("id").asText()).isEqualTo("cli-second");
        assertThat(second.get("run").get("status").asText()).isEqualTo("QUEUED");
        awaitSuccessfulRun(projectId, second.get("run").get("id").asText());

        // 移除实例保留其报告，然后按引用方向删除用例及接口。
        cli(null, "instance", "delete", "--project", projectId, "--id", "cli-first");
        JsonNode retainedHistory = request(HttpMethod.GET, projectPath + "/instances/cli-first/runs", null).getBody();
        assertThat(retainedHistory.size()).isEqualTo(1);
        cli(null, "instance", "delete", "--project", projectId, "--id", "cli-second");
        cli(null, "case", "delete", "--project", projectId, "--id", "cli-login-case");
        cli(null, "endpoint", "delete", "--project", projectId, "--id", "cli-profile");
        cli(null, "endpoint", "delete", "--project", projectId, "--id", "cli-session");
        assertThat(workbenchStore.recentRuns(projectId)).hasSize(2);

        // 最后删除整个项目时才清理历史，CLI 接受无正文的 204 响应。
        JsonNode deleted = cli(null, "project", "delete", "--project", projectId);
        assertThat(deleted.get("deleted").asBoolean()).isTrue();
        assertThat(workbenchStore.project(projectId)).isEmpty();
        assertThat(workbenchStore.recentRuns(projectId)).isEmpty();
    }

    /**
     * 真实 HTTP 测试确认调用链身份和不含工作台标识的简单写入均被禁止。
     */
    @Test
    void localWriteBoundaryRejectsRunnerAndMissingHeader() {
        // 未设置自定义请求头的简单投稿不能发起本地写入。
        assertThat(testRestTemplate.postForEntity("/api/demo", null, String.class).getStatusCode())
            .isEqualTo(HttpStatus.FORBIDDEN);

        // 执行器不得读取包含配置的工作台 API。
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Parasol-Runner", "chain");
        assertThat(testRestTemplate.exchange("/api/projects", HttpMethod.GET, new HttpEntity<>(headers),
            String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    /**
     * 发送与工作台契约匹配的 HTTP 请求。
     * @param method 当前场景的 HTTP 动词
     * @param path 本地测试 API 路径
     * @param body 可选请求体
     * @return 包含状态码和 JSON 文档的响应
     */
    private ResponseEntity<JsonNode> request(HttpMethod method, String path, Object body) {
        // 使用工作台写入标识通过本地边界。
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Parasol-Client", "workbench");
        return testRestTemplate.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    /**
     * 在仓库根目录启动 CLI 子进程，固定指向本测试的临时后端并解析其 JSON 结果。
     * @param input 通过标准输入提交的定义；null 时不写入正文
     * @param args 不含程序名和后端地址的命令参数
     * @return CLI 成功输出的 JSON 对象
     * @throws IOException 启动进程或读写 JSON 失败
     * @throws InterruptedException 等待 CLI 进程时被中断
     */
    private JsonNode cli(Object input, String... args) throws IOException, InterruptedException {
        // Maven 测试工作目录为 backend，CLI 和示例文件从仓库根目录解析。
        Path cliPath = Path.of("../cli/parasol.mjs").toAbsolutePath().normalize();
        List<String> command = new ArrayList<>(List.of("node", cliPath.toString()));
        command.addAll(List.of(args));
        command.addAll(List.of("--url", "http://127.0.0.1:" + TEST_PORT));
        Process process = new ProcessBuilder(command).directory(cliPath.getParent().getParent().toFile()).start();

        try {
            // 写完即关闭标准输入，让 --file - 能确定输入边界。
            try (OutputStream inputStream = process.getOutputStream()) {
                if (input != null) {
                    inputStream.write(objectMapper.writeValueAsBytes(input));
                }
            }

            // CLI 的输出只有标识与状态；限定等待时间，失败时保留错误流作为断言证据。
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("CLI 应在超时前退出").isTrue();
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as(stderr).isZero();
            return objectMapper.readTree(stdout);
        } finally {
            // 断言或 IO 失败也结束本测试自己的子进程，不留下后台任务。
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * 轮询真实后端直至运行结束，并要求示例链成功而非仅被接受入队。
     * @param projectId 运行所属的测试项目 ID
     * @param runId CLI 返回的运行 ID
     * @throws InterruptedException 等待下一次轮询时被中断
     */
    private void awaitSuccessfulRun(String projectId, String runId) throws InterruptedException {
        // 每次响应完成后再查询，避免重叠请求影响结果顺序。
        Instant deadline = Instant.now().plusSeconds(12);
        JsonNode run = null;
        while (Instant.now().isBefore(deadline)) {
            run = request(HttpMethod.GET, "/api/projects/" + projectId + "/runs/" + runId, null).getBody();
            String status = run.get("status").asText();
            if (status.equals("SUCCEEDED") || status.equals("FAILED")) {
                break;
            }
            Thread.sleep(60);
        }

        // 到达终态或超时后都检查成功，失败消息只包含后端已脱敏的运行文档。
        assertThat(run).isNotNull();
        assertThat(run.get("status").asText()).as(run.toString()).isEqualTo("SUCCEEDED");
    }

    /**
     * 测试启动前从内核选择一个临时端口，不复用用户工作台的固定端口。
     * @return 当前环境中的可用测试端口
     */
    private static int freePort() {
        // 仅用于测试，关闭探测套接字后由 Spring 监听。
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException exception) {
            throw new IllegalStateException("找不到可用的测试端口", exception);
        }
    }
}
