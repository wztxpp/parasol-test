package dev.parasol.web;

import dev.parasol.model.ProjectModels.Project;
import dev.parasol.model.RunModels.Run;
import dev.parasol.store.WorkbenchStore;
import dev.parasol.store.WorkbenchStore.ProjectDeleteResult;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * 提供工作台的项目编辑入口，以及实例的运行和查询入口。
 */
@RestController
@RequestMapping("/api/projects")
public class WorkbenchController {

    @Resource
    private WorkbenchStore workbenchStore;

    @Resource
    private RunService runService;

    public record CreateProjectRequest(String name) {}

    /**
     * 工作台初始化时读取可选项目及其编辑内容。
     * @return 当前数据库中保存的项目列表
     */
    @GetMapping
    public List<Project> projects() {
        // 持久化层直接返回同一项目文档格式。
        return workbenchStore.projects();
    }

    /**
     * 工作台提交项目名后创建空项目，不创建接口或运行任务。
     * @param request 新建对话框提交的名称
     * @return 分配初始版本和 ID 的项目
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Project createProject(@RequestBody CreateProjectRequest request) {
        // 全新项目从版本 0 开始，供首次编辑比较。
        ProjectValidation.validateName(request.name());
        Project project = new Project(UUID.randomUUID().toString(), 0, request.name(), List.of(), List.of(), List.of());
        workbenchStore.insertProject(project);
        return project;
    }

    /**
     * 工作台保存整个项目；未通过校验或版本冲突时不修改数据库。
     * @param id 路由中的项目 ID
     * @param request 客户端基于其编辑版本提交的完整项目
     * @return 已保存且版本递增的项目
     */
    @PutMapping("/{id}")
    public Project saveProject(@PathVariable String id, @RequestBody Project request) {
        // 先拒绝请求体与路由不一致，再校验引用和内容。
        if (!id.equals(request.id()) || request.revision() < 0 || request.revision() == Long.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目 ID 或编辑版本无效");
        }
        requireProject(id);
        ProjectValidation.validate(request);

        // 版本匹配检查由数据库原子执行。
        Project saved = new Project(id, request.revision() + 1, request.name(),
            request.endpoints(), request.testCases(), request.instances());
        if (!workbenchStore.updateProject(saved, request.revision())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "项目已被更新，请重新加载后再编辑");
        }
        return saved;
    }

    /**
     * CLI 删除选定项目及全部历史；未完成的运行不会被此操作中断。
     * @param id 路由中的项目 ID
     * @param revision 客户端读取项目时取得的版本
     */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteProject(@PathVariable String id, @RequestParam(required = false) Long revision) {
        // 删除必须基于有效版本，不能绕过既有的并发编辑保护。
        if (revision == null || revision < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供有效的项目版本 revision");
        }

        // 数据库在同一事务内检查版本和运行状态，再清理配置及历史。
        ProjectDeleteResult result = workbenchStore.deleteProject(id, revision);
        // 将明确的持久化结果转换成 CLI 可辨别的 HTTP 状态。
        switch (result) {
            case NOT_FOUND -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "项目不存在");
            case REVISION_CONFLICT -> throw new ResponseStatusException(HttpStatus.CONFLICT, "项目已被更新，请重新读取后删除");
            case ACTIVE_RUNS -> throw new ResponseStatusException(HttpStatus.CONFLICT, "项目仍有未完成的运行，请结束后再删除");
            case DELETED -> { }
        }
    }

    /**
     * 工作台通过此入口从已保存定义创建异步运行任务。
     * @param id 路由指定的项目
     * @param instanceId 该项目中的可运行实例 ID
     * @return 供客户端轮询的排队状态
     */
    @PostMapping("/{id}/instances/{instanceId}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Run startRun(@PathVariable String id, @PathVariable String instanceId) {
        // 不执行客户端未保存的草稿；运行服务负责排队和快照。
        return runService.queueRun(requireProject(id), instanceId);
    }

    /**
     * 运行历史页获取指定项目最近的运行记录。
     * @param id 工作台当前项目 ID
     * @return 最近三十条记录；没有运行时为空
     */
    @GetMapping("/{id}/runs")
    public List<Run> recentRuns(@PathVariable String id) {
        // 历史为空与项目不存在是不同的 API 结果。
        requireProject(id);
        return workbenchStore.recentRuns(id);
    }

    /**
     * 实例列表一次获取当前项目所有实例的最近运行；未运行的实例由列表显示为空状态。
     * @param id 路由指定的项目
     * @return 每个已运行实例的最新快照，含已删除实例的历史摘要
     */
    @GetMapping("/{id}/instances/latest-runs")
    public List<Run> latestInstanceRuns(@PathVariable String id) {
        // 先确认项目存在，再按项目读取各实例自己的最新运行。
        requireProject(id);
        return workbenchStore.latestInstanceRuns(id);
    }

    /**
     * 从实例行打开其历史，允许查询同一项目里已删除实例的历史。
     * @param id 路由指定的项目
     * @param instanceId 实例行对应的稳定 ID
     * @return 当前实例的最近三十次运行；没有历史时为空
     */
    @GetMapping("/{id}/instances/{instanceId}/runs")
    public List<Run> recentInstanceRuns(@PathVariable String id, @PathVariable String instanceId) {
        // 不要求当前项目仍保存实例定义，否则无法回看被移除配置的运行。
        requireProject(id);
        return workbenchStore.recentInstanceRuns(id, instanceId);
    }

    /**
     * 运行界面按当前项目和运行 ID 轮询完整状态。
     * @param id 项目范围
     * @param runId 排队时收到的运行 ID
     * @return 当前已持久化的快照
     */
    @GetMapping("/{id}/runs/{runId}")
    public Run run(@PathVariable String id, @PathVariable String runId) {
        // 查询仅在当前项目内匹配 ID，不接受别的项目的运行。
        return workbenchStore.run(id, runId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "运行记录不存在"));
    }

    /**
     * 为项目级接口读取目标文档，将缺项转换为 HTTP 404。
     * @param id 路由中的项目 ID
     * @return 已保存的项目文档
     */
    private Project requireProject(String id) {
        // 使用仓储按主键查询，不依赖客户端传回的内容。
        return workbenchStore.project(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "项目不存在"));
    }
}

/**
 * 将可展示的请求错误统一为工作台读取的 message 字段。
 */
@RestControllerAdvice
class WorkbenchErrors {

    /**
     * 拒绝无法转换为声明类型的请求参数，不回显原始参数值。
     * @return HTTP 400 和简短的参数错误说明
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Map<String, String>> invalidParameter() {
        // 保持错误正文与其他工作台接口相同，便于 CLI 展示。
        return ResponseEntity.badRequest().body(Map.of("message", "请求参数类型不正确"));
    }

    /**
     * 捕获业务入口明确给出的 HTTP 错误，不改变其状态码。
     * @param exception 服务端构造的业务错误
     * @return 工作台可直接显示的错误文档
     */
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        // 业务错误文案不包含请求头或变量原值。
        String message = exception.getReason() == null ? "工作台无法处理此请求" : exception.getReason();
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("message", message));
    }

    /**
     * 拒绝无法反序列化的 JSON，不将原请求体回显到错误消息中。
     * @return HTTP 400 错误文档
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> malformedJson() {
        // Jackson 的原始异常可能包含接口配置或变量内容。
        return ResponseEntity.badRequest().body(Map.of("message", "JSON 不完整或字段类型不正确"));
    }
}
