-- NEW02 最小持久字段 sourcebatch：仅 SQL 源，不执行，不接入自动迁移。
-- 真实实体 @Table 为 agent_session；id 是 Long 主键，session_id 是公开 String(64)。
-- 本源需要后续旧库迁移专项授权，不能宣称零 schema 即可使用。
-- 不修改 ddl-auto，不通过启动 Java 触发更新，不清表、不级联删除。
--
-- 执行前（由获授权的迁移人员在实际数据库核验）：
-- 1. 备份 agent_session 数据、表定义和索引，验证备份可恢复；保留行数、
--    id/session_id/user_id、会话与既有消息/run 关联的数据完整性基线。
-- 2. 确认数据库方言/版本及实际表；检测两列是否已存在、类型/长度/可空性，
--    并检测同名或等价索引。已存在项先核等价再跳过对应语句，不盲目重跑。
-- 3. 正向顺序：先添加两列，再创建 owner/parent 查询索引；不回填旧根会话。
--    DDL 的事务/锁表行为由实际方言决定，不假设三条语句可原子回滚。

ALTER TABLE agent_session ADD COLUMN parent_session_id VARCHAR(64) NULL;
ALTER TABLE agent_session ADD COLUMN origin_run_id VARCHAR(64) NULL;

CREATE INDEX idx_agent_session_owner_parent
    ON agent_session (user_id, parent_session_id);

-- 执行后：核两列 VARCHAR(64)/nullable 与复合索引；对比备份基线，确认旧行
-- 两列均为 NULL，原 id/session_id/user_id、行数及消息/run 关联未变。
-- 新字段不默认创建子 Agent；origin 有值必须有 parent，父会话与来源 run 的
-- owner、来源 run 所属父会话及自关系完整性由本题 service 契约校验；运行验收仍未执行。
-- 本源不盲加外键：父会话/run 关联及唯一键契约须后续完整核验，无级联删除。
--
-- 回滚源仅保留在注释，禁止自动执行；须另获回滚授权、先回退应用并备份/导出
-- 已写入的层级元数据，确认不再有读写依赖；先删新索引，再删新列。
-- 索引回滚按已核实际方言只选择一条（示例不代表本阶段已核真实数据库）：
-- MySQL:     DROP INDEX idx_agent_session_owner_parent ON agent_session;
-- PostgreSQL: DROP INDEX idx_agent_session_owner_parent;
-- ALTER TABLE agent_session DROP COLUMN origin_run_id;
-- ALTER TABLE agent_session DROP COLUMN parent_session_id;
-- 回滚后再次核原行数、主键/公开会话标识与既有消息/run 完整性；备份与本源保留。

-- Keep the owner/request mapping after deletion so a late retry cannot recreate a session.
CREATE TABLE IF NOT EXISTS agent_session_creation_ledger (
    owner_user_id BIGINT NOT NULL,
    creation_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    snapshot_hash CHAR(64) NOT NULL,
    session_id VARCHAR(64) NULL,
    PRIMARY KEY (owner_user_id, creation_request_id)
) ENGINE=InnoDB;
