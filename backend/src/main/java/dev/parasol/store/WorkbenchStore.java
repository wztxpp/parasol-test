package dev.parasol.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.parasol.model.ProjectModels.Project;
import dev.parasol.model.RunModels.Run;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 使用参数化 SQL 保存项目及运行快照；两者不共享版本和更新事务。
 */
@Repository
public class WorkbenchStore {

    /**
     * 项目删除的数据库结果，由 HTTP 入口转换为对应响应。
     */
    public enum ProjectDeleteResult {
        DELETED, NOT_FOUND, REVISION_CONFLICT, ACTIVE_RUNS
    }

    @Resource
    private JdbcClient jdbcClient;

    @Resource
    private ObjectMapper objectMapper;

    /**
     * 项目列表接口读取本地工作台的所有已保存项目。
     * @return 按项目 ID 排序的项目；无项目时为空列表
     */
    public List<Project> projects() {
        // 列表和编辑共用项目文档，不重建实体之间的引用。
        return jdbcClient.sql("SELECT document FROM parasol_project ORDER BY id")
            .query((row, index) -> decode(row.getString("document"), Project.class))
            .list();
    }

    /**
     * 运行入口按项目 ID 取得创建快照时需要的定义。
     * @param id 已保存项目的 ID
     * @return 项目快照，未找到时为空
     */
    public Optional<Project> project(String id) {
        // 仅查询请求指定的项目，以免跨项目误用用例或实例。
        return jdbcClient.sql("SELECT document FROM parasol_project WHERE id = ?")
            .param(id)
            .query((row, index) -> decode(row.getString("document"), Project.class))
            .optional();
    }

    /**
     * 新建项目接口插入初始文档；调用方分配 ID 并初始化版本。
     * @param project 待保存的项目
     */
    public void insertProject(Project project) {
        // 版本列支持条件更新；文档中也保留该版本供客户端使用。
        jdbcClient.sql("INSERT INTO parasol_project (id, revision, document) VALUES (?, ?, ?)")
            .params(project.id(), project.revision(), encode(project))
            .update();
    }

    /**
     * 编辑入口用数据库原子比较更新，拒绝基于旧版本的覆盖。
     * @param project 校验后构建的新版本
     * @param previousRevision 请求编辑时基于的旧版本
     * @return 成功更新时为 true；项目不存在或版本已变时为 false
     */
    public boolean updateProject(Project project, long previousRevision) {
        // 比较和写入用同一条 SQL，避免两个标签页相互覆盖。
        int updated = jdbcClient.sql(
                "UPDATE parasol_project SET revision = ?, document = ? WHERE id = ? AND revision = ?")
            .params(project.revision(), encode(project), project.id(), previousRevision)
            .update();
        return updated == 1;
    }

    /**
     * 删除入口在同一事务中清理项目及其历史，拒绝旧版本和尚未完成的运行。
     * @param id 待删除项目的 ID
     * @param revision 客户端读取项目时取得的版本
     * @return 删除结果；被拒绝时项目及历史保持不变
     */
    // 项目行锁与运行入库共用，避免检查后出现新任务；两次删除共同提交或回滚。
    @Transactional
    public ProjectDeleteResult deleteProject(String id, long revision) {
        // 先锁定当前项目；并发编辑或运行入库须等待此次事务结束。
        Optional<Long> currentRevision = jdbcClient.sql("SELECT revision FROM parasol_project WHERE id = ? FOR UPDATE")
            .param(id).query(Long.class).optional();
        // 项目已被其他请求删除时，不触碰任何其他项目的记录。
        if (currentRevision.isEmpty()) {
            return ProjectDeleteResult.NOT_FOUND;
        }
        // 不允许基于旧列表删除别人刚修改的项目。
        if (currentRevision.get() != revision) {
            return ProjectDeleteResult.REVISION_CONFLICT;
        }

        // 正在执行或等待执行的记录仍需要保存进度，不能随项目移除。
        long activeRuns = jdbcClient.sql(
                "SELECT COUNT(*) FROM parasol_run WHERE project_id = ? AND status IN ('QUEUED', 'RUNNING')")
            .param(id).query(Long.class).single();
        // 不借删除项目中断任务或回滚已经发出的远程请求。
        if (activeRuns > 0) {
            return ProjectDeleteResult.ACTIVE_RUNS;
        }

        // 按外键顺序删除本项目的历史和配置，其他项目不受影响。
        jdbcClient.sql("DELETE FROM parasol_run WHERE project_id = ?").param(id).update();
        jdbcClient.sql("DELETE FROM parasol_project WHERE id = ?").param(id).update();
        return ProjectDeleteResult.DELETED;
    }

    /**
     * 排队前写入运行快照，使首次轮询能看到尚未出队的任务。
     * @param run 由运行服务初始化的快照
     * @return 已保存时为 true；项目已删除时为 false
     */
    // 先锁项目再插入运行；删除事务看到此记录后会拒绝删除，后台提交发生在本事务返回后。
    @Transactional
    public boolean insertRun(Run run) {
        // 与项目删除使用同一行锁，避免旧项目快照产生悬空运行。
        Optional<String> projectId = jdbcClient.sql("SELECT id FROM parasol_project WHERE id = ? FOR UPDATE")
            .param(run.projectId()).query(String.class).optional();
        // 项目已删除时通知调度层终止入队，不发起被测请求。
        if (projectId.isEmpty()) {
            return false;
        }

        // 运行记录引用项目，但不引用可编辑或删除的实例或节点。
        jdbcClient.sql("""
                INSERT INTO parasol_run (id, project_id, instance_id, started_at, status, document)
                VALUES (?, ?, ?, ?, ?, ?)
                """)
            .params(run.id(), run.projectId(), run.instanceId(), run.startedAt(), run.status().name(), encode(run))
            .update();
        return true;
    }

    /**
     * 运行进度回调保存新的状态；每次写入给轮询端提供完整快照。
     * @param run 执行器发出的当前运行状态
     */
    public void updateRun(Run run) {
        // 同步更新索引状态和报告正文，避免两处状态不一致。
        jdbcClient.sql("UPDATE parasol_run SET status = ?, document = ? WHERE project_id = ? AND id = ?")
            .params(run.status().name(), encode(run), run.projectId(), run.id())
            .update();
    }

    /**
     * 轮询入口按项目与运行 ID 查询，不允许绕过项目范围。
     * @param projectId 查询范围
     * @param runId 需要显示的运行 ID
     * @return 已保存的运行快照，未找到时为空
     */
    public Optional<Run> run(String projectId, String runId) {
        // 查询只返回本项目里的运行。
        return jdbcClient.sql("SELECT document FROM parasol_run WHERE project_id = ? AND id = ?")
            .params(projectId, runId)
            .query((row, index) -> decode(row.getString("document"), Run.class))
            .optional();
    }

    /**
     * 历史列表读取项目最近三十次运行，包含进行中的记录。
     * @param projectId 已保存项目的 ID
     * @return 从新到旧的运行快照
     */
    public List<Run> recentRuns(String projectId) {
        // 限制列表大小；旧记录仍可凭其 ID 查询。
        return jdbcClient.sql("""
                SELECT document FROM parasol_run WHERE project_id = ?
                ORDER BY started_at DESC, id DESC LIMIT 30
                """)
            .param(projectId)
            .query((row, index) -> decode(row.getString("document"), Run.class))
            .list();
    }

    /**
     * 实例列表请求每份配置最近的一次运行，含已删除实例的历史标识。
     * @param projectId 当前工作台项目
     * @return 每个有历史的实例最多一条运行，按时间从新到旧排序
     */
    public List<Run> latestInstanceRuns(String projectId) {
        // 先限定项目再分组，防止不同项目复用实例 ID 时混在一起。
        return jdbcClient.sql("""
                SELECT document FROM (
                    SELECT document, started_at, id, ROW_NUMBER() OVER (
                        PARTITION BY instance_id ORDER BY started_at DESC, id DESC
                    ) AS instance_rank
                    FROM parasol_run WHERE project_id = ?
                ) latest_instances
                WHERE instance_rank = 1
                ORDER BY started_at DESC, id DESC
                """)
            .param(projectId)
            .query((row, index) -> decode(row.getString("document"), Run.class))
            .list();
    }

    /**
     * 展开实例时读取其最近三十条运行，包括已删除配置保留的历史。
     * @param projectId 当前工作台项目
     * @param instanceId 当前被展开的实例
     * @return 该实例从新到旧的运行记录；从未运行时为空列表
     */
    public List<Run> recentInstanceRuns(String projectId, String instanceId) {
        // 在 SQL 中应用实例范围和上限，而非从项目最近三十条中截取。
        return jdbcClient.sql("""
                SELECT document FROM parasol_run WHERE project_id = ? AND instance_id = ?
                ORDER BY started_at DESC, id DESC LIMIT 30
                """)
            .params(projectId, instanceId)
            .query((row, index) -> decode(row.getString("document"), Run.class))
            .list();
    }

    /**
     * 服务启动时读取未结束的运行，让调度层把上次停机遗留任务标为失败。
     * @return 数据库中尚未完成的旧快照
     */
    public List<Run> unfinishedRuns() {
        // 不重新发送历史 HTTP 请求，避免重复外部操作。
        return jdbcClient.sql("SELECT document FROM parasol_run WHERE status IN ('QUEUED', 'RUNNING')")
            .query((row, index) -> decode(row.getString("document"), Run.class))
            .list();
    }

    /**
     * 将项目或运行快照序列化后交给参数化 SQL。
     * @param document 待入库的完整业务对象
     * @return 可持久化 JSON 文本
     */
    private String encode(Object document) {
        try {
            // 使用应用共享的 Jackson 配置，与 HTTP 命名保持一致。
            return objectMapper.writeValueAsString(document);
        } catch (JsonProcessingException exception) {
            // 终止写入；避免把文档内容和凭据写进错误文本。
            throw new IllegalStateException("无法编码工作台记录");
        }
    }

    /**
     * 将 JDBC 返回的 JSON 还原为领域文档；损坏记录不返回空结果。
     * @param document 数据库原始文档
     * @param documentType 项目或运行模型类型
     * @param <T> 调用方所需的文档类型
     * @return 还原后的项目或运行
     */
    private <T> T decode(String document, Class<T> documentType) {
        try {
            // 使用调用方指定的类型恢复文档。
            return objectMapper.readValue(document, documentType);
        } catch (JsonProcessingException exception) {
            // 将损坏记录和未找到区分开；错误中不包含存储原文。
            throw new IllegalStateException("无法读取工作台记录");
        }
    }
}
