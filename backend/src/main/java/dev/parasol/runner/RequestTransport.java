package dev.parasol.runner;

import dev.parasol.model.RunModels.RequestSnapshot;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * 发送测试节点的单个 HTTP 请求，只允许已配置的固定来源，不跟随重定向。
 */
final class RequestTransport {

    static final String RUNNER_HEADER = "X-Parasol-Runner";
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    private static final int MAX_REQUEST_BYTES = 256 * 1024;
    private static final int MAX_HEADER_CHARS = 64 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    private static final Set<String> BLOCKED_HEADERS = Set.of(
        "host", "connection", "content-length", "transfer-encoding", "expect", "upgrade",
        "proxy-authorization", "proxy-connection", "te", "trailer", "x-parasol-runner"
    );

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    /**
     * 将配置和实例地址统一为 scheme、主机和有效端口，不允许路径或用户凭据。
     * @param address 实例配置的基础地址或部署允许的来源
     * @return 用于精确比较和解析请求路径的来源
     * @throws RunFailure 地址格式不合法或包含不属于来源的部分时终止运行
     */
    static URI parseOrigin(String address) {
        // 仅让 URI 解析结构，不将错误对象内的原始地址写入运行记录。
        URI addressUri;
        try {
            addressUri = URI.create(address);
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new RunFailure("基础地址不是有效的 HTTP(S) 来源");
        }

        // 缺省端口按协议比较；只接受明确主机名，不接受 URI 用户名或密码。
        String scheme = addressUri.getScheme();
        boolean http = "http".equalsIgnoreCase(scheme);
        boolean https = "https".equalsIgnoreCase(scheme);
        if (!(http || https) || addressUri.getHost() == null || addressUri.getRawUserInfo() != null) {
            throw new RunFailure("基础地址必须包含 HTTP(S) 协议和主机，且不能携带凭据");
        }
        // 基础地址不是路径前缀：路径和查询归属接口定义。
        String path = addressUri.getRawPath();
        if ((!path.isEmpty() && !path.equals("/"))
            || addressUri.getRawQuery() != null || addressUri.getRawFragment() != null) {
            throw new RunFailure("基础地址只能包含协议、主机和端口");
        }
        // 显式端口须与客户端可连接的端口区间一致。
        int port = addressUri.getPort();
        if (port == 0 || port > 65535) {
            throw new RunFailure("基础地址端口无效");
        }
        // 缺省端口与显式默认端口参与同一次来源匹配。
        if (port < 0) {
            port = http ? 80 : 443;
        }

        // URI#getHost 保留 IPv6 的方括号，统一主机大小写后重建来源。
        String host = addressUri.getHost().toLowerCase(Locale.ROOT);
        return URI.create(scheme.toLowerCase(Locale.ROOT) + "://" + host + ":" + port);
    }

    /**
     * 校验展开后的路径与实例来源，使脚本和上游输出无法改写请求目标。
     * @param origin 已通过部署允许列表验证的实例来源
     * @param path 用当前节点变量展开的根相对路径
     * @return 可安全发往原来源的完整地址
     */
    private URI resolvePath(URI origin, String path) {
        // 拒绝网络路径、反斜杠和片段，避免浏览器与 HTTP 客户端对地址解释不一致。
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("\\") || path.contains("#")) {
            throw new RunFailure("接口路径必须以单个 / 开头，不能包含反斜杠或片段");
        }
        if (path.length() > 8192) {
            throw new RunFailure("展开后的接口路径超过 8192 字符");
        }

        // 拼接经过验证的来源与根路径。只报告路径字段错误，不返回展开后的值。
        URI target;
        try {
            target = URI.create(origin + path);
        } catch (IllegalArgumentException exception) {
            throw new RunFailure("接口路径包含无效字符，请对参数进行 URL 编码");
        }
        // 再核对解析结果，确保即使渲染结果异常也不会改变目标来源。
        if (!origin.getRawAuthority().equals(target.getRawAuthority())) {
            throw new RunFailure("接口路径不能更改实例来源");
        }
        return target;
    }

    /**
     * 供执行器发送当前节点的单次请求，在发送边界发布请求快照并有界读取响应。
     * @param origin 已授权的实例来源
     * @param method 接口定义的 HTTP 方法
     * @param path 变量替换后的根相对路径
     * @param headers 模板和前置脚本生成的请求头
     * @param body 变量替换后的请求正文，空串表示不带正文
     * @param remainingNanos 整条用例剩余的纳秒预算，上限仍受单次请求超时约束
     * @param requestReady 接收通过校验且即将提交给客户端的不可变请求快照
     * @return 节点判定 HTTP 状态及导出 JSON 字段所需的临时响应
     * @throws InterruptedException 运行线程取消或停止时立即交还给执行器
     */
    HttpResponse<byte[]> send(
        URI origin, String method, String path, Map<String, String> headers, String body, long remainingNanos,
        Consumer<RequestSnapshot> requestReady
    ) throws InterruptedException {
        // 从入口开始扣减整条用例预算，校验和同步保存请求快照的耗时同样计入。
        long enteredAtNanos = System.nanoTime();

        // 先核对地址和正文限制，不在网络请求消耗完预算后才检查。
        URI target = resolvePath(origin, path);
        byte[] requestBody = body.getBytes(StandardCharsets.UTF_8);
        if (requestBody.length > MAX_REQUEST_BYTES) {
            throw new RunFailure("请求正文超过 256 KiB");
        }

        // 已经耗尽用例预算时不再准备请求；真正的网络超时在快照保存之后设置。
        if (remainingNanos - (System.nanoTime() - enteredAtNanos) <= 0) {
            throw new RunFailure("测试用例运行超时");
        }
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(target);
        try {
            // 只让 HTTP 客户端维护目标、连接和传输正文相关的协议头。
            int headerChars = 0;
            for (Map.Entry<String, String> header : headers.entrySet()) {
                String normalizedName = header.getKey().toLowerCase(Locale.ROOT);
                if (BLOCKED_HEADERS.contains(normalizedName)) {
                    throw new RunFailure("不允许修改连接、目标或传输相关的请求头");
                }
                // 限制全部头字段的累积大小，避免把长上下文重复转发成超量请求。
                headerChars += header.getKey().length() + header.getValue().length();
                if (headerChars > MAX_HEADER_CHARS) {
                    throw new RunFailure("展开后的请求头总长度超过限制");
                }
                // 头字段由客户端底层校验，不拼接原始 HTTP 报文。
                requestBuilder.header(header.getKey(), header.getValue());
            }

            // 空正文不附请求体；HTTP 方法仍来自单个已保存的接口。
            HttpRequest.BodyPublisher bodyPublisher = HttpRequest.BodyPublishers.noBody();
            if (requestBody.length > 0) {
                bodyPublisher = HttpRequest.BodyPublishers.ofByteArray(requestBody);
            }
            requestBuilder.method(method, bodyPublisher);
            // 工作台用标记拒绝运行器反向调用管理接口，避免链路递归启动。
            requestBuilder.header(RUNNER_HEADER, "chain");
        } catch (IllegalArgumentException exception) {
            throw new RunFailure("HTTP 方法或请求头格式无效");
        }

        // 从最终请求对象生成快照；发送前的校验失败不会伪造已准备好的请求。
        HttpRequest request = requestBuilder.build();
        String transmittedBody = new String(requestBody, StandardCharsets.UTF_8);
        requestReady.accept(new RequestSnapshot(
            request.method(), request.uri().toString(), request.headers().map(), transmittedBody
        ));

        // 快照保存可能等待数据库；扣除全部准备耗时，预算耗尽时绝不发出请求。
        long sendingAtNanos = System.nanoTime();
        long availableNanos = remainingNanos - (sendingAtNanos - enteredAtNanos);
        if (availableNanos <= 0) {
            throw new RunFailure("测试用例运行超时");
        }
        // 客户端与同步等待共用更新后的时限，且仍不超过单请求限制。
        long timeoutNanos = Math.min(availableNanos, REQUEST_TIMEOUT.toNanos());
        request = requestBuilder.timeout(Duration.ofNanos(timeoutNanos)).build();

        // 等待整个有界响应而非仅等待响应头；超时或中断时取消原请求。
        Future<HttpResponse<byte[]>> response = httpClient.sendAsync(
            request, responseInfo -> new BoundedBodySubscriber()
        );
        try {
            // 提交异步请求也消耗同一预算，不能在等待阶段重新获得完整超时时长。
            long waitNanos = timeoutNanos - (System.nanoTime() - sendingAtNanos);
            if (waitNanos <= 0) {
                throw new TimeoutException();
            }
            return response.get(waitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException exception) {
            response.cancel(true);
            throw new RunFailure("HTTP 请求超时");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof RunFailure failure) {
                throw failure;
            }
            // 底层错误可能带有 URL、服务器文本或请求数据，不直接进入历史。
            throw new RunFailure("HTTP 请求失败：无法连接、超时或未能读取响应");
        } catch (InterruptedException exception) {
            response.cancel(true);
            throw exception;
        }
    }

    /**
     * 在交给标准正文订阅者累积前限制字节数，使无 Content-Length 的响应同样受限。
     */
    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int received;

        /**
         * 将正文订阅者的异步结果交给 HTTP 客户端；达到上限时该结果异常完成。
         * @return 整个响应体完成后的字节数组阶段
         */
        @Override
        public CompletionStage<byte[]> getBody() {
            // 复用标准实现的累积逻辑，不将响应块写盘。
            return delegate.getBody();
        }

        /**
         * 保存流订阅以便达到上限时取消，并向标准订阅者传递需求控制权。
         * @param upstream HTTP 客户端创建的响应流订阅
         */
        @Override
        public void onSubscribe(Flow.Subscription upstream) {
            // 客户端用此订阅控制正文流量；保留引用以便超量时主动取消。
            subscription = upstream;
            delegate.onSubscribe(upstream);
        }

        /**
         * 检查当前分片的总长度，未超限才传给标准订阅者。
         * @param buffers 客户端收到的本批响应字节，不修改其读取位置
         */
        @Override
        public void onNext(List<ByteBuffer> buffers) {
            // 按剩余字节累加，不信任服务器的长度声明。
            for (ByteBuffer buffer : buffers) {
                int incomingBytes = buffer.remaining();
                if (incomingBytes > MAX_BODY_BYTES - received) {
                    // 先停止后续读取，再使本节点失败，不保留被截断的正文。
                    subscription.cancel();
                    delegate.onError(new RunFailure("HTTP 响应正文超过 1 MiB"));
                    return;
                }
                received += incomingBytes;
            }
            // 仅在整批未超限时交给实际的正文累积器。
            delegate.onNext(buffers);
        }

        /**
         * 将 HTTP 客户端的读取失败传给正文结果；调用方负责过滤异常消息。
         * @param failure 正文流报告的错误
         */
        @Override
        public void onError(Throwable failure) {
            // 读取失败不能返回部分成功的正文。
            delegate.onError(failure);
        }

        /**
         * 仅在响应流正常结束时将已累积的字节返回给执行节点。
         */
        @Override
        public void onComplete() {
            // 标准订阅者在此完成整个正文结果。
            delegate.onComplete();
        }
    }
}
