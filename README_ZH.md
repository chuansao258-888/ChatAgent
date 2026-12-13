# ChatAgent

[English README](README.md)

ChatAgent 是一个全栈 AI 助手平台，包含 Spring Boot 后端、React 前端、基于文档和知识库的 RAG、长期记忆、MCP 工具接入，以及覆盖 RAG、Memory、Agent 行为的可复现实验评测工具链。

这个项目的核心价值不只是“能聊天”，而是把一个 Agent 系统拆成可运行、可管理、可评测的工程模块：文档解析、切分、向量化、检索、重排、回答生成、记忆抽取、意图路由和工具调用都有对应的运行链路与评测支持。

## 应用截图

以下截图来自本地真实运行的 React 前端和 Spring Boot 后端，运行时已启动 Docker 中的 PostgreSQL、Redis、RabbitMQ 和 Milvus 服务。

| 聊天工作台 | 管理仪表盘 |
| --- | --- |
| ![聊天工作台](docs/assets/readme/chat-workspace.png) | ![管理仪表盘](docs/assets/readme/admin-dashboard.png) |

| 知识库管理 | 意图树管理 |
| --- | --- |
| ![知识库管理](docs/assets/readme/knowledge-bases.png) | ![意图树管理](docs/assets/readme/intent-tree.png) |

## 功能特性

- 多轮聊天会话，支持 SSE 流式输出。
- JWT 登录鉴权，access token 由前端携带，refresh token 使用 HttpOnly Cookie。
- ReAct Agent 运行时，并支持 DeepThink 模式，用于规划、执行、反思、验证和最终综合。
- 支持会话文件和后台知识库两类 RAG 数据来源。
- 支持多格式文档摄取：Apache Tika、Apache POI、JSoup、Flexmark，PDF 可接入 MinerU 和 VLM 解析。
- 支持 Ollama 兼容 embedding 服务、Milvus 向量库和可选 BGE HTTP reranker。
- 后台可维护意图树，包含草稿、发布、版本激活流程。
- 记忆系统包含 L1 近期上下文、L2 压缩摘要/片段、L3 长期记忆条目。
- MCP 服务器管理、工具目录同步、连通性测试、限流、熔断、灰度和凭据加密能力。
- 管理后台覆盖用户、仪表盘、助手模板、知识库、意图树、MCP 运维和聊天路由。
- Python 评测模块支持确定性检索/文本指标、官方 Ragas、Memory 语义评测、Agent 模块评测、文档摄取分析和参数调优。

## 项目亮点

### 首包探测与模型路由

路由器按优先级探测候选模型，先缓存流式事件，收到有效信号后再转发。如果在此之前超时、报错或空流结束，路由器会尝试下一个候选模型。

关键机制：

| 机制 | 作用 |
| --- | --- |
| 候选模型优先级 | 按 provider/model 的优先级和能力要求选择候选。 |
| 首包探测 | 不只看 HTTP 是否连通，而是等待第一段 stream packet，避免 provider 卡住却占用用户 turn。 |
| 熔断状态 | 跟踪 closed、open、half-open 状态，让异常模型冷却后再探测恢复。 |
| 运行时 override | 后台 chat-routing API 可临时覆盖或清除候选，不需要改代码。 |
| 指标观测 | 使用 Micrometer 记录路由尝试、延迟、熔断事件和决策。 |

供应商返回的元数据也能通过首包探测，因此需要单独测量用户收到首字的时间。路由器一旦选定并开始转发响应，就不会在其他模型上自动重放请求。

### MQ、Outbox 与看门狗

项目使用 RabbitMQ 承载异步 Agent 调度和知识库文档摄取，并用 PostgreSQL transactional outbox 保证业务状态与消息意图一起提交。用户消息或文档状态保存成功后，即使进程重启或 RabbitMQ 短暂不可用，待发布任务仍然保留在 outbox 中。

可靠性设计：

| 组件 | 职责 |
| --- | --- |
| Transactional outbox | 避免“消息已保存但任务丢失”或“任务发出但业务状态未提交”。 |
| Publisher confirm | broker ack 后标记 sent；nack、return、timeout 进入可重试状态。 |
| Retry/DLQ | retry queue 处理暂时失败，DLQ 暴露 poison message，便于排查和重放。 |
| Idempotency key | DLQ 重放保留事件身份，消费者可做幂等保护。 |
| 分布式锁 | agent-run、ingest-task、session-exec 锁防止多个 worker 同时处理同一任务。 |
| Lock watchdog | 周期性续租锁，并记录锁丢失或续租失败。 |
| MQ 后台管理 | 可查看 outbox 状态、retry/DLQ 深度，并在合适时重放 DLQ 消息。 |

这套链路的目标是“可恢复、可观测、可重放”：普通 broker 波动、confirm 超时、worker 重启、重复投递都不应让会话 turn 静默丢失或重复执行。

### RAG 链路

RAG 在本项目里不是一个简单的 retrieval helper，而是一条完整生产链路，覆盖会话文件和后台知识库两类数据源。

```mermaid
flowchart LR
  Upload["上传文件 / 知识库文档"] --> Parse["解析与质量路由"]
  Parse --> Chunk["结构感知切分"]
  Chunk --> Enhance["可选上下文增强"]
  Enhance --> Embed["Embedding endpoint"]
  Embed --> Store["Milvus 向量库"]
  Store --> Retrieve["混合检索: topK / candidateK / RRF"]
  Retrieve --> Rerank["可选 BGE reranker"]
  Rerank --> Answer["带引用上下文的回答生成"]
```

摄取侧使用 Apache Tika、Apache POI、JSoup、Flexmark 处理 Office、HTML、Markdown、文本等格式；复杂 PDF 可接入 MinerU 或 VLM 解析。检索侧把召回和精排拆开：top-k、candidate-k、RRF、reranker 阈值、超时和 fallback 都可以独立调优。

### 意图识别与路由

意图识别发生在重型 Agent 执行之前。系统会先判断用户 turn 是否需要澄清、是否能绑定到意图树 topic、应该使用哪些知识库范围，以及是否需要查询改写，再决定是否进入 RAG 或工具执行。

意图树的层级：

| 层级 | 作用 |
| --- | --- |
| Domain | 最高层业务领域。 |
| Category | 领域下的中间分类。 |
| Topic | 可运行时路由的叶子节点；只有 Topic 绑定知识库。 |

后台维护草稿树，发布后形成版本化 snapshot，再激活某个已发布版本供运行时读取。若当前问题信息不足，澄清结果会直接返回给用户，不进入 Agent runtime，从而节省模型、工具和 RAG 预算。

### RAGAS 评测与指标

评测模块用于把 RAG 链路变成可度量的工程对象。当前 B3.4 回答质量评测的有效范围是：只评估 full-RAG answer rows，并只计算：

| 指标 | 含义 |
| --- | --- |
| `faithfulness` | 生成答案是否被检索上下文支持。 |
| `factual_correctness` | 生成答案是否与参考答案/事实一致。 |

旧的 No-RAG、wrong-context、oracle、reranker A/B 对照组，以及额外 RAGAS 指标，当前不属于默认有效范围，除非后续明确重新开启。

确定性检索指标采用业界常见 IR 定义：

| 指标 | 计算方式 |
| --- | --- |
| Hit@K | top K 中至少出现一个相关结果则为 `1`，否则为 `0`，再对 query 求平均。 |
| Recall@K | top K 中召回的相关结果数 / 该 query 的相关结果总数。 |
| Precision@K | top K 中相关结果数 / K。 |
| MRR | 第一个相关结果排名的倒数，即 `1/rank`；没有相关结果则为 `0`。 |
| NDCG@K | 按排名折损后的相关性收益，再除以理想排序下的收益。 |

这些指标和 RAGAS 分工不同：检索指标回答“证据有没有找对”，RAGAS 回答“最终答案有没有忠于证据并符合事实”。

### 并发控制与压测

入口通过 Redis 令牌桶限制用户的请求频率。任务规划完成后，RabbitMQ 消费者先申请 Redis 并发许可，再执行 Agent。许可用尽时，消费者安排延迟重投，不消耗失败重试次数。规划阶段的模型调用不受这层执行许可限制。

运行脚本前请先阅读 [Gatling 压测说明](chatagent/tools/gatling/README.md)。旧客户端可能把中间事件误判为完成，因此[历史结果](chatagent/tools/gatling/BENCHMARK_RESULTS.md)无法证明每秒完成的对话轮数或端到端延迟。

## 项目结构

```text
ChatAgent/
|- chatagent/                         # Java 后端工作区
|  |- pom.xml                         # Maven 父工程
|  |- framework/                      # API 响应、异常、SSE、Trace、异步、CORS 等通用能力
|  |- infra/                          # Provider 与外部集成
|  `- bootstrap/                      # Spring Boot 启动模块和业务模块
|     |- src/main/java/com/yulong/chatagent/
|     |  |- agent/                    # ReAct、DeepThink、运行上下文、Prompt
|     |  |- conversation/             # 会话、消息、单轮编排、SSE
|     |  |- rag/                      # 解析、切分、向量化、检索、重排
|     |  |- memory/                   # L1/L2/L3 记忆
|     |  |- intent/                   # 意图树、查询改写、路由
|     |  |- knowledge/                # 知识库与文档管理
|     |  |- mcp/                      # MCP 运行时集成
|     |  |- mq/                       # RabbitMQ、outbox、锁
|     |  |- user/, admin/, file/      # 鉴权、后台接口、会话附件
|     |  `- support/                  # 共享 DTO、持久化、健康检查
|     |- src/main/resources/
|     |  |- application.yaml          # 主配置文件
|     |  |- db/migration/             # Flyway 迁移
|     |  `- prompts/                  # Markdown Prompt 模板
|     `- src/test/                    # 后端单测、集成测试、评测测试
|- ui/                                # React + Vite 前端
|- tools/
|  |- eval/                           # Python 评测 runner 和测试
|  |- bge-reranker-server/            # 本地 HTTP reranker 服务
|  `- mineru/                         # 本地 MinerU 服务脚本
|- MCP/weather-server/                # 示例 MCP HTTP/SSE 服务
|- docker/                            # 本地基础设施 Compose 项目
|  |- compose.yaml                    # 普通环境，统一归入 `chatagent`
|  |- compose.load-test.yaml          # 隔离的压测环境
|  `- README.md                       # Docker 命令与数据安全说明
|- README.md
|- README_ZH.md
`- LICENSE
```

本地/私有文档、artifact、模型权重、运行数据、虚拟环境、IDE 文件和包含敏感值的本地记录都已通过 Git 忽略。

## 技术栈

| 领域 | 技术 |
| --- | --- |
| 后端 | Java 17, Spring Boot 3.5.8, Spring Web, WebFlux, Actuator |
| AI Provider 层 | Spring AI BOM 1.1.0, Z.AI Coding Anthropic/OpenAI 兼容客户端, DeepSeek 兼容兜底 |
| 持久化 | PostgreSQL, MyBatis, Flyway |
| 缓存与协调 | Redis, Caffeine, 会话保护锁, 分布式锁 |
| 消息队列 | RabbitMQ, Spring AMQP, outbox, retry/DLQ |
| RAG 解析 | Apache Tika, Apache POI, JSoup, Flexmark, 可选 MinerU, 可选 VLM |
| 检索 | Ollama 兼容 embedding, Milvus, 可选 BGE HTTP reranker |
| 安全 | JWT, BCrypt, Spring Security Crypto, 角色注解 |
| 可观测性 | Spring Boot Actuator, Micrometer Prometheus |
| 前端 | React 19, TypeScript 5.9, Vite 7, Ant Design 6, Ant Design X, Tailwind CSS 4 |
| 前端测试 | Vitest, Testing Library, jsdom |
| 评测 | Python 3.11, 可选 `ragas`, 可选 OpenAI 兼容客户端 |
| 本地工具 | MinerU 脚本, BGE reranker 服务, MCP weather 示例服务 |

## 安装

### 环境要求

| 依赖 | 用途 | 说明 |
| --- | --- | --- |
| JDK 17 | 后端构建与运行 | 运行 Maven 前需要设置 `JAVA_HOME`。 |
| Maven Wrapper | 后端构建 | 仓库已包含 `chatagent/mvnw` 和 `chatagent/mvnw.cmd`。 |
| Node.js 20+ | 前端 | 项目使用 Vite 和 React 19。 |
| Python 3.11+ | 评测与本地 AI 工具 | `tools/eval`、MinerU、reranker 服务会用到。 |
| PostgreSQL | 应用数据库 | Flyway 自动执行 schema 迁移。 |
| Redis | 缓存、锁和运行协调 | 后端配置依赖 Redis。 |
| RabbitMQ | 异步 Agent 与文档摄取流程 | MQ/outbox 模块使用。 |
| Milvus | 向量库 | `CHATAGENT_MILVUS_ENABLED=true` 时需要。 |
| Ollama 或兼容 embedding API | 文本向量化 | 默认指向 `http://127.0.0.1:11434`。 |
| 可选 GPU | MinerU/reranker 加速 | CPU 模式可能可用，但会更慢。 |

### 克隆仓库

```bash
git clone <repository-url>
cd ChatAgent
```

### 安装后端依赖

```powershell
cd chatagent
.\mvnw.cmd -pl bootstrap -am -DskipTests install
```

Linux/macOS:

```bash
cd chatagent
./mvnw -pl bootstrap -am -DskipTests install
```

### 安装前端依赖

```bash
cd ui
npm install
```

### 安装 Python 评测工具

```bash
cd tools/eval
python -m venv .venv
# Windows: .\.venv\Scripts\Activate.ps1
# Unix: source .venv/bin/activate
python -m pip install -e .
python -m pip install -e ".[ragas]"   # 仅在需要官方 Ragas 指标时安装
```

## 配置

运行配置位于：

```text
chatagent/bootstrap/src/main/resources/application.yaml
```

正常运行配置只写在唯一的 `application.yaml` 中；具名 Profile YAML 仅用于隔离容量、韧性和评测场景。模型名、本地服务 URL、超时、MQ 名称、功能开关、RAG top-k/candidate-k/RRF、reranker 阈值、MCP 运行限制等非敏感默认值都直接放在 `application.yaml` 里。

后端环境变量只用于密钥和凭据。`chatagent/.env.example` 是可能需要配置的私密项空白目录；被忽略的 `docs/env_variables.txt` 只保存本机已经配置且非空的秘密。非敏感的端点、用户名、功能开关、限制和调优参数都在 application YAML 的默认值旁直接说明。

这一个被忽略的文件同时作为后端与 Docker 凭据的唯一本地来源。Spring 和
Compose YAML 只引用变量名，不保存密码值；Docker 命令通过 `--env-file` 显式加载它。

不要把真实 API key、JWT secret、数据库密码或本地 provider token 写入源码、文档、测试、artifact 或日志。未配置的秘密应从 `docs/env_variables.txt` 删除，让 application YAML fallback 生效；该文件已被 Git 忽略。

从 PowerShell 启动后端前，只需把这个权威文件的非秘密路径交给 Spring；真实值由
Spring 直接读取，不会逐项复制到进程配置：

```powershell
Set-Location .\chatagent
$env:CHATAGENT_SECRETS_FILE='../docs/env_variables.txt'
```

本机 IDEA 的 `ChatAgentApplication` 运行配置已经只保存这个路径，不保存任何秘密值。
部署环境可以不设置该路径，继续使用平台注入的普通环境变量。

### 私有环境变量

| 变量 | 是否必需 | 作用 |
| --- | --- | --- |
| `CHATAGENT_DB_PASSWORD` | 大多数环境需要 | PostgreSQL 密码。 |
| `CHATAGENT_REDIS_PASSWORD` | 取决于 Redis 配置 | Redis 密码。 |
| `CHATAGENT_RABBITMQ_PASSWORD` | 凭据不同于本地 YAML 默认值时需要 | RabbitMQ 密码。 |
| `CHATAGENT_DEEPSEEK_API_KEY` | 使用 DeepSeek 时需要 | Chat provider 凭据。 |
| `CHATAGENT_ZAI_CODING_API_KEY` | 使用 Z.AI Coding 时需要 | Z.AI Coding Plan provider 凭据。 |
| `CHATAGENT_RAG_RERANKER_API_KEY` | reranker 需要鉴权时 | Reranker 凭据。 |
| `CHATAGENT_RAG_VDP_MINERU_BEARER_TOKEN` | MinerU 需要鉴权时 | MinerU bearer token。 |
| `CHATAGENT_MILVUS_PASSWORD` | 启用 Milvus 鉴权时 | Milvus 密码。 |
| `CHATAGENT_MINIO_ACCESS_KEY` | 本地向量栈必需 | MinIO 访问凭据。 |
| `CHATAGENT_MINIO_SECRET_KEY` | 本地向量栈必需 | MinIO 秘密凭据。 |
| `CHATAGENT_WEB_SEARCH_BRAVE_API_KEY` | 启用原生网页搜索时 | Brave Search 凭据。 |
| `CHATAGENT_MCP_CIPHER_KEY` | 加密 MCP 凭据时需要 | MCP 凭据加密密钥。 |
| `CHATAGENT_JWT_SECRET` | 非临时本地运行必须 | JWT 签名密钥，需要足够长且随机。 |

修改非敏感默认值时，优先改对应 YAML profile，而不是新增环境变量。评测专用 provider override 仍由 `tools/eval` 中的 Python CLI 读取。

## 使用方法

### 启动本地基础设施

普通 Compose 栈显式使用项目名 `chatagent`，因此无论仓库目录如何变化，
Docker Desktop 都会把所属容器归入同一个分组。在仓库根目录启动 PostgreSQL、
Redis 和 RabbitMQ：

```bash
docker compose --env-file docs/env_variables.txt -f docker/compose.yaml up -d
```

不需要完整核心栈时，可以只启动指定依赖：

```bash
docker compose --env-file docs/env_variables.txt -f docker/compose.yaml up -d postgres redis
```

Milvus、etcd 和 MinIO 是同一个 `chatagent` 项目里的可选服务。启用 `vector`
Profile，即可让它们与核心依赖一起启动并显示在同一个 Docker Desktop 分组：

```bash
docker compose --env-file docs/env_variables.txt -f docker/compose.yaml --profile vector up -d
```

停止容器不会删除命名卷中的数据；完整重置前请先查看 `docker/README.md`。
在后端通过 `CHATAGENT_MILVUS_ENABLED=true` 启用。Ollama embedding 示例：

```bash
ollama pull bge-m3
```

### 启动可选本地 AI 服务

BGE reranker:

```powershell
.\tools\bge-reranker-server\start-reranker.ps1
```

MinerU:

```powershell
.\tools\mineru\check-mineru-env.ps1
.\tools\mineru\download-models.ps1 -Source huggingface -ModelType pipeline
.\tools\mineru\start-mineru-api.ps1
```

### 启动后端

```powershell
cd chatagent
.\mvnw.cmd -pl bootstrap spring-boot:run
```

后端默认使用 Spring Boot 默认端口，除非你在本地 Spring 配置中覆盖。前端默认请求 `http://localhost:8080/api`。

### 启动前端

```bash
cd ui
npm run dev
```

打开终端输出的 Vite 地址，通常是 `http://localhost:5173`。

### 基础检查

```bash
curl http://localhost:8080/health
curl http://localhost:8080/api/user/me
```

`/api/user/me` 需要登录后携带有效 access token。

### 端到端测试（正式 Playwright）

主要浏览器 E2E 已迁移到 `ui/e2e/specs` 下的正式 Playwright specs。运行前需要后端已经监听
`localhost:8080`；Playwright 配置会启动 Vite 到 `localhost:5173`，并使用单 Chromium worker，
避免 refresh-cookie storage state 在并发进程间漂移。

```bash
cd ui
npm run e2e:install          # 首次：下载 Chromium
npm run e2e                  # 正式 Playwright specs，默认 headless
npm run e2e:headed -- --grep @smoke
npm run e2e:headed -- --grep "@smoke|@core-agent"
npm run e2e:headed:full      # 按 tier 顺序执行，每个 tier 使用新的 run id
```

常用 tier 标签：

| 标签 | 覆盖范围 |
| --- | --- |
| `@smoke` | 登录、refresh、路由保护、基础会话壳。 |
| `@core-agent` | 语言跟随、ReAct、DeepThink、SSE 恢复。 |
| `@memory` | L1/L2/L3 记忆和多轮相关性。 |
| `@rag` | 知识库摄取/检索、引用、证据展示、会话文件。 |
| `@tools` | MCP、Web Search fixture、安全内置工具。 |
| `@intent` | 意图树草稿/发布/激活和运行时命中。 |
| `@routing` | 首包路由 fixture 和真实 provider smoke。 |
| `@admin` | 仪表盘、用户、知识库、助手绑定、MCP 运维、MQ/routing 证据。 |
| `@vlm` | 多模态/会话文件 provider 能力路径。 |

部分 tier 需要先启动本地 fixture：

```powershell
.\MCP\weather-server\start-http.ps1              # @tools 和 @admin 的 MCP 路径需要
cd ui
npm run e2e:routing-fixture                      # @routing fixture 模式需要
# 原生 Web Search 使用 Brave LLM Context；请配置仅后端可见的 Brave 密钥。
```

浏览器和 API origin 请保持 `localhost`，不要混用 `127.0.0.1`，否则 auth cookie 可能无法稳定复用。
只有本地端口不同时才设置 `PLAYWRIGHT_UI_BASE_URL` 和 `PLAYWRIGHT_API_BASE_URL`。

`CHATAGENT_JWT_SECRET`（>=32 字节）和本地数据库凭据是启动后端和提升生成 admin fixture 的前提。
请从被忽略的本地环境加载私有值，不要提交或粘贴 `docs/env_variables.txt` 里的内容。

### 端到端测试（手动 AX Driver）

旧的探索式 Playwright AX driver 仍然可用，适合需要一个有头、持久化浏览器并通过小型 HTTP API
手动驱动页面时使用：

```bash
cd ui
npm run e2e:driver              # driver 监听 http://127.0.0.1:7878
```

随后可以手动驱动它：

```bash
curl -X POST localhost:7878/goto -d '{"url":"http://localhost:5173/"}'
curl localhost:7878/ax                                   # 可访问性树（role + name）
curl -X POST localhost:7878/act -d '{"locator":{"role":"button","name":"Log in"},"action":"click"}'
```

## API

所有 JSON 接口统一返回：

```json
{
  "code": 200,
  "message": "success",
  "data": {}
}
```

认证接口之外，请使用 `Authorization: Bearer <access-token>`。refresh token 由 HttpOnly Cookie 管理。

| 模块 | 方法与路径 | 主要参数 |
| --- | --- | --- |
| Auth | `POST /api/auth/register` | JSON: `username`, `password` |
| Auth | `POST /api/auth/login` | JSON: `username`, `password` |
| Auth | `POST /api/auth/refresh` | refresh token cookie |
| Auth | `POST /api/auth/logout` | refresh token cookie |
| User | `GET /api/user/me` | Bearer token |
| Session | `GET /api/chat-sessions` | Bearer token |
| Session | `POST /api/chat-sessions` | JSON: `title` |
| Session | `GET/PATCH/DELETE /api/chat-sessions/{chatSessionId}` | PATCH JSON: `title` |
| Message | `GET /api/chat-messages/session/{sessionId}` | Session ID |
| Message | `POST /api/chat-messages` | JSON: `sessionId`, `role`, `content`, 可选 `turnId`, `executionMode`, `metadata` |
| Message | `PATCH/DELETE /api/chat-messages/{chatMessageId}` | PATCH JSON: `content`, `metadata` |
| SSE | `GET /api/sse/connect/{chatSessionId}` | 聊天进度和内容流 |
| Session file | `POST /api/chat-sessions/{sessionId}/files/upload` | Multipart 字段: `file` |
| Session file | `GET /api/chat-sessions/{sessionId}/files` | Session ID |
| Session file | `DELETE /api/chat-sessions/{sessionId}/files/{sessionFileId}` | 路径 ID |
| Knowledge base | `POST /api/admin/knowledge-bases` | Admin, JSON: `name`, `description` |
| Knowledge base | `GET/PATCH/DELETE /api/admin/knowledge-bases/{knowledgeBaseId}` | Admin |
| Knowledge document | `POST /api/admin/knowledge-bases/{knowledgeBaseId}/documents/upload` | Admin, multipart `file` |
| Knowledge document | `POST /api/admin/knowledge-bases/{knowledgeBaseId}/documents/{documentId}/replace` | Admin, multipart `file` |
| Assistant template | `GET/POST/PATCH/DELETE /api/admin/assistant/templates` | Admin, template 字段 |
| Intent tree | `GET /api/admin/assistant/intent-tree` | Admin |
| Intent tree | `POST/PATCH/DELETE /api/admin/assistant/intent-tree/nodes` | Admin, intent-node payload |
| Intent tree | `PUT /api/admin/assistant/intent-tree/nodes/{nodeId}/knowledge-bases` | Admin, `knowledgeBaseIds` |
| MCP server | `GET/POST/PATCH/DELETE /api/admin/mcp-servers` | Admin, `slug`, `name`, `protocol`, `authType`, `endpointUrl`, `credentials` |
| MCP server | `POST /api/admin/mcp-servers/{serverId}/test` | Admin |
| MCP server | `POST /api/admin/mcp-servers/{serverId}/sync` | Admin |
| Dashboard | `GET /api/admin/dashboard/overview` | Admin, 可选 `window` |
| Health | `GET /health` | 基础健康检查 |

## 工作流程

```mermaid
flowchart LR
  UI["React UI"] --> API["Spring Boot API"]
  API --> Auth["JWT/Auth"]
  API --> Conv["Conversation Orchestrator"]
  Conv --> Agent["Agent Runtime: ReAct / DeepThink"]
  Agent --> Router["Intent Router + Query Rewriter"]
  Agent --> Memory["L1/L2/L3 Memory"]
  Agent --> Tools["MCP / Web Search / Built-in Tools"]
  Router --> RAG["RAG Retrieval"]
  RAG --> Parser["Document Parsing + Chunking"]
  Parser --> Embed["Embedding Endpoint"]
  Embed --> Milvus["Milvus"]
  RAG --> Reranker["Optional BGE Reranker"]
  Agent --> LLM["Configured Chat Provider"]
  API --> MQ["RabbitMQ Outbox + Workers"]
  API --> PG["PostgreSQL"]
  API --> Redis["Redis"]
```

### 数据流

1. 用户登录并创建聊天会话。
2. 前端调用 `POST /api/chat-messages`，同时打开 SSE 流。
3. 后端获取会话级保护锁，开始处理一个 turn。
4. 编排层准备意图、记忆上下文、附件和知识库范围。
5. Agent runtime 根据当前 turn 选择直接回答、RAG、工具、Web Search 或 DeepThink 步骤。
6. RAG 链路负责文档解析、切分、embedding、Milvus 存储、候选检索、可选 rerank 和引用上下文格式化。
7. 配置的 chat provider 生成助手回复。
8. 消息、trace、记忆更新、MQ 状态和后台指标按需持久化或通过 SSE 推送。

### 模型调用流程

- `ChatModelRouter` 根据配置选择 provider/model。
- 运行时模块通过 `PromptLoader` 加载 Markdown Prompt。
- 模型、temperature、top-p、max tokens 等通过环境变量控制。
- DeepThink 使用独立的规划、步骤执行、反思、验证、最终综合 Prompt。
- RAG 和 Memory 可分别配置查询改写、摘要、VLM、文档增强、L3 抽取模型。

### Prompt 设计

Prompt 模板位于：

```text
chatagent/bootstrap/src/main/resources/prompts/
```

模板由 `PromptLoader` 从 `classpath:prompts/` 懒加载。这样可以避免大型 Prompt 散落在 Java 业务代码中，并让 Agent、DeepThink、意图路由、查询改写、RAG 格式化、VLM 解析、文档增强和记忆抽取复用同一套模板加载方式。

### 向量库与检索流程

1. 用户上传会话文件，或管理员上传知识库文档。
2. 文档解析器处理 PDF、Office、HTML、Markdown、文本等格式。
3. 内容被切分并可选增强。
4. 通过 Ollama 兼容 endpoint 生成 embedding。
5. 向量写入 Milvus collection。
6. 运行时检索使用 top-k、candidate-k 和 RRF 参数。
7. 可选 HTTP reranker 对候选片段过滤或重排，再进入回答生成。

## 评测指标

评测模块位于 `tools/eval`，默认不会随后端普通测试运行。

```bash
cd tools/eval
python run_eval.py --help
```

主要 runner：

| Runner | 用途 |
| --- | --- |
| `ragas-smoke` | 对导出样本运行官方 Ragas 指标。 |
| `text-recall-smoke` | 对真实源文件运行确定性文本召回。 |
| `memory-smoke` | 对多轮任务运行 Memory V2 确定性检查。 |
| `memory-semantic` | 评估记忆 support/usefulness 等语义质量。 |
| `agent-modules-smoke` | 检查意图、改写、工具调用和模块行为。 |
| `doc-ingestion-preflight` | 文档摄取评测前置检查。 |
| `doc-ingestion-answer` | 生成 B3.4 风格 RAGAS answer rows。 |
| `tune-suite` | 带 sealed holdout 的可复现参数调优。 |

当前 B3.4 回答质量流程中，有效 RAGAS 运行导出 full-RAG answer rows，并只评分 `faithfulness` 与 `factual_correctness`。历史 No-RAG、wrong-context、oracle、reranker A/B 对照组和额外 RAGAS 指标默认不启用，除非后续明确重开。

确定性指标包括 Hit@K、Recall@K、Precision@K、MRR、NDCG 和文本召回。Memory 评测跟踪 precision、recall、F1、support、usefulness；Agent 模块评测跟踪 intent accuracy 等指标。

生成的评测 artifact 均为本地文件，默认被 Git 忽略。

## 开发指南

### 后端

```powershell
cd chatagent
.\mvnw.cmd -pl bootstrap -DskipTests test-compile
.\mvnw.cmd -pl bootstrap test
```

默认 Maven 测试会排除长耗时或 live suite，排除组在 `surefire.excludedGroups` 中配置。评测、可靠性、压力、chaos 等 suite 需要显式启用。

### 前端

```bash
cd ui
npm run lint
npm run test
npm run build
```

### 评测工具

```bash
cd tools/eval
python -m unittest discover -s tests -v
python -m compileall -q chatagent_eval tests
```

### 代码与文档规范

- 每个独立任务使用对应的 feature 分支；同一任务的各 Phase 和 review-fix
  保持在同一分支，并且只在 cross-review 验收后创建 Phase checkpoint。
- 不要把密钥写入源码、文档、测试、artifact 或日志。
- 生成物应放在被忽略的本地目录中。
- 使用环境变量，不要硬编码个人路径。
- 公共接口或必要配置变化时同步更新 README/API 说明。
- AI 行为变化应尽量补充对应的评测证据。

## 部署

当前仓库没有生产级部署 manifest。生产部署仍需要补充：

- 容器镜像或平台专用服务定义。
- 托管 PostgreSQL、Redis、RabbitMQ、Milvus 和对象/文件存储。
- Provider key、JWT secret、MCP cipher key、数据库密码等 secret 管理。
- TLS、域名路由、CORS 策略和前端静态资源托管。
- 日志、指标、告警和 artifact 保留策略。
- 如果使用本地模型、MinerU、reranker 或 embedding，需要规划 GPU/CPU 容量。

后端最小打包命令：

```powershell
cd chatagent
.\mvnw.cmd -pl bootstrap -am -DskipTests package
```

前端生产构建：

```bash
cd ui
npm run build
```

## 常见问题

### 后端无法连接 PostgreSQL。

检查 `application.yaml` 中的 `spring.datasource.url` 和 `spring.datasource.username`，再检查 `CHATAGENT_DB_PASSWORD`，并确认数据库已创建且 Flyway 有权限执行迁移。

### 登录成功但后续接口 401。

检查 `CHATAGENT_JWT_SECRET`、浏览器 Cookie、CORS 设置，以及请求是否携带 `Authorization: Bearer <access-token>`。

### RAG 没有召回有效内容。

确认 embedding 服务可用、Milvus 已启用且可连接、向量维度与 embedding 模型一致、文档摄取成功，并确认 reranker 健康或已明确禁用。

### PDF 解析慢或结果不完整。

需要视觉/PDF 解析时启动 MinerU，并检查 `CHATAGENT_RAG_VDP_MINERU_BASE_URL`。CPU-only 解析可能较慢。

### 前端请求了错误的后端地址。

运行或构建前设置 `VITE_API_BASE_URL`。

### 找不到评测 artifact。

评测 artifact 是本地生成文件，默认被 Git 忽略。先运行对应 `tools/eval/run_eval.py` 命令，再查看 runner 输出的 manifest/report 路径。

## License

本项目使用 MIT License。详见 [LICENSE](LICENSE)。
