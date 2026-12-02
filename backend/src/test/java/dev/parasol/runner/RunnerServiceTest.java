package dev.parasol.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.parasol.model.ProjectModels.Endpoint;
import dev.parasol.model.ProjectModels.InputBinding;
import dev.parasol.model.ProjectModels.OutputBinding;
import dev.parasol.model.ProjectModels.Project;
import dev.parasol.model.ProjectModels.Script;
import dev.parasol.model.ProjectModels.TestCase;
import dev.parasol.model.ProjectModels.TestInstance;
import dev.parasol.model.ProjectModels.TestNode;
import dev.parasol.model.RunModels.Run;
import dev.parasol.model.RunModels.InputValue;
import dev.parasol.model.RunModels.RequestSnapshot;
import dev.parasol.model.RunModels.Step;
import dev.parasol.model.RunModels.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 用临时本机 HTTP 服务验证真实请求和运行状态，不连接用户接口或数据库。
 */
class RunnerServiceTest {

    private HttpServer httpServer;
    private RunnerService runnerService;
    private String origin;

    /**
     * 每个测试使用独立随机端口的只读服务和运行器，避免依赖固定端口与已安装环境。
     * @throws IOException 本机地址不能绑定时不运行测试
     */
    @BeforeEach
    void startFixture() throws IOException {
        // 使用操作系统分配的回环端口，禁止成为外部网络监听点。
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.start();
        origin = "http://127.0.0.1:" + httpServer.getAddress().getPort();

        // 只验证执行服务本身，通过测试工具注入生产中由 Spring 提供的成员。
        runnerService = new RunnerService();
        ReflectionTestUtils.setField(runnerService, "allowedOrigins", origin);
        ReflectionTestUtils.setField(runnerService, "objectMapper", new ObjectMapper());
    }

    /**
     * 单例测试结束后释放临时监听端口，不保留操作记录。
     */
    @AfterEach
    void stopFixture() {
        // 立即停止临时服务，不让后续测试关联本轮请求。
        httpServer.stop(0);
    }

    /**
     * 验证前置动作、显式连线、同名输出隔离、后置断言和两次请求之间的间隔。
     */
    @Test
    void runsLinkedNodesAndRetainsTransferSnapshots() {
        // 第一节点导出原始身份；第二节点覆盖共享同名键，第三节点显式选第一节点。
        String sourceValue = "private-id-68";
        AtomicLong lastSourceAt = new AtomicLong();
        AtomicLong destinationAt = new AtomicLong();
        httpServer.createContext("/first", exchange -> respond(exchange, 200, "{\"id\":\"" + sourceValue + "\"}"));
        httpServer.createContext("/second", exchange -> {
            lastSourceAt.set(System.nanoTime());
            respond(exchange, 200, "{\"id\":\"second\"}");
        });
        httpServer.createContext("/third/", exchange -> {
            destinationAt.set(System.nanoTime());
            boolean pathMatches = exchange.getRequestURI().getRawPath().equals("/third/" + sourceValue);
            boolean headerMatches = sourceValue.equals(exchange.getRequestHeaders().getFirst("X-Linked"));
            boolean removed = exchange.getRequestHeaders().getFirst("X-Remove-Me") == null;
            boolean marked = "chain".equals(exchange.getRequestHeaders().getFirst("X-Parasol-Runner"));
            boolean bodyMatches = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                .equals("{\"identity\":\"" + sourceValue + "\"}");
            int status = pathMatches && headerMatches && removed && marked && bodyMatches ? 201 : 400;
            respond(exchange, status, "{\"ok\":true}");
        });

        // 创建三段定义，并用别名避免覆盖原运行变量；后置断言读取已导出的布尔值。
        Endpoint first = new Endpoint("first", "获取身份", "GET", "/first", Map.of(), "");
        Endpoint second = new Endpoint("second", "刷新身份", "GET", "/second", Map.of(), "");
        Endpoint third = new Endpoint("third", "验证原始身份", "POST", "/third/${linked}",
            Map.of("X-Remove-Me", "${absent}"), "{\"identity\":\"${bodyIdentity}\"}");
        TestNode firstNode = new TestNode("n1", first.name(), first.id(), List.of(), List.of(),
            List.of(new OutputBinding("/id", "id")), List.of(), 200);
        TestNode secondNode = new TestNode("n2", second.name(), second.id(), List.of(), List.of(),
            List.of(new OutputBinding("/id", "id")), List.of(), 200);
        TestNode thirdNode = new TestNode("n3", third.name(), third.id(),
            List.of(new Script("removeHeader", "x-remove-me", ""),
                new Script("addContextEntry", "bodyIdentity", "${linked}"),
                new Script("addHeader", "X-Linked", "${bodyIdentity}")),
            List.of(new Script("assertEquals", "ok", "true")),
            List.of(new OutputBinding("/ok", "ok")), List.of(new InputBinding("n1", "id", "linked")), 201);

        // 运行真实通信；请求快照必须对应模板展开和前置脚本后的实际内容。
        List<Run> snapshots = run(List.of(first, second, third), List.of(firstNode, secondNode, thirdNode), origin, 75);
        Run completed = snapshots.getLast();
        assertThat(completed.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(completed.finishedAt()).isNotBlank();
        assertThat(completed.steps().getLast().httpStatus()).isEqualTo(201);
        assertThat(completed.steps().getLast().exports()).containsExactly("ok");
        assertThat(snapshots).anyMatch(snapshot -> snapshot.steps().getLast().status() == Status.RUNNING);
        assertThat(snapshots.getFirst().steps().getLast().status()).isEqualTo(Status.QUEUED);
        Step thirdStep = completed.steps().getLast();
        assertThat(thirdStep.request().method()).isEqualTo("POST");
        assertThat(thirdStep.request().url()).isEqualTo(origin + "/third/" + sourceValue);
        assertThat(thirdStep.request().headers()).containsEntry("X-Linked", List.of(sourceValue));
        assertThat(thirdStep.request().headers()).doesNotContainKeys("X-Remove-Me", "x-remove-me");
        assertThat(thirdStep.request().body()).isEqualTo("{\"identity\":\"" + sourceValue + "\"}");
        assertThat(thirdStep.response().body()).isEqualTo("{\"ok\":true}");
        assertThat(thirdStep.expectedStatus()).isEqualTo(201);

        // 显式连线保留第一节点的原值，不被第二节点的同名输出覆盖。
        assertThat(thirdStep.inputs()).containsExactly(new InputValue("n1", "id", "linked", sourceValue));
        assertThat(completed.steps().getFirst().outputs()).containsEntry("id", sourceValue);
        assertThat(completed.steps().get(1).outputs()).containsEntry("id", "second");
        assertThat(thirdStep.outputs()).containsEntry("ok", "true");
        assertThat(snapshots.getFirst().steps().getFirst().inputs()).isNull();
        assertThat(snapshots.getFirst().steps().getFirst().outputs()).isNull();
        assertThatThrownBy(() -> thirdStep.outputs().put("ok", "changed"))
            .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> thirdStep.request().headers().get("X-Linked").add("changed"))
            .isInstanceOf(UnsupportedOperationException.class);
        assertThat(TimeUnit.NANOSECONDS.toMillis(destinationAt.get() - lastSourceAt.get())).isGreaterThanOrEqualTo(75);
    }

    /**
     * 验证错误状态保留实际 HTTP 编号，后续节点不会发送请求。
     */
    @Test
    void stopsOnUnexpectedResponse() {
        // 本机接口明确返回非预期状态，报告须保留实际响应解释失败。
        AtomicInteger laterRequests = new AtomicInteger();
        httpServer.createContext("/failure", exchange -> respond(exchange, 500, "private-response"));
        httpServer.createContext("/later", exchange -> {
            laterRequests.incrementAndGet();
            respond(exchange, 200, "");
        });

        // 两步均预期 200；前一步真实失败后，第二步应该保持未发送。
        List<Run> snapshots = run(
            List.of(endpoint("failure", "/failure"), endpoint("later", "/later")),
            List.of(node("failure", 200), node("later", 200)), origin, 0
        );
        Run failed = snapshots.getLast();
        assertThat(failed.status()).isEqualTo(Status.FAILED);
        assertThat(failed.steps().getFirst().httpStatus()).isEqualTo(500);
        assertThat(failed.steps().getLast().status()).isEqualTo(Status.SKIPPED);
        assertThat(laterRequests).hasValue(0);
        assertThat(failed.steps().getFirst().request().url()).isEqualTo(origin + "/failure");
        assertThat(failed.steps().getFirst().response().body()).isEqualTo("private-response");
        assertThat(failed.steps().getFirst().expectedStatus()).isEqualTo(200);
        assertThat(failed.steps().getFirst().outputs()).isNull();
        assertThat(failed.steps().getLast().request()).isNull();
        assertThat(failed.steps().getLast().inputs()).isNull();
    }

    /**
     * 验证用户配置的网站不能通过路径或 HTTP 重定向改变请求目标。
     */
    @Test
    void rejectsUnapprovedOriginsAndDoesNotFollowRedirects() {
        // 两个路径都在本机上；命中第二路径说明客户端错误地跟随重定向。
        AtomicInteger targetRequests = new AtomicInteger();
        httpServer.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/target");
            respond(exchange, 302, "");
        });
        httpServer.createContext("/target", exchange -> {
            targetRequests.incrementAndGet();
            respond(exchange, 200, "");
        });

        // 仅授权带给定端口的 127.0.0.1，localhost 即使指向同机也不是授权来源。
        String unapproved = origin.replace("127.0.0.1", "localhost");
        Run denied = run(List.of(endpoint("target", "/target")), List.of(node("target", 200)), unapproved, 0).getLast();
        assertThat(denied.error()).contains("允许列表");
        assertThat(denied.steps().getFirst().status()).isEqualTo(Status.SKIPPED);
        assertThat(denied.steps().getFirst().request()).isNull();
        assertThat(denied.steps().getFirst().expectedStatus()).isEqualTo(200);

        // 网络相对路径不发请求；合法请求只读到 302，本机目标仍未收到。
        Run invalid = run(List.of(endpoint("target", "//localhost/target")),
            List.of(node("target", 200)), origin, 0).getLast();
        assertThat(invalid.error()).contains("单个 /");
        assertThat(invalid.steps().getFirst().request()).isNull();
        Run redirected = run(List.of(endpoint("redirect", "/redirect")),
            List.of(node("redirect", 302)), origin, 0).getLast();
        assertThat(redirected.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(redirected.steps().getFirst().httpStatus()).isEqualTo(302);
        assertThat(targetRequests).hasValue(0);
    }

    /**
     * 验证过大的响应会失败，即使没有配置 JSON 导出或响应长度未知。
     */
    @Test
    void rejectsOversizedChunkedBody() {
        // 固定长度为 0 让测试服务以分块响应发送超过上限的数据。
        httpServer.createContext("/large", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(new byte[1024 * 1024 + 1]);
            } catch (IOException ignored) {
                // 客户端超限会取消读取，写端关闭正是该测试预期的情况。
            }
        });
        Run failed = run(List.of(endpoint("large", "/large")), List.of(node("large", 200)), origin, 0).getLast();
        assertThat(failed.status()).isEqualTo(Status.FAILED);
        assertThat(failed.error()).contains("超过 1 MiB");
        assertThat(failed.steps().getFirst().request().url()).isEqualTo(origin + "/large");
        assertThat(failed.steps().getFirst().response()).isNull();
    }

    /**
     * 验证后置断言失败仍保留实际状态码、响应和已提取的输出值。
     */
    @Test
    void retainsResponseAndOutputsWhenAssertionFails() {
        // 请求实际成功，解析和后置断言负责业务层结果。
        httpServer.createContext("/assert", exchange -> respond(exchange, 200, "{\"ok\":false}"));
        Endpoint endpoint = endpoint("assert", "/assert");
        TestNode node = new TestNode("assert", "状态断言", endpoint.id(), List.of(),
            List.of(new Script("assertEquals", "ok", "expected-secret-value")),
            List.of(new OutputBinding("/ok", "ok")), List.of(), 200);

        // 断言失败不可被 HTTP 200 覆盖，已取得的响应和输出仍用于解释失败。
        Run failed = run(List.of(endpoint), List.of(node), origin, 0).getLast();
        assertThat(failed.status()).isEqualTo(Status.FAILED);
        assertThat(failed.steps().getFirst().httpStatus()).isEqualTo(200);
        assertThat(failed.error()).contains("断言").doesNotContain("expected-secret-value", "false");
        assertThat(failed.steps().getFirst().response().body()).isEqualTo("{\"ok\":false}");
        assertThat(failed.steps().getFirst().outputs()).containsEntry("ok", "false");
        assertThat(failed.steps().getFirst().exports()).containsExactly("ok");
    }

    /**
     * 用真实回环响应验证声明字符集、多值响应头和不可解码正文的无损保存。
     */
    @Test
    void retainsResponseCharsetHeadersAndBinaryBody() {
        // 响应字符集独立于运行机器编码；重复响应头不能只保留最后一个值。
        httpServer.createContext("/latin", exchange -> {
            try (exchange) {
                byte[] body = "café".getBytes(StandardCharsets.ISO_8859_1);
                exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=ISO-8859-1");
                exchange.getResponseHeaders().add("X-Repeated", "first");
                exchange.getResponseHeaders().add("X-Repeated", "second");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        Run text = run(List.of(endpoint("latin", "/latin")), List.of(node("latin", 200)), origin, 0).getLast();
        assertThat(text.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(text.steps().getFirst().response().body()).isEqualTo("café");
        assertThat(text.steps().getFirst().response().bodyEncoding()).isEqualTo("text");
        assertThat(text.steps().getFirst().response().headers().get("x-repeated")).containsExactly("first", "second");

        // 非 UTF-8 字节不能用替换字符丢掉原值，Base64 可还原完整正文。
        byte[] binaryBody = {(byte) 0xff, 0, 1, 2};
        httpServer.createContext("/binary", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
                exchange.sendResponseHeaders(200, binaryBody.length);
                exchange.getResponseBody().write(binaryBody);
            }
        });
        Run binary = run(List.of(endpoint("binary", "/binary")), List.of(node("binary", 200)), origin, 0).getLast();
        assertThat(binary.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(binary.steps().getFirst().response().bodyEncoding()).isEqualTo("base64");
        assertThat(Base64.getDecoder().decode(binary.steps().getFirst().response().body())).isEqualTo(binaryBody);
    }

    /**
     * 通过短预算触发真实 HTTP 超时，请求快照应在等待响应之前已经发布。
     */
    @Test
    void retainsPreparedRequestWhenHttpTimesOut() {
        // 仅延迟本测试的回环响应，不访问外部服务或改变生产超时配置。
        httpServer.createContext("/slow", exchange -> {
            try (exchange) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        AtomicReference<RequestSnapshot> recorded = new AtomicReference<>();
        RequestTransport transport = new RequestTransport();
        assertThatThrownBy(() -> transport.send(URI.create(origin), "POST", "/slow", Map.of("X-Check", "sent"),
            "request-before-timeout", Duration.ofMillis(50).toNanos(), recorded::set))
            .isInstanceOf(RunFailure.class);

        // 即使没有取得完整响应，报告仍能显示请求方法、地址、头和正文。
        assertThat(recorded.get().method()).isEqualTo("POST");
        assertThat(recorded.get().url()).isEqualTo(origin + "/slow");
        assertThat(recorded.get().headers()).containsEntry("X-Check", List.of("sent"));
        assertThat(recorded.get().body()).isEqualTo("request-before-timeout");
    }

    /**
     * 同步保存快照耗尽运行预算后，传输层必须失败且不能向回环服务发出请求。
     */
    @Test
    void doesNotSendWhenSavingRequestExhaustsRunBudget() {
        // 服务端计数证明超时发生在发送之前，而不是收到请求后才取消等待。
        AtomicInteger requests = new AtomicInteger();
        httpServer.createContext("/after-snapshot", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, "unexpected-request");
        });
        AtomicReference<RequestSnapshot> recorded = new AtomicReference<>();
        RequestTransport transport = new RequestTransport();

        // 延迟回调模拟报告写库耗时，超过传入预算但不修改生产超时常量。
        assertThatThrownBy(() -> transport.send(URI.create(origin), "GET", "/after-snapshot", Map.of(), "",
            Duration.ofMillis(100).toNanos(), request -> {
                recorded.set(request);
                try {
                    Thread.sleep(150);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("测试中的快照保存等待被中断", exception);
                }
            }))
            .isInstanceOf(RunFailure.class)
            .hasMessage("测试用例运行超时");

        // 已生成的请求快照仍可用于失败报告，但服务端没有收到任何请求。
        assertThat(recorded.get()).isNotNull();
        assertThat(recorded.get().url()).isEqualTo(origin + "/after-snapshot");
        assertThat(requests).hasValue(0);
    }

    /**
     * 验证无效模板和保留运行器标记都在网络请求之前失败。
     */
    @Test
    void rejectsInvalidTemplateAndRunnerHeaderOverride() {
        // 本机监听计数；两个非法节点均不应发送任何 HTTP 请求。
        AtomicInteger requests = new AtomicInteger();
        httpServer.createContext("/blocked", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, "");
        });

        // 变量键含空格时不把它作为待发送的普通字符串。
        Run badKey = run(List.of(endpoint("badKey", "/blocked/${bad key}")),
            List.of(node("badKey", 200)), origin, 0).getLast();
        assertThat(badKey.error()).contains("变量键格式无效");

        // 保留标记始终由传输层发送，不能从任何大小写的脚本字段删除。
        TestNode removeMarker = new TestNode("remove", "删除标记", "blocked",
            List.of(new Script("removeHeader", "x-parasol-runner", "")),
            List.of(), List.of(), List.of(), 200);
        Run badHeader = run(List.of(endpoint("blocked", "/blocked")), List.of(removeMarker), origin, 0).getLast();
        assertThat(badHeader.error()).contains("运行器标记");
        assertThat(requests).hasValue(0);
    }

    /**
     * 组装单个测试实例并同步执行，用测试中的回调收集全部状态。
     * @param endpoints 此测试中可访问的接口定义
     * @param nodes 链路执行顺序与节点契约
     * @param baseUrl 预期用于本次运行的实例来源
     * @param intervalMs 两次请求间隔的毫秒数
     * @return 按发布顺序排列的独立快照，最后一条是终态
     */
    private List<Run> run(List<Endpoint> endpoints, List<TestNode> nodes, String baseUrl, long intervalMs) {
        // 固定非敏感标识便于对比节点状态，保留隔离的测试项目文档。
        TestInstance instance = new TestInstance("instance", "示例实例", "case", baseUrl, intervalMs, Map.of());
        Project project = new Project("project", 0, "测试", endpoints, List.of(new TestCase("case", "链路", nodes)),
            List.of(instance));
        Run initialRun = new Run("run", project.id(), instance.id(), instance.name(), Status.QUEUED,
            "2026-12-02T00:00:00Z", null, List.of(), null);

        // 生产代码由调度层持久化，此测试替换为内存列表以便检查不可变快照。
        List<Run> snapshots = new ArrayList<>();
        runnerService.execute(project, instance, initialRun, snapshots::add);
        return snapshots;
    }

    /**
     * 创建无模板的测试 GET 接口，供传输和失败短路场景复用。
     * @param id 供节点引用的接口编号
     * @param path 本场景要测试的请求路径
     * @return 可放进测试项目的 GET 接口定义
     */
    private Endpoint endpoint(String id, String path) {
        // 这些场景不需要正文或请求头。
        return new Endpoint(id, id, "GET", path, Map.of(), "");
    }

    /**
     * 创建不带脚本及绑定的原样节点，供 HTTP 状态相关场景复用。
     * @param endpointId 该节点引用的测试接口编号
     * @param expectedStatus 判断成功的预期状态码
     * @return 仅依据 HTTP 状态判断的最小节点
     */
    private TestNode node(String endpointId, int expectedStatus) {
        // HTTP 传输是本组测试唯一的失败来源。
        return new TestNode(endpointId, endpointId, endpointId, List.of(), List.of(), List.of(), List.of(),
            expectedStatus);
    }

    /**
     * 向真实本机请求写出预定响应，并关闭请求交换。
     * @param exchange Java 临时服务接受的 HTTP 交换对象
     * @param status 本测试定义的 HTTP 状态
     * @param body UTF-8 测试正文，空字符串使用无正文响应
     * @throws IOException 客户端断开或写入测试响应失败时抛出
     */
    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        // 空正文走无响应体的状态，避免额外分块影响响应时间断言。
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
        }
    }
}
