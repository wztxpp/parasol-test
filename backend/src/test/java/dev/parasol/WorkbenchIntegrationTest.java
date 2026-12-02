package dev.parasol;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.parasol.model.RunModels.Run;
import dev.parasol.model.RunModels.Status;
import dev.parasol.store.WorkbenchStore;
import jakarta.annotation.Resource;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
     * 示例必须通过真实 HTTP 请求传递凭证和属性；运行记录不得暴露实际值。
     * @throws InterruptedException 等待后台任务时测试线程被中断
     */
    @Test
    void demoRunsThroughHttpAndStoresRedactedHistory() throws InterruptedException {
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
        assertThat(run.toString()).doesNotContain("parasol-demo-token", "demo-42");

        // 查询历史从数据库读到同一运行，而不是客户端临时合成状态。
        JsonNode history = request(HttpMethod.GET, projectPath + "/runs", null).getBody();
        assertThat(history.get(0).get("id")).isEqualTo(run.get("id"));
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
