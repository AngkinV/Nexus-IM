# 隔离审计启动说明

本文件是隔离运行契约，不是启动、迁移或发布成功证明。回归测试与构建不验证真实 MySQL/Redis、模型、SMTP、浏览器或旧库升级；这些操作必须另行授权。不要复制私有配置或修改日常服务。

## 用户必须先满足的前提

- 使用干净的审计专属终端环境，不能继承日常 `SPRING_*`、`JAVA_TOOL_OPTIONS`、`NODE_OPTIONS`、`PYTHONPATH`、模型/邮件/OTEL变量。不要读取、source 或复制任何 main/private `.env`/properties。不要在 shell 开启 `set -x`，也不要打印环境。
- 用户自行提供独立 MySQL endpoint、库及账户（库和账户均 `nexus_audit_` 前缀），独立 loopback Redis endpoint。端口不得是3306/6379或应用端口。可自行选择13306/16379，**这些不是存在的服务或默认fallback**。不能只换Redis DB index；Java cache/relay DB0和Java/Python memory DB2共用的endpoint必须独立于日常Redis。当前最小预检只支持无认证的独立本机Redis；若必须认证，先补审Java/Python凭据URL一致性，不降级到空密码。
- `NEXUS_AUDIT_ISOLATED_ENDPOINTS_CONFIRMED=true`是用户确认，不是预检查明的事实。只读预检不会连接endpoint，不能识别端口转发其实指向日常库的情况。
- 用户自行准备JDK17、Node 24+、Python3.11+及已安装依赖；不在此任务安装。Python运行解释器必须是本树内非symlink路径；标准venv默认向外链接会被预检拒绝，用户准备本树环境时使用Python3.11的 `-m venv --copies`，不是通过关闭预检绕过。该环境及依赖目前没有在本轮创建或安装。供应商Key保持空；MCP encryption key可空，其凭据业务真实不可用。
- 用户/后续获准验证者提供当前源码构建的可执行Java JAR，放在RUN内，以 `NEXUS_AUDIT_JAR`指定。旧JAR不能证明当前源码加载。未提供JAR预检拒绝；此任务没有打包。
- 用户批准并完成独立新库手工schema审查/建表，才允许启动Java。`ddl-auto=validate`只验证、不会补表；这不是覆盖所有JDBC结构的证明。MySQL语法、enum/column type兼容性、旧数据、锁/并发及SQL实测全部未验。
- 使用浏览器独立用户目录访问 `http://127.0.0.1:15173`，不要复用同origin旧SID/token/cache/outbox。不要在这个无凭据审计里保存真实供应商凭据、触发模型测试/embedding/SMTP发送。未授权浏览器/Electron实测。

## 空模板与变量

受管空模板：`audit/local-audit.env.template`。仅作键清单，不source它，不把真实配置写回受管文件。用户在干净的本机终端注入值；四个内部安全秘密由用户配置为本审计独有且互不相同，JWT至少64 UTF-8字节，其余至少32字节。这里没有给出、生成或打印密码/Key。

从源码核对的Java目标键：`spring.datasource.*`、`jwt.secret`、`companion.api-key.secret`、`agent.internal.token`、`agent.internal.signing-secret`、`agent.mcp.credential-key-base64`。受管audit profile映射 `JAVA_INTERNAL_TOKEN`/`INTERNAL_SIGNING_SECRET`，与Python Settings同一变量对应；MCP key若配置须是32字节的Base64编码。

非秘密固定变量如下（在每个审计终端配置一致）：

```sh
TREE="$(git rev-parse --show-toplevel)"
export NEXUS_AUDIT_RUN="$TREE/RUN/local-audit"
export NEXUS_AUDIT_MODE=true USE_REAL_MODEL=true SERVICE_PORT=18100
export JAVA_INTERNAL_BASE_URL=http://127.0.0.1:18081/internal/agent
export EXPECTED_CALLER=nexus-chat-backend
export VITE_DEV_LOOPBACK_PAIR=true
export VITE_API_BASE_URL=http://127.0.0.1:18081/api
export VITE_WS_URL=http://127.0.0.1:18081/ws
export CHROMA_PERSIST_DIR="$NEXUS_AUDIT_RUN/data/chroma"
export CHECKPOINT_PATH="$NEXUS_AUDIT_RUN/data/checkpoints.sqlite"
export TMPDIR="$NEXUS_AUDIT_RUN/tmp"
export XDG_CACHE_HOME="$NEXUS_AUDIT_RUN/cache"
export PYTHONPYCACHEPREFIX="$NEXUS_AUDIT_RUN/cache/pycache"
export HF_HOME="$NEXUS_AUDIT_RUN/cache/huggingface"
export SENTENCE_TRANSFORMERS_HOME="$NEXUS_AUDIT_RUN/cache/sentence-transformers"
export HOME="$NEXUS_AUDIT_RUN/home"
```

还必须由用户设置：`NEXUS_AUDIT_DB_PORT/NAME/USER/PASSWORD`、`NEXUS_AUDIT_REDIS_PORT`、`NEXUS_AUDIT_JWT_SECRET`、`NEXUS_AUDIT_CRYPTO_SECRET`、`JAVA_INTERNAL_TOKEN`、`INTERNAL_SIGNING_SECRET`、`NEXUS_AUDIT_JAVA_BIN`（JDK17 java绝对路径）、`NEXUS_AUDIT_PYTHON_BIN`（本树非symlink解释器绝对路径）、`NEXUS_AUDIT_JAR`（RUN内当前可执行JAR），确认独立endpoint后设置上述CONFIRMED变量。

Redis两端URL：用户端口配置好后设置 `REDIS_URL=redis://127.0.0.1:${NEXUS_AUDIT_REDIS_PORT}/2`。不要使用6379，即使/2也拒绝。`OPENAI_API_KEY`、`EMBEDDING_API_KEY`、`EMBEDDING_PROVIDER`、所有其它供应商embedding key、SMTP和OTEL exporter都不配置。Python audit模式不加载CWD .env且强制真实模式，缺账号凭据走原真实拒绝路径，不返回mock成功。知识查询原有unconfigured/disabled状态保留；没有真实credential时不能声称ready/hits。服务健康不证明模型可用。

## 用户准备RUN（这些命令本任务没有运行）

确认路径无symlink并只操作此树：

```sh
mkdir -p "$NEXUS_AUDIT_RUN"/{tmp,logs,home,frontend-env,cache,data,uploads/agent-kb,storage/workspace-locks,storage/companion-user-assets,assets/models,assets/motions}
cp "$TREE/audit/vite-audit.config.mjs" "$NEXUS_AUDIT_RUN/vite.config.mjs"
cd "$NEXUS_AUDIT_RUN"
node "$TREE/audit/preflight.mjs"
```

预检只读元数据/环境验证，不读取dotenv/数据库/上传文件内容，不建目录、连接、建库、安装或启动。缺配置、危险端口/库、API/WS错配、路径越界、symlink、RUN或前端env目录下dotenv等均拒绝。错误只输出键/原因，不输出值。成功仅代表静态清单符合，不代表endpoint真实独立、schema有效或服务可运行。配置改变后须再次预检。

## 手工schema边界

- fresh审计库：用户自行选定已批准的 `nexus_audit_` 库后审查 `nexus-chat-backend/src/main/resources/schema_full.sql`；它包含保留的原结构、上传真实列、clock/revision、ingestion lease、四类journals/ledger、workspace BLOB/JSON、当前其它实体表及缺列。**本任务零SQL执行**。
- historical库不是fresh：停全部writer并备份，先核对实际类型/索引/缺列；新增表参考 `audit/entity-schema-additions.sql`、workspace/user asset/KB manual（它们不推断旧数据）。`db/manual/local-audit-structure-v1.sql`是条件ADD/INDEX与上传身份拒绝的增量审查材料，前提是其引用的表已经存在。不要把它当独立完整建库脚本。
- 新条件块可替代旧message-pipeline/kb-ingestion无条件ADD步骤，不能把多个文件无脑连跑。保留历史manual原稿不等于要求重复执行。schema_full包含相同新条件块，不须再重复执行增量。
- 旧file_id先允许NULL列存在，缺失/空/重复立即SIGNAL拒绝收紧；须用户提供真实身份映射、审查后才能NOT NULL+unique。没有UUID伪造、从其它owner猜uploader、清usage/删除冲突行或预seed occupied_bytes=0。
- clock只保留现有值；缺clock从已持久revision最大值初始化，只有NULL历史revision基线0。已有异常clock不自动修复。MySQL DDL非事务，拒绝之后已ADD部分不会回滚，不用 `--force` 继续。
- 条件DDL不证明旧列类型/constraint完全匹配，亦不自动给旧session恢复scope授权或旧KB配置embedding；不把权限/向量凭据从环境补入账号。

## 用户明确启动命令（不是自动启动器）

每个终端同样的干净变量和RUN CWD，先预检再由用户选择启动对应层。不要用默认profile、`python main.py`（0.0.0.0）或原DEV5173快捷启动。

Java：
```sh
cd "$NEXUS_AUDIT_RUN"
node "$TREE/audit/preflight.mjs" && "$NEXUS_AUDIT_JAVA_BIN" \
  -Djava.io.tmpdir="$NEXUS_AUDIT_RUN/tmp" -Duser.home="$NEXUS_AUDIT_RUN/home" \
  -jar "$NEXUS_AUDIT_JAR" \
  --spring.config.location="file:$TREE/nexus-chat-backend/src/main/resources/application-audit.properties" \
  --spring.profiles.active=audit
```
此独立文件location排除classpath私有application.properties和CWD配置，禁止再加additional-location/import/CLI覆盖。Java只监听127.0.0.1:18081，Python目标18100，exclusive CORS和SockJS/native WS origin都是15173；audit-only primary Redis工厂DB0，原memory工厂DB2。原prod/Electron设置不改。audit同步发送验证码入口先报SMTP unconfigured、零proof持久写/零发送；异步EmailService亦兜底拒绝，不冒称发信成功。

Python：
```sh
cd "$NEXUS_AUDIT_RUN"
node "$TREE/audit/preflight.mjs" && "$NEXUS_AUDIT_PYTHON_BIN" -m uvicorn app:app \
  --app-dir "$TREE/nexus-agent-backend" --host 127.0.0.1 --port 18100
```
不加reload/env-file；包仍按真实应用初始化，不替换provider/authority/SMTP。源文件bytecode/cache、Chroma、checkpoint、临时文件在RUN；Java固定CWD uploads/agent-kb与storage/workspace-locks也在RUN。

前端：
```sh
cd "$NEXUS_AUDIT_RUN"
node "$TREE/audit/preflight.mjs" && node "$TREE/nexus-chat-frontend/node_modules/vite/bin/vite.js" \
  "$TREE/nexus-chat-frontend" --config "$NEXUS_AUDIT_RUN/vite.config.mjs" --mode audit
```
受管wrapper必须先复制到RUN，使Vite5 bundled-config临时文件也在RUN。audit模式不load源树.env，envDir是RUN/frontend-env，cacheDir是RUN/cache/vite，strictPort15173；runtime绝对API/WS和代理共用18081配对。缺任何一项不fallback。普通DEV无显式opt-in仍8080，公共build仍HTTPS/public同origin校验，Electron不采用新DEV开关。

## 验证入口与边界

新Node测试：`node --test "$TREE/audit/preflight.test.mjs"`；前端新增 `src/services/devBackendUrls.test.mjs`，原runtimeConfig测试只补新import的data-URL转换，旧断言全部保留。新Java `AuditMailBoundaryTest`验证同步proof/邮件零调用；新Python `tests/test_audit_settings.py`验证不加载dotenv/不选mock/拒绝server key。没有删除、skip或运行旧测试。

新单轮窗口需先串行编译/Java全套、Python全套、Node全套及Vite build；真实MySQL/Redis/Java/Python启动、浏览器/WS、旧库迁移、模型/SMTP均需另有明确权限。此说明不继承旧1054/964/766数字为当前结果。审计CLI预检先检查Node 24+，以保证RUN wrapper动态导入源树ESM配置的语法检测；普通DEV与导入的纯回归不被此审计运行门槛改变。验证码无效proof不写日志，发送任务提交也不冒称SMTP已送达；新VerificationCodeLoggingTest保留真实拒绝/零proof写入及日志值/参数脱敏断言，具体结果以当前源码的实际验收日志为准。
