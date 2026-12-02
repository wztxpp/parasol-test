package dev.parasol.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * 使用隔离 H2 验证历史库从 V1 升级时保留原来的运行文档。
 */
class InstanceHistoryMigrationTest {

    /**
     * 模拟升级前已有一次运行，升级后仍可按其原实例 ID 查询。
     */
    @Test
    void preservesExistingRunDocumentAndBackfillsItsInstance() {
        // 先只迁移到 V1，插入当时版本写入的行形状。
        String url = "jdbc:h2:mem:migration-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        DriverManagerDataSource database = new DriverManagerDataSource(url, "sa", "");
        Flyway.configure().dataSource(database).target("1").load().migrate();

        JdbcTemplate jdbcTemplate = new JdbcTemplate(database);
        jdbcTemplate.update("INSERT INTO parasol_project (id, revision, document) VALUES (?, ?, ?)", "project", 0, "{}");
        String oldDocument = "{\"id\":\"run\",\"instanceId\":\"archived\",\"status\":\"FAILED\"}";
        jdbcTemplate.update("""
            INSERT INTO parasol_run (id, project_id, started_at, status, document) VALUES (?, ?, ?, ?, ?)
            """, "run", "project", "2026-12-01T00:00:00.000Z", "FAILED", oldDocument);

        // 实例定义已不在项目里，仍以运行时的 JSON 为准归档。
        Flyway.configure().dataSource(database).load().migrate();
        String savedDocument = jdbcTemplate.queryForObject(
            "SELECT document FROM parasol_run WHERE project_id = ? AND instance_id = ?",
            String.class,
            "project",
            "archived"
        );
        assertThat(savedDocument).isEqualTo(oldDocument);
    }
}
