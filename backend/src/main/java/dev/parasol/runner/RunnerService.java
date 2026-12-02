package dev.parasol.runner;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import dev.parasol.model.RunModels.ResponseSnapshot;
import dev.parasol.model.RunModels.Status;
import dev.parasol.model.RunModels.Step;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 将测试实例绑定到指定调用链。线程池、运行快照保存和项目访问由调用方负责。
 */
@Service
public class RunnerService {

    private static final int MAX_NODES = 100;
    private static final int MAX_TEMPLATE_CHARS = 256 * 1024;
    private static final long MAX_RUN_NANOS = Duration.ofMinutes(5).toNanos();
    private static final int MAX_VARIABLE_CHARS = 8 * 1024;
    private static final int MAX_CONTEXT_KEYS = 512;
    private static final int MAX_RETAINED_OUTPUT_CHARS = 1024 * 1024;
    private static final Pattern VARIABLE_REFERENCE = Pattern.compile("\\$\\{([^{}]*)}");
    private static final Pattern VARIABLE_KEY = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_.-]{0,119}");

    // 精确匹配来源，不允许通配符；默认仅开放本机内置示例服务器。
    @Value("${parasol.allowed-origins:http://127.0.0.1:18083}")
    private String allowedOrigins;

    @Resource
    private ObjectMapper objectMapper;

    private final RequestTransport requestTransport = new RequestTransport();

    /**
     * 在运行调度线程上执行已入队实例。依次发送节点状态和终态，不直接访问数据库。
     * @param project 调度时取得的项目快照，含接口定义和用例
     * @param instance 项目内与待运行记录对应的测试实例
     * @param initialRun 已入队记录，用于保留运行编号和创建时间
     * @param progress 按产生顺序接收不可变快照，调用方负责持久化
     */
    public void execute(Project project, TestInstance instance, Run initialRun, Consumer<Run> progress) {
        // 用单调时钟约束整条用例，避免系统时间变化影响延时和截止时间。
        long deadline = System.nanoTime() + MAX_RUN_NANOS;
        TestCase testCase = project.testCases().stream()
            .filter(candidate -> candidate.id().equals(instance.testCaseId())).findFirst().orElse(null);

        // 使用入队记录的节点顺序；未创建步骤时按用例定义初始化。
        List<Step> steps = new ArrayList<>(initialRun.steps());
        if (steps.isEmpty() && testCase != null) {
            for (TestNode testNode : testCase.nodes()) {
                steps.add(new Step(testNode.id(), testNode.name(), Status.QUEUED, null, null, null, List.of(),
                    testNode.expectedStatus(), null, null, null, null));
            }
        }
        progress.accept(snapshot(initialRun, Status.RUNNING, steps, null));

        // 运行前检查用例、来源和时限相关配置，不发送未经验证的首个请求。
        URI origin;
        try {
            origin = prepareRun(instance, testCase, steps.size());
        } catch (RunFailure failure) {
            skipQueued(steps);
            progress.accept(snapshot(initialRun, Status.FAILED, steps, failure.getMessage()));
            return;
        }

        // 将接口定义按 ID 索引；共享上下文只存本次运行产生的值，不会写入快照。
        Map<String, Endpoint> endpointById = new LinkedHashMap<>();
        for (Endpoint endpoint : project.endpoints()) {
            endpointById.put(endpoint.id(), endpoint);
        }
        Map<String, String> runContext = new LinkedHashMap<>(instance.variables());
        Map<String, Map<String, String>> outputByNode = new LinkedHashMap<>();
        int retainedOutputChars = 0;

        // 按快照中确认的节点顺序执行；即使调用方并行运行其他实例也不共用变量。
        for (int index = 0; index < testCase.nodes().size(); index++) {
            TestNode testNode = testCase.nodes().get(index);
            Step queuedStep = steps.get(index);
            steps.set(index, new Step(
                queuedStep.nodeId(), queuedStep.name(), Status.RUNNING, null, null, null, List.of(),
                testNode.expectedStatus(), null, null, null, null
            ));
            progress.accept(snapshot(initialRun, Status.RUNNING, steps, null));

            // 节点记录耗时从进入运行状态开始，包含发送前在节点间的配置延时。
            long startedAtNanos = System.nanoTime();
            Integer httpStatus = null;
            // null 表示阶段尚未开始，空集合表示确实执行过但没有连线或输出。
            List<InputValue> inputValues = null;
            Map<String, String> nodeOutputs = null;
            try {
                // 首节点不等待，后续请求按实例设置留出间隔。
                if (index > 0) {
                    waitBeforeRequest(instance.intervalMs(), deadline);
                }

                // 复制上下文，节点输入别名覆盖本地变量但不会泄漏到后续节点。
                Endpoint endpoint = endpointById.get(testNode.endpointId());
                if (endpoint == null) {
                    throw new RunFailure("节点引用的接口不存在");
                }
                inputValues = new ArrayList<>();
                Map<String, String> nodeContext = bindInputs(testNode.inputs(), runContext, outputByNode, inputValues);
                Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                headers.putAll(endpoint.headers());
                // 先让前置脚本修改请求头和上下文，再渲染最终请求。
                applyScripts(testNode.before(), true, nodeContext, runContext, headers);
                String path = render(endpoint.path(), nodeContext);
                String body = render(endpoint.body(), nodeContext);
                // 统一在发送前对保留的头字段求值；已移除的字段不触发变量校验。
                headers.replaceAll((name, template) -> renderHeader(template, nodeContext));

                // 请求提交前发布真实内容，网络失败或停机时仍可查到已经准备的请求。
                int stepIndex = index;
                List<InputValue> boundInputs = inputValues;
                HttpResponse<byte[]> response = requestTransport.send(
                    origin, endpoint.method(), path, headers, body, deadline - System.nanoTime(), request -> {
                        steps.set(stepIndex, new Step(
                            queuedStep.nodeId(), queuedStep.name(), Status.RUNNING, null, null, null, List.of(),
                            testNode.expectedStatus(), request, null, boundInputs, null
                        ));
                        progress.accept(snapshot(initialRun, Status.RUNNING, steps, null));
                    }
                );
                // 先保存响应再判断状态和断言，失败报告也能解释实际收到的内容。
                httpStatus = response.statusCode();
                Step requestedStep = steps.get(index);
                ResponseSnapshot responseSnapshot = snapshotResponse(response);
                steps.set(index, new Step(
                    queuedStep.nodeId(), queuedStep.name(), Status.RUNNING, httpStatus, null, null, List.of(),
                    testNode.expectedStatus(), requestedStep.request(), responseSnapshot, inputValues, null
                ));
                if (httpStatus != testNode.expectedStatus()) {
                    throw new RunFailure("HTTP 状态应为 " + testNode.expectedStatus() + "，实际为 " + httpStatus);
                }

                // 提取结果独立于后置断言，后续失败仍保留已经得到的输出值。
                nodeOutputs = new LinkedHashMap<>();
                exportValues(testNode.exports(), response.body(), nodeOutputs);
                for (Map.Entry<String, String> output : nodeOutputs.entrySet()) {
                    // 连线可引用某次输出的原始值，因此单独限制整条链需保留的历史输出。
                    retainedOutputChars += output.getValue().length();
                    if (retainedOutputChars > MAX_RETAINED_OUTPUT_CHARS) {
                        throw new RunFailure("运行期间保留的输出值超过总量限制");
                    }
                    writeContext(output.getKey(), output.getValue(), nodeContext, runContext);
                }
                applyScripts(testNode.after(), false, nodeContext, runContext, headers);
                outputByNode.put(testNode.id(), nodeOutputs);
                long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
                steps.set(index, new Step(
                    queuedStep.nodeId(), queuedStep.name(), Status.SUCCEEDED,
                    httpStatus, durationMs, null, List.copyOf(nodeOutputs.keySet()), testNode.expectedStatus(),
                    requestedStep.request(), responseSnapshot, inputValues, nodeOutputs
                ));
            } catch (RunFailure failure) {
                // 报告脱敏原因并跳过未执行节点；不为失败请求自动重试。
                finishFailed(initialRun, progress, steps, index, httpStatus, startedAtNanos, failure.getMessage(),
                    inputValues, nodeOutputs);
                return;
            } catch (InterruptedException exception) {
                // 发布终态后恢复中断标志，避免影响调用方写入最终快照。
                finishFailed(initialRun, progress, steps, index, httpStatus, startedAtNanos, "运行已停止",
                    inputValues, nodeOutputs);
                Thread.currentThread().interrupt();
                return;
            }

            // 先发布已完成节点，再允许下一个节点进入运行状态。
            progress.accept(snapshot(initialRun, Status.RUNNING, steps, null));
        }
        progress.accept(snapshot(initialRun, Status.SUCCEEDED, steps, null));
    }

    /**
     * 执行首节点前检查运行大小、间隔和来源许可；此方法不会发出请求。
     * @param instance 包含部署来源和节点间隔的测试实例
     * @param testCase 实例引用的用例，不存在时传 null
     * @param stepCount 已入队节点数，须与项目快照一致
     * @return 已归一化且在部署允许列表中的实例来源
     */
    private URI prepareRun(TestInstance instance, TestCase testCase, int stepCount) {
        // 空链不会产生可判定的成功；对超大链设置独立节点上限。
        if (testCase == null || testCase.nodes().isEmpty()) {
            throw new RunFailure("测试实例未选择包含节点的测试用例");
        }
        if (testCase.nodes().size() > MAX_NODES || testCase.nodes().size() != stepCount) {
            throw new RunFailure("用例节点快照不一致或超过 100 个节点");
        }
        // 数据库快照可能来自不同版本，发送前再次守住执行层延时范围。
        if (instance.intervalMs() < 0 || instance.intervalMs() > 60_000) {
            throw new RunFailure("节点间隔须在 0 到 60000 毫秒之间");
        }

        // 仅匹配部署者显式配置的完整来源；列表留空时不允许外发。
        URI origin = RequestTransport.parseOrigin(instance.baseUrl());
        for (String allowedAddress : allowedOrigins.split(",")) {
            if (!allowedAddress.isBlank() && origin.equals(RequestTransport.parseOrigin(allowedAddress.strip()))) {
                return origin;
            }
        }
        throw new RunFailure("实例来源不在部署允许列表中");
    }

    /**
     * 等待下一个节点的发送间隔。若剩余运行预算不足则不再等待和发出请求。
     * @param intervalMs 测试实例配置的毫秒间隔，已检查取值范围
     * @param deadline 整条链在单调时钟上的终止时刻
     * @throws InterruptedException 调度线程停止时交给调用层发布终态
     */
    private void waitBeforeRequest(long intervalMs, long deadline) throws InterruptedException {
        // 若配置延时已超过整条链预算，本节点不再发起任何 HTTP 请求。
        if (TimeUnit.MILLISECONDS.toNanos(intervalMs) >= deadline - System.nanoTime()) {
            throw new RunFailure("测试用例运行超时");
        }
        // 禁用间隔时仍保留调用方进程的中断检查。
        Thread.sleep(intervalMs);
    }

    /**
     * 为当前节点构建变量可见范围；绑定按来源节点编号查找而不是读可能被覆盖的共享同名键。
     * @param inputs 当前节点显式配置的输入连线
     * @param runContext 运行实例的共享变量，保持原样
     * @param outputByNode 已经完成的节点各自的原始输出
     * @param inputValues 接收每条连线绑定时的来源和值，供当前节点报告保存
     * @return 含节点局部输入别名的可变上下文副本
     */
    private Map<String, String> bindInputs(
        List<InputBinding> inputs, Map<String, String> runContext, Map<String, Map<String, String>> outputByNode,
        List<InputValue> inputValues
    ) {
        // 继承实例初始变量和前序节点共享值，显式连线可覆盖当前节点变量。
        Map<String, String> nodeContext = new LinkedHashMap<>(runContext);
        for (InputBinding input : inputs) {
            Map<String, String> sourceOutput = outputByNode.get(input.sourceNodeId());
            if (sourceOutput == null || !sourceOutput.containsKey(input.sourceKey())) {
                throw new RunFailure("输入连线指向未执行的节点或不存在的输出键");
            }
            // 原始输出按源节点编号保留，避免多个节点输出同名键时串值。
            String value = sourceOutput.get(input.sourceKey());
            nodeContext.put(input.targetKey(), value);
            // 值在绑定时冻结，之后的脚本或同名输出不会改写这条传值记录。
            inputValues.add(new InputValue(input.sourceNodeId(), input.sourceKey(), input.targetKey(), value));
        }
        return nodeContext;
    }

    /**
     * 执行限定动作集合，不加载脚本引擎或执行用户提供的程序代码。
     * @param scripts 节点定义的前置或后置动作，按数组顺序运行
     * @param before 表示请求尚未发出，仅这时允许修改请求头
     * @param nodeContext 模板当前可见的变量，脚本新增键立即可用
     * @param runContext 共享变量，接收脚本明确写入的键
     * @param headers HTTP 请求头模板，在请求发送前以最终节点变量统一展开
     */
    private void applyScripts(
        List<Script> scripts, boolean before, Map<String, String> nodeContext,
        Map<String, String> runContext, Map<String, String> headers
    ) {
        // 顺序处理白名单动作，使前一步写入的变量对后一步动作可见。
        for (Script script : scripts) {
            switch (script.op()) {
                case "addHeader" -> {
                    // 后置脚本不允许伪造已经发送的请求头。
                    if (!before) {
                        throw new RunFailure("addHeader 只能用于前置脚本");
                    }
                    if (RequestTransport.RUNNER_HEADER.equalsIgnoreCase(script.key())) {
                        throw new RunFailure("不允许修改工作台运行器标记");
                    }
                    headers.put(script.key(), script.value());
                }
                case "removeHeader" -> {
                    // 请求头映射忽略大小写，对不存在的头删除无副作用。
                    if (!before) {
                        throw new RunFailure("removeHeader 只能用于前置脚本");
                    }
                    // 工作台标记属于传输层，不能从脚本中移除。
                    if (RequestTransport.RUNNER_HEADER.equalsIgnoreCase(script.key())) {
                        throw new RunFailure("不允许修改工作台运行器标记");
                    }
                    headers.remove(script.key());
                }
                case "addContextEntry" -> {
                    // 双写当前可见范围和全链共享范围；只渲染一次，值不会公开。
                    String value = render(script.value(), nodeContext);
                    writeContext(script.key(), value, nodeContext, runContext);
                }
                case "assertEquals" -> {
                    // 区分缺少键与空字符串，不在失败提示中公开实际值或期望值。
                    String expected = render(script.value(), nodeContext);
                    String actual = nodeContext.get(script.key());
                    if (!Objects.equals(expected, actual)) {
                        throw new RunFailure("上下文相等断言未通过");
                    }
                }
                default -> throw new RunFailure("脚本类型不受支持");
            }
        }
    }

    /**
     * 在脚本或响应输出写变量时校验运行内存额度，随后同步当前和共享两个作用域。
     * @param key 脚本或响应输出定义的变量名
     * @param value 本次运行提取或渲染后的变量值
     * @param nodeContext 当前节点可见的变量
     * @param runContext 供后续节点继承的共享变量
     */
    private void writeContext(
        String key, String value, Map<String, String> nodeContext, Map<String, String> runContext
    ) {
        // 写入前检查键格式和单值限制，不在失败消息中披露变量名或内容。
        if (!VARIABLE_KEY.matcher(key).matches()) {
            throw new RunFailure("上下文变量键格式无效");
        }
        if (value.length() > MAX_VARIABLE_CHARS) {
            throw new RunFailure("单个上下文变量超过 8192 字符");
        }
        // 允许覆盖已有键，限制链路不断累积新的共享值。
        if (!runContext.containsKey(key) && runContext.size() >= MAX_CONTEXT_KEYS) {
            throw new RunFailure("运行上下文最多包含 512 个键");
        }
        nodeContext.put(key, value);
        runContext.put(key, value);
    }

    /**
     * 请求发出前展开保留的头字段，并拒绝异常大的单字段值。
     * @param template 接口定义或前置脚本写入的头字段模板
     * @param nodeContext 该请求可引用的上下文
     * @return 展开后的 HTTP 请求头值
     */
    private String renderHeader(String template, Map<String, String> nodeContext) {
        // 单字段限额低于正文额度，避免批量渲染使运行器堆积大请求头。
        String value = render(template, nodeContext);
        if (value.length() > MAX_VARIABLE_CHARS) {
            throw new RunFailure("单个展开后的请求头超过 8192 字符");
        }
        return value;
    }

    /**
     * 将单个模板中的变量引用替换为当前节点上下文值。值本身不做递归替换。
     * @param template 来自节点脚本或接口定义的文本
     * @param nodeContext 运行中的共享变量与当前节点局部别名
     * @return 限制长度的已替换文本，用于请求或比较
     */
    private String render(String template, Map<String, String> nodeContext) {
        // 在匹配前检查原模板大小，避免为超限字符串创建大缓冲。
        if (template.length() > MAX_TEMPLATE_CHARS) {
            throw new RunFailure("模板长度超过限制");
        }
        Matcher matcher = VARIABLE_REFERENCE.matcher(template);
        StringBuilder rendered = new StringBuilder();
        int segmentStart = 0;
        while (matcher.find()) {
            // 检查键是否存在，不把空字符串判成缺少值，也不回显变量内容。
            String key = matcher.group(1);
            if (!VARIABLE_KEY.matcher(key).matches()) {
                throw new RunFailure("模板中的上下文变量键格式无效");
            }
            String replacement = nodeContext.get(key);
            if (replacement == null) {
                throw new RunFailure("模板引用了未定义的上下文变量");
            }
            // 在拼接前检查展开大小；变量内容按普通文字追加而不是当成模板。
            long expandedLength = (long) rendered.length() + matcher.start() - segmentStart + replacement.length();
            if (expandedLength > MAX_TEMPLATE_CHARS) {
                throw new RunFailure("模板展开后超过长度限制");
            }
            rendered.append(template, segmentStart, matcher.start()).append(replacement);
            segmentStart = matcher.end();
        }
        // 收尾未匹配片段也参与上限计算。
        if (rendered.length() + template.length() - segmentStart > MAX_TEMPLATE_CHARS) {
            throw new RunFailure("模板展开后超过长度限制");
        }
        return rendered.append(template, segmentStart, template.length()).toString();
    }

    /**
     * 将完整响应转为报告正文，文本按声明字符集读取，非文本字节保留 Base64。
     * @param response 传输层在现有大小限制内完整读取的响应
     * @return 不丢失原始正文且带有表示方式的响应快照
     */
    private ResponseSnapshot snapshotResponse(HttpResponse<byte[]> response) {
        // 没有声明字符集时按 UTF-8 读取；不使用系统默认字符集。
        try {
            Charset charset = StandardCharsets.UTF_8;
            String contentType = response.headers().firstValue("Content-Type").orElse(null);
            if (contentType != null) {
                Charset declaredCharset = MediaType.parseMediaType(contentType).getCharset();
                if (declaredCharset != null) {
                    charset = declaredCharset;
                }
            }

            // 解码器拒绝非法字节，不用替换字符掩盖正文；控制字节不当作可读文本。
            String body = charset.newDecoder().decode(ByteBuffer.wrap(response.body())).toString();
            boolean hasBinaryControl = body.chars()
                .anyMatch(character -> Character.isISOControl(character)
                    && character != '\r' && character != '\n' && character != '\t');
            if (!hasBinaryControl) {
                return new ResponseSnapshot(response.headers().map(), body, "text");
            }
        } catch (IllegalArgumentException | CharacterCodingException exception) {
            // 字符集无效或字节无法解码时仅改变展示编码，不让报告转换改变测试结论。
        }

        // 不可按文本展示时完整保存原始字节，由页面明确标注 Base64。
        String body = Base64.getEncoder().encodeToString(response.body());
        return new ResponseSnapshot(response.headers().map(), body, "base64");
    }

    /**
     * 仅在节点有输出绑定时解析响应 JSON。缺少字段与合法 JSON null 分开处理。
     * @param bindings 用户配置的 JSON Pointer 到输出键的映射
     * @param body 已经过传输层大小限制的临时响应字节
     * @param exports 接收按定义顺序提取的输出；中途失败时保留已提取部分
     */
    private void exportValues(List<OutputBinding> bindings, byte[] body, Map<String, String> exports) {
        // 没有导出要求时允许空正文或其他格式。
        if (bindings.isEmpty()) {
            return;
        }

        // 有输出绑定时必须读到 JSON；解析异常可能包含响应内容，不传播原消息。
        JsonNode responseBody;
        try {
            responseBody = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(body);
        } catch (IOException exception) {
            throw new RunFailure("响应正文不是可读取的 JSON，无法导出变量");
        }
        if (responseBody == null || responseBody.isMissingNode()) {
            throw new RunFailure("响应正文为空，无法导出变量");
        }

        // 逐项读取路径：字符串取原始文本，布尔值、对象和 null 保留 JSON 表示。
        for (OutputBinding binding : bindings) {
            JsonNode value;
            try {
                value = responseBody.at(binding.path());
            } catch (IllegalArgumentException exception) {
                throw new RunFailure("输出绑定的 JSON Pointer 格式无效");
            }
            if (value.isMissingNode()) {
                throw new RunFailure("响应中缺少输出绑定指定的字段");
            }
            String exportValue = value.isTextual() ? value.textValue() : value.toString();
            if (exportValue.length() > MAX_VARIABLE_CHARS) {
                throw new RunFailure("单个上下文变量超过 8192 字符");
            }
            exports.put(binding.key(), exportValue);
        }
    }

    /**
     * 将节点错误与已知 HTTP 状态写入终态，然后跳过所有未运行的节点。
     * @param initialRun 调度创建的运行记录，仅取固定标识和开始时间
     * @param progress 调用方提供的快照发布函数
     * @param steps 当前运行步骤数组，被更新为最终状态
     * @param index 失败节点在步骤数组中的位置
     * @param httpStatus 收到响应后为实际状态，未收到时为 null
     * @param startedAtNanos 失败节点在单调时钟上的开始时刻
     * @param message 脱敏后的固定失败说明
     * @param inputValues 当前节点已经绑定的连线值，尚未绑定时为 null
     * @param nodeOutputs 当前节点已经提取的输出值，尚未提取时为 null
     */
    private void finishFailed(
        Run initialRun, Consumer<Run> progress, List<Step> steps, int index,
        Integer httpStatus, long startedAtNanos, String message,
        List<InputValue> inputValues, Map<String, String> nodeOutputs
    ) {
        // 保留失败前取得的请求、响应和传值，使 HTTP 成功后的业务失败可追溯。
        Step step = steps.get(index);
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
        List<String> exportKeys = nodeOutputs == null ? List.of() : List.copyOf(nodeOutputs.keySet());
        steps.set(index, new Step(
            step.nodeId(), step.name(), Status.FAILED, httpStatus, durationMs, message, exportKeys,
            step.expectedStatus(), step.request(), step.response(), inputValues, nodeOutputs
        ));
        // 后续未执行节点与失败节点分开，方便调用链定位停止位置。
        skipQueued(steps);
        progress.accept(snapshot(initialRun, Status.FAILED, steps, message));
    }

    /**
     * 在运行失败后标记未执行节点，不改动之前已经完成的节点。
     * @param steps 当前运行的可变内存步骤，用来生成最终快照
     */
    private void skipQueued(List<Step> steps) {
        // 只替换 QUEUED 状态，保留成功节点及触发短路的失败节点。
        steps.replaceAll(step -> {
            if (step.status() != Status.QUEUED) {
                return step;
            }
            return new Step(step.nodeId(), step.name(), Status.SKIPPED, null, null, null, List.of(),
                step.expectedStatus(), step.request(), step.response(), step.inputs(), step.outputs());
        });
    }

    /**
     * 将执行器内存状态复制为发布对象；历史快照不会随下一次步骤变化而被改写。
     * @param initialRun 入队记录，保留其中的标识和开始时间
     * @param status 当前运行状态，只有终态写入结束时刻
     * @param steps 执行器当前步骤数组，复制后交给调用方
     * @param error 终态失败说明，非失败时为 null
     * @return 可通过进度通道持久化的运行快照
     */
    private Run snapshot(Run initialRun, Status status, List<Step> steps, String error) {
        // 生命周期结束后才写结束时间，进度推送不影响任务状态判断。
        boolean terminal = status == Status.SUCCEEDED || status == Status.FAILED;
        String finishedAt = terminal ? Instant.now().toString() : null;
        return new Run(
            initialRun.id(), initialRun.projectId(), initialRun.instanceId(), initialRun.instanceName(),
            status, initialRun.startedAt(), finishedAt, List.copyOf(steps), error
        );
    }
}
