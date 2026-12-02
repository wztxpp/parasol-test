package db.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * 从已有运行快照回填实例 ID，使每个项目的实例历史可以独立查询。
 */
public class V2__index_runs_by_instance extends BaseJavaMigration {

    private static final int BATCH_SIZE = 500;

    private record RunInstance(String runId, String instanceId) {}

    /**
     * 由 Flyway 在 V1 之后执行，保留已删除实例的既有运行归属。
     * @param context Flyway 提供的迁移连接，不在此关闭或提交
     * @throws Exception 原有快照损坏或表结构操作失败时中止迁移
     */
    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        // V1 的每份运行文档已有 instanceId；仅添加查询需要的列。
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE parasol_run ADD COLUMN instance_id VARCHAR(36)");
        }

        // 分批回填，避免把所有历史 JSON 同时读进内存；同批读取完成后才写入。
        ObjectMapper objectMapper = new ObjectMapper();
        String afterRunId = "";
        while (true) {
            List<RunInstance> instances = readBatch(connection, objectMapper, afterRunId);
            if (instances.isEmpty()) {
                break;
            }
            writeBatch(connection, instances);
            afterRunId = instances.getLast().runId();
        }

        // 老运行和新运行按同一组合键查询；不创建指向可删除实例的外键。
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                CREATE INDEX idx_parasol_run_instance
                ON parasol_run (project_id, instance_id, started_at, id)
                """);
        }
    }

    /**
     * 在迁移中按运行 ID 取一批快照，使用 JSON 原有实例 ID，不从现有项目定义推测。
     * @param connection 当前迁移连接
     * @param objectMapper 用于解析旧 JSON 的读取器
     * @param afterRunId 上一批的末尾运行 ID，首批传空字符串
     * @return 本批运行和归属；空列表表示扫描完成
     * @throws Exception 查询失败或历史运行缺少合法实例 ID
     */
    private List<RunInstance> readBatch(Connection connection, ObjectMapper objectMapper, String afterRunId)
        throws Exception {
        List<RunInstance> instances = new ArrayList<>();
        // 使用主键游标，避免 OFFSET 随已有记录数量增长。
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT id, document FROM parasol_run WHERE id > ? ORDER BY id LIMIT ?"
        )) {
            query.setString(1, afterRunId);
            query.setInt(2, BATCH_SIZE);

            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String runId = rows.getString("id");
                    JsonNode instanceId = objectMapper.readTree(rows.getString("document")).path("instanceId");
                    // 损坏记录不能静默丢到其他实例。保留原文并终止迁移。
                    if (!instanceId.isTextual() || instanceId.asText().isBlank() || instanceId.asText().length() > 36) {
                        throw new SQLException("运行记录缺少合法实例 ID：" + runId);
                    }
                    instances.add(new RunInstance(runId, instanceId.asText()));
                }
            }
        }

        return instances;
    }

    /**
     * 将一批已解析的归属写到同一条运行记录，只改新增查询列。
     * @param connection 当前迁移连接
     * @param instances 已从历史快照验证的记录
     * @throws SQLException 任意历史记录无法更新时停止迁移
     */
    private void writeBatch(Connection connection, List<RunInstance> instances) throws SQLException {
        // 原始报告、状态和时间均不重写。
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE parasol_run SET instance_id = ? WHERE id = ?"
        )) {
            for (RunInstance instance : instances) {
                update.setString(1, instance.instanceId());
                update.setString(2, instance.runId());
                update.addBatch();
            }
            update.executeBatch();
        }
    }
}
