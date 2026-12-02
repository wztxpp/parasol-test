package dev.parasol.web;

import dev.parasol.model.ProjectModels.Project;
import dev.parasol.model.ProjectModels.TestCase;
import dev.parasol.model.ProjectModels.TestInstance;
import dev.parasol.model.RunModels.Run;
import dev.parasol.model.RunModels.Status;
import dev.parasol.model.RunModels.Step;
import dev.parasol.runner.RunnerService;
import dev.parasol.store.WorkbenchStore;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 连接项目快照、异步任务和运行历史，不负责网络调用的实现。
 */
@Service
public class RunService {

    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    @Resource
    private WorkbenchStore workbenchStore;

    @Resource
    private RunnerService runnerService;

    // 单机并发两个执行任务；排队有上限，防止工作台无限积压。
    private final ThreadPoolExecutor runExecutor = new ThreadPoolExecutor(
        2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(12)
    );

    /**
     * 将已保存的实例与用例快照排队，返回可轮询的运行记录。
     * @param project 从数据库读取的项目定义
     * @param instanceId 用户选择运行的实例 ID
     * @return 开始状态为 QUEUED 的历史记录
     */
    public Run queueRun(Project project, String instanceId) {
        // 从同一个快照查找实例及其用例，避免编辑影响正在运行的链。
        TestInstance instance = project.instances().stream()
            .filter(candidate -> candidate.id().equals(instanceId))
            .findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "测试实例不存在"));
        TestCase testCase = project.testCases().stream()
            .filter(candidate -> candidate.id().equals(instance.testCaseId()))
            .findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "实例引用的测试用例不存在"));
        if (testCase.nodes().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用例至少需要一个节点才能运行");
        }

        // 先保存排队记录，再让后台逐次保存进度。
        List<Step> steps = testCase.nodes().stream()
            .map(node -> new Step(node.id(), node.name(), Status.QUEUED, null, null, null, List.of(),
                node.expectedStatus(), null, null, null, null))
            .toList();
        Run run = new Run(UUID.randomUUID().toString(), project.id(), instance.id(), instance.name(),
            Status.QUEUED, TIMESTAMP.format(Instant.now()), null, steps, null);
        // 项目可能在读取快照后被删除；未持久化的任务不能提交到执行器。
        if (!workbenchStore.insertRun(run)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "项目已删除，无法启动运行");
        }
        try {
            // 提交只表示入队；最终执行结果由历史状态报告。
            runExecutor.execute(() -> execute(project, instance, run));
        } catch (RejectedExecutionException exception) {
            // 排队满时终止本条记录，不重复调用目标。
            fail(run, "运行队列已满，请稍后重试");
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "运行队列已满，请稍后重试");
        }
        return run;
    }

    /**
     * 后台线程执行已排队的实例，并把每个进度事件写入运行记录。
     * @param project 排队时冻结的项目
     * @param instance 排队时选定的实例
     * @param initialRun 当前任务的初始记录
     */
    private void execute(Project project, TestInstance instance, Run initialRun) {
        try {
            // 进度写入与外部调用无共同事务；外部动作不因进度写入失败而回滚。
            runnerService.execute(project, instance, initialRun, workbenchStore::updateRun);
        } catch (RuntimeException exception) {
            // 读取最后已知状态，不覆盖已完成节点；异常内容可能包含敏感配置，不回显。
            Run lastRun = workbenchStore.run(initialRun.projectId(), initialRun.id()).orElse(initialRun);
            fail(lastRun, "运行意外中止，请检查本地服务与数据库");
        }
    }

    /**
     * 停机恢复、队列拒绝和意外异常共用收尾逻辑，不自动补发外部请求。
     * @param run 最近一次保存的进度
     * @param reason 可显示给用户的中止原因
     */
    private void fail(Run run, String reason) {
        // 未开始的节点标为跳过，正在运行的节点可能有外部副作用。
        List<Step> steps = run.steps().stream().map(step -> {
            if (step.status() == Status.QUEUED) {
                return new Step(step.nodeId(), step.name(), Status.SKIPPED, null, null, null, List.of(),
                    step.expectedStatus(), step.request(), step.response(), step.inputs(), step.outputs());
            }
            if (step.status() == Status.RUNNING) {
                // 中止只改变结果，保留停机前已经发布的 HTTP 和传值证据。
                return new Step(step.nodeId(), step.name(), Status.FAILED, step.httpStatus(), step.durationMs(),
                    reason, step.exports(), step.expectedStatus(), step.request(), step.response(),
                    step.inputs(), step.outputs());
            }
            return step;
        }).toList();
        workbenchStore.updateRun(new Run(run.id(), run.projectId(), run.instanceId(), run.instanceName(), Status.FAILED,
            run.startedAt(), TIMESTAMP.format(Instant.now()), steps, reason));
    }

    /**
     * 单机服务启动后，把上一次进程留下的状态标成失败；不恢复外部请求。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void closeInterruptedRuns() {
        // 上一次运行的请求可能已经被目标处理，只结束历史显示。
        for (Run run : workbenchStore.unfinishedRuns()) {
            fail(run, "上一次 Parasol 服务停止，此运行未完成");
        }
    }

    /**
     * Spring 关闭服务时停止接收任务并中断运行线程。
     */
    @PreDestroy
    public void shutdown() {
        // 尚未写入终态的任务会在下次启动时恢复为失败。
        runExecutor.shutdownNow();
    }
}
