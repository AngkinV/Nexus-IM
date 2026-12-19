# 工作台外部终端 Agent 契约（首版）

本模块连接并观察用户已启动的控制面；在经过协议、主机配置、目标状态和短时授权校验后，Java 也可为受支持的 Codex 目标排队受限控制动作。Java 是账号、主机、目标、授权记录、事件和回执的唯一业务数据源；连接器连接用户已启动的 Codex app-server WebSocket，不启动 Agent、终端或 app-server，也不执行 shell。上游 WebSocket 使用数字 loopback 地址时可用 `ws`/`wss`；远程地址必须使用 `wss`、与配置的允许 origin 完全一致，并提供至少 32 字符的独立 Bearer 凭据。TLS 证书校验保持开启。

首版使用有界内存注册表：主机/目标/事件/幂等回执随 Java 重启失效，连接器重连须重新报告，用户须重新登记主机。连接器的未确认事件/回执只保存在进程内；同一 epoch 内只在收到逐条 Java ACK 后移除。进程退出或 epoch 变更会丢弃不可安全重放的旧批次，并发出明确 history gap；连接器遇到传输/协议错误会关闭连接并暂停，不自动换 epoch 或重放。每批最多 16 个目标、128 个事件、64 个回执；Java 每个目标最多保留 128 条事件，超出后通过事件页的首游标和 `historyGap` 标记暴露缺口。没有持久任务恢复保证。断线、心跳过期、代次改变和撤销接入均关闭控制；已经下发或结果未知的命令维持 unknown，禁止按新 request ID 重发。

连接器当前只实现固定 JSON-RPC allowlist：请求为 `initialize`、`thread/list`、`thread/resume`、`turn/steer`、`turn/interrupt`，通知为 `initialized`；观察的上游通知限于 `thread/started`、`thread/name/updated`、`thread/status/changed`、`turn/started`、`turn/completed`、`item/started`、`item/completed`、`item/agentMessage/delta`。`thread/read` 和 `turn/start` 均不在 allowlist。控制配置必须显式允许 `CODEX_EXPERIMENTAL_WS=true`，并同时匹配固定 `CODEX_PROTOCOL_COMMIT` 与服务端 `userAgent` 精确 allowlist；上游传输还必须满足前述 loopback 或远程 WSS/凭据条件。该固定 profile 仅描述本连接器实现，不构成对 Codex Remote Control 或通用稳定公开 API 的兼容声明。未知 server request 会返回 JSON-RPC unsupported error、记录脱敏事件，并将该 adapter 的控制权限锁定为只读；后续初始化不能解除此拒绝。普通 Claude Code CLI 不提供本连接器使用的已确认 attach 控制面，因此显示 unsupported。

API 命名空间：

- 登录用户：`/api/terminal/hosts`、`/api/terminal/targets`、`/api/terminal/targets/{id}/events`、`/api/terminal/targets/{id}/grant`、`/api/terminal/targets/{id}/commands`。
- 连接器：`/api/terminal-connector/connect`、`/api/terminal-connector/exchange`、`/api/terminal-connector/claim`。每次验证服务端配置的 host identity 与独立环境凭据；不使用用户登录 JWT 充当连接器凭据。连接器只允许 HTTPS 访问远程 Nexus；HTTP 只接受数字 loopback。所有 HTTP 重定向均拒绝，防止 Bearer 凭据跟随跳转。

事件页游标是绑定 host、host epoch、target、instance 与 generation 的 opaque token。切换任一绑定后，旧游标返回 `TERMINAL_CURSOR_EXPIRED`；前端同时清空旧绑定的页缓存，不混接不同代次事件。回执的 `turnId`、`status`、`code` 独立存储，turn ID 仅从真实上游字段接收，不用状态或错误码代替。

目标名称上限 160、事件正文上限 4096，统一按 UTF-16 code unit 计数（BMP 字符占 1，非 BMP 字符占 2）。连接器先脱敏，再在完整 Unicode 字符边界截断；不能切开代理对。Java 拒绝超过上限或包含孤立代理项的输入；空事件正文仍合法。

Java 主机 heartbeat lease 保持 15 秒，不新增续租接口或 exchange 语义。连接器不调用 `thread/read`；它在握手时用 `thread/list` 建立观察快照，之后只处理已缓存快照与 WebSocket 通知。每轮串行处理快照、exchange 与可能的控制动作共享最多 5 秒的绝对 deadline（15 秒减去 8 秒 Nexus 请求预算及 2 秒余量），HTTP 回应等待也占用这 5 秒。每次处理前后及发送快照前均检查；超限后清除本地完整快照、为所有目标保留 unknown/history gap 事件并关闭连接暂停，不再发送快照或命令，不自动重连、不重放未确认命令。unknown/gap 此时只保留在连接器内存与 stderr，不发送超预算批次；Java 沿用原租约过期规则显示 stale/unknown。因此慢目标或目标过多时允许保守暂停，不保证一轮能读取完 16 个目标。

Codex 发起的未知 server request 不获批准或执行；连接器回 JSON-RPC unsupported error、记录不含参数/凭据的活动事件，并写入标准错误。半帧超时立即关闭 WebSocket；如果它发生在已发送请求后，结果记为 unknown，不当作拒绝，也不重发该命令。协议不可解释时断开并保持只读。

主机登记需匹配服务端预配置的账号归属。Java 当前支持 `send`、`stop`、`reconnect` 三类受限 Codex 控制动作，并要求逐目标短时授权和再次确认；授权与命令绑定 host connection epoch、external session、target instance、generation、active turn 和当时状态。相同 request ID 与相同 payload 返回原回执，异 payload 冲突。`stop` 收到上游 accepted 回执只表示请求已接收，不代表 turn 已中断：同一 turn 的真实 `turn/completed`/`interrupted` 事件才会确认 `interrupted`；若该 turn 以 `completed` 或 `failed` 结束，则回执以 `rejected` / `INTERRUPT_NOT_CONFIRMED_TURN_TERMINATED` 结束，不冒称中断。没有终态事件（包括超时）时结果保持 `unknown` 并阻止后续控制；连接器只处理仍有效的原代次命令，迟到回执不能更新新代次。

前端外部目标选择独立于内部 `agent.sessionId`，使用专用详情与输入框。切换/离开/关闭不产生控制命令，Enter 换行，Esc 仅关闭确认；每目标草稿和滚动独立。状态、输出、时间与回执来自 Java，不能合成协作关系或进度。

源码交付不代表真实 Agent、设备、账号、数据库或 UI 已验收。
