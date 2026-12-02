package dev.parasol.model;

import java.util.List;

/**
 * 运行历史只记录状态和输出键，不记录 HTTP 正文、请求头或变量值。
 */
public final class RunModels {

    public enum Status {
        QUEUED, RUNNING, SUCCEEDED, FAILED, SKIPPED
    }

    public record Run(String id, String projectId, String instanceId, String instanceName, Status status,
                      String startedAt, String finishedAt, List<Step> steps, String error) {}

    public record Step(String nodeId, String name, Status status, Integer httpStatus, Long durationMs,
                       String error, List<String> exports) {}
}
