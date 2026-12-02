-- 项目使用 JSON 文档保存接口、用例、实例与关联；版本用于拒绝过期编辑。
CREATE TABLE parasol_project (
    id VARCHAR(36) PRIMARY KEY,
    revision BIGINT NOT NULL,
    document LONGTEXT NOT NULL
);

-- 运行快照独立于项目编辑，并带有项目和时间索引供历史页读取。
CREATE TABLE parasol_run (
    id VARCHAR(36) PRIMARY KEY,
    project_id VARCHAR(36) NOT NULL,
    started_at VARCHAR(35) NOT NULL,
    status VARCHAR(16) NOT NULL,
    document LONGTEXT NOT NULL,
    CONSTRAINT fk_parasol_run_project FOREIGN KEY (project_id) REFERENCES parasol_project (id)
);
CREATE INDEX idx_parasol_run_history ON parasol_run (project_id, started_at);
