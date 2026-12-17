# AI-04 / AI-05：持久模型预算契约

> **文档元数据**
> - 类型：Agent 持久模型预算与托管 MCP 边界契约；正文同时包含实现阶段记录和未运行的回归说明。
> - 适用范围：文中描述的 Agent 模型调用次数、上下文/输出预算、超时、恢复计量与托管 MCP 接线边界。
> - 正式版本：未指定。Owner：未指定。权威源码基线：未指定。正式消费者清单：未指定。
> - 状态：本文自称“当前整合契约”；具体代码与运行状态未在本次文档整理中核验。文中回归未运行的声明仅代表文档记录。
> - 核验记录：本文未标明源码核验 commit/日期；本次审阅日期为 `2026-12-16`，仅核对文档结构与声明边界。
> - 更新/审批流程：未指定。契约条款、实现阶段记录和未运行验证不得互相替代；本文不构成任务授权。

## 当前整合契约

以下保留原实现阶段的范围和回归设计，不以其中“未运行”或历史数字推定当前验收。实际结果须绑定当前源码指纹；真实模型/MCP/旧库和部署仍未验证。当前上限、自动输出与三流并发语义已按整合源码修正。

## 原实现阶段记录

本轮只读/编辑/写文件；没有命令、编译、测试、模型调用、服务操作或父线程源文件写入。Python 修改需由用户重启服务后加载。旧 920、历史通过数及 fixture 声明均不作为本轮通过证据。

### 实现

- 读 Java `AgentSessionAndChatDtos.Options`：maxIterations 1–32、maxOutputTokens 为正 32 位整数或 auto/null（自动输出）、temperature 0–2；Python `Options` 已加入相同数值边界、有限浮点校验及严格类型，布尔开关不接受字符串/整数。非法值直接校验失败，不偷偷截断成合法请求。Java/Python 均保留自动输出语义；Python 严格数值类型校验不等于 Java 全部反序列化 coercion 逐字一致。Java visibility 不在 Python 执行 Options 的真实范围中，未新增托管授权字段。
- `_MeteredClient.complete` 的外层执行窗口使用 min(调用配置 timeout, 持久绝对 deadline 剩余)，包括排队；拿到串行槽后重新计算并将较小 timeout_sec 实际传给下游模型/provider。持久 model_attempt 提交后再检查绝对 deadline，不能在持久提交期间过期后仍放行 transport；未知 attempt 保守保留消耗。
- `_RunContext` 使用同一个已保存 policy；工具发现和 `_run_tool` 实际执行也受 min(tool_timeout_sec, deadline 剩余) 的可执行异步取消边界约束。工具 attempt 提交后再次检查过期；未知远端结果不标成功、不擅自授权 replay。`ToolExecutor` 同时接收内部 deadline 并包裹 execute（包含托管执行），而不是从客户端读取时间窗。
- 普通模型预算拒绝明确 finishReason=limited，实际流出的正文继续保留；超时仍是 timeout，真实 length 保留 length，limited 不进入 clean-stop memory。没有将 reasoning 当正文。resume 继续复用 policy/model_attempt，不重置累计。
- 未修改已有协作缓存、授权交集和 KB 墓碑实现。

### 托管 MCP：真实不可用，不伪造接线

已读 `ToolExecutor` 构造、orchestrator 创建处、`app.create_app`、`McpContext` 与 `T4BPolicyAdapter`：入口确实没有传 mcp_context；启动只装 management_policy，其 JavaMcpAuthority 无 business delegate、执行无 journal/版本 scope/provenance，不能取得真正 RunSnapshot 与四方 egress 授权。只有业务聊天 scope 或服务 allowedTools 不能填充这些权限。

因此本轮未凭空构造 McpContext、permissionSnapshot 或 allowExternalData=True，也未开放客户端 claim；真实入口上报 managed-mcp unavailable。托管调用接线仍未完成，需后端提供已授权业务上下文与上述真实适配器；管理/安全探测与 Nexus 内部工具不是因此一并关闭。没有读取私有运行配置来声称部署已有这些服务。

### 回归源与待验证

新增 `tests/test_ai04_ai05_entry_budget.py`：复用现有隔离 lifecycle 的真实 run_agent/resume_agent + graph/store 入口，合成 provider 覆盖非法 Options、Java数值端点、invoke失败后resume累计调用拒绝、provider实际较小timeout、length正文与memory排除。保留原 MeteredClient/协作回归，不以新增源码存在当运行通过。

未执行任何回归/编译；新测试 fixture 导入与隔离环境、resume语义、工具取消及各provider SDK对timeout参数的行为均待授权执行器验证。没有真实模型、真实 MCP、真实 DB、部署/线上生效证据。工具时间窗已补入，下面旧“工具deadline不属于交付”的说明只代表前轮。


依据原审计 AI-04/05；本轮仅文件读取/编辑/写入，运行次数为 0。未改知识/RAG、Java、前端；未提交、未部署。

## 生产接线

`produce → _MeteredClient(ScopedModel(real), durable stats, policy) → provider.complete`。

- 协作两个 complete 都先取 request/server 的较小输出上限；最终包装器再收紧到 BudgetLimits.output_reserve_tokens（默认 1024）。普通、分析、汇总、修复均经过同一下游边界。
- 包装器使用现有 ContextBudget.fit，实际传给下游的是其 detached messages/tools，输出限制也实际传入 provider。默认总上下文 12000；原生多模态没有计量器则拒绝，而不是把 URL 长度冒充图片 token。
- 整 run 默认最多 6 次实际 dispatch；普通还受 maxIterations 约束，协作为三分析加汇总至少提供四个槽，但不超过六次。分析不能消耗最后一个汇总槽。
- 一个 run 的 provider 活跃流最多三个，durable dispatch 分配串行；三分析流必须能够并发推进，避免汇合栅栏死锁。此边界不是跨 run / 跨进程供应商配额。
- dispatch 先持久化现有 model_attempt，再更新现有 stats，再允许 transport；model_usage 仍只保存供应商真实 usage。未知 usage 不估造、不补零冒充完整。
- graph 的 model_calls 仍是图轮数，不是实际四次调用；总调用拒绝只看 durable model_attempt，未另造重复调用账本。

## resume 和重算

新增 `model_budget/policy/v1` 保存调用上限、输出上限、上下文上限和绝对 deadline（默认创建后 120 秒）。resume 读取同一 policy 和已有 model_attempt，不刷新 deadline、不清除未知/失败调用的消耗。当前服务器策略可进一步收紧。旧 checkpoint 没有 policy 时采取 fail-closed：可以继续授权缓存判定，但不给新模型调用一个新时间窗。

完整 analyst 仍按原 fingerprint、authorization binding 和实时 authorize_reuse 复用；limited 保留可见正文及真实 length 标记，不冒充完整、不缓存为完整。limited 重算仍允许尝试，但须服从同一持久预算；无可用角色时真实 failed，不能伪造汇总。模型窗口超时包含排队时间；这里没有声称覆盖图中全部非模型工具时间。

## RunBudget 边界

已读现有 RunBudget：其 stream_model 要求同步 on_model_start 严格更新真实 dispatch getter；生产 RunStore.commit 是异步持久提交。本轮不把异步 durable 写入伪装成同步 hook，也不使用第二份内存调用计数。生产拒绝层直接放进现有 MeteredClient，并复用 BudgetLimits / ContextBudget；**没有宣称已接入 RunBudget.stream_model / run_scope 或 worker AdmissionController**。全 worker 多 run 配额未接入；工具 deadline 已在当前执行路径收紧，旧范围描述不应据此否定现有实现。

## 费用口径

次数 × 有界输入 × 有界输出提供文本 token 资源上界，并限制恢复累计重算。不是人民币/美元硬上限：没有可信的价格表、供应商原生多模态/隐藏思考定价和账单适配器，不能承诺确切金额。真实 usage 仍由原有 durable receipts 汇总；禁止将 conservative context estimate 当实际 usage。供应商不遵守 max_tokens 的情况不能由客户端代码证明账单有界。

## 新回归源码（未运行）

`tests/test_ai04_ai05_budget_contract.py` 使用内存 receipts 和 signals_dispatch 假 provider：

1. 下游实际 max_tokens clamp、最多三个活跃流、四个 durable starts，缺 usage 不伪造；新包装器恢复后拒绝第五次。
2. 三个 limited 正文诚实返回、不完整缓存；恢复重算不能 reset 次数。
3. 绝对 deadline 过期时零 dispatch/零 receipt。
4. 完整角色缓存拒绝未经授权复用，授权后只新增一次汇总调用。

待另一获授权执行器静态编译/运行这些源码并复核与现有 lifecycle 回归兼容性。本轮没有测试通过、真实供应商兼容、发布或线上生效的证据。
