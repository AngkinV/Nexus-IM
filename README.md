<div align="center">
  <img src="nexus-chat-frontend/public/icons/icon-192.png" width="96" height="96" alt="Nexus" />
  <h1>Nexus IM</h1>
  <p><strong>在聊天里整理讨论，在 AI 工作台跟进每一项决定。</strong></p>
  <p>可自托管的即时通讯应用 · Web 与 Electron 桌面端</p>
  <p>
    <a href="#product">产品体验</a>　·　<a href="#architecture">系统组成</a>　·　<a href="#deploy">源码部署</a>　·　<a href="#publish">发布 Web 端</a>
  </p>
</div>

<a id="product"></a>

## 从一段群聊开始

假设团队刚在群里讨论完一次发版。你想知道哪些事情已经定了、谁在跟进、还有哪些问题需要确认。Nexus 把这几步放在同一条工作流程里。

| 在哪里 | 可以做什么 |
| --- | --- |
| **聊天** | 打开群聊，用「AI 纪要」梳理最近的讨论，用「提炼待办」列出任务。需要回复时，先看仅自己可见的建议。 |
| **同步到工作台** | 把纪要或待办连同上下文保存到工作台。打开对应会话，查看附件、确认排期、勾选进度。 |
| **继续追问** | 需要参考另一段讨论时，在「聊天读取范围」里选中联系人或群组，限定时间并确认本次请求。也可以从这里直接回到群聊。 |

> **你决定 AI 能读什么，也决定哪些内容发出去。** 同步到工作台只保存资料和任务。要继续询问模型或把结论发回群里，都由你发起。

### 聊天、知识与角色

- **日常沟通**　私聊、群聊、联系人和文件分享共用消息记录。通过引用、搜索和已读状态找到上下文，断线后按增量同步消息。
- **模型与知识库**　在工作台切换模型渠道，给会话关联知识库，结合上传的文档提问。对话与向量检索可以分别选择服务商。
- **工具与终端**　工作台支持 MCP 工具。接入终端连接器后，可以查看外部会话的任务状态、输出和操作回执。本机终端发现需要桌面端和本机服务授权。
- **酒馆**　为角色设置背景、语气和开场白，搭配立绘或 3D 形象，通过独立的角色会话、技能和记忆延续对话。

桌面布局采用黑白灰配色，支持浅色与深色主题。主导航和会话列表可以分别收起，方便在群聊、长文档和工作台之间切换。

<a id="architecture"></a>

## 系统组成

| 模块 | 职责 | 本机入口 |
| --- | --- | --- |
| [Vue / Electron 客户端](nexus-chat-frontend/) | 聊天、工作台、酒馆、本地缓存与桌面集成 | `127.0.0.1:5173` |
| [Spring Boot 服务](nexus-chat-backend/) | 账号、权限、消息投递、文件、会话数据与工具调用 | `8080` · `/api`、`/ws` |
| [FastAPI / LangGraph 服务](nexus-agent-backend/) | 模型调用、流式回答、任务恢复与知识检索 | `8100` · 内部服务 |
| [终端连接器](connectors/terminal-agent/) | 接入已有终端会话，回传会话事件与状态 | 按需接入 |

客户端通过 Java 服务访问业务数据。Java 校验账号和读取权限，把模型请求交给 Python，工具需要读取业务数据时再由 Java 校验权限。MySQL 保存业务记录，Redis 用于实时通信和短期上下文。

<a id="deploy"></a>

## 源码部署

以下步骤在一台 macOS 或 Linux 主机上部署 Web 客户端和两个后端。准备 **JDK 17、Maven、Python 3.11、Node.js 22、npm、MySQL 8、Redis 7**，并启动 MySQL 和 Redis。默认端口分别为 `3306` 和 `6379`。

```bash
git clone https://github.com/AngkinV/Nexus-IM.git
cd Nexus-IM
```

### 1. 初始化新数据库

Java 的默认配置为 `ddl-auto=none`。准备一个有建库、建表和创建存储过程权限的 MySQL 账号，在仓库根目录运行以下命令，将 `nexus_admin` 换成实际账号。

```bash
cd nexus-chat-backend/src/main/resources
mysql --default-character-set=utf8mb4 -u nexus_admin -p
```

在 MySQL 客户端中逐条执行。下面的顺序适用于**首次创建的空库**。已有数据库请根据实际表结构选择 [增量迁移](nexus-chat-backend/src/main/resources/migrations/) 和 [手工迁移](nexus-chat-backend/src/main/resources/db/manual/)。

```sql
CREATE DATABASE nexus_chat CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE nexus_chat;
SOURCE schema_full.sql
SOURCE migrations/2026_11_29_companion_role_output.sql
SOURCE migrations/2026_11_29_companion_role_version.sql
SOURCE migrations/2026_12_05_companion_role_portrait.sql
SOURCE db/manual/agent-preset-snapshot-v1.sql
```

角色版本列是会话预设迁移的前置条件。当前建表脚本还缺少 [工作台记忆](nexus-chat-backend/src/main/java/com/nexus/chat/model/agent/AgentLongMemory.java) 和 [角色记忆](nexus-chat-backend/src/main/java/com/nexus/chat/model/CompanionMemory.java) 使用的四列，在同一新库中补齐后退出客户端。

```sql
ALTER TABLE agent_long_memory ADD COLUMN source_created_at DATETIME(6) NULL;
ALTER TABLE companion_memories
  ADD COLUMN occurred_at DATETIME(6) NULL,
  ADD COLUMN source_created_at DATETIME(6) NULL,
  ADD COLUMN corrects_id BIGINT NULL;
EXIT
```

### 2. 配置两个后端

在下列两个本地文件中填写配置。已有文件按键更新，保留原有值。示例中的尖括号内容需要替换。四个密钥分别用 `openssl rand -hex 32` 生成，两个服务共用同一对签名密钥和回调令牌。

**Java** · `nexus-chat-backend/src/main/resources/application-local.properties`

```properties
server.address=127.0.0.1
spring.datasource.username=<有权读写 nexus_chat 的账号>
spring.datasource.password=<数据库密码>
spring.mail.username=<发件邮箱>
spring.mail.password=<SMTP 授权码>
jwt.secret=<登录签名密钥>
companion.api-key.secret=<模型凭据加密密钥>
agent.python.base-url=http://127.0.0.1:8100
agent.internal.signing-secret=<服务间签名密钥>
agent.internal.token=<服务间回调令牌>
```

默认注册流程需要邮箱验证码。示例沿用 [Java 配置](nexus-chat-backend/src/main/resources/application.properties) 中的 QQ 邮箱 SMTP 和 SSL 端口 `465`。使用其他邮箱时，同步调整 `spring.mail.host`、端口和 SSL 设置。

**Python** · `nexus-agent-backend/.env`

```dotenv
JAVA_INTERNAL_BASE_URL=http://127.0.0.1:8080/internal/agent
INTERNAL_SIGNING_SECRET=<与 agent.internal.signing-secret 相同>
JAVA_INTERNAL_TOKEN=<与 agent.internal.token 相同>
REDIS_URL=redis://127.0.0.1:6379/2
USE_REAL_MODEL=true
```

### 3. 启动服务与客户端

打开三个终端，各自从仓库根目录开始。每组命令的最后一行会持续运行。

**终端一 · Python 模型服务**

```bash
cd nexus-agent-backend
python3.11 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python -m uvicorn app:app --host 127.0.0.1 --port 8100
```

**终端二 · Java 消息服务**

```bash
cd nexus-chat-backend
mvn spring-boot:run
```

<a id="frontend"></a>

**终端三 · Web 客户端**

```bash
cd nexus-chat-frontend
npm ci
npm run dev:web
```

打开 [http://127.0.0.1:5173](http://127.0.0.1:5173) 注册并登录。使用 **Electron 桌面端** 时，将第三组的最后一行换成 `npm run dev`。两种启动方式共用 `5173` 端口。

### 4. 接入自己的模型

打开工作台的「AI 模型设置」，选择「新增服务商」，填写服务地址、API Key 和默认模型。可选择 OpenAI 兼容、Anthropic 或 Gemini 接口格式。使用知识库时，再配置支持 `/embeddings` 的渠道，上传文档并将知识库关联到会话。

<a id="publish"></a>

## 发布 Web 端

在 `nexus-chat-frontend/.env.production.local` 中填写对外网关地址。将 `api.example.com` 换成自己的域名。API 和 SockJS 使用同一个 HTTPS 源，分别以 `/api` 和 `/ws` 结尾。

```dotenv
VITE_API_BASE_URL=https://api.example.com/api
VITE_WS_URL=https://api.example.com/ws
```

在已安装依赖的 `nexus-chat-frontend/` 目录执行 `npm run build`，将 `dist/` 发布到静态站点。修改后端地址后需重新构建。

| 部署位置 | 配置 |
| --- | --- |
| 静态站点 | 为前端路由设置 `index.html` 回退，使直接访问会话链接或刷新页面时能加载应用。 |
| HTTPS 网关 | 把 `/api`、`/ws` 及其子路径和 `/uploads/` 转发到 Java，保留路径，支持 WebSocket 升级和 SSE 流式响应。`/internal/agent` 与 Python 服务仅供内部通信。 |
| Java 服务 | 将 `cors.exclusive-origins` 设为前端实际来源，例如 `https://chat.example.com`。该设置同时作用于 HTTP 和 WebSocket。 |

### 更新已有部署

如果以前直接编辑过 `.env.production`，先把自己的 API 和 SockJS 地址保存到同目录的 `.env.production.local`，再同步仓库。Java 的 `application-local.properties`、Python 的 `.env` 和前端的 `.env.production.local` 都已由 Git 忽略。

升级前备份 MySQL、上传文件、角色素材和 Python 数据目录。保留原有的 `companion.api-key.secret`，已有模型凭据依赖它解密。

---

[前端许可](nexus-chat-frontend/LICENSE)　·　[Java 后端许可](nexus-chat-backend/LICENSE)
