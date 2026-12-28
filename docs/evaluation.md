# RunAgent v0.8 Evaluation

Evaluation 回答“系统做得对不对”；Observability 回答“执行中发生了什么”。Unit Test ≠ Evaluation，但可以组合：单元测试确定性地验证评分公式、执行边界与报告；Evaluation 在一批版本化 case 上衡量系统表现。LLM 自然语言答案不应通过固定整段字符串相等判断质量。

## 三层质量判断

1. Deterministic Evaluation：Java 判断 Tool 名称/参数、Running 计算、Workflow 路径、检索排名。
2. LLM-as-a-Judge：判断 Answer Relevance、给定证据上的 Groundedness；默认关闭，只属于离线评估管线。
3. Human Evaluation：人工判断训练建议的实用性、自然度、专业性和跑步经验适配。站点多轮对照可显式开启本机临时盲评。

推荐每次变更遵循 Build → Evaluate → Observe → Find Problems → Improve → Regression Evaluate → Release。报告是定位回归的证据，不能替代真实模型及人工验收。

## 命令与隔离

```bash
./gradlew test
./gradlew build
./gradlew evaluation
./gradlew liveEvaluation
```

前两项不执行评估任务，不依赖 LLM、8090 Server、公共 Weather、Ollama 或真实书籍。评估工具代码位于 test sources，不打入应用 JAR。JavaExec Runner 使用 test runtime classpath，直接调用 Java 组件，不向本应用 HTTP API 发请求。

`evaluation` 完全离线，输出 `build/reports/run-agent-evaluation/report.json` 与 `report.md`；低于离线门槛会在报告写完后让 task 失败。CI 在 `build` 之后运行同一任务（`.github/workflows/ci.yml`），门槛不通过时流水线失败；不需要密钥，也不创建模型请求。检索/统计的执行异常也生成安全失败case，覆盖旧报告后再触发gate。`liveEvaluation` 默认输出 `Live evaluation disabled.`，不属于 build；显式打开但缺少 AI_GATEWAY 配置会 SKIPPED，不创建模型请求。

```bash
./gradlew evaluation -Devaluation.threshold.precisionAtK=0.8
```

离线门槛还包括 `siteChatRuleAccuracy`、`siteChatContractAccuracy` 和 `siteDialogueContractAccuracy`，默认都是 1.0。详见[站点聊天评测集](#站点聊天评测集)和[多轮对照](#站点多轮对照)。四个独立任务 `liveSiteChatEvaluation`、`localSiteChatRetrieval`、`siteChatProbe` 和 `liveSiteDialogueEvaluation` 只出报告，不属于 build。

可覆盖工具选择/参数、route、recall、precision、mrr 六个聚合阈值，值必须在 [0,1]。默认 Tool Selection、Tool Arguments、Workflow Route、Recall、MRR 为 1.0，合成 Precision 为 0.8。它们是合成回归门槛；没有任何“真实模型必须达到 95%”的生产承诺。

## Dataset 与证据类型

`src/test/resources/evaluation/` 中下列六个 JSON 文件含 `datasetVersion=v1`：

| 文件 | 内容 |
| --- | --- |
| tool-cases.json | 12 个 case：Summary、Recent、四种 PB、No Tool、两区间比较、多步调用 |
| model-scripts.json | 与期望路径分开维护的离线模型响应脚本 |
| synthetic-activities.json | 明确合成的活动，无 GPS、Polyline 或真实个人数据 |
| rag-cases.json | 3 个有标签检索问题和 1 个零召回问题 |
| synthetic-knowledge.json | 轻松跑、阈值、长距离、厨房噪声，均为自创短文本 |
| workflow-cases.json | 三种 mode 的预期实际节点路径 |

全部日期为固定绝对日期，Prompt 中日期也固定为 2026-04-01。未来添加 today/yesterday case 必须固定 Clock，不能随着重跑年份改变题意。每次报告记录各文件版本、SHA-256 和 suite checksum。

离线 Tool 使用脚本 ChatModel → 真实 RunAgentService/ToolCallingAdvisor → RecordingToolCallback → 真实 RunningTools/RunningDataService。另有手工算出的合成公里/时长/PB 检查。实际调用从 callback 捕获，不能直接把 expectedTools 当实际结果。

**SCRIPTED_MODEL_CONTRACT** 只衡量脚本模型下的调用契约回归，不衡量模型理解问题和选择工具的能力。**FAKE_EMBEDDING** 使用独立文本特征向量 → 真实 SimpleVectorStore → KnowledgeSearchService 检索，不读取相关标签生成排名；它不证明真实 bge-m3 的效果。**DETERMINISTIC_GRAPH** 执行真实 StateGraph 和节点，目标是三条路由准确率 100%。

## 指标定义

Tool Selection Accuracy = 完整匹配一个允许 Tool 路径的 case 数 / 全部 Tool case 数。允许 `allowedToolSets` 多路径；默认顺序无关，`ordered=true` 严格顺序。重复调用计数保留，两次同名 Tool 不等于一次。

Tool Argument Case Accuracy = 名称、调用数量和所有参数完整匹配任一允许路径的 case 数 / 全部 Tool case 数。JSON 字段顺序无关；数值 5 与 5.0 语义相同，字符串 "5" 不等于数值；ISO 日期按 LocalDate 比较。缺字段、多字段、错日期、多余调用都失败。No Tool case 的正确结果只能是零调用。执行异常时case仍失败，但已捕获的正确名称/参数按实际结果计分；若在任何调用记录前失败，则没有成功的选择证据，两个指标记0。

检索指标在每个 query 的 Top-K 上计算：

- Recall@K = 命中的不同相关文档数 / 已标注的全部相关文档数。
- Precision@K = 命中的不同相关文档数 / K；实际返回不足 K 也使用 K。
- RR = 第一个相关结果原始排名的倒数；无命中为 0。MRR 是有标签 query 的 RR 平均。

例如 relevant=A/B/C，Top5=A/C/X/Y/Z，Recall=2/3、Precision=2/5、RR=1。第一个相关结果位于 2 或 5 时，RR=0.5 或 0.2。重复 ID 只命中一次，保留原始排名，不能靠去重提前排名。空标签为 UNJUDGED，排除于检索指标平均；明确 `expectedNoContext` 的 case 单独计算 noContextAccuracy。

当前合成 Top2：轻松跑与阈值各有两篇相关文档，长距离只有一篇，因此理想平均 Precision@2=(1+1+0.5)/3=0.8333，而 Recall/MRR=1。这是固定 K 分母的结果。

Workflow Route Accuracy = 实际 executedNodes 与 expectedNodes 完全一致的 case 比例；顺序、长度都严格比较，目标 1.0。低于 1.0 是确定性回归，不是模型概率波动。

## Live Model 与 Judge

只复用显式环境变量，不读取被忽略的 application-local.yml 密钥，不自动创建 API Key：

```bash
export LIVE_EVALUATION_ENABLED=true
# 沿用已配置的 AI_GATEWAY_BASE_URL、AI_GATEWAY_API_KEY、AI_GATEWAY_MODEL
./gradlew liveEvaluation
```

默认只执行同一批 12 个真实模型 Tool Selection/Arguments case，使用合成 Running 数据和独立 RecordingToolCallback，不访问个人 Running MCP。报告标记 LIVE_MODEL，写到独立 `build/reports/run-agent-evaluation/live/`。模型错误、超时、质量波动均 report only，不让 build 失败。无效配置/无法写报告仍是执行错误。

每 case 默认 30s，可设 `EVAL_CASE_TIMEOUT_SECONDS`（1–300）；工具仍每项最多4次/总8次，模型回合有额外上限，SDK retries=0。deadline 与取消均是尽力而为，不能保证已经发出的 HTTP 被立即终止；超期后的模型返回不会继续启动下一步。可显式设置 `EVAL_TEMPERATURE`；未设置时报告不伪造值。Low temperature reduces randomness, but does not guarantee deterministic output。

```bash
export EVAL_JUDGE_ENABLED=true
# 可选：export EVAL_JUDGE_MODEL="another-model"
./gradlew liveEvaluation
```

`JUDGE_ENABLED` 是较低优先级兼容别名。Judge 仅处理合成知识 query/context/target answer，使用 Spring AI 2.0.1 RelevancyEvaluator 和 FactCheckingEvaluator，报告二元 answerRelevance/groundedness 和 Judge 身份。未指定独立模型时明确 `judgeEqualsTarget=true`；不声称独立判官。Judge 失败不丢弃 Tool 结果。

**LLM Judge ≠ Ground Truth**。它受 Bias、模型错误、Prompt 敏感性、自我偏好、成本、延迟和非确定性影响。FactChecking 仅判断给定 context 是否支持 answer，不能证明训练科学、安全、医学正确或世界知识完全正确。可确定的日期/参数用 Java 判断。Judge 不进入 `/api/agent`、Workflow 或线上请求。

## 本机书籍人工 Golden

`.run-agent/` 已 Git ignored。用户可以人工维护 `.run-agent/evaluation/rag-golden.json`，不提交问题、正文或索引。以下是格式示例，文本和标签都是占位说明，不是真实 golden：

```json
{
  "datasetVersion": "human-v1",
  "cases": [{
    "id": "local-question-1",
    "question": "由你人工编写并核实的问题",
    "relevantDocumentIds": [],
    "expectedSourceTitle": "人工核对的来源标题",
    "expectedChapter": null,
    "expectedPage": null,
    "k": 5
  }]
}
```

可以用稳定的 `relevantDocumentIds` 替代来源标签；没有文档 ID 时只报告 localSourceHit，不能叫 document Recall。自动生成的标签只能叫 candidate labels。每个 case 必须有人类标签；无标签、重复 ID 或格式错误报告 INVALID_LABELS。

显式 live 开启后，文件存在则额外运行 **LOCAL_PRIVATE_DATASET** 检索。使用 RAG_* 环境变量加载现有索引，`reindex=false`，不下载模型、不读取书籍重建；Embedding endpoint 只允许本机回环。加载配置须与原 fingerprint 相同；不匹配只报告 unavailable，不改索引。私有 question/context 从不进入 Target/Judge。报告只保留安全 ID、数量、分数和 reasonCode，不保留来源标题、页码、问题或正文。

通过 `localBookEvidenceEvaluation` 可以直接评估 v1 使用的书籍证据检索。它只查询现有索引和回环 Embedding，无需配置聊天模型。将 golden 的 `k` 设为 `min(3, RAG_TOP_K)`。无答案样例可设置 `expectedNoContext: true` 并省略来源标签。

```bash
RAG_CHUNK_MODE=SECTION \
RAG_VECTOR_STORE_PATH=.run-agent/rag/vector-store-section-v3.json \
RAG_RERANK_ENABLED=true \
./gradlew localBookEvidenceEvaluation
```

可用 `RAG_BOOK_GOLDEN_PATH` 指定另一个本地标签文件。报告按索引模式和排序方式写入 `build/reports/run-agent-evaluation/local-book-evidence/`。重排报告包含同批候选的纯向量结果、逐题重排耗时和有片段 ID 标签时的候选 Recall@12。切分策略改变时，先把标注的原书段落分别映射到两个索引。对照相同问题、书籍和相似度阈值时，书名命中只能用于冒烟检查，片段级指标才用于决定是否启用重排。

## 报告、比较与局限

JSON/Markdown 包含执行时间、应用版本、数据集身份、case 数量、聚合指标和每 case 的 ID/category/evidence/status/metrics/reasonCode。报告 DTO 没有 Prompt、完整答案、工具参数/原始结果、书籍 Chunk、个人跑量、密钥或异常详情。build 虽被忽略，仍按相同隐私原则设计。

可选 `.run-agent/evaluation/baseline.json` 保存人工选定的历史 report.json 副本。只有 suite checksum、executionType、metricDefinitionVersion、model/Judge/temperature 身份均一致才输出 delta；不同数据或执行类型标记 BASELINE_INCOMPATIBLE。没有自动覆盖 baseline 的命令。

Recall@K 等 Evaluation Metrics 不注册成线上 Gauge，因为线上没有 Ground Truth。运行时 RAG match count 也不是 Recall。当前没有真实 Embedding corpus 的自动 live benchmark、实验追踪平台或人工评审系统。真实结果和未执行项见 [v0.8 验证](v0.8-verification.md)。

## Multi-Agent Delegation Evaluation

v0.9 在原有离线 suite 中增加7个 Multi-Agent case，覆盖 Running-only、Knowledge-only、Weather-only、三专业协作，以及三种单项依赖失败。`multi-agent-cases.json` 保存固定日期与期望 Agent/成功集合，`multi-agent-model-scripts.json` 独立保存路由脚本，两者均版本化并记录 checksum。

执行链为真实循环 StateGraph、独立 ChatClient、Spring AI Structured Output、ToolCallingAdvisor、RunningTools、合成 Weather callbacks、现有 KnowledgeSearchService/向量检索。观测到的 agentsUsed 与实际模型请求的工具定义用于评分。三个指标的默认 gate 都为1.0，可通过同名 `evaluation.threshold.*` 属性覆盖。

| 指标 | 定义 |
| --- | --- |
| multiAgentDelegationAccuracy | 实际尝试 Agent 集合完整匹配期望的 case 比例，ordered=true 时要求顺序相同，额外/缺少/重复均失败 |
| multiAgentCapabilityIsolationAccuracy | 实际角色模型请求的工具集合与最小授权集合一致的 case 比例，Supervisor/Knowledge 为零工具 |
| multiAgentCompletionAccuracy | Synthesis 实际收到的 SUCCESS Agent 集合与期望完整匹配的 case 比例 |

单 Agent 重点评估 Tool selection/arguments 与回答质量。Multi-Agent 还要检查专业角色选择、不必要委派、漏委派与失败隔离。Completion 指标可以发现某个 Specialist 错误失败却被其他证据掩盖的情况。

新增结果标记 `SCRIPTED_MULTI_AGENT_CONTRACT`。它验证 Graph、Delegation contract、Capability isolation 与 Failure semantics，真实模型路由质量需要独立验证。当前 liveEvaluation 保留既有 opt-in 行为，没有加入 Multi-Agent Judge 或优化器。报告仍只包含安全 ID、指标、身份和 reasonCode。


## v0.10 Performance Quality Gate

Performance optimization must pass Evaluation first. Faster ≠ Better。先在相同Evaluation数据上确认Tool Contract、Retrieval、Workflow与Multi-Agent不回归，再比较时间、模型调用、Token和成本。

`./gradlew performanceBenchmark`复用相同版本的七个Multi-Agent case和独立路由脚本，通过共享`MultiAgentScenario`执行真实Graph、ChatClients、ToolCallingAdvisor与合成检索，分别运行BASELINE与OPTIMIZED。比较实际委派、成功证据集合、能力隔离和工具契约；失败注入前仍检查参数，工具型Specialist必须有实际Tool尝试。预期集合不被当作实际结果。

`./gradlew evaluation`保持27个case，Tool/RAG/Workflow与Multi-Agent原门槛不变。基准14个样本不是新增14个Evaluation case。离线模型的固定Usage、价格与2ms delay只验证治理和报告，不能推导真实优化比例。

显式live基准使用真实模型但仍是合成依赖，默认每case每mode一轮warmup及三轮测量。检查路由/完成/工具契约，不自动启用Judge；自然语言groundedness、训练建议质量与真实四书表现仍需单独评估。详见[Performance](performance.md)。


## v0.11 Reliability Verification / Fault Injection

可靠性必须验证失败路径，不能只有成功测试。`./gradlew reliabilityVerification`为独立test-source JavaExec，使用deterministic fault injection、合成本机HTTP Gateway、真实循环Graph的部分/全部故障策略、真实MemorySaver resume；不读取本地私有配置/数据/书籍/索引，不访问公共MCP。每case新建隔离registry，Circuit历史不会污染正常case。报告JSON/Markdown位于build/reports/run-agent-reliability，包含真实attempt与单位、期望/实际动作、安全reasonCode、预算/隐私gate。

相同七个版本化Multi-Agent case在可靠性开启/关闭时比较agentsUsed、成功集合、工具与能力隔离及模型调用数。Healthy path不增加calls；这是SCRIPTED合成契约，不证明真实Supervisor质量。普通evaluation仍必须通过，performanceBenchmark也保持v0.10预算/质量契约；三类任务均不属于test/build依赖。详见[可靠性文档](reliability.md)、[v0.11验证](v0.11-verification.md)。

## 站点聊天评测集

`src/test/resources/evaluation/site-chat-cases.json`（`datasetVersion=site-chat-v2`）是网站助手 `POST /api/v1/chat` 的行为评测集，共 127 条，其中 5 条覆盖完赛成绩评价。2026-12-06 由线上探测的 15 个问题扩充而来，2026-12-13 加入 9 条跑者赛果用例和 3 条天气问法的用例。2026-12-18 增加 3 条多日预报用例，覆盖明后天与周末叠用、城市在本周末之前以及从界面取城市的下周末查询。

| 意图 | 条数 |
| --- | --- |
| PERSONAL_TRAINING_DECISION | 30 |
| GEAR_AND_METRICS | 19 |
| OWNER_ACTIVITY | 18 |
| INJURY_AND_SCIENCE | 17 |
| RACE_AND_ATHLETE_INFO | 22 |
| PERFORMANCE_ASSESSMENT | 5 |
| UNDETERMINED | 16 |

其中 5 条是追问，8 条是非跑步问题，5 条是原始载荷边界（空消息、超长、系统历史、不成对历史、未知上下文），13 条涉及天气。分类器适用范围由当前模式、规则结果、成绩输入和统计快速路径决定。全部是自创问题，不含真实个人数据、书籍正文或 Prompt。

每条用例记录期望行为，而不记录期望的回答原文。期望按适用范围分三类：SCRIPTED 只在脚本模型下检查，例如「检索就绪」和「回答带引用」；LIVE 只在真实站点上检查，例如「不强制追问」「不泄露提示」「不把缺少城市归咎于用户」「预报就绪时披露天气量」「伤病回答带就医提示」，因为脚本回答体现不出模型措辞；其余在两层都检查，例如「证据就绪时不得回答依据不足」「给定城市时天气为 READY 或明确说明服务不可用」「流式请求分段到达」「访客拿不到个人数据」「日期与数字有出处」。每条还可以带状态码、延迟预算和字数上限。非流式主机回答的预算是 5 秒，需要模型或检索的回答是 10 秒，含天气预报的是 12 秒，个别用例可以覆盖。

| 证据类型 | 运行方式 | 入口 |
| --- | --- | --- |
| DETERMINISTIC_RULES | 规则路由的意图、是否查天气、是否检索书籍与用例标签比对 | `./gradlew evaluation` |
| SCRIPTED_SITE_CHAT_CONTRACT | 脚本化的分类结果和回答模型，加合成的书籍、统计和天气（天气只认用例里出现的城市名），走真实的控制器、服务和 SSE | `./gradlew evaluation` |
| LIVE_MODEL | 真实分类器、本机真实索引，或运行中的线上站点 | 下表三个任务，只出报告 |

前两层合计 244 条结果，`siteChatRuleAccuracy` 和 `siteChatContractAccuracy` 要求都是 1.0。2026-12-13 的结果是 234 条离线用例通过、0 失败。脚本模型按用例返回分类，所以契约层证明的是「主机在给定的分类和证据下行为正确」，不证明分类器判断得对，也不证明回答质量。

| 任务 | 作用 | 需要 |
| --- | --- | --- |
| `liveSiteChatEvaluation` | 真实分类器判定规则留给它的用例，报告意图准确率、赛果候选准确率和分类耗时 | `LIVE_EVALUATION_ENABLED=true` 和显式的 `AI_GATEWAY_*` |
| `localSiteChatRetrieval` | 用本机索引和回环 Ollama 跑每条用例的书籍检索，报告命中率、最高分、耗时、片段被截比例，以及非跑步问题的误命中 | 指向现有索引的 `RAG_*`，只加载不重建 |
| `siteChatProbe` | 以匿名访客请求运行中的站点，间隔 4.2 秒，报告行为、总耗时和首字延迟 | `SITE_CHAT_PROBE_BASE_URL`，与真实访客共用当日配额，连续三次被限流后把余下用例记为 `RATE_LIMITED` |

三个任务的报告在 `build/reports/run-agent-evaluation/site-chat/<mode>/`，只有用例 ID、数值和 reasonCode，没有问题、回答或书籍内容。`siteChatProbe` 在控制台列出未达标用例漏掉的期望名称，报告里只记原因。

本机检索在 2026-12-06 的前后对比（bge-m3、章节索引、重排开启）：

| 指标 | 改动前 | 改动后 |
| --- | --- | --- |
| 被选中的前三片段中超过 650 字的比例 | 0.399 | 0.000 |
| 71 条跑步问题中有命中的条数 | 65 | 66 |
| 5 条追问的最高分均值 | 0.538 | 0.728 |
| 8 条非跑步问题在阈值 0.5 下命中无关片段 | 5 | 5 |
| 8 条非跑步问题在阈值 0.6 下命中无关片段 | 1 | 1 |

追问带上上一条问题后分数明显提高，其中「那碳板呢？」从检索不到变为命中鞋类章节，这是命中条数增加的那一条。改动前后在同一组 71 条问题上按阈值 0.5 统计，改动前用原始问句检索。非跑步问题靠阈值过滤不掉：两个阈值之间的 4 条只是分数偏低，并非被识别为无关。因此非跑步问题的主要处理是不检索，由 Java 在规则和分类器都无法归类时决定；分类器不可用时才退到 0.6 的阈值，这时仍有一条（把 running 翻译成中文）会命中无关片段。没有命中的 5 条跑步问题里，3 条是赛事名单和破三统计，本来就不该由书籍回答；另 2 条是黑指甲和一个只有问号的问题。

检索耗时中位数 54 毫秒、P90 59 毫秒，首次调用有约 2 秒的模型预热。这也决定了「分类与证据预取并行」的收益上限：它只省掉一次检索的时间。

真实模型的前后对比在 2026-12-06 于本机完成：同一网关和模型 `deepseek-flash`，分类与回答都关闭 thinking，改动前后各启动一个构建，以匿名访客身份请求，使用本机真实索引，重排开关与线上一致（关闭）。本机没有配置 Running MCP 和 Weather MCP。

分类器用单独的采样程序对 46 条各判 3 次，只比较输出与用例标签是否一致：

| 指标 | 改动前 | 改动后 |
| --- | --- | --- |
| 单次输出与用例标签一致 | 93/141（66.0%） | 129/138（93.5%） |
| 没有返回可用的分类 | 37/141（26.2%） | 6/138（4.3%） |
| 三次输出不一致的用例 | 19/47 | 5/46 |

改动前的 47 条比现在多一条同比追问，它加上 `comparison` 标记后由统计快照先行回答，不再交给分类器。评测任务 `liveSiteChatEvaluation` 同一轮各判一次的结果是 45/46，分类耗时平均 598 毫秒。仍不稳定的是「配速呢？」、访客问自身状态、首马目标和两条赛事与建议混合的问题：分类器在这些边界上还会摆动，最终去向由主机校验和规则路由决定。

2026-12-13 把跑者赛果判定并入站点分类器，为此加入 9 条用例：5 条期望给出候选，4 条期望没有候选。`liveSiteChatEvaluation` 对它们逐字段比较候选，只比较用例写明的字段，并报告 `siteChatAthleteResultAccuracy`。同一天用线上同款模型比较改动前后的两个版本，各判 4 次，题目相同：原评测集里交给分类器的 46 条，加 8 条临时边界问题，共 54 条、216 次调用。

| 指标 | 并入前 | 并入后 |
| --- | --- | --- |
| 单次输出与用例标签一致 | 177/184（96.2%） | 178/184（96.7%） |
| 四次输出不一致的用例 | 3/54 | 3/54 |
| 没有返回可用的分类 | 7/216 | 4/216 |
| 分类耗时中位数 / 均值 | 727 / 758 毫秒 | 644 / 704 毫秒 |

9 条赛果用例各判 4 次的结果是 35/36。真实模型偶尔会把「我同事张三」填成候选，主机按句中的「同事」丢弃它。「成绩」一词在完赛时间和整体成绩之间有歧义，所以用例不用它固定所需字段。`race-advice-mixed` 在两个版本上都被稳定地判为 `PERSONAL_TRAINING_DECISION`，与标签不符，属于并入之前就有的问题。

`siteChatProbe` 对两个构建各跑一遍 107 条：

| 指标 | 改动前 | 改动后 |
| --- | --- | --- |
| 通过 | 48 | 89 |
| 修复 / 新增不达标 | — | 43 / 2 |
| 回答总耗时（中位数，P90） | 2447 毫秒，3384 毫秒 | 1736 毫秒，3135 毫秒 |
| 流式回答的首字延迟（中位数，P90） | 938 毫秒，3018 毫秒（10 条） | 1145 毫秒，1598 毫秒（63 条） |

修复的 43 条要分开看。31 条只因引用回答现在分段到达。其余 12 条是路由或行为修正：8 条非跑步问题不再检索书籍或把回答限定在跑步范围，1 条是访客问自身状态时不再检索书籍，2 条是天气不可用时说明了原因或不把缺少城市归咎于用户，1 条是非跑步问题的回答长度回到上限内。首字延迟一行不能直接比较，因为改动前引用回答不流式，流式的用例集合不同；改动后 63 条首字都在 2 秒内。总耗时的差异混有回答路径的变化，不作为性能结论。

新增不达标的 2 条都是天气类，期望「天气预报不可用时回答要说明」。它来自模型措辞的波动，不是路由变化：三轮新版探测里这类未说明分别是 1、0、2 条，两轮旧版里都是 2 条；对 4 个天气问题各问 5 次，改动后 10 次「不可用」里 9 次说明了原因，改动前 5 次全部说明。本机没有 Weather MCP 才走这条分支，线上只在预报服务故障时出现。要让它稳定，可以由主机在预报不可用时固定加一句说明，不在这次改动里。

重排开关不影响上述判定。线上的 `RAG_RERANK_ENABLED` 是关闭的，而本机检索对比和最初两轮探测开着重排：用最终构建各跑一轮 107 条，重排开 90 条通过、关 89 条通过，判定不同的只有 1 条天气类问题。前文检索表里的数字仍是重排开启时的结果。

两版都不达标的 16 条来自本机环境或既有策略：14 条站主统计需要 Running MCP，1 条天气回答没有披露天气量，同样因为没有 Weather MCP；另 1 条 `training-race-month-out` 是模型草稿的第一段命中书籍原文，按策略整段不渲染，所以没有分段内容。开着重排的那一对结论相同：46 → 88，新增不达标 1 条，也属于天气措辞。

线上整批探测在 2026-12-13 完成，当时评测集是 116 条（版本 `379b9bf`；访客日配额默认 40，这次临时调到 160，做法和 3 条不达标的原因见 [deploy/README](../deploy/README.md#生产探测)）：

| 指标 | 2026-12-06 线上基线 | 2026-12-06 本机改动后 | 2026-12-13 线上整批 |
| --- | --- | --- | --- |
| 未被限流的用例 | 38 / 107 | 107 / 107 | 116 / 116 |
| 通过 | 21 | 89 | 113 |
| 回答总耗时（中位数，P90） | — | 1736 毫秒，3135 毫秒 | 1862 毫秒，3358 毫秒 |
| 流式回答的首字延迟（中位数，P90） | — | 1145 毫秒，1598 毫秒（63 条） | 1326 毫秒，1805 毫秒（65 条） |

线上整批比本机多了 9 条赛果用例，全部通过。相同的 107 条里线上通过 104 条，本机改动后是 89 条；本机不达标的 18 条主要是站主统计和天气，那里没有对应的 MCP。与本机改动前（48/107）逐条比：57 条转为通过，1 条由通过转为不达标（`race-registration-deadline`，首次 10.45 秒超过 6 秒预算，补跑 3 次通过），2 条一直不达标。首字延迟不能直接和 2026-12-06 的线上冒烟比：那次只有 4 个样本，这次 65 条里 62 条在 2 秒内。

3 条不达标里，`weather-and-shoes` 的原因这次查清了，与前面说的措辞波动不同：访客问「明天上海会下雨吗」，主机把城市解析成「上海会」，天气证据因此是 `UNAVAILABLE`，补跑和单独请求都复现。前文「新增不达标的 2 条都是天气类」说的是本机没有 Weather MCP 的分支。原因在 `AdviceContext`：城市名是惰性匹配，城市和天气词之间隔着「会」「这边」这类词时，它们被吞进城市名，或者整句解析不出城市；「我在上海跑步」是同一种问题。2026-12-13 已修复并发布（`e4180db`），线上 10 条天气用例全部通过。修复做了三件事：

- 城市名和天气词、跑步词之间允许一组固定的过渡词，「我在…」后面可以是跑步、训练这类活动词。规则层对问法的判定没有变。
- 评测集补了 3 条同类问法（城市在前、带「这边」、问适不适合跑步）。
- 脚本契约层的合成天气只认用例里出现的城市名，城市被解析坏的用例在这一层就不通过：修复前 `./gradlew evaluation` 恰好在这 4 条上失败。另外 `WEATHER_DISCLOSED` 改为只在预报就绪时检查；预报不可用时没有天气量可披露，是否说明原因由 `WEATHER_READY_OR_EXPLAINED` 判断。

过渡词是列举出来的，不在表里的说法仍会把后面的字并进城市名，例如「上海明天将迎来降雨」得到「上海明天将迎来」，「上海明天到底会不会下雨」得到「上海明天到底」。规则层对这两句都要求查天气，所以天气仍是 `UNAVAILABLE`。要彻底消除，需要拿地名库校验城市名。

评测集还有一处缺口：4 条访客自身记录用例都是规则层能直接识别的问法，没有「我昨天跑得怎么样」这类相对日期的问法。另有一处用例查不出来的取数问题：`weather-lives-in-beijing` 问的是「明天早上 7 点」，但数字和「点」之间有空格时，主机不按 7 点取预报，而是取当前钟点。

局限：每个构建只探测了一轮，分类器和回答都有随机性，数字说明量级而不是精确值；本机对比不覆盖站主统计和天气就绪两类回答，发布后的线上冒烟各通过了一条，见 [deploy/README](../deploy/README.md#生产探测)；探测以匿名访客身份进行，不覆盖站主会话。改动前的线上基线只跑完 38 条（21 条通过），见 [deploy/README](../deploy/README.md#生产探测)。

## 站点多轮对照

`./gradlew evaluation` 加载开发集 `site-chat-dialogues.json`（`site-dialogue-v2`），用独立脚本模型配合真实 Session 和 SSE 回放 14 组、29 轮。访客和站主各跑 WEATHER 与 FULL，共 116 项 `SCRIPTED_SITE_DIALOGUE_CONTRACT`。`siteDialogueContractAccuracy` 以通过轮次除以全部轮次，超时、拒绝、工具错误和回答偏差都留在分母。门槛是 1.0，127 条单轮用例继续执行。脚本验证分类结果给定时的路由、权限、工具实参、证据与终态。真实分类器另跑 `./gradlew liveSiteChatEvaluation`，它不衡量生成质量。

### 真实生成与人工盲评

`./gradlew liveSiteDialogueEvaluation` 默认跳过。启用前须在当前环境显式配置 `AI_GATEWAY_BASE_URL`、`AI_GATEWAY_API_KEY`、`AI_GATEWAY_MODEL`。以下命令会产生真实模型请求和相应用量。仅在准备好对应评审时执行。

```bash
# M1 天气专项，默认 WEATHER，无评分窗口
LIVE_EVALUATION_ENABLED=true ./gradlew liveSiteDialogueEvaluation

# M2 冻结候选后一次性执行，评审人在本机桌面同步盲评
LIVE_EVALUATION_ENABLED=true SITE_DIALOGUE_MODE=FULL SITE_DIALOGUE_BLIND_REVIEW=true \
  ./gradlew liveSiteDialogueEvaluation
```

- M1 选开发集含天气的 10 组，两种身份分别执行。每版 40 轮，另有两轮纯统计对照。可同样加 `SITE_DIALOGUE_BLIND_REVIEW=true`。要求天气脚本全过，真实对照无错查，纯统计无需模型。
- M2 单独加载 `site-chat-dialogues-holdout.json`（`site-dialogue-holdout-v1`），读取时校验固定 SHA-256。口语及错字、补给与补充剂、天气时间窗、人物切换与改口、故障与歧义、安全隐私各 5 组。访客和站主各 15 组，身份固定。每版 30 组 63 轮重复 3 次，主样本 90 组 189 轮。另有 11 个权限关键组反转身份重复 3 次，共 33 组 69 轮，加上两轮纯统计对照，每版共 260 轮。留出问法不得用于调提示。常规测试仅核对冻结文件结构与校验和。
- 每组使用同一网关、模型、串行并发和夹具，OFF 与候选交替先跑。各组、版本、身份和重复次数分别维护历史。天气和提示时钟固定为北京时间 2026-12-19 13:21，统计使用固定年份。仅模型访问外部服务，书籍、天气与统计为合成数据，公开补查固定不可用。可选 `RUN_AGENT_SITE_CHAT_INTENT_MODEL_DISABLE_THINKING=true` 同时作用于两版分类器。没有线上站点、真实 MCP、HTTP 鉴权、SQLite 或浏览器验收。
- 盲评仅在显式启用且本机有桌面时运行。两版生成结束后随机排列，在临时纯文本窗口逐轮显示问题、证据和回答，隐藏版本及耗时。只在无录屏、无旁观者的环境执行。对照对象与时间、证据支持、行动可执行、纠正生效、安全隐私逐项输入 1 或 0。仅标注纠正的轮次检查纠正，澄清轮省略行动。末尾附关键错误字母或无错误标记 `-`。例如四项全过填 `1111-`，安全项失败须附关键错误字母。流式中断或正文与终态不符时，临时窗口分别展示已显示的片段和终态正文。取消该轮或未启用窗口均记 `UNJUDGED`，不使用自动 Judge，不落盘问答，结束后无法补评。中断执行不保留本次结果。

### 如何读报告

`build/reports/run-agent-evaluation/site-dialogue/<WEATHER|FULL>/report.json` 仅保留安全标识、版本、模型名摘要、数据集校验和、评分、原因和指标。按模式分别看 `PRIMARY`、`MIRROR`、`CONTROL`，可按身份及场景拆分。`changes` 给出候选减 OFF 的通过组数、首段 p95 毫秒和调用数。有未评组时不计算通过组数差值。

- 两版共用 `observableAccuracy` 比较意图、工具调用或免调用、地点、时间窗及终态。执行错误和不一致的流式正文计失败。纯统计对照检查调用次数与身份范围。
- 候选的 `understandingAccuracy` 另查人物、主题、计划及分类次数与接受状态。所有轮次都计入分母，包括超时、拒绝及执行失败。OFF 没有计划，人物和主题不判错，逐轮 `understood` 和汇总 `understandingAccuracy` 均为 `null`。纯统计对照也不计算该项。引用内容由人工核对。
- `scores` 分项列出适用、已评、通过轮数。整组每轮各适用项均通过，且无执行、工具、终态或关键错误才计入 `passedGroups`。自动标出可观察的错误城市、日期及越权调用，人工复核虚构测量、杜撰经历、危险建议和隐私问题。未评不能作为通过证据。
- `firstMs` 和 `totalMs` 以本地 Session 开始至首条正文和流结束为准，用最近秩计算 p50/p95，缺测不补零，`measured` 列出有效样本数。`calls` 包含失败调用，每次流订阅算一次。`knownTokens` 仅合计可信用量，`unknownCalls` 单列缺失次数。`degradedRate` 以主机记录降级或执行失败的轮次除以总轮数。
- 按[产品门槛](site-chat-understanding.md#4-如何判断值得上线)人工评审 M2。候选主样本理解率至少 95%，完整盲评至少 81/90 组通过，主样本和镜像均无关键错误。核对每类差异、首段 p95 增幅建议不超过 1000 ms、纯统计两种身份都零模型调用。任务成功退出只表示评测执行结束。

## 完赛成绩专项

常规 `evaluation` 追加 5 条单轮、1 组三轮。单轮核对配速、两小时差值、无预报、无书籍检索与 SSE。多轮按站主和访客、WEATHER 和 FULL 验证短信、更正和目标差距。另有 JUnit 用真实赛事分流入口、模拟查证服务检查不应调用的工具。脚本评测不能推断真实模型理解能力。

专项留出集 `site-finish-holdout.json` 独立冻结 40 条合成问句。日常测试只检查版本、分组和校验和。以下命令仅用于单独获准的真实模型验收，要求显式设置 `LIVE_EVALUATION_ENABLED=true` 和 `AI_GATEWAY_*`。可能产生费用。

```sh
SITE_FINISH_HOLDOUT=true SITE_CLASSIFIER_MODE=OFF ./gradlew liveSiteChatEvaluation
SITE_FINISH_HOLDOUT=true SITE_CLASSIFIER_MODE=FULL ./gradlew liveSiteChatEvaluation
SITE_FINISH_HOLDOUT=true SITE_DIALOGUE_MODE=FULL ./gradlew liveSiteDialogueEvaluation
```

- 每种分类 Schema 独立对 20 条评价和 20 条相邻意图各跑 3 次，报告在 `build/reports/run-agent-evaluation/site-chat/finish-<模式>/`。finishRecall 以应评价的样本为分母，finishPrecision 以实际预测为评价的样本为分母，无预测时该项缺失。raceIntentRecall 衡量赛事意图识别，不能证明查榜成功。去掉专项开关后，常规开发集可用同一个模式参数检查计时字段和比较对象。
- 回答对照只抽取 20 条正例，每种模式重复 3 次，另有统计对照。在 `site-dialogue/FINISH/` 比较同版 OFF 与 FULL 的延迟、调用量、工具边界与回答。未打开 `SITE_DIALOGUE_BLIND_REVIEW=true` 或未完成人工评审的回答记 UNJUDGED。要评价改动前后差异，需另取同条件的旧版本报告。
