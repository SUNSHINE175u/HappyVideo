<h1 align="center">DOVideo-AI</h1>

<p align="center">
  <strong>面向长视频内容理解的 Video Agent</strong><br>
  上传视频，提出分析目标，获得带时间戳证据的结构化结论，并围绕同一视频继续追问。
</p>

<p align="center">
  <a href="https://github.com/Xiaoc7r/DOVideo-AI/stargazers"><img src="https://img.shields.io/github/stars/Xiaoc7r/DOVideo-AI?style=flat-square" alt="GitHub Stars"></a>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-22c55e?style=flat-square" alt="MIT License"></a>
  <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-6DB33F?style=flat-square" alt="Spring Boot 3.5.9">
  <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
  <img src="https://img.shields.io/badge/LangChain4j-Agent-20232A?style=flat-square" alt="LangChain4j">
</p>

<p align="center">
  <a href="#项目预览">项目预览</a> ·
  <a href="#核心功能">核心功能</a> ·
  <a href="#系统流程">系统流程</a> ·
  <a href="#本地运行">本地运行</a> ·
  <a href="./docs/infistar.md">Infistar 接入</a> ·
  <a href="#赞助">赞助</a>
</p>

---

## 项目预览

<p align="center">
  <img src="https://github.com/user-attachments/assets/8bfeed0e-28df-4527-86bf-e549f5516dcc" width="100%" alt="DOVideo-AI 工作台中的 Agent 分析结果">
</p>

视频工作台集中管理解析任务。选中视频后可手动选择分析模式，也可交给 Agent 自动判断。分析结果会展示结构化结论、时间戳证据、执行计划、阶段轨迹和质量评估，并支持结合历史上下文继续追问。

<table>
  <tr>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/video-library.png"><img src="docs/images/video-library.png" width="100%" alt="DOVideo-AI 视频工作台"></a><br>
      <b>视频工作台</b><br>
      <sub>上传视频、管理解析任务</sub>
    </td>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/agent-compose.png"><img src="docs/images/agent-compose.png" width="100%" alt="DOVideo-AI Agent 目标输入"></a><br>
      <b>Agent 目标输入</b><br>
      <sub>选择分析模式，输入任务目标</sub>
    </td>
  </tr>
</table>

<details>
<summary>更多界面截图</summary>

**登录与注册**

![DOVideo-AI 登录与注册](docs/images/login-register.png)

**Agent 分析详情**

<img src="https://github.com/user-attachments/assets/9e04ecca-a2a5-4d59-89d7-8f4329858070" width="100%" alt="DOVideo-AI Agent 分析详情">

</details>

---

## 核心功能

长视频处理天然是**长耗时、高资源消耗、外部调用成本敏感**的场景。DoVideoAI 的设计都围绕这一背景展开，可以概括为四层能力。

### 🎬 可靠的视频任务链路

> 把大文件上传与耗时的视频解析从请求主链路中剥离，提交即返回，不阻塞、不重复烧钱。

- **分片上传 + 断点续传** — 前端按 5 MB 分片，Redis 记录已完成分片，MinIO 保存合并后的视频，弱网中断后可从断点续传。
- **异步削峰** — RocketMQ 将视频解析移出请求线程，提交后立即返回任务 ID；任务按「媒体记录 + 分析目标 + 模式」隔离，同内容结果通过共享锁复用，避免重复消费和重复计算。
- **成本护栏** — 用户级与全局令牌桶限制 AI 请求速率；ASR 与模型调用采用有限次数的指数退避重试，兜底第三方网络抖动。

### 🧩 时序多模态 VideoContext

> 把语音、画面文字与时间戳融合成一份可检索、可校验的统一上下文。

- **双分支抽取** — FFmpeg 将音频按 60 秒切片，同时通过场景变化检测抽取关键帧，并以 30 秒保底采样避免遗漏静态板书。
- **并行与容错** — ASR 与 OCR 使用独立有界线程池并行执行；相邻画面通过感知哈希去重，单路失败时仍保留另一条有效信息。
- **统一结构** — 语音区间、OCR 文本、关键帧与时间戳被合并为统一的 `VideoSegment`，后续检索与校验不再依赖底层模型格式。

```text
[02:00 - 03:00]
ASR      接下来讲解二叉树的前序遍历
OCR      前序遍历：根节点、左子树、右子树
Evidence frame_000125.jpg
```

### 🔁 有证据约束的 AgentLoop

> 每条结论都必须绑定可在原始视频中核验的时间戳证据，拒绝模型自由发挥。

- **角色分工** — Planner 将用户目标拆成可执行任务，Executor 生成固定结构的结论、证据与建议。
- **闭环校验** — Critic 检查目标覆盖、结构完整性与时间戳证据；不通过时依据缺失内容和时间范围定向重新检索。
- **自动模式路由** — 根据用户目标自动选择通用、学习、审查或创作模式；路由不可用时回退通用模式，不阻断分析任务。
- **四类结构化产物** — 通用模式生成结论与建议，学习模式生成大纲、自测题与易错点，审查模式定位逻辑漏洞与存疑结论，创作模式提取爆点、标题与口播脚本。
- **成本可控** — AgentLoop 最多执行两轮，既允许定向修正，也通过轮次上限约束延迟与 Token 成本。

### 🔍 长视频检索与断点恢复

> 面向数小时长视频的分段检索，以及分阶段可恢复的任务状态机。

- **混合检索** — 每 5 分钟生成片段摘要、关键词与 Embedding，通过关键词匹配与 Qdrant 语义召回选出 TopK 原始证据。
- **优雅降级** — Qdrant 或 Embedding 服务不可用时，退化到本地关键词与已有向量排序，不阻断主分析链路。
- **断点恢复** — Checkpoint 以 MySQL 为恢复真源，Redis 用于协调任务，持久化 `VideoContext`、分块、计划、Critic 状态与最终结果。
- **状态可观测** — 前端通过 SSE 接收任务阶段；失败消息写入独立失败主题与失败任务表，可由管理接口重新投递。

## 系统流程

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Web as Vue 工作台
    participant API as Spring Boot API
    participant MQ as RocketMQ
    participant Worker as 分析消费者
    participant Context as VideoContext
    participant Search as Qdrant 检索
    participant Agent as AgentLoop
    participant State as MySQL + Redis

    User->>Web: 上传视频并填写分析目标
    Web->>API: 分片上传与合并
    API->>MQ: 投递视频分析任务
    API-->>Web: 返回 202 Accepted
    MQ->>Worker: 异步消费
    Worker->>State: 查询幂等结果与 Checkpoint

    alt 已存在可恢复结果
        State-->>Worker: 返回最近成功阶段
    else 首次解析
        par 语音分支
            Worker->>Context: FFmpeg 分段 + ASR
        and 视觉分支
            Worker->>Context: 关键帧抽取 + OCR
        end
        Context->>State: 保存时序多模态上下文
    end

    Worker->>Search: 摘要、关键词与 Embedding 混合检索
    Search-->>Agent: 返回相关原始证据
    loop Critic 未通过且未达到两轮
        Agent->>Agent: Planner -> Executor -> Critic
        Agent->>Search: 按反馈定向补充证据
    end
    Agent->>State: 保存结构化结果与 Checkpoint
    Worker-->>Web: SSE 推送阶段与最终结果
    Web-->>User: 展示结论、证据与后续追问
```

## 技术栈

| 层次 | 技术 | 用途 |
| :--- | :--- | :--- |
| Web | Vue 3、Vite、SSE、Marked | 上传、Agent 工作台、实时进度与安全 Markdown 展示 |
| API | Java 21、Spring Boot 3.5.9、Undertow、MyBatis-Plus | 鉴权、媒体管理、任务编排与 REST API |
| 异步与缓存 | RocketMQ 5.3.4、Redis 7.4、Redisson | 异步削峰、状态缓存、限流、锁与消费幂等 |
| 数据与存储 | MySQL 8、MinIO、Qdrant | 业务数据、视频对象、Checkpoint 与向量检索 |
| 视频与 AI | FFmpeg、Tesseract、LangChain4j、DeepSeek、Qwen-Audio-3.1-ASR、Text-Embedding-V3 | 音视频处理、多模态解析、Agent 推理与 Embedding |
| 部署 | Docker Compose | 本地中间件编排 |

---

## 本地运行

### 环境要求

| 组件 | 要求 | 说明 |
| :--- | :--- | :--- |
| JDK | 21 | 后端运行环境 |
| Node.js | 22.12+ | Vue 与 Vite 构建环境 |
| Docker | Compose v2 | 启动 MySQL、Redis、MinIO、Qdrant 与 RocketMQ |
| FFmpeg | `ffmpeg` 和 `ffprobe` 均可调用 | 音频切分与关键帧抽取 |
| Tesseract | 安装 `chi_sim` 与 `eng` | 中英文关键帧 OCR |
| yt-dlp | 可选 | 仅解析在线视频链接时需要 |

建议先确认命令均可用：

```bash
java -version
node --version
docker compose version
ffmpeg -version
tesseract --version
```

### 1. 准备配置

```bash
cp .env.example .env
```

编辑 `.env`，至少替换数据库、Redis、MinIO、Qdrant 的示例密码，并设置两套模型凭据：`SILICONFLOW_API_KEY`（LLM 网关）与 `DASHSCOPE_API_KEY`（阿里云百炼，供 ASR 与 Embedding 使用）。全新数据库中 `DB_USERNAME` 与 `MYSQL_APP_USER` 应保持一致；`MYSQL_ROOT_PASSWORD` 仅供数据库初始化使用。密钥只保存在本地 `.env`，不要提交到仓库。

ASR 与 Embedding 的凭据都独立于 LLM 网关：DeepSeek 不提供语音识别与 `/embeddings`，复用它的 Key 会分别得到 `401 Token is invalid` 与 `404 not_found_error`。两者默认都走阿里云百炼 DashScope，但**协议不同**：

- **Embedding**：OpenAI 兼容模式 `https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings`，默认 `text-embedding-v3`。`EMBEDDING_DIMENSIONS` 必须与 Qdrant collection 维度一致，设为 `0` 则不下发该参数、由模型默认维度决定。
- **ASR**：DashScope 兼容模式**没有任何** `/audio/*` 端点（实测一律 404，区域 MaaS 网关同样如此），语音识别只有两条路。默认走原生 HTTP `https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation`，把 60 秒 MP3 分段以 base64 data URI 放进 `input.messages`（实现见 `DashScopeAsrUtils`）；也可以走 WebSocket 实时识别 `wss://<host>/api-ws/v1/inference`：`run-task` 声明音频参数 → 二进制帧推流 → `finish-task`，转写结果按 `result-generated` 事件累积、同一句以 `sentence_id` 覆盖去重（实现见 `DashScopeWsAsrUtils`）。默认模型都是 `qwen-audio-3.1-asr-flash-message`。

`AliyunAsrUtils` 按 `ASR_URL` 自动选协议：`wss://`（或 `/api-ws/` 路径）走 WebSocket 实时识别，路径以 `/api/v1/services/` 开头走 DashScope 原生 HTTP，否则走 OpenAI 兼容的 multipart `/audio/transcriptions`。所以换回 SiliconFlow（`ASR_URL` + `ASR_API_KEY` + `ASR_MODEL=TeleAI/TeleSpeechASR` 三项一起覆盖）或任何其他兼容服务商都不需要改代码。配错成 DashScope 兼容模式的音频路径时，启动日志会打 `asr_url_unsupported`。走 WebSocket 时还要保证 `ASR_WS_FORMAT` / `ASR_WS_SAMPLE_RATE` 与分片的真实参数一致 —— 分片由 ffmpeg 统一压成 16kHz 单声道 MP3，声明错了服务端不会报错、只会解出静音或乱码；启动日志的 `asr_protocol=dashscope_ws` 与 `asr_ws_audio format=… sample_rate=…` 用于核对。

默认 LLM 为 `deepseek-ai/DeepSeek-V3.2`。历史示例模型 `deepseek-ai/DeepSeek-R1-Distill-Qwen-32B` 已被硅基流动禁用，会返回 `Model disabled`。`LLM_TIMEOUT_SECONDS` 默认是 `300`，用于避免长视频证据分析在模型响应尚未返回时过早超时；模型或超时配置变更后需要重启后端。

三个时长预算是嵌套关系，外层只会被内层收紧，配置时按 `AGENT_MAX_DURATION_MS` > `LLM_TIMEOUT_SECONDS` × 单次分析的模型调用数、且 < `ANALYSIS_TOTAL_TIMEOUT_MS` 来取值：

| 变量 | 默认 | 覆盖范围 |
| --- | --- | --- |
| `LLM_TIMEOUT_SECONDS` | `300` | 单次模型调用 |
| `AGENT_MAX_DURATION_MS` | `1800000` | 整个 plan / execute / critique 循环（含 `AGENT_MAX_ROUNDS` 轮） |
| `ANALYSIS_TOTAL_TIMEOUT_MS` | `4500000` | 排队、上下文抽取、Agent 循环与重投的端到端时限 |

`AGENT_MAX_DURATION_MS` 小于 `LLM_TIMEOUT_SECONDS` 时，模型调用的超时会被夹到剩余预算，超时后判定为预算耗尽而非可重试超时：日志出现 `video_analysis_budget_exhausted ... reason=模型调用超过 Agent 剩余时间预算`，任务落到 `BUDGET_EXHAUSTED` 且不会自动重投，需要调大该值并重新提交分析。

时长之外还有两个 Token 预算，二者共同决定单次调用实际下发的 `max_tokens = min(LLM_MAX_OUTPUT_TOKENS, AGENT_MAX_ESTIMATED_TOKENS 剩余量 - 本次 prompt 估算)`：

| 变量 | 默认 | 覆盖范围 |
| --- | --- | --- |
| `LLM_MAX_OUTPUT_TOKENS` | `65536` | 单次模型响应的输出上限 |
| `AGENT_MAX_ESTIMATED_TOKENS` | `500000` | 单次分析中所有模型调用的 input+output 之和 |

推理模型（如 `deepseek-flash`，即 DeepSeek-V4.1-Flash，模型自身上限 393216）的 reasoning token 同样计入输出额度。`max_tokens` 被挤小到几百时，reasoning 会吃光全部额度、`content` 返回空串（`finish_reason=length`），日志表现为 `模型返回空响应`。reasoning 长度本身波动也很大：同一份 VideoContext 有时 1.5k token 收尾，有时超过 16k 仍未结束，因此 16384 这样的上限会被偶发长推理直接打穿。

现在这类响应按「模型输出被截断」处理：先记 `modelOutputTruncated`，再用同一个 `max_tokens` 关闭 thinking 补投一次（日志 `model_output_truncated ... fallback=thinking-disabled`，计数 `thinkingFallbackCalls`），让输出额度全部留给正文；补投仍被截断才按不可重试收敛，任务进失败台账，不再空转。`LLM_TRUNCATION_THINKING_FALLBACK=false` 可关闭兜底，恢复「截断即失败」。`LLM_MAX_OUTPUT_TOKENS` 不建议超过 `LLM_TIMEOUT_SECONDS` 内能生成完的量（实测约 270 token/s，300s ≈ 80k），否则只是把截断换成超时。

推理和 Embedding 也可选择 [Infistar 推荐接入配置](docs/infistar.md)。

### 2. 启动中间件

```bash
./scripts/dev-up.sh
```

首次启动会从固定的 MinIO 源码版本构建本地镜像，需要能访问 GitHub 和 Go 模块源。脚本会检查本机命令与版本、校验 Compose 配置，并等待 MySQL、Redis、MinIO、Qdrant 和 RocketMQ 启动。中间件与后端默认只监听 `127.0.0.1`，不会直接暴露到局域网；远程部署时再显式修改 `SERVER_ADDRESS` 并配置反向代理。

设置 `QDRANT_ENABLED=false` 可以跳过向量服务。手工运行 Compose 时，启用向量服务需设置 `QDRANT_API_KEY` 并指定 `--profile vector`。停止时使用相同的 profile。

### 3. 启动后端

升级前备份数据库。空库直接执行 Flyway，已纳管的数据库保留 V1 至 V3 校验和。仅首次接管已确认兼容且没有迁移历史的旧库时，临时启用 `FLYWAY_BASELINE_ON_MIGRATE=true`，迁移后恢复默认值。V4 至 V6 的变更见[审查处理记录](docs/review-2026-12-12.md)。升级 V7、V8 前先暂停旧消费者，按[升级、巡检和回滚说明](docs/analysis-reliability.md#升级巡检和回滚)操作。

```bash
set -a
source .env
set +a

cd server
./mvnw spring-boot:run
```

后端默认地址为 `http://localhost:9090`，启动时会初始化项目所需数据表。另开终端确认服务可用：

```bash
curl http://localhost:9090/health
```

成功时返回 `{"code":0,"message":"success","data":"UP"}`。

### 4. 启动前端

```bash
set -a
source .env
set +a

cd client
npm ci
npm run dev
```

浏览器访问 `http://localhost:5173`。开发环境默认通过 Vite 代理访问后端；后端地址不同时修改 `VITE_DEV_PROXY_TARGET`，前后端分开部署时再设置 `VITE_API_BASE_URL`。

只查看前端 Agent 工作台时，可以打开 `http://localhost:5173/?demo`。Demo 模式使用内置示例数据，不依赖后端服务。

### 常见问题

| 现象 | 处理方式 |
| :--- | :--- |
| 后端无法连接 MySQL 或 Redis | 运行 `docker compose --env-file .env ps`，确认服务健康且 `.env` 密码一致 |
| 页面提示无法连接后端 | 先访问 `/health`；再检查 `VITE_DEV_PROXY_TARGET` 或 `VITE_API_BASE_URL` |
| 视频解析提示命令不存在 | 确认 `ffmpeg`、`tesseract` 可在终端执行，必要时配置 `FFMPEG_DIR`、`OCR_COMMAND` |
| AI 接口返回 401 或模型不可用 | LLM 看 `SILICONFLOW_API_KEY`，ASR 与 Embedding 看 `DASHSCOPE_API_KEY`，两套凭据互不通用；修改后重启后端 |
| 日志出现「模型返回空响应」「模型输出被截断」 | 推理模型的 reasoning token 计入 `max_tokens`：确认 `LLM_MAX_OUTPUT_TOKENS`（默认 `65536`）没被调小，`AGENT_MAX_ESTIMATED_TOKENS` 足够容纳长视频的多次调用；截断会自动关闭 thinking 补投一次，仍失败才进失败台账 |
| ASR 分支失败但分析仍继续 | 视频只有 OCR 证据、没有语音转写，结论质量会下降；检查 `ASR_API_KEY`（或 `DASHSCOPE_API_KEY`）、`ASR_URL` 与 `ASR_MODEL` 是否属于同一服务商与同一协议 |
| Maven 提示 `maven-default-http-blocker` | 在 `server` 目录执行 `./mvnw -s .mvn/central-settings.xml spring-boot:run`，临时绕过失效的用户级镜像 |

停止本地中间件：

```bash
docker compose --env-file .env --profile vector down
```

该命令不会删除 `mysql/data`、`redis/data`、`minio/data`、`qdrant/data` 或 RocketMQ 命名卷。需要完全重置时请先备份，再使用 `docker compose --env-file .env down --volumes` 并手动清理这些数据目录。

## 目录结构

```text
DoVideoAI
├── client/              # Vue 3 工作台
├── server/              # Spring Boot API 与 Video Agent
├── extension/           # Chrome 侧栏扩展与回归测试
├── docs/                # 设计、审查报告与项目截图
├── scripts/             # 本地启动脚本
├── rocketmq/            # Broker 配置
├── docker-compose.yml   # 中间件编排
└── .env.example         # 本地配置模板
```

## 性能与开发规范

默认每个后端实例同时处理 2 个分析消息、运行最多 2 个媒体工具进程；FFmpeg 编解码与滤镜、OCR 的线程预算默认为 1。可以在 `.env` 中通过 `ANALYSIS_WORKER_CONCURRENCY`、`MEDIA_MAX_PROCESSES`、`MEDIA_PROCESS_THREADS` 调整。限制作用于单个后端实例，多实例部署需要按总机器容量分配预算。重负载会排队，媒体工具等待超过 30 秒时提示繁忙，不应通过无限提高并发来消除排队。

知识分块与视频预处理分别复用已有检查点。关键帧按视频时长和临时盘可用空间分配。模型请求按剩余预算限制输出，优先按服务商返回的用量估算成本。详见[分析质量、故障演练与监控](docs/analysis-reliability.md)。

Java 使用 Google Java Format，网页与扩展使用 Prettier，CI 检查格式、分层依赖与功能回归。开发命令及目录职责见 [贡献规范](CONTRIBUTING.md)，实测结果和边界见 [性能与代码治理报告](docs/performance-review-2026-11-22.md)。

---

## 赞助

<p align="center">
  <a href="https://mozhenzhen.com/go/dovideo-ai">
    <img src="docs/images/mozhenzhen-dovideo-ai.png" width="48%" alt="DOVideo-AI × 模真真">
  </a>
  <a href="https://www.infistar.cc/register?aff=NQ47XGQE&amp;ref_source=link">
    <img src="docs/images/infistar-dovideo-ai.png" width="48%" alt="DOVideo-AI × Infistar 无限星河AI">
  </a>
</p>

- **[模真真](https://mozhenzhen.com/go/dovideo-ai)** · 对比 AI 模型与 API 价格，查看渠道口碑、模型实测和免费额度。
- **[Infistar 无限星河 AI](https://www.infistar.cc/register?aff=NQ47XGQE&ref_source=link)** · 用一个 API Key 接入多种推理和向量模型。[接入指南](docs/infistar.md)

---

## Star History

<a href="https://www.star-history.com/?repos=Xiaoc7r%2FDOVideo-AI&amp;type=date&amp;legend=top-left">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=xiaoc7r%2Fdovideo-ai&amp;type=date&amp;legend=top-left&amp;theme=dark">
    <img alt="DOVideo-AI Star History" src="https://api.star-history.com/chart?repos=xiaoc7r%2Fdovideo-ai&amp;type=date&amp;legend=top-left">
  </picture>
</a>

## License

本项目基于 [MIT License](LICENSE) 开源。
