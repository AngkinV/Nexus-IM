<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/public/qoderone-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="docs/public/qoderone-light.png" />
    <img src="docs/public/qoderone-light.png" width="168" height="168" alt="Nexus 黑白手绘头像" />
  </picture>
  <h1>Nexus IM</h1>
  <p><strong>把群聊里的决定，带到能继续跟进的 AI 工作台。</strong></p>
  <p>可自托管的即时通讯应用，支持 Web 与 Electron 桌面端。</p>

  <p>
    <img src="https://img.shields.io/badge/Vue.js-3-24272B?style=flat-square&amp;logo=vuedotjs&amp;logoColor=42B883" alt="Vue.js 3" />
    <img src="https://img.shields.io/badge/Electron-45-24272B?style=flat-square&amp;logo=electron&amp;logoColor=9FEAF9" alt="Electron 45" />
    <img src="https://img.shields.io/badge/Java-17-24272B?style=flat-square&amp;logo=openjdk&amp;logoColor=FFFFFF" alt="Java 17" />
    <img src="https://img.shields.io/badge/Spring%20Boot-3.2-24272B?style=flat-square&amp;logo=springboot&amp;logoColor=79C957" alt="Spring Boot 3.2" />
    <img src="https://img.shields.io/badge/Python-3.11-24272B?style=flat-square&amp;logo=python&amp;logoColor=white" alt="Python 3.11" />
    <br />
    <img src="https://img.shields.io/badge/FastAPI-24272B?style=flat-square&amp;logo=fastapi&amp;logoColor=27D3B3" alt="FastAPI" />
    <img src="https://img.shields.io/badge/LangGraph-24272B?style=flat-square&amp;logo=langgraph&amp;logoColor=FFFFFF" alt="LangGraph" />
    <img src="https://img.shields.io/badge/MySQL-8-24272B?style=flat-square&amp;logo=mysql&amp;logoColor=89CFF0" alt="MySQL 8" />
    <img src="https://img.shields.io/badge/Redis-7-24272B?style=flat-square&amp;logo=redis&amp;logoColor=FF6058" alt="Redis 7" />
    <img src="https://img.shields.io/badge/ChromaDB-24272B?style=flat-square" alt="ChromaDB" />
  </p>

  <p>
    <a href="#product">产品体验</a>　·　<a href="#workbench">AI 工作台</a>　·　<a href="#stack">技术栈</a>　·　<a href="#architecture">系统架构</a>　·　<a href="#deploy">源码部署</a>　·　<a href="#publish">Web 发布</a>
  </p>
</div>

<a id="product"></a>

## 从一段群聊到一份发布清单

周五要发版，设计稿在私聊里，接口变更散落在群里，发布流程又写在一份 PDF 里。你可以从刚刚结束的群聊开始，把三处资料带到同一个工作台会话中。

| 你想解决的问题 | 在 Nexus 中怎么做 |
| --- | --- |
| **刚才定了什么？** | 在群聊里打开「AI 纪要」，梳理最近的讨论。用「提炼待办」找出任务，核对聊天里提到的负责人和时间。 |
| **接下来谁来做？** | 点「同步工作台」，把讨论上下文保存为附件。同步后的待办可以确认排期、勾选完成状态，后续再回到同一会话跟进。 |
| **私聊里有没有遗漏的修改？** | 在「聊天读取范围」中选中对应联系人和时间段，确认后追问。要核对群里的原话，也能从面板直接进入选中的群聊。 |
| **发布前还缺什么？** | 关联存放发布流程的知识库，让模型对照文档和已有待办列出遗漏项。检查结果后，再决定把哪些内容发回群里。 |

> **可以这样问**　“对照发布流程，把这周讨论过的事项分成已确认、待确认和缺少负责人的三组。群里没提到的截止时间请留空。”

### 日常聊天与角色对话

**聊天、联系人与群组**　从联系人资料发起私聊，或进入群组继续讨论。消息支持引用回复、编辑、撤回、搜索和已读状态，图片与文件可以直接在会话中分享。重新连接后，客户端会补齐离线期间的变化。

**酒馆**　为角色编写背景、语气和开场白，选择一张立绘或一个 3D 形象。角色可以绑定模型与技能，保留自己的会话和记忆。阅读长对话时可以展开对话区，想看角色动作时可以切换到沉浸视野。

**桌面布局**　聊天、联系人、群组、工作台和酒馆共用一套黑白灰导航，支持浅色与深色主题。主导航和会话列表能独立收起，双栏工作区适合一边看资料、一边继续对话。

<a id="workbench"></a>

## AI 工作台

### 由你选择每次请求的上下文

工作台把已经存进会话的资料、临时读取的聊天和可重复检索的文档分开管理。

| 来源 | 如何使用 | 适合的内容 |
| --- | --- | --- |
| **会话附件** | 将聊天纪要或待办同步到工作台，也可以直接添加文件。同步只保存资料与任务，后续提问由你发起。 | 已经整理好的讨论、需求草稿 |
| **聊天读取范围** | 选择联系人或群组，再限定「最近 24 小时」「本周」等时间段。每次确认只用于一次请求。 | 最新反馈、跨群讨论 |
| **知识库** | 上传 PDF、Markdown、Word 或 TXT，完成入库后关联到会话。提问时检索相关片段。 | 规范、手册、项目长期资料 |

### 看得见的执行过程

- **模型渠道**　为各个服务商分别保存接口地址、密钥和默认模型。对话模型负责回答，Embedding 模型负责向量检索，两者可独立选择。
- **执行视图**　工作台按服务端事件展示上下文准备、知识库检索、模型调用和工具调用。点开执行图中的节点，可以查看状态、耗时与上游依赖。
- **任务恢复**　连接中断后，有可用检查点的任务可以继续执行。若服务端已经完成任务，客户端可以取回保留期内的结果。
- **工具与终端**　通过 MCP 接入工具。登记主机并运行终端连接器后，可查看已接入会话的活动记录、连接状态和操作回执。可用操作取决于目标能力与本次授权。

<a id="stack"></a>

## 技术栈

| 层次 | 核心技术 | 在项目中的用途 |
| --- | --- | --- |
| 客户端 | Vue 3 · Vite 5 · Pinia · Electron 45 | Web 与桌面端共用会话界面和状态管理，桌面端通过本机桥接接入终端能力。 |
| 界面与角色 | Tailwind CSS · Element Plus · Three.js · VRM | 主题、交互组件、角色模型与动作渲染。 |
| 实时通信 | WebSocket · STOMP · SockJS · WebRTC | 消息与在线事件推送、通话信令及音视频连接。 |
| 业务服务 | Java 17 · Spring Boot 3.2 · Spring Security · JPA | 账号认证、群组权限、消息持久化、会话授权与文件访问。 |
| AI 服务 | Python 3.11 · FastAPI · LangGraph · MCP | 编排模型和工具调用，通过 SSE 流式返回文本与执行事件。 |
| 消息与缓存 | MySQL 8 · Redis 7 · IndexedDB / Dexie | 保存业务数据和短期上下文，按账号缓存消息、会话与同步进度。 |
| 检索与恢复 | LangChain · ChromaDB · SQLite | 文档分块、向量检索、单次运行的检查点与结果保存。 |

依赖清单　[客户端 package.json](nexus-chat-frontend/package.json) · [Java pom.xml](nexus-chat-backend/pom.xml) · [Python requirements.txt](nexus-agent-backend/requirements.txt)

<a id="architecture"></a>

## 系统架构

| 模块 | 职责 | 本机入口 |
| --- | --- | --- |
| [Vue / Electron 客户端](nexus-chat-frontend/) | 聊天、工作台、酒馆、本地缓存与桌面集成 | `127.0.0.1:5173` |
| [Spring Boot 服务](nexus-chat-backend/) | 账号、权限、消息投递、文件、会话数据与工具调用 | `8080` · `/api`、`/ws` |
| [FastAPI / LangGraph 服务](nexus-agent-backend/) | 模型调用、流式回答、任务恢复与知识检索 | `8100` · 内部服务 |
| [终端连接器](connectors/terminal-agent/) | 接入已有终端会话，回传会话事件与状态 | 按需接入 |

### 消息如何同步

客户端先读取当前账号在 IndexedDB 中的聊天记录。建立实时连接后，客户端从上次保存的消息版本继续拉取变化，将新消息、编辑和撤回合并到本地。新加入的会话再单独补入历史消息。

[本地缓存](nexus-chat-frontend/src/services/offlineStore.js) · [增量同步](nexus-chat-frontend/src/services/syncService.js) · [实时事件](nexus-chat-frontend/src/services/websocket.js)

### 一次 AI 请求如何完成

1. **确定范围**　Java 服务核对用户、会话归属和本次允许读取的聊天，向 Python 服务发起签名请求。
2. **准备资料**　Python 根据会话选择加载上下文、检索知识库。模型调用业务工具时，Java 会按当前用户的权限处理请求。
3. **返回结果**　模型输出与工具事件通过 SSE 逐步返回工作台。执行图按事件中的节点关系展示进度，未完成的运行可在保留期内从检查点继续。

[会话授权](nexus-chat-backend/src/main/java/com/nexus/chat/service/agent/scope/AgentScopeService.java) · [任务编排](nexus-agent-backend/app/orchestrator.py) · [知识检索](nexus-agent-backend/app/knowledge/) · [执行图](nexus-chat-frontend/src/components/agent/AgentRunGraph.vue)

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

### 数据存放位置

| 需要保留的内容 | 默认位置 |
| --- | --- |
| 账号、消息、会话、任务和模型凭据 | MySQL 的 `nexus_chat` 数据库 |
| 上传文件 | Java 服务工作目录下的 `uploads/`，可用 `nexus.uploads.dir` 调整 |
| 知识库向量 | `nexus-agent-backend/data/chroma/` |
| AI 运行检查点和已完成结果 | `nexus-agent-backend/data/checkpoints.sqlite`，当前按单个 Python 服务实例部署 |

升级前备份数据库、上传文件、角色素材和 Python 数据目录。保留原有的 `companion.api-key.secret`，已有模型凭据依赖它解密。

## 许可证

[MIT License](LICENSE) © 2026 AngkinV
