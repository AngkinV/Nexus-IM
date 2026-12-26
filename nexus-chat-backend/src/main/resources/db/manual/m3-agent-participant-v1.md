# M3 participant v1 人工运行与检查说明

对应唯一源码迁移：`src/main/resources/migrations/2026_12_17_m3_agent_participant_v1.sql`
，版本 `m3-agent-participant-v1`。本文件只记录同版人工门禁，不复制 SQL，也不构成自动执行器。

## 人工顺序

1. 停止全部消息 writer，确认备份、目标库、当前 `messages.sender_id` 类型/NULL/FK、既有 `client_message_id` 唯一索引和 `message_pipeline_clock` 形状；本批源码不会连接目标库。
2. 审阅并人工执行同版 migration source；DDL 完成后确认 `schema_migrations` 有且只有对应版本与脚本名，`agent_actors` 只有经批准的目录记录，不能把 agent 写入 `chat_members`。
3. 先保持 `agent.chat-participant.enabled=false` 部署双读兼容代码；确认关闭路径没有新表访问。
4. 只有目标库结构与版本登记通过、JPA `ddl-auto` 已改为 `none` 或 `validate` 后，才可在独立授权窗口打开开关。缺任一项由启动 preflight 拒绝。

## 只读检查要点

- `messages.sender_id` 仍为 `BIGINT NOT NULL`，并保留指向 `users(id)` 的旧 FK；本版没有调整它。
- `messages.client_message_id`、`client_request_id`、`client_request_fingerprint`、`sequence_number`、`revision`、`reply_to_message_id` 以及原有消息序号/revision 结构仍存在。
- `message_pipeline_clock` 只有 `id=1`，其 revision 不低于现有消息最大 revision；不得用 0 或 `MAX(revision)` 的猜测覆盖既有事实。
- `agent_actors` 是稳定目录；`chat_agent_participants(chat_id, agent_id)` 是独立关系；两者都不产生 `users` 或 `chat_members` 行。
- `message_author_metadata` 以 `message_id` 一对一保存 typed author、JWT invoker 和结构化来源；旧消息缺行时由 Java 解释为 `USER(sender_id)`。

任何检查未通过都保持关闭并停止在源码/文档层，不能静默回退到 USER，也不能应用 C 阶段的 NULL sender 或一次性写授权。
