# RunAgent Agent Guide

本文件适用于整个 `run-agent` 仓库。所有 AI Agent、代码助手和自动化工具开始任务前都应先阅读本文件，再根据任务读取相关源码、测试和文档。

## 项目定位

- RunAgent 是 Watson 的个人跑步 AI 后端，也是按阶段学习 LLM 应用工程的 Java 项目。
- 当前仓库：<https://github.com/bells/run-agent>。
- 前端项目是独立仓库 [Watson Running](https://github.com/bells/watson-running)，本地通常位于相邻目录 `../watson-running`。
- [Running MCP Server](https://github.com/bells/running-mcp-server) 是独立的只读统计服务，本地通常位于 `../running-mcp-server`。
- `bells/running_page` 是 Watson Running 独立迁移前的历史仓库，不是 RunAgent 当前应对接的前端目标。
- 三个项目各自维护 Git 历史和构建。香港用 Docker Compose 同机发布 RunAgent 和 Running MCP，Watson Running 通过 Vercel 独立发布。跨仓库修改需要用户授权。

```text
watson-running
React / TypeScript / maps / charts / RunAgent UI
        |
        | HTTPS REST / SSE
        v
run-agent
Java 21 / Spring Boot / Spring AI
        |
        | MCP Streamable HTTP（回环）
        v
running-mcp-server
公开与私有只读快照
```

## 当前阶段

当前版本是 v0.12（0.12.0-SNAPSHOT），阶段为 Production Readiness，已经实现：

- v0.12 站点聊天和站主会话轮次支持 JSON 与 UTF-8 SSE。启用公开访问后，访客经同源路由使用公开快照。站主通过 Bearer 令牌访问私有快照和独立 SQLite 会话。
- `POST /api/v1/training/stats` 默认关闭。启用后由 RunAgent 调用 Running MCP 查询日期汇总或近似 PB，纯统计由 Java 计算和渲染。站点聊天使用混合路由，明确的统计参数优先走 Java，改写和追问可用结构化模型分类。Java 校验日期、对象和权限后执行查询。
- 赛事查询复用赛历、经核验的成绩与公开来源。精英名单优先核验赛事和届次，保留赛前名单、组别及来源。单次复盘使用已发布活动的数值证据。[集成契约](docs/watson-running-integration.md) · [运维文档](deploy/README.md)。
- 站点引用回答按确定性策略降级：输出截断时保留完整段落并说明，没有可用段落时在剩余请求时间内改为一次普通回答，仍失败返回 502；只有模型主动返回空段落才提示依据不足。伪造引用仍整段丢弃，降级回答同样通过原文校验。Weather 兼容带时区偏移的小时，服务成功却缺少所请求的小时返回 `UNAVAILABLE` 并计入降级。
- 站点引用回答按段落流式输出：解析器从增量 JSON 逐段交付，每段先通过引用校验和原文校验再发 `delta`，`done` 里的 `content` 仍是完整回答。命中原文的段落及其后内容不再渲染，计入 `EXCERPT_BLOCKED`。首字延迟记录在 `runagent.chat.stream.first_delta`。流式生成在最后一段之后等待供应商的收尾帧再取消订阅，以便记录真实的结束原因和 token 用量；没有上报的用量记 `unknown`，不记 0。
- 站点提示按意图组织：`prompts/site-chat-system.txt` 是核心，天气节按需加入，`prompts/site-chat/<intent>.txt` 只放已校验意图的规则，系统提示带 `Initial intent`。追问只在缺少会改变答案的事实时提出，且最多一个。
- 检索由 Java 决定：承接上一句的追问带上上一条用户问题，送给模型的片段是最多 1200 字的完整开头（重排仍只看前 650 字）。规则与分类器都无法归类的问题不检索书籍，承接上一句的追问除外（用上一条问题加本句检索）；分类器不可用时改用 `RAG_UNDETERMINED_SIMILARITY_THRESHOLD`（默认 0.6），追问不用严格阈值。规则无法归类且启用分类器时，书籍检索与分类并行，只有最终路由需要同一份书籍证据时才采用预取结果。
- 站点分类结果经 Java 校验后采用。校验把模型对同一含义的几种写法归一后再判断：非站主意图下全为空的 `activity` 对象、多余的 `trainingAdvice`、赛事需求与意图矛盾（按需求对齐）。访客问自己的记录附带建议、英文裸年份都应被采纳并各自走到正确的主机路径。修改校验前先用 `liveSiteChatEvaluation` 和原始输出确认是主机丢弃还是模型判错。
- 跑者赛果由站点分类器在同一次结构化调用里给出候选，不再单独调用模型；Java 校验后才查证，姓名、赛事和日期短语都要在当前问题里有依据，解析不了或晚于今天的日期直接丢弃。站点分类器关闭时才走独立的赛果识别，启用但失败或超时不补做查证。
- `site-chat-cases.json`（122 条）是站点聊天的行为评测集。规则层和脚本契约层是 `./gradlew evaluation` 的门槛（`siteChatRuleAccuracy`、`siteChatContractAccuracy` 均为 1.0），CI 在 `build` 之后运行它；真实分类器、本机检索和线上探测是三个独立任务，只出报告。契约层的合成天气只认用例里出现的城市名，访客在问句里写的城市被解析坏时这一层会失败。
- 赛历回答是 Markdown 列表，每场赛事的倒计时和日期在首行，开跑时间、报名和来源在子项，覆盖范围与更新时间另起一段；快照超过三天未更新时提示以官网为准。应用上报 `runagent.marathon.calendar.snapshot.age.seconds` 和 `snapshot.file.loaded`，宿主机 `marathon-calendar-sync` 定时器每天发布快照，超期告警为 `RunAgentMarathonCalendarStale`。

- `POST /api/chat`：普通 Chat。
- `GET /api/chat/stream`：UTF-8 SSE Streaming Chat。
- `POST /api/intent`：`RunningIntent` Structured Output。
- `getRunningSummary`：通过配置的本地 `activities.json` 只读统计真实跑步数据；普通与 Streaming Chat 可使用。
- `POST /api/agent`：基于 Spring AI ToolCallingAdvisor 的多步 Tool Calling；新增 `getRecentRuns`、`getPersonalBest`、调用限制、请求超时和执行 trace。
- v0.4 为开发接口 `/api/agent` 加入基于 `conversationId` 的进程内有界 Conversation Memory。网站会话使用 v0.12 的独立链路。详情见 `docs/memory.md`。

- v0.5 新增独立、无状态的 `/api/knowledge/ask`，使用本地书籍、Tika / TextReader、TokenTextSplitter、Ollama Embedding、SimpleVectorStore 和 QuestionAnswerAdvisor；仅 local profile 提供 `/api/knowledge/search`。默认关闭，详情见 `docs/rag.md`。

- v0.6 新增默认关闭的 Spring AI MCP Client、独立同级 Running MCP Server，以及可选第三方 Weather MCP；Streamable HTTP、3+3工具白名单、故障隔离和本地Trace，详见 `docs/mcp.md`。普通启动默认provider=local，启用mcp profile后默认provider=mcp（可由RUNNING_TOOL_PROVIDER显式覆盖）；MCP模式不创建本地RunningTools/RunningDataService，数据路径归Server。

- v0.7 新增 `POST /api/workflows/training-analysis`，使用 LangGraph4j Core 1.8.27 StateGraph，五节点与显式 mode Conditional Edge；复用 local/MCP Running Gateway 和现有 RAG 检索。无状态，Analysis 无 Tools、Memory 或 QuestionAnswerAdvisor。详见 `docs/workflow.md`。

- v0.8 新增独立 `evaluation` / 显式 opt-in `liveEvaluation`、版本化合成 Dataset 与安全报告；Actuator/Micrometer/Prometheus/OpenTelemetry、Agent/Workflow/Node/RAG 业务观测。详见 `docs/evaluation.md`、`docs/observability.md`。

- v0.9 新增 `POST /api/multi-agent/training-advice`，使用有界循环 StateGraph 的 Supervisor / 三个 Specialist / Handoff、能力隔离、压缩报告、失败隔离以及独立 Evaluation / Observation。详见 `docs/multi-agent.md`。

- v0.10 新增任务级 Performance/Cost Governance：模型路由、逐轮调用/输出/软Token预算、真实Usage与UNKNOWN成本、独立Benchmark；详见 `docs/performance.md`。
- v0.11 新增默认关闭的 Failure Classification、单Owner有界Retry、CircuitBreaker、Bulkhead与确定性降级；Workflow独立opt-in官方MemorySaver恢复。详见 `docs/reliability.md`。

站主会话使用独立 SQLite。长期用户 Memory、持久化 Workflow Checkpoint、Workflow Streaming、并行节点及自定义 Agent Loop 仍属后续工作。其他能力按对应模块的当前契约验证。

## 已验证技术基线

- Java 21。
- Gradle Wrapper 9.7.1。
- Spring Boot 4.1.1。
- Spring AI 2.0.1。
- LangGraph4j Core 1.8.27（1.8.x LTS；仅 Graph orchestration）。
- Spring WebFlux / Reactor、Bean Validation、JUnit 5。

使用 Gradle Wrapper，不要引入 Maven 构建或提交本机 Gradle/JDK 文件：

```bash
./gradlew test
./gradlew build
./gradlew bootRun
```

修改版本前必须确认 Spring Boot、Spring AI、Gradle 和 Java 的官方兼容关系，并以实际编译和测试结果为准，不照搬旧版 API 示例。

## 架构边界

请求链路保持简单：

```text
Controller -> RunAgentService -> ChatClient -> LLM
```

- `controller/` 只处理 HTTP、参数校验、响应映射和协议层行为，不直接堆放 Spring AI 调用或未来工具编排。
- `agent/RunAgentService` 集中管理 ChatClient 调用，是后续 Tool Calling 和 Agent Loop 的首选扩展点。
- `model/` 保存明确的请求、响应和跨边界类型，优先使用 Java record 和 enum。
- `prompt/PromptCatalog` 加载 `src/main/resources/prompts/` 下的提示词。不要把大段 Prompt 散落在 Controller 或 Service 方法中。
- `exception/` 提供小而明确的异常和安全的 HTTP 错误响应，不建立庞大的通用基础框架。
- 不要仅为“分层”创建没有真实替换需求的 interface + impl。
- Workflow 入口独立为 `Controller -> TrainingAnalysisWorkflow -> Nodes`；不把既有 Agent 改成 Graph。

## Java 与 Spring AI 约定

- 使用 Java 21 原生能力，DTO 优先 record；不引入 Lombok，除非它解决了明确且反复出现的问题。
- 使用构造器注入，类和方法保持单一职责。
- 所有模型调用失败必须转换为明确的领域异常，不能向客户端返回完整堆栈或供应商响应细节。
- Structured Output 优先使用 Spring AI Java 类型/Schema 映射，例如 `entity(RunningIntent.class)`；不能只依赖“请返回 JSON”的 Prompt。
- 模型输出是不可信输入。映射后仍需验证日期范围、枚举、必填字段和业务约束。
- 用户询问真实个人跑步统计时，必须依赖 Running Tool 的结果；数据不可用时明确说明，不得捏造历史、里程、配速或 PB。
- 真实模型验证是可选 smoke test，单元测试和常规构建不得依赖外部 API、网络或付费调用。

## WebFlux 与 Streaming 约定

- 不在 Netty event loop 上执行阻塞式 `ChatClient.call()`；同步调用继续通过 `boundedElastic` 或后续明确的阻塞边界执行。
- Streaming 保持 Reactor `Flux` 链路，使用 `text/event-stream;charset=UTF-8`。
- 保留客户端取消信号的传播，不在流外创建无法取消的后台任务。
- 流开始后的失败返回安全且稳定的 SSE error event，不泄漏异常详情。
- 当前不增加复杂 Retry 或自定义 Backpressure。以后增加时必须限定次数、超时，并说明幂等性。

## API 与跨仓库契约

- 每个跨仓库 payload 都要在 Java 和 TypeScript 中显式定义并保持对称，禁止以 `Map<String, Object>` 代替稳定契约。
- 生产前端使用 `/api/v1/*`。未版本化的开发接口保持既有行为，端点变更需核对同源转发与客户端兼容。
- `POST /api/v1/chat` 和 `POST /api/v1/conversations/{id}/turns` 的 SSE 事件为 `delta`、`done`、`error`。保留 JSON 兼容、`X-Request-Id` 和终态。站主重试同一轮次复用 `clientTurnId`，完整轮次保存后才能发出 `done`。
- 浏览器跨域策略、服务地址和认证必须显式配置；不要为图方便默认开放任意 Origin。
- 详细边界见 `docs/watson-running-integration.md`。

## Watson Running 数据与隐私边界

- `watson-running` 负责 React/TypeScript UI、地图、图表、统计、历史展示及现有静态数据生成流程。
- RunAgent 负责模型接入、意图路由、证据编排、站主会话、分析与服务端授权。Running MCP Server 按 Host 明确选择的快照返回只读统计。
- 不要把 Java/Spring AI、模型密钥、Memory 或 Agent 业务逻辑复制到前端仓库。
- 本地数据提供方通过 `RUNNING_DATA_PATH` 读取生成快照。生产 MCP 使用隔离的公开和私有只读导出，访客只查询 `scope=PUBLIC`。保持公开失败时的范围隔离。地点回答使用公开聚合。
- 模型可用有限历史解释追问，实际数字以当次工具结果为准。站主私有统计在鉴权后可回看，续聊上下文仅使用占位符。
- 跑步轨迹包含精确位置。原始轨迹、起终点、平台凭据和仓库 Secrets 默认不得发送给浏览器或 LLM。
- 跨仓库任务先检查各相关工作树，分别报告修改、验证和部署结果。历史仓库 `running_page` 仅用于溯源。

## RAG 边界

- RAG 只用于外部非结构化知识，禁止对 `activities.json` 或 Conversation Memory 做 Embedding。
- Chat 使用 OpenAI-compatible gateway；Embedding 使用独立 `RAG_OLLAMA_BASE_URL` / `RAG_EMBEDDING_MODEL`，禁止自动下载模型。
- 每个书籍目录只选一个格式，保留安全来源 metadata。书籍、正文、完整 Chunk 和索引 JSON / manifest 不进入 Git。
- 修改 Embedding 模型、书籍内容或集合后必须 Reindex；加载失败不能伪装 Ready 或回退为模型常识。
- QuestionAnswerAdvisor 只用于 Knowledge QA，不全局加到 Agent。自动测试用自创知识和 fake 模型，不访问真实书籍或 Ollama。

## MCP 边界

- MCP Client 默认关闭；`mcp` profile 配置Running，`weather-mcp`配置公共默认地址并允许WEATHER_MCP_URL覆盖。校验最终生效的连接URL，不单独校验原始环境变量；不要在Java中硬编码公共端点。
- 使用官方2.0.1 Starter/Provider，单一McpToolFilter按配置连接和服务身份白名单，未知默认拒绝；不要手写JSON-RPC或每请求重新发现。
- provider=mcp时不同时注册local Running Tools；不要把RAG做成MCP或Agent Tool。
- Trace保留Host本地，noOp metadata converter加空委托ToolContext；不记录原始请求/结果。SDK错误日志可能含payload，保持关闭。
- Running Server无认证时只能回环绑定并验证Origin，不得公开代理。Weather不能接收历史GPS、路径、Memory或网关密钥。
- 启动时逐连接隔离发现；当前快照需重启恢复，不实现动态Server管理。保留每工具4次/总8次、MCP10s/Agent30s。
- 自动测试不访问公共MCP、真实模型或私有数据；真实验收需单独说明结果及网络限制。

## Workflow 边界

- `TrainingAnalysisWorkflow` 启动 compile 一次，真实 StateGraph / Node / Edge / Conditional Edge；mode 只支持 RUNNING_ONLY、KNOWLEDGE_ONLY、COMBINED，不使用 LLM Router。
- 每次请求独立 State 和 UUID executionId；executedNodes 使用 Appender Channel，其他字段覆盖。State 不等于 Conversation Memory 或 Checkpoint。
- `ValidateInputNode` 使用共享 `RunningDateRange` 校验含首尾最多 366 天；Controller 只做 HTTP 和 Bean Validation。
- Running 节点使用当前 provider；local 复用 RunningDataService，mcp 只通过 McpCatalog 已过滤 callback，不创建本地 service，不重新发现，不手写 JSON-RPC。
- RAG 节点复用 KnowledgeSearchService.retrieveDocuments 和现有 TopK/threshold/索引；不通过 QA Advisor 隐藏检索。关闭、故障或零召回均 fail fast。
- Analysis 使用独立 ChatClient，不注册 Tools、Memory、QA Advisor，并关闭 Spring AI 2.0.1 ToolCallingAdvisor 自动注册。拒绝模型意外的 Tool Call。
- 默认 Workflow 不启用 Saver/Resume；v0.11 可显式启用官方 MemorySaver 与 Java 恢复服务。仍无持久化 Checkpoint、Workflow Retry/并行节点、Weather 或 Multi-Agent 编排、LLM Judge。
- Graph/MCP/LLM 阻塞调用在 boundedElastic 执行，WORKFLOW_TIMEOUT 默认 60s；只是 deadline + best-effort cancellation。每订阅独立的 WorkflowExecutionControl 通过本地 RunnableConfig metadata 传递，节点前后检查统一 deadline/取消标记，即使底层吞掉 interrupt 也不启动后续节点。
- Trace 不复用 AgentExecutionTrace；只记录 workflowExecutionId、node、phase/status、latencyMs。框架 Graph 日志关闭，不能打开后泄露 State、正文或 Prompt。

## Evaluation / Observability 边界

- 普通 test/build 不执行 live、Judge 或私有 golden；evaluation 是 test runtime classpath 上的独立 JavaExec，不打包进应用。
- Committed fixtures 只能是合成数据，固定日期，包含 datasetVersion/checksum。脚本模型结果标 SCRIPTED_MODEL_CONTRACT，不能当真实模型选择质量。
- live 仅 `LIVE_EVALUATION_ENABLED=true` 且显式 AI_GATEWAY_* 时运行；Judge 仅 `EVAL_JUDGE_ENABLED=true`。私有 golden 仅本机检索，不发给 Target/Judge。
- 报告只包含安全 case ID、指标、身份和 reasonCode，不存 Prompt/Answer/Chunk/工具参数/结果。无标签为 UNJUDGED；Precision@K 分母固定 K；重复 Tool/文档必须正确处理。
- SDK模型请求默认零自动重试（spring.ai.openai.max-retries=0），避免隐藏重试消耗Agent/Workflow/Multi-Agent deadline。
- 内置 AI 观测优先；自定义统一 runagent.*，executionId/conversationId/queryId/问题/地点/书页/参数不得作 Meter tag。Tool count 是每请求一次最终值，不是每次 Tool value=1。
- 默认网络 Trace/OTLP Metrics/Logs export 关闭；observability profile 的 Management 仍只绑定127.0.0.1，白名单 health/info/metrics/prometheus。
- 必须保留敏感采集 false 配置、PrivacySafeVectorStoreConvention 和先于 tracing group 的 AiObservationErrorSanitizer；log flags 不能防止 query 属性或 exception event 泄露。
- Analysis 独立 ChatClient 注入 registry，仍无 Tools/Memory/QA Advisor；索引只增加 registry/convention，不改变 fingerprint 或要求 Reindex。
- 真实供应商/Jaeger/Prometheus 未运行时明确说明；不以 Context 或 Bean 存在代替端到端验收。线上 Multi-Agent 不接入 Judge。

## Multi-Agent 边界

- 独立无状态 endpoint，没有 conversationId、ChatMemory、persistent checkpoint 或跨请求 shared state。
- Supervisor routing / synthesis 独立 ChatClient，没有 tools、RAG Advisor 或 Memory；record/enum Structured Output 之后再次验证。
- Running 只接收 Running tools，local/MCP 遵循当前 provider，禁止 Host local fallback。Weather 只接收 weather 连接三项工具。Knowledge 显式 retrieval + 独立无 tools 模型。
- 每个 Specialist 只接收原问题、自己的子任务和所需 hints/evidence。其他报告只提供给 Supervisor。显式日期/地点优先，并在相应工具参数边界约束。
- Specialist 固定 edge 返回 Supervisor，不能直接 peer handoff。每个 Specialist 最多尝试一次，失败也标 completed；默认 maxDelegations=3，范围1–3。
- 达到预算或耗尽可选能力后跳过 Router LLM；至少一个 SUCCESS 才能 synthesis。全部失败返回 MULTI_AGENT_INSUFFICIENT_EVIDENCE。
- State 只保存 bounded reports，默认2500字符。Raw Running/MCP/Weather JSON、RAG Documents、Prompt 与 ToolContext 不进入 State、HTTP 或 telemetry。
- Deadline/cancel control 通过本地 RunnableConfig metadata 传递，模型和工具前后检查；timeout 是 best effort，取消后不能启动下一 Agent。
- Weather Server 的 structuredContent 由 StructuredWeatherToolCallback 保留；复用官方 Provider/Filter 接受的 schema 与 SDK client，一次类型化 CallToolRequest、空 metadata，旧 content 格式仍兼容。禁止退回只取 content 导致坐标证据丢失。
- Specialist trace 独立于 AgentExecutionTrace。MCP 仍使用 noOp converter 和空委托上下文，本地 MethodToolCallback 只接收固定非空 marker。
- runagent.multi_agent / specialist 使用固定低基数 outcome/specialist，executionId 仅 high-cardinality；delegations 每请求最终记录一次。
- Offline Evaluation 标 SCRIPTED_MULTI_AGENT_CONTRACT，使用合成数据、真实循环 Graph 和隔离 clients。不能据此声称真实 Supervisor 质量。
- 默认没有 retry；v0.11 opt-in ReliabilityExecutor 可对依赖做有限 retry。仍无并行 Specialist、peer-to-peer network、动态 Agent、Multi-Agent Memory 或在线 Judge。

## v0.10 Performance Governance

- Performance governance applies primarily to multi-agent execution; other API model semantics remain unchanged.
- Performance optimization must be measured against the same evaluation dataset. Do not trade quality for lower latency without reporting the regression.
- Model names come only from trusted configuration. All tiers use the existing OpenAI-compatible gateway; no multi-provider routing.
- BASELINE is default and uses DEFAULT plus existing context bounds. Both modes enforce the new absolute output/call safety guards. OPTIMIZED stage/context limits are experimental, not universal best values.
- Stage reasoning effort is optional trusted configuration, OPTIMIZED only and PROVIDER_DEFAULT by default. Never mutate shared model options or disable reasoning globally; verify gateway support and distinguish requested effort from actual reasoning usage.
- Unknown usage is UNKNOWN, never zero. Unknown price produces UNKNOWN cost. Ambiguous normalized zero completion without explicit native usage is UNKNOWN.
- Execution budget is task-wide and never resets on handoff. Reuse MultiAgentExecutionControl deadline and existing delegation limit.
- Model-call budget must count internal ToolCallingAdvisor model calls. One final synthesis call is reserved.
- Install/clear ExecutionScope in each graph node via local RunnableConfig metadata. Never send budgets to MCP or retain executions in a global map.
- No parallel Agent execution in v0.10. No hidden provider retry. No sensitive prompt/tool/report content in performance telemetry.
- PerformanceSnapshot is internal; do not add model/tokens/cost to MultiAgentResponse. Metric tags use fixed stage/tier/status/reason only.
- performanceBenchmark is offline SYNTHETIC_CONTRACT; livePerformanceBenchmark requires its own explicit flag and explicit AI_GATEWAY_* environment. Neither belongs to test/build.
- Both benchmark types use committed synthetic Running/RAG/Weather and the same versioned seven multi-agent cases. Never load private local config/data/index for benchmark.
- Report quality, latency, actual calls, usage/cost completeness together. A passing scripted contract does not prove real-model answer quality or a performance gain.

## 配置与安全

- 模型通过 Spring AI OpenAI Chat 客户端连接 OpenAI 兼容端点；`AI_GATEWAY_BASE_URL`、`AI_GATEWAY_API_KEY`、`AI_GATEWAY_MODEL` 在启动时选择 DeepSeek、OpenRouter 或本地 Ollama。旧 `DEEPSEEK_*` 和本地 profile 中 `spring.ai.deepseek.*` 仅作为过渡回退。
- API Key、Authorization Header、平台密码、refresh token、真实个人数据不得出现在源码、测试、日志、README、提交记录或命令输出中。
- `application-local.yml`、`.env*` 等本地配置必须保持忽略；示例文件只能使用占位符或环境变量引用。
- 日志可以记录请求类型、长度、耗时、状态和非敏感标识，不记录完整用户消息、模型密钥或原始轨迹。

## 测试与验证

- 修改业务代码至少运行 `./gradlew test`。
- 修改依赖、配置、启动流程或打包行为运行 `./gradlew build`。
- Controller 测试覆盖校验、状态码和安全错误体；Service 测试使用 stub/mock ChatModel，不调用真实模型 API。
- Streaming 修改需测试正常片段、错误事件和取消/结束行为；自动测试无法证明真实供应商流式语义时要明确说明。
- 只修改 Markdown 等文档时至少运行 `git diff --check`。
- 修改 `deploy/` 下的脚本或告警规则时运行 `deploy/test/` 中对应的脚本，并用 `promtool test rules` 验证规则；没有 promtool 时明确说明未验证。
- 修改赛历回答格式时同时核对前端渲染：`watson-running` 用 react-markdown 渲染，列表后紧跟的段落必须空一行。
- 不得用“Context 能启动”代替真实的 API、SSE 或供应商兼容性验证结论。

## Git 与交付

- 开始修改前检查 `git status --short --branch`，保留用户现有改动。
- 不使用 `git reset --hard`、`git checkout --` 等破坏性命令清理工作树。
- 提交前只暂存本任务文件，检查 working tree、staged diff 和 `git diff --cached --check`。
- 用户说“提交代码”时，重跑相关检查、创建本地提交并报告 commit hash。
- 除非用户明确要求，不要 push、打 tag、创建 release 或修改 `watson-running`。

## Roadmap 扩展顺序

```text
v0.3 Agent Loop
v0.4 Memory
v0.5 RAG
v0.6 MCP
v0.7 Workflow / LangGraph4j
v0.8 Evaluation / Observability
v0.9 Multi-Agent
v0.10 Performance / Cost Governance
v0.11 Reliability / Failure Governance
v0.12 Production Readiness (current)
```

每一阶段都应先确认学习目标和最小可验证闭环，再增加依赖与抽象。


## v0.11 Reliability / Failure Governance

- Reliability is opt-in by default (`RELIABILITY_ENABLED=false`); protect Multi-Agent model/MCP attempts without globally changing Chat/Streaming/Intent/Agent semantics.
- Exactly one application retry owner: programmatic ReliabilityExecutor. `spring.ai.openai.max-retries` stays 0. No retry annotations/AOP or additional TimeLimiter.
- Retries consume the same execution deadline and ExecutionBudget. Every actual LLM retry consumes another model-call slot, including internal ToolCallingAdvisor rounds. Preserve the final Synthesis call.
- Failed calls without returned usage/cost remain UNKNOWN, never zero. Circuit/Bulkhead rejections do not reserve model calls.
- Retry-safe tools must be explicitly classified by accepted dependency + original name. Current Running/Weather three tools each are read-only; unknown/null/new tools are not retry-safe. No Host local fallback in MCP mode.
- Typed exception/status/cause classification only, never exception-message parsing. Unknown is not retryable; RAG does not retry by default.
- Circuit breakers are dependency-scoped across requests, never execution-scoped. Ignore input/output/budget/cancel/task-deadline failures. Bulkheads use semaphores and fail fast. Backoff never holds permits.
- Fallback decisions are deterministic Java policy, not extra LLM calls. Partial successful evidence may degrade; missing evidence must never be invented. Supervisor Route and Synthesis remain critical; never concatenate private reports as fallback.
- Checkpoint is independently opt-in (`RELIABILITY_CHECKPOINT_ENABLED=false`). Official LangGraph4j MemorySaver; threadId=workflow executionId. No public resume endpoint or persistent Multi-Agent checkpoint.
- Checkpoint excludes question/prompt/raw RAG/raw Running JSON/GPS/tool context/answer/exception. Keep only mode/dates/safe RunningSummary/executedNodes/analysisStatus plus executionId. Sensitive ephemeral context is capped64 sessions,30min idle expiry, explicit forget, JVM-only.
- Resume must not re-execute checkpoint-completed nodes; a new explicit resume invocation gets one new deadline. Checkpoint does not replace idempotency. No write tools/durable idempotency store in this version.
- No prompt/tool/evidence/exception-body content enters reliability telemetry. Metric tags are fixed dependency/category/outcome/action/phase; IDs remain high-cardinality only in existing spans/logs.
- Fault injection belongs in test sources. `reliabilityVerification` is offline JavaExec, independent of test/build; no real-provider rate-limit/timeout injection. Isolate registries per verification case.
- Use the same seven synthetic Multi-Agent cases for enabled/disabled quality and model-call regression. Scripted passing does not prove real-model quality or latency gain.
