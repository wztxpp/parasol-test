package dev.parasol.web;

import dev.parasol.model.ProjectModels.Endpoint;
import dev.parasol.model.ProjectModels.InputBinding;
import dev.parasol.model.ProjectModels.OutputBinding;
import dev.parasol.model.ProjectModels.Project;
import dev.parasol.model.ProjectModels.Script;
import dev.parasol.model.ProjectModels.TestCase;
import dev.parasol.model.ProjectModels.TestInstance;
import dev.parasol.model.ProjectModels.TestNode;
import dev.parasol.store.WorkbenchStore;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 内置示例仅使用固定的虚构记录，可在没有外部业务服务时验证调用链。
 */
@RestController
@RequestMapping("/api/demo")
public class DemoController {

    private static final String SAMPLE_USER = "demo-42";
    private static final String SAMPLE_TOKEN = "parasol-demo-token";

    @Resource
    private WorkbenchStore workbenchStore;

    @Resource
    private ServletWebServerApplicationContext servletWebServerApplicationContext;

    /**
     * 工作台点击示例时创建可编辑的独立项目，不修改用户已有项目。
     * @return 已保存的示例项目，包含一条两节点测试用例及一个实例
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Project createDemo() {
        // 使用应用实际监听端口，方便本机随机端口验收。
        int port = servletWebServerApplicationContext.getWebServer().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        // 接口定义保留变量占位符；示例不访问外部网络。
        Endpoint createSession = new Endpoint("session", "签发示例凭证", "POST", "/api/demo/session", Map.of(), "");
        Endpoint getProfile = new Endpoint("profile", "核对示例资料", "GET", "/api/demo/profile/${profileId}",
            Map.of("X-Unused", "removed-before-send"), "");

        // 第二个节点用显式连线把上游用户 ID 映射到路径变量。
        TestNode sessionNode = new TestNode("issue-token", "签发示例凭证", createSession.id(), List.of(),
            List.of(new Script("addContextEntry", "requestLabel", "${prefix}-${userId}")),
            List.of(new OutputBinding("/token", "token"), new OutputBinding("/userId", "userId")), List.of(), 200);
        TestNode profileNode = new TestNode("check-profile", "核对示例资料", getProfile.id(),
            List.of(new Script("addHeader", "Authorization", "Bearer ${token}"),
                new Script("addHeader", "X-Request-Label", "${requestLabel}"),
                new Script("removeHeader", "X-Unused", "")),
            List.of(new Script("assertEquals", "actualUser", "${profileId}")),
            List.of(new OutputBinding("/id", "actualUser")),
            List.of(new InputBinding(sessionNode.id(), "userId", "profileId")), 200);

        // 实例的等待间隔让运行界面能看清两个请求的切换。
        TestCase testCase = new TestCase("demo-chain", "登录 → 资料核对", List.of(sessionNode, profileNode));
        TestInstance instance = new TestInstance("demo-local", "本地示例", testCase.id(), baseUrl, 650,
            Map.of("prefix", "demo"));
        Project project = new Project(UUID.randomUUID().toString(), 0, "Parasol 示例 · 登录与资料",
            List.of(createSession, getProfile), List.of(testCase), List.of(instance));
        ProjectValidation.validate(project);
        workbenchStore.insertProject(project);
        return project;
    }

    /**
     * 示例链第一步返回固定用户与虚构凭证，不创建真实会话。
     * @return 示例输出，供链提取用户 ID 和 token
     */
    @PostMapping("/session")
    public Map<String, String> session() {
        // 响应字段对应示例第一步配置的两个 JSON Pointer。
        return Map.of("token", SAMPLE_TOKEN, "userId", SAMPLE_USER);
    }

    /**
     * 示例链第二步校验路径参数和前置脚本的增删头行为。
     * @param id 上游输出映射得到的路径变量
     * @param authorization 前置脚本根据上下文添加的示例凭证
     * @param requestLabel 第一节点后置脚本生成的请求标签
     * @param unusedHeader 前置脚本应移除的示例请求头
     * @return 核对成功的虚构资料
     */
    @GetMapping("/profile/{id}")
    public Map<String, String> profile(@PathVariable String id,
                                      @RequestHeader(name = "Authorization", required = false) String authorization,
                                      @RequestHeader(name = "X-Request-Label", required = false) String requestLabel,
                                      @RequestHeader(name = "X-Unused", required = false) String unusedHeader) {
        // 缺少凭证或脚本未正确传递上下文时，示例实际返回失败。
        if (!("Bearer " + SAMPLE_TOKEN).equals(authorization)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "示例凭证未正确传递");
        }
        if (!SAMPLE_USER.equals(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "示例用户 ID 不正确");
        }
        if (!"demo-demo-42".equals(requestLabel) || unusedHeader != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "示例前后置脚本未正确修改请求");
        }
        return Map.of("id", SAMPLE_USER, "name", "示例用户");
    }
}
