package dev.parasol.web;

import dev.parasol.model.ProjectModels.Endpoint;
import dev.parasol.model.ProjectModels.InputBinding;
import dev.parasol.model.ProjectModels.OutputBinding;
import dev.parasol.model.ProjectModels.Project;
import dev.parasol.model.ProjectModels.Script;
import dev.parasol.model.ProjectModels.TestCase;
import dev.parasol.model.ProjectModels.TestInstance;
import dev.parasol.model.ProjectModels.TestNode;
import java.net.URI;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 在保存项目时拒绝无效定义和悬空引用；实际目标网络权限仍由执行器检查。
 */
final class ProjectValidation {

    private static final Set<String> HTTP_METHODS =
        Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private static final Set<String> BEFORE_OPS = Set.of("addHeader", "removeHeader", "addContextEntry", "assertEquals");
    private static final Set<String> AFTER_OPS = Set.of("addContextEntry", "assertEquals");

    /**
     * 创建和编辑入口检查项目名称，保留用户提供的字符。
     * @param name HTTP 请求中的名称
     */
    static void validateName(String name) {
        // 空白或过长的名称无法在项目导航中稳定辨认。
        require(name != null && !name.isBlank() && name.length() <= 120, "名称需为 1–120 字符");
    }

    /**
     * 按接口、用例、实例顺序校验项目文档；不写库和发起请求。
     * @param project 客户端提交的项目文档
     */
    static void validate(Project project) {
        validateName(project.name());
        // 限制单项目配置规模，并要求各集合完整提交。
        require(project.endpoints() != null && project.endpoints().size() <= 200, "接口列表最多 200 个");
        require(project.testCases() != null && project.testCases().size() <= 100, "用例列表最多 100 个");
        require(project.instances() != null && project.instances().size() <= 100, "实例列表最多 100 个");

        // 后续的节点只允许引用当前项目已定义的接口。
        Set<String> endpointIds = new HashSet<>();
        for (Endpoint endpoint : project.endpoints()) {
            require(endpoint != null, "接口定义不能为空");
            validateIdentity(endpoint.id(), endpoint.name(), endpointIds);
            require(endpoint.method() != null && HTTP_METHODS.contains(endpoint.method()), "接口 HTTP 方法不支持");
            require(endpoint.path() != null && endpoint.path().startsWith("/") && !endpoint.path().startsWith("//")
                && !endpoint.path().contains("#") && endpoint.path().length() <= 3000, "接口路径须为相对路径");
            require(endpoint.body() != null && endpoint.body().length() <= 262144, "接口正文最多 262144 字符");
            validateValues(endpoint.headers(), "接口请求头");
        }

        // 用例可暂存为空；运行时才要求有节点。
        Set<String> testCaseIds = new HashSet<>();
        for (TestCase testCase : project.testCases()) {
            require(testCase != null, "用例定义不能为空");
            validateIdentity(testCase.id(), testCase.name(), testCaseIds);
            validateNodes(testCase.nodes(), endpointIds);
        }

        // 每个实例独立选择用例、环境和变量；只接受同项目用例。
        Set<String> instanceIds = new HashSet<>();
        for (TestInstance instance : project.instances()) {
            require(instance != null, "实例定义不能为空");
            validateIdentity(instance.id(), instance.name(), instanceIds);
            require(testCaseIds.contains(instance.testCaseId()), "实例引用的用例不存在");
            require(instance.intervalMs() >= 0 && instance.intervalMs() <= 60000, "节点间隔须为 0–60000 毫秒");
            validateBaseUrl(instance.baseUrl());
            validateValues(instance.variables(), "实例变量");
            for (String key : instance.variables().keySet()) {
                require(validKey(key), "实例变量名须以字母或下划线开头");
            }
        }
    }

    /**
     * 在项目校验中逐节点检查引用；按运行顺序累积已知的上游输出。
     * @param nodes 用户配置的有序调用链
     * @param endpointIds 同项目接口 ID
     */
    private static void validateNodes(List<TestNode> nodes, Set<String> endpointIds) {
        require(nodes != null && nodes.size() <= 100, "调用链最多 100 个节点");
        // 只有通过校验的前序节点输出能作为后续连线来源。
        Map<String, Set<String>> previousOutputs = new HashMap<>();
        Set<String> nodeIds = new HashSet<>();
        for (TestNode node : nodes) {
            require(node != null, "用例节点不能为空");
            validateIdentity(node.id(), node.name(), nodeIds);
            require(endpointIds.contains(node.endpointId()), "节点引用的接口不存在");
            require(node.expectedStatus() >= 100 && node.expectedStatus() <= 599, "期望 HTTP 状态码为 100–599");
            validateScripts(node.before(), BEFORE_OPS);
            validateScripts(node.after(), AFTER_OPS);

            // 验证当前节点输出键及可解析的 JSON Pointer 形式。
            require(node.exports() != null && node.exports().size() <= 100, "节点最多 100 个输出");
            Set<String> outputKeys = new HashSet<>();
            for (OutputBinding output : node.exports()) {
                require(output != null && output.path() != null && output.path().length() <= 1024
                    && (output.path().isEmpty() || output.path().startsWith("/"))
                    && !output.path().matches("(?s).*~(?:[^01]|$).*"), "输出路径须为 JSON Pointer");
                require(validKey(output.key()) && outputKeys.add(output.key()), "节点输出键无效或重复");
            }

            // 每条入边要指向已登记的输出；同一局部名不能有两个来源。
            require(node.inputs() != null && node.inputs().size() <= 100, "节点最多 100 条输入连线");
            Set<String> targetKeys = new HashSet<>();
            for (InputBinding input : node.inputs()) {
                require(input != null, "节点输入不能为空");
                Set<String> sourceKeys = previousOutputs.get(input.sourceNodeId());
                require(sourceKeys != null && sourceKeys.contains(input.sourceKey()), "输入须连接前序节点已有的输出");
                require(validKey(input.targetKey()) && targetKeys.add(input.targetKey()), "节点输入键无效或重复");
            }
            previousOutputs.put(node.id(), outputKeys);
        }
    }

    /**
     * 项目校验时检查脚本操作允许出现在指定执行阶段。
     * @param scripts 节点提交的前置或后置脚本
     * @param allowedOps 当前阶段允许的操作
     */
    private static void validateScripts(List<Script> scripts, Set<String> allowedOps) {
        require(scripts != null && scripts.size() <= 100, "每阶段最多 100 个脚本操作");
        // 值在实跑时才能求值，保存时只检查字段和操作类型。
        for (Script script : scripts) {
            require(script != null && script.op() != null && allowedOps.contains(script.op()), "脚本操作不适用于当前阶段");
            require(script.key() != null && !script.key().isBlank() && script.key().length() <= 120, "脚本键不合法");
            boolean contextOp = script.op().equals("addContextEntry") || script.op().equals("assertEquals");
            require(!contextOp || validKey(script.key()), "脚本上下文变量名无效");
            boolean needsValue = !script.op().equals("removeHeader");
            require(!needsValue || (script.value() != null && script.value().length() <= 8192), "脚本值不合法");
        }
    }

    /**
     * 保存时检查实例地址是纯 HTTP(S) 源，不授予执行权限。
     * @param baseUrl 实例填写的地址
     */
    private static void validateBaseUrl(String baseUrl) {
        require(baseUrl != null && baseUrl.length() <= 250, "实例地址应为 HTTP(S) 源");
        try {
            // 路径、凭据和查询参数不属于实例源。
            URI uri = URI.create(baseUrl);
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            require(http && uri.getHost() != null && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null && uri.getRawFragment() == null
                && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                && uri.getPort() != 0 && uri.getPort() <= 65535, "实例地址应为 HTTP(S) 源");
        } catch (IllegalArgumentException exception) {
            // 不回显可能包含敏感字段的原始 URL。
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "实例地址格式不正确");
        }
    }

    /**
     * 保存时检查请求头或实例变量集合的数量和文本长度。
     * @param values HTTP 请求提供的键值对
     * @param label 发生错误时指出集合用途
     */
    private static void validateValues(Map<String, String> values, String label) {
        require(values != null && values.size() <= 100, label + "最多 100 项");
        // 空字符串值可用；null 不能提供确定的替换或 HTTP 值。
        for (Map.Entry<String, String> entry : values.entrySet()) {
            require(entry.getKey() != null && !entry.getKey().isBlank() && entry.getKey().length() <= 120
                && entry.getValue() != null && entry.getValue().length() <= 8192, label + "包含无效键或值");
        }
    }

    /**
     * 保存时在当前集合内登记 ID，并确认对象有可显示的名称。
     * @param id 客户端为新对象生成的稳定 ID
     * @param name 用户在编辑器填写的名称
     * @param ids 当前同类对象已使用的 ID 集合
     */
    private static void validateIdentity(String id, String name, Set<String> ids) {
        // 节点 ID 只能在本用例内使用一次；其他对象在各自项目集合内去重。
        require(id != null && id.matches("[a-zA-Z0-9_-]{1,36}") && ids.add(id), "对象 ID 无效或重复");
        validateName(name);
    }

    /**
     * 连线校验复用执行器模板中的键字符范围。
     * @param key 配置的变量名
     * @return 能作为模板键时为 true
     */
    private static boolean validKey(String key) {
        // 允许点号和短横线作为键的一部分，不解释为对象路径。
        return key != null && key.matches("[a-zA-Z_][a-zA-Z0-9_.-]{0,119}");
    }

    /**
     * 将失败的单项校验转换为可显示给工作台的 HTTP 400。
     * @param condition 当前项目条目是否满足规则
     * @param message 不包含原始变量值的错误说明
     */
    private static void require(boolean condition, String message) {
        // 一旦发现非法配置即停止保存，不写入部分文档。
        if (!condition) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }
}
