# 工作台外部终端 Agent 契约（首版）

## 本机原终端聚焦

本节定义本机工作台外部终端区、工作区 CLI 会话及其 Electron/Java 本机链路。下方 app-server/远程连接器契约独立保留，本机列表不借用其远程主机、目标身份或控制能力。

主动作聚焦用户已经启动的 CLI 所在的原 Terminal.app 标签页。不启动 Claude、Codex 或 Pi，不执行 resume/fork，不创建 Terminal 窗口或 tab，不附着 PTY，不向终端输入命令，不读取屏幕、滚动历史或会话正文。成功只返回 focused_existing_terminal，originalProcessAttached 固定为 false；它不是 PTY attach 声明。

本机 observation session 与既有连接器 TargetView 使用不同动作入口。已登记的 local/remote 连接器仍按真实协议、capabilities 和短时授权提供原控制动作；本机 observationOnly 条目只允许精确 focus，不能因同产品或同工作区进入命令发送管线。目标选择、事件分页、草稿和回执共用同一 store 的 pane，不建立第二份选择或事件缓存。

### 软件内授权与可信实例

首次开启先在软件内明确选择产品，分别勾选工作区路径和 Terminal 自动化授权，再由 Nexus 原生确认窗口展示本机账号、产品、配置目录与安装/更新范围。没有 workspaceBinding 不采集/展示 cwd、Pi session 文件路径；没有 terminalFocus 不提取、存储或展示 controlling TTY，也不运行终端自动化。Pi session 文件路径只作已授权 metadata，聚焦既不打开也不 stat 原会话文件，不依赖会话是否已经保存。

Java 的 /api/local-agent-discovery 只在非 public/funnel profile 生效。setup 是 metadata-free bootstrap；authorization、processes 和 revoke 要求登录 JWT、私有本机 capability、设备 HMAC proof、nonce 与匹配账号/设备/epoch。账号来自鉴权，不能用 renderer 自报 accountId 代替。Electron 只调用数字 loopback 的 Java 8080 固定路径，不接受任意 URL，不转发到远程服务。

Claude/Codex 从真实 SessionStart/SessionEnd hook stdin 只保留 session_id、事件、source/reason，cwd 另需授权；prompt、transcript_path、模型消息、工具正文等都丢弃，不打开原 transcript。Codex notify turn-complete 不是本模块的生命周期来源。Pi 从进程内 SDK 当前 session/header 获取真实 session ID，从扩展自身 PID 取进程身份，并使用既有白名单任务事件。

实例由产品、session ID、instance UUID、lifecycle generation 区分；同产品多个运行实例分行。出生身份是 PID、启动秒和纳秒字段（macOS libproc 为微秒精度，转换为纳秒单位），不是 PID 单独或秒级 lstart。Claude/Codex 以实际 hook 子进程为锚点，沿同 UID 的可识别 shell/Electron 祖先链找到原生产品进程，并重读整条链的 PID、父 PID、出生身份、executable path。普通 Node wrapper 不能确证产品时拒绝。Pi 在 CLI 进程内直接取自身 PID。

Java 校验 registry 白名单字段后，只对已授权记录中的 PID 调用同一个已验证 native helper，取得精确出生身份；ProcessHandle 继续核对用户、产品和存活。JDK 17 的 startInstant 按毫秒构造，因此只核对它与 native 时间的毫秒部分，精确实例匹配使用 native 微秒字段，不把 Java 的毫秒值冒充完整出生身份。同秒、同毫秒 PID 复用的 native 出生纳秒不一致即拒绝。缺失精确出生字段或 helper 的记录可以读取，但 processAlive=false，不能用于聚焦。重复 session/instance/generation，或同一个活进程对应多条尚未结束的实例时，拒绝歧义行并报告 LOCAL_SESSION_IDENTITY_AMBIGUOUS，不按“最新记录”猜。

lifecycle 与 processAlive 独立：live 表示尚无已确认的 end，不能据此声称进程存活；SessionEnd/session_shutdown 为 ended，即使产品进程仍活着。crash、缺失 PID 或出生身份变化使 processAlive=false，前端运行中列表不展示该行。observedAt 是最近观测时间，不用 TTL 判死空闲 CLI。Claude/Codex 按 hook 子进程出生时间排序，晚到旧事件不能覆盖新 lifecycle，compact 不复活 ended 行；Pi 按进程内事件更新。未先观察到 start 的 end 可保留结束 tombstone。写入前重验授权 epoch、scope 与 state 文件身份，拒绝撤销/重启用期间的旧采集。

既有 Codex 离线 metadata adapter 仍可生成绑定账号/epoch 的未核验诊断。未安装 native observer 时，同一 Java reader 可读取原 Nexus registry 格式；这些记录没有可信 PID 出生身份，保持 unmatched、processAlive=false、无控制能力，结束事件也只作候选。native monitor-state 一旦存在，reader 只按 native 格式处理，禁用或撤销时不回退旧记录。两种格式不合并成第二份运行中列表，旧 metadata 不能代替原终端 identity。

### 原终端主动作

链路为 AgentSessionList → externalTerminal store → terminalAPI.openLocalAgentSession → preload local-discovery:open-session → main 可信主 frame IPC → bridge.openSession。renderer 仅可提交 id、agentKind、sessionId、instanceId、lifecycleGeneration、processId、processAlive、lifecycle、event、startSource、startedAt、observedAt、taskState、cwd、sessionFile、controllingTty、accountId、authorizationEpoch。未知字段、无效身份或非 live/已核验进程请求在 IPC 边界拒绝；不能指定 helper、应用路径或命令。

bridge 在原生聚焦确认窗口前后重读 Java 授权与唯一实例，比较稳定的 session/instance/generation、PID 出生身份、首次观察时间、已授权 cwd 和 TTY。taskState、event、observedAt 可在同一实例正常活动时更新，不被误当作新实例。source 必须是 claude-hook、codex-hook 或 pi-monitor，且存在同产品 processAlive=true 的对应 ProcessDto。

helper 再验实际 UID、完整出生身份、executable path、controlling TTY 和前台进程组，沿当前进程链找到正在运行的 com.apple.Terminal。遇到 tmux/screen、iTerm2、IDE 或其它应用链即 unsupported。ScriptingBridge 按该 Terminal PID 寻址，不按 bundle ID 启动应用；只枚举窗口/tab 对象、tty 与 selected/index/miniaturized 属性，不读 title、cwd、contents 或 history。最多 64 窗口、256 tab；TTY 必须唯一匹配。

Codex 的磁盘 canonical path/dev/inode 只证明文件，不能证明仍在运行的旧 PID 加载了哪个版本。installer 在显式确认后的版本检查前后取得并比对已签名 executable 的 CodeDirectory hash，和精确 0.173.0 版本、磁盘文件身份一起写入自有 manifest。hook 写入前、Java 会话列表经 Electron 投影时、native focus 动作前及动作回执后，都用同一个 helper 验证实际加载镜像。它用 SecCodeCopyGuestWithAttributes 定位该 PID，编译固定 cdhash requirement，并强制 SecCodeCheckValidity 的 kSecCSMatchGuestRequirementInKernel；不以单独的 SigningInformation 或同路径 stat 代替内核匹配。

版本身份无法核验的 Codex 活会话不进入运行中/可聚焦列表，返回 LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED，并在现有状态区域明示；已确认 processAlive 的进程 metadata 仍保留，不把版本能力失败伪装为进程死亡。缺 hash 的旧 manifest 显示 version_identity_unverified，允许重新明确授权 installer，不能聚焦。无签名、内核不支持 requirement 匹配、SDK/API 缺失或同路径更新后仍运行旧镜像均 fail closed；没有磁盘或 application-activate fallback。签名核验禁止联网，也不批准 hook trust、改变系统策略或宣称完成发行方信任/公证校验。

唯一匹配后 helper 发内部 focus_ready 并等待 Electron。Electron 此时再次从 Java 校验完整授权/实例快照，同时检查本机 state、Java 发布的账号/epoch 和精确 registry 行。有效时才向自有 helper stdin 写固定 focus 握手；字节不会送往 CLI/TTY。helper 重验进程/Terminal 出生身份、应用链及唯一 TTY tab，选中原 tab、恢复最小化的原 window、将原窗口置前并 activate 已运行 Terminal，再确认 selected/index/active。

取消、页面导航、账号切换、新授权或 revoke 使 main 请求 generation 失效；只终止本次单个自有 helper，不向 CLI/TTY 或用户服务发取消信号。派发前无匹配、多匹配、进程结束、授权变化均明确拒绝；派发后超时、取消、进程/授权变化或 Apple Event 结果不可证返回 LOCAL_SESSION_FOCUS_RESULT_UNKNOWN，不自动重发。

Electron 的异常出口统一按 focus 握手是否已发送分类：输出超限、重复 ready/result、无效响应、stdin/stdout/child error 和异常退出在派发前为明确失败，派发后均为 LOCAL_SESSION_FOCUS_RESULT_UNKNOWN。一次失败立即阻止迟到的 revalidate 再发送握手，即使终止自有 helper 未成功也不重发。native 能确证在任何选中/置前动作之前拒绝时可返回具体拒绝码；OS 动作已经开始后的不确定性只返回 unknown。

Java、Electron、registry 和 Apple Event 不是跨进程原子事务。最后检查到 OS 调用间仍有窄窗口，用户也能随时关闭原 tab；取消不能撤回已经生效的选中/置前。检查尽量靠近动作，派发后的不确定性报告为 unknown，不声明零竞态。

### 产品与终端支持矩阵

| 产品/形态 | 本机观察 | 原 Terminal.app 聚焦 | 条件/拒绝原因 |
|---|---|---|---|
| 原生 Claude Code，executable=claude | 真实 start/end hook metadata | 通过核验后聚焦 | 同 UID 祖先链、完整出生身份、软件授权、唯一原 tab |
| Claude 普通 Node wrapper / 模糊 launcher | 不虚报活进程 | 拒绝 | 不读 argv，不按 title/cwd 推测产品 |
| Pi CLI TUI | 原进程 SDK 扩展 | 通过核验后聚焦 | 自身 PID、真实 session/header、node/nodejs executable、前台 TTY |
| Codex 原生 CLI 0.173.0，executable=codex | 官方 SessionStart/SessionEnd command hook | 通过核验后聚焦 | 精确版本、Mach-O、磁盘身份及已加载镜像的内核 CodeDirectory requirement 匹配；新 hook 需 /hooks 信任 |
| Codex 无签名、加载版本身份缺失/不匹配或内核 matcher 不可用 | 不制造可聚焦活会话，保留真实进程存活 metadata | 拒绝 | version_identity_unverified / LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED；同路径更新不证明原 PID 版本 |
| 其它/未知 Codex 版本、未证 wrapper 映射 | 不虚报支持或 live | 拒绝 | 不因版本更高推定兼容，不绕过 hook trust |
| iTerm2 | 可有已授权 lifecycle metadata | unsupported | 未证实 CLI→iTerm session ID 映射；不以 application activate 冒充选 session |
| tmux/screen、IDE、其它终端 | 不误标终端映射支持 | unsupported | 无受支持原生 Terminal.app 进程链或属于复用器 |
| 非 macOS、缺 helper、退出或无 controlling TTY | 不虚报可聚焦实例 | 拒绝 | 无新 Terminal/CLI 或 PTY fallback |

Codex profile 依据固定 0.173.0 release 的官方 config.schema.json 和官方 hooks 文档；字段支持不代表这台机器已经安装该版本。installer 只向显式确认的 CODEX_HOME/hooks.json 合并自有两类 command handler，保留原 handler/config.toml/requirements/trust；不写 /hooks 批准记录。未信任、features.hooks=false 或 managed-only 策略可使官方 hook 不运行；在真实有效事件和加载镜像核验前，界面显示“已信任的生命周期事件和已加载版本身份尚未核验，暂不可聚焦”，不制造 live 会话。版本、磁盘身份或已加载镜像变化会拒绝本机聚焦，需重新明确授权和核验。

官方来源：[Codex hooks](https://developers.openai.com/codex/hooks/)、[0.173.0 config schema](https://github.com/openai/codex/blob/rust-v0.173.0/codex-rs/core/config.schema.json)、[XNU proc_bsdinfo](https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/proc_info.h)、[Apple Scripting Bridge](https://developer.apple.com/library/archive/documentation/Cocoa/Conceptual/ScriptingBridgeConcepts/UsingScriptingBridge/UsingScriptingBridge.html)。

加载镜像身份核验的官方依据：[SecCodeCheckValidity](https://developer.apple.com/documentation/security/seccodecheckvalidity(_:_:_:))、[内核 requirement matcher](https://developer.apple.com/documentation/security/seccsflags/matchguestrequirementinkernel)、[cdhash requirement 语法](https://developer.apple.com/library/archive/documentation/Security/Conceptual/CodeSigningGuide/RequirementLang/RequirementLang.html)、[Apple Security 动态/磁盘身份比较源码](https://github.com/apple-oss-distributions/Security/blob/main/OSX/libsecurity_codesigning/lib/Code.cpp)、[内核 guest 映射源码](https://github.com/apple-oss-distributions/Security/blob/main/OSX/libsecurity_codesigning/lib/cskernel.cpp)。官方 SigningInformation 文档明确其 unique hash 是磁盘静态信息；不能单靠该字段声称已核运行镜像。

### helper 打包、获取与缺失状态

mac electron-builder extraResources 将 local CJS、local-pi-extension.ts 和 local-terminal-metadata.m 放入 Nexus.app/Contents/Resources/local-agent-discovery/，排除 *.test.cjs。打包后的 main 从 process.resourcesPath 下的真实目录加载 bridge，开发时从原 electron 目录加载；本机源文件不依赖 ASAR 伪目录。Windows 的既有打包路径不变。

原生确认通过后才调用已安装的 /Library/Developer/CommandLineTools/usr/bin/clang，在 ~/.nexus/local-agent-discovery/native/ 构建自有临时 helper；不调用会弹安装提示的工具 shim，不自动安装 CLT。helper 嵌入用途/bundle ID Info.plist，以 /usr/bin/codesign --sign - 作本机 ad-hoc 签名，仅携带 automation.apple-events entitlement。软件 Info.plist 声明 NSAppleEventsUsageDescription；macOS Automation/TCC 权限仍由系统与用户决定，本机软件授权不绕过它。

固定 executable 路径为 ~/.nexus/local-agent-discovery/native/local-terminal-metadata，mode=0700；local-terminal-metadata.json 记录源码/binary SHA-256。每次调用验证同 UID、私有目录/文件、非 symlink、单硬链接与 hash。自有 Claude/Codex hook 和 Pi 扩展取得匹配 CJS/.m 来源后调用该固定 helper。失败清理本次私有临时输出，不能证明 helper 有效时明确不可用，不走新终端回退。

同 sourceHash 只有完整 binary 验证成功才短路。已知自有 manifest 仍在而 binary 为 ENOENT，可在原生明确确认后沿原 installer 重建；未知清单、未知 binary 或 hash 篡改为 LOCAL_SESSION_NATIVE_HELPER_CONFLICT，不覆盖未知内容。Codex 的 native 安装清单完整交付 local-codex-hook.cjs、local-codex-install.cjs、local-terminal-focus.cjs、local-discovery-files.cjs 和 .m；hook 的循环模块引用仅加载已交付文件，不能遗漏 installer 的运行期 verifier。mac extraResources 同时包含这些传递依赖；helper 链接 Security framework 供加载镜像核验。

setup 返回 nativeHelperStatus：ready、install_required、unavailable、unsupported_platform。缺 helper/CLT、hash 冲突或权限失败拒绝本机操作；软件下一次显式启用可执行同一 installer 获取路径。helper source 和 nativeHelperStatus 不能替代当前安装、权限及实机能力核验。

### 用户动作与诚实状态

| 场景 | 返回/显示 |
|---|---|
| 初次未授权、账号被另一设备绑定 | authorization_required / bound_elsewhere；不枚举、不安装、不聚焦 |
| 原生启用或聚焦窗口取消 | cancelled；store 返回 false，不制造成功状态 |
| helper 尚未取得或不可用 | nativeHelperStatus=install_required / unavailable；聚焦报 LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE |
| 缺少 cwd 或 TTY/自动化授权 | LOCAL_SESSION_WORKSPACE_CONSENT_REQUIRED / LOCAL_SESSION_TERMINAL_FOCUS_CONSENT_REQUIRED |
| 原 tab 唯一、已选中，原 window 已恢复并置前 | focused_existing_terminal；返回原 account/epoch/session/instance/generation/processId，originalProcessAttached=false |
| 原 tab 找不到或已关闭 | LOCAL_SESSION_TERMINAL_TAB_NOT_FOUND |
| 同 TTY 多 tab 匹配或枚举超限 | LOCAL_SESSION_TERMINAL_TAB_AMBIGUOUS |
| macOS 拒绝 Apple Events | LOCAL_SESSION_TERMINAL_AUTOMATION_DENIED |
| 平台或应用链不支持 | LOCAL_SESSION_TERMINAL_UNSUPPORTED_PLATFORM / LOCAL_SESSION_TERMINAL_UNSUPPORTED |
| PID 退出/复用、UID/产品/TTY 改变 | processAlive=false，或动作前 LOCAL_SESSION_PROCESS_UNVERIFIED；不 fallback |
| Codex 已加载版本未核、同路径镜像更新或内核 matcher 不可用 | version_identity_unverified / LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED；不可聚焦，不把进程存活改为死亡 |
| SessionEnd / session_shutdown | lifecycle=ended；可保留仍活进程的身份供诊断，退出运行中列表 |
| 撤销单产品 | 先禁用该 observer，再仅删除自有 hook/扩展；保留其它仍授权产品；cleanupPending 报告清理失败 |
| 撤销全部本机产品 | Java grant 失效；revoked / revocation_pending，旧行不显示 |
| 派发前授权/instance/generation/页面改变 | LOCAL_SESSION_AUTHORIZATION_CHANGED / LOCAL_SESSION_IDENTITY_CHANGED / LOCAL_BRIDGE_CALLER_CHANGED |
| 派发后取消、超时或结果不可证 | LOCAL_SESSION_FOCUS_RESULT_UNKNOWN；不重发，也不声称 OS 动作必然未发生 |

### 回归覆盖与验证边界

聚焦回归应覆盖多实例、同秒/同毫秒 PID 复用、Java 毫秒与 native 微秒差异、Node/子 shell 误配、重复 identity、授权/路径/TTY scope、native readiness 阶段的结束/撤销/取消、派发后 unknown 及 store 原实例回执。安装与协议回归还应覆盖缺失自有 binary 的重建、有效 binary 的同 hash 短路、未知内容冲突、Codex hook 传递依赖、版本 manifest 与内核实际加载镜像绑定，以及派发前后的协议/child 异常分类。

focus helper 的默认超时为 20 秒。可控计时器回归应独立覆盖等待 ready、等待 revalidate 和已派发后的超时：派发前返回 LOCAL_SESSION_TERMINAL_OPEN_FAILED，派发后返回 LOCAL_SESSION_FOCUS_RESULT_UNKNOWN。超时不得自动重试；迟到的 revalidate、ready 或成功响应不得再发第二次握手，即使终止自有 helper 未成功。回归使用可控计时器，无需真实等待 20 秒。

静态依赖检查应确认 bridge 的 9 份 CJS 都包含在 mac resources，Codex 的 4 份 CJS 传递依赖和 .m 都在 native 安装清单。Java 类型/调用核对、JS/Vue script 与 package.json 的纯语法解析只检查源码，不能代替 Objective-C 编译与 SDK linkage、内核 matcher 能力、同路径旧镜像、ScriptingBridge selector、签名/TCC、真实 PID/TTY/Terminal tab、账号与数据绑定、CLI 版本与 hook trust、UI 视觉/业务验证。

Java native probe 只查询已授权 PID，对单个 PID 的等待上限为 2 秒；签名/加载镜像 helper 调用上限为 3 秒。JDK 17 的毫秒时间与 native 微秒出生身份必须按实际精度比对。多实例性能及 Electron HTTP/握手时限需要单独验证，源码或 fixture 不能作为真实运行验收。

## 既有 app-server / 连接器契约（本批保留）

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
