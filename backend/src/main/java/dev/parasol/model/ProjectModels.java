package dev.parasol.model;

import java.util.List;
import java.util.Map;

/**
 * 项目文档中的接口、调用链和可运行实例；保存时按版本整份更新。
 */
public final class ProjectModels {

    public record Project(String id, long revision, String name, List<Endpoint> endpoints,
                          List<TestCase> testCases, List<TestInstance> instances) {}

    public record Endpoint(String id, String name, String method, String path,
                           Map<String, String> headers, String body) {}

    public record TestCase(String id, String name, List<TestNode> nodes) {}

    public record TestNode(String id, String name, String endpointId, List<Script> before, List<Script> after,
                           List<OutputBinding> exports, List<InputBinding> inputs, int expectedStatus) {}

    public record Script(String op, String key, String value) {}

    /** 将响应 JSON Pointer 对应的值登记为当前节点的输出。 */
    public record OutputBinding(String path, String key) {}

    /** 将明确的上游输出映射为当前节点的局部变量。 */
    public record InputBinding(String sourceNodeId, String sourceKey, String targetKey) {}

    public record TestInstance(String id, String name, String testCaseId, String baseUrl, long intervalMs,
                               Map<String, String> variables) {}
}
