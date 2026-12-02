package dev.parasol.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 保存执行时的 HTTP 请求、响应和节点传值快照，不从当前项目配置重建历史。
 */
public final class RunModels {

    public enum Status {
        QUEUED, RUNNING, SUCCEEDED, FAILED, SKIPPED
    }

    public record Run(String id, String projectId, String instanceId, String instanceName, Status status,
                      String startedAt, String finishedAt, List<Step> steps, String error) {}

    public record Step(String nodeId, String name, Status status, Integer httpStatus, Long durationMs,
                       String error, List<String> exports, Integer expectedStatus, RequestSnapshot request,
                       ResponseSnapshot response, List<InputValue> inputs, Map<String, String> outputs) {

        /**
         * 冻结节点已经取得的传值结果；旧运行文档缺少的新字段仍保留 null。
         * @param nodeId 执行节点标识
         * @param name 执行时的节点名称
         * @param status 当前节点状态
         * @param httpStatus 完整响应的实际状态码，未取得时为 null
         * @param durationMs 节点执行耗时，尚未完成时为 null
         * @param error 节点失败原因，未失败时为 null
         * @param exports 已提取的输出键
         * @param expectedStatus 执行时配置的预期状态码，旧记录为 null
         * @param request 经过校验并进入发送边界的请求，尚未准备好时为 null
         * @param response 完整读取的响应，未取得时为 null
         * @param inputs 显式连线实际绑定的值，尚未绑定或旧记录为 null
         * @param outputs 已提取的输出值，尚未提取或旧记录为 null
         */
        public Step {
            // 拷贝集合，避免后续节点处理或外部调用修改已发布的进度。
            exports = List.copyOf(exports);
            if (inputs != null) {
                inputs = List.copyOf(inputs);
            }
            // 空映射表示没有已提取值；null 表示尚未进入提取阶段或旧历史未记录。
            if (outputs != null) {
                outputs = Collections.unmodifiableMap(new LinkedHashMap<>(outputs));
            }
        }
    }

    public record RequestSnapshot(String method, String url, Map<String, List<String>> headers, String body) {

        /**
         * 冻结交给 HTTP 客户端的请求，保留模板及前置操作处理后的内容。
         * @param method 实际请求方法
         * @param url 实际请求地址
         * @param headers 请求对象上的应用请求头，不包含客户端自动添加的协议头
         * @param body 实际发送的 UTF-8 正文
         */
        public RequestSnapshot {
            // 请求头值也复制为不可变列表，后续请求不能覆盖本次记录。
            headers = immutableHeaders(headers);
        }
    }

    public record ResponseSnapshot(Map<String, List<String>> headers, String body, String bodyEncoding) {

        /**
         * 冻结完整接收的响应，保留重复响应头和可展示的正文。
         * @param headers 本次 HTTP 响应头
         * @param body 按响应字符集解码的文本或原始字节的 Base64
         * @param bodyEncoding 正文表示方式，text 为文本，base64 为不可解码字节
         */
        public ResponseSnapshot {
            // 每个响应头保留全部值，不将 Set-Cookie 等重复字段覆盖成一个值。
            headers = immutableHeaders(headers);
        }
    }

    public record InputValue(String sourceNodeId, String sourceKey, String targetKey, String value) {}

    /**
     * 请求与响应快照共用的头字段复制，保留字段顺序及多值且禁止后续修改。
     * @param headers HTTP 客户端提供的请求或响应头
     * @return 独立且不可修改的头字段映射
     */
    private static Map<String, List<String>> immutableHeaders(Map<String, List<String>> headers) {
        // 深拷贝每个字段的值列表，不能只冻结最外层映射。
        Map<String, List<String>> copied = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> header : headers.entrySet()) {
            copied.put(header.getKey(), List.copyOf(header.getValue()));
        }
        // 交给快照持有，不再暴露可写引用。
        return Collections.unmodifiableMap(copied);
    }
}
