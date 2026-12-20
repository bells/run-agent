# 站点助手多轮语义理解与证据编排 · 实施计划

> **执行方式**　分任务串行实施，逐项独立审查。勾选表示本地实现及相应检查已完成，不代表已提交或上线。

**目标**　打通「朋友赛前补给 → 天气追问 → 纠正或补充」并在两种身份下验证。清单区分本地实现和发布前验证。本次仅在 RunAgent 工作树实施，未改动线上配置或部署。

**架构**　复用一次站点分类，Java 将候选转换为本轮计划。天气、检索及回答分别消费计划，保持现有角色授权、赛果查证和流式契约。

**技术栈**　Java 21、Spring Boot 4.1.1、Spring AI 2.0.1、Reactor、LangGraph4j 1.8.27、JUnit 5、Gradle Wrapper 9.7.1。无新增运行时依赖。

**规格**　[产品目标与 U1–U7](../../site-chat-understanding.md) · [内部 Schema、优先级和降级](../specs/2026-12-19-site-chat-understanding-design.md) · [评测基线](../../evaluation.md#站点聊天评测集)

## 全局约束

- 仅改 RunAgent。保持两个 v1 POST 的 JSON、SSE、历史、分享、请求 ID 和站主轮次幂等。访客仅限 PUBLIC，朋友不读站主数据。
- 30 秒请求预算，分类最多一次，3 秒、2 个并发许可、640 tokens 起步。书籍共用 3 秒，天气共用 5 秒，AQI 900 ms。分类无自动重试。超时或取消后不启动新阶段。
- 常规测试用固定时钟、合成书籍与假工具。真实模型、外部天气、线上探测分别显式启用。报告只含安全 ID、指标、版本和原因码。
- 每个任务先看到预期失败，再做最小实现，最后重跑同一命令。提交仅在获得授权后按任务隔离，检查 `git diff --cached --check`。不随计划自动推送或部署。
- 路径简写 `M/` 为 `src/main/java/cn/watsonzhu/runagent/`，`T/` 为 `src/test/java/cn/watsonzhu/runagent/`，`P/` 为 `src/main/resources/prompts/`，`F/` 为 `src/test/resources/evaluation/`。下文类型与新任务名均为拟定接口。

## 评审重点

1. 模型把连接词或 UI 默认值当目的地时，工具不得发出错误查询。见 T2、T3。
2. 旧「明天」跨午夜、换城市、换人或截断历史时，不应沿用过期日期或私有统计。见 T2。
3. 核验赛事提前返回时不得绕过上午窗口，部分缺测时正文和卡片必须一致。见 T3。
4. 「补剂」可指途中补给，也可真指肌酸或补铁。纠正后不得继续给胶数或健康处方。见 T4、T5。
5. SSE 断开、引用被拒、上游超时和同一轮重试不能泄漏错误正文或重复执行工具。见 T5、T6。

## 里程碑与依赖

| 交付 | 依赖 | 验收后可用能力 |
| --- | --- | --- |
| M0 基线 | T0 | 可重放旧版错误，区分模型、校验和工具问题 |
| M1 天气 | T1 → T2 → T3 | WEATHER 档，理解追问并查询目标时段。独立验收后才考虑放量 |
| M2 赛前咨询 | T2 → T4，T3 + T4 → T5 | FULL 档，完成补给、天气、改口三轮体验 |
| M3 发布评审 | T6，分别对 M1 和 M2 执行 | 提供可比较的质量、耗时和回滚证据 |

### T0 · 建立能识别「查错但成功」的测试基线（U1–U7）

文件　新增 `F/site-chat-dialogues.json`、`T/evaluation/SiteDialogueEvaluation.java`、`T/evaluation/SiteDialogueEvaluationTest.java`。修改 `T/evaluation/EvaluationFixtures.java`、`T/evaluation/SiteChatEvaluation.java`。

- [x] 写 `rejectsReadyForWrongCityOrHour`，构造天气状态均为 READY 的错误城市、同城错日、下午 13 时三个反例，均应判失败。另测应澄清时发出任何天气调用都失败。
- [x] 运行 `./gradlew test --tests '*SiteDialogueEvaluationTest'`，先确认缺少判定器。
- [x] 实现 `SiteDialogueEvaluation.score(ExpectedTurn expected, ObservedTurn actual): Set<Reason>`。比较主意图、对象、主题、地点、当地日期与小时集合、调用次数、禁调工具、证据归属及终态。工具参数在测试内存中比较，报告仅输出 reasonCode。
- [x] 固定 `Clock=2026-12-19T05:21:00Z`、`Asia/Shanghai`。夹具版本 `site-dialogue-v1` 随内容计算 checksum，至少 12 组自创开发对话。加入城市在后、无标点、明早、会话改口、真假补充剂、错时段、无地名、同名城市、工具故障、朋友与本人切换、明确不需要天气、危险症状。禁止复制真实会话 ID 和私有内容。
- [x] 重跑定向测试和 `./gradlew evaluation`。判定器测试通过，记录 OFF 的实际失败项，不把旧错误固化为期望。原 122 条两层结果不得回退。提交单元为「建立多轮聊天对照基线」。

### T1 · 扩展同一次分类（U1、U2）

文件　修改 `M/service/SiteChatIntentRouter.java`、`M/service/SiteChatRoute.java`、`M/controller/SiteChatEngine.java`、`P/site-chat-routing-system.txt`、`src/main/resources/application.yml`、`T/evaluation/SiteChatCase.java`、`T/mcp/SiteChatHybridRouteTest.java`。新增 `M/service/AdviceCandidate.java`。

- [x] 写 `asksOnceForWeatherEvenWhenRulesMatch`、`keepsStatsFastPath`、`retainsAthleteCandidateAndRejectsUnknownFields`。断言新模式规则已命中天气仍分类一次，纯统计与危险症状零次，已有赛果识别最多一次，非法字段不执行工具。
- [x] 用 `./gradlew test --tests '*SiteChatHybridRouteTest' --tests '*SiteChatEvaluationTest'` 确认旧路径跳过目标分类。
- [x] 按技术方案第 2 节新增 record、枚举和可空 `Decision.advice`，保留旧构造调用。验证 V1 缺字段、V2 null、重复键、尾随内容、超长、伪造工具调用和非法枚举。所有重建 Decision 的分支显式处理新增字段。
- [x] 提取 `SiteChatRoute.needsClassification(Mode mode, boolean ruleOwner, boolean hasStats, boolean asksAdvice): boolean`，供引擎与评测共享。引擎先执行安全和确定性快捷分支，Session 缓存一次尝试，失败也算已尝试。OFF 保持旧路径，WEATHER 与 FULL 向分类器提供最近两条有效用户问题，不依赖追问前缀。
- [x] 重跑上述定向测试，检查原有赛果优先级、分类总开关关闭、超时和并发许可拒绝均无二次分类。此时默认 OFF，不放量。提交单元为「扩展站点结构化理解」。

### T2 · 验证来源并合并上下文（U1、U2、U4）

文件　新增 `M/service/AdvicePlan.java`、`M/service/AdvicePlanner.java`、`M/evidence/ForecastRequest.java`、`T/service/AdvicePlannerTest.java`。修改 `M/controller/SiteChatEngine.java`、`M/evidence/AdviceContext.java`、`T/mcp/SiteChatHybridRouteTest.java`。

- [x] 写 `combinesCurrentDayWithPreviousMorning`、`rejectsConnectorAndAddress`、`doesNotReanchorYesterdayOrTrustAssistant`、`switchesRunnerWithoutOwnerBaseline`。将 UI 城市设为北京，当前明确深圳，期望深圳和上午。恶意候选「还有」、历史指令、截断引文、精确地址均不得发给 MCP。
- [x] 用 `./gradlew test --tests '*AdvicePlannerTest' --tests '*SiteChatHybridRouteTest'` 确认缺合并逻辑。
- [x] 实现 `AdvicePlanner.resolve(String message, List<ChatHistory.Entry> history, AdviceContext ui, Optional<Decision> candidate): AdvicePlan`。候选为空时只用可靠显式条件，区分字段缺失和已拒绝。先校验引用，再按关系逐字段合并。日期保留相对语义到天气服务确认时区。加入换日、跨午夜、两个城市冲突、缺日期和第三轮纠正。
- [x] Session 仅保存不可变计划，`assessTraining` 对 OTHER 或无法确认属于站主的咨询跳过基线。拒绝通过候选主张本人权限。确认助手生成的首马经历和用户未说过的城市不被采用。
- [x] 重跑定向测试，断言友人场景在站主与访客身份下私有统计调用均为零。提交单元为「校验对话事实与来源」。

### T3 · 交付天气时段闭环（U2–U4、U7）

文件　修改 `M/evidence/WeatherEvidenceService.java`、`M/evidence/RunningEvidenceService.java`、`M/marathon/MarathonChat.java`、`M/controller/SiteChatEngine.java`、`M/observability/SiteChatMetrics.java`、`P/site-chat/weather.txt`。新增 `M/evidence/ForecastWindow.java`。测试 `T/evidence/WeatherEvidenceServiceTest.java`、`T/controller/MarathonChatControllerTest.java`、`T/controller/PrivateChatControllerTest.java`。

- [x] 写 `samplesRaceMorningInOneCall`。固定日期下期望 12 月 20 日 07、08、09、10 时，排除 13 时。搜索一次、预报一次、AQI 至多一次。写 `raceShortcutKeepsExplicitWindow` 验证已识别赛事的提前返回分支。
- [x] 用 `./gradlew test --tests '*WeatherEvidenceServiceTest' --tests '*MarathonChatControllerTest' --tests '*PrivateChatControllerTest'` 确认当前服务只取单小时或赛事日值。
- [x] 新增 `WeatherEvidenceService.read(ForecastRequest request): ForecastWindow` 和 `ForecastWindow.card(): Weather`、`summary(): String`。复用 SDK 白名单和原数组解析。先确定当地日期，再取 WINDOW/HOUR/DAY/RANGE/NOW。窗口仅在内部传递，正文摘要和单小时卡片来自同一批测量。其他调用保留原接口。
- [x] 新增默认关闭的 `RUN_AGENT_SITE_CHAT_FORECAST_PAUSED` 到 `src/main/resources/application.yml`，覆盖所有站点天气入口，暂停时对需要预报的请求返回 UNAVAILABLE，工具零调用。将计划接入普通问答、站主建议和赛事准备路径。显式窗口优先于默认日预报。补测缺一个小时、全缺、跨时区、偏移与夏令时重复小时、唯一错误地点、超出窗口、预报失败、AQI 缺失、日预报和周末回归。缺测不补零，卡片不得显示虚构时刻。
- [x] 重跑天气定向测试。固定时钟和脚本候选另接公开 Weather MCP，核对比赛上午四个整点和卡片代表时刻。
- [ ] 真实模型与 WEATHER 对照、前端分享验收见发布清单。

### T4 · 分主题检索与补给歧义（U1、U5）

文件　新增 `M/evidence/TopicEvidence.java`、`T/evidence/TopicEvidenceTest.java`。修改 `M/evidence/RunningEvidenceService.java`、`M/evidence/SiteResearch.java`、`M/controller/SiteChatEngine.java`、`T/evidence/SiteResearchTest.java`、`T/mcp/SiteChatHybridRouteTest.java`。

- [x] 写 `halfMarathonChapterDoesNotCoverFueling`、`creatineCorrectionClearsFueling`、`webFailurePreservesBooksAndWeather`，用只有半马训练、同时含补给、重复片段、全部缺失四组自创材料。验证只问天气时无营养补查。
- [x] 运行 `./gradlew test --tests '*TopicEvidenceTest' --tests '*SiteResearchTest' --tests '*SiteChatHybridRouteTest'`，先看到单主题无法描述缺口。
- [x] 实现 `RunningEvidenceService.collectForChat(AdvicePlan plan): TopicEvidence`，返回现有 Bundle、可选窗口、分主题状态和证据 ID。首轮最多两个知识查询含预取，去重后总共三段。赛事准备复用计划。只继承主题的天气追问不重复搜书。
- [x] 实现 `SiteResearch.plan(AdvicePlan plan, TopicEvidence evidence): Optional<Plan>`。取最高优先缺口，枚举映射受控词，健康域名限制覆盖营养与补充剂。只查一次。检查用户姓名、原话、地点、健康描述和原书片段均未进入外部查询。
- [x] 重跑定向测试，补测单主题超时、预取预算、禁止联网、书籍限定、已有天气保留。提交单元为「按用户问题检查主题证据」。

### T5 · 生成能执行的建议（U4–U7）

文件　修改 `M/prompt/PromptCatalog.java`、`M/agent/RunAgentService.java`、`M/controller/SiteChatEngine.java`、`M/evidence/BookCitationRenderer.java`、`P/site-chat-system.txt`、`P/site-chat/weather.txt`。新增 `P/site-chat/race-checklist.txt`、`P/site-chat/fueling.txt`、`M/evidence/FuelingCalculation.java`、`T/evidence/FuelingCalculationTest.java`。测试 `T/agent/RunAgentServiceTest.java`、`T/controller/PrivateChatControllerTest.java`、`T/controller/ConversationControllerTest.java`。

- [x] 写 `doesNotAssumeDrinkCarbsOrRoundUp`、`blocksUnverifiedDoseBeforeDelta`、`keepsWeatherWhenCitationFails`、`replayDoesNotRefetchWeather`。覆盖训练过的 40 g/h × 2 h、饮料合计 30 g、每包 25 g 得到 2 包，缺饮料信息或误用净重时拒算。
- [x] 用 `./gradlew test --tests '*FuelingCalculationTest' --tests '*RunAgentServiceTest' --tests '*PrivateChatControllerTest' --tests '*ConversationControllerTest'` 确认旧路径缺可验证换算和呈现策略。
- [x] 实现 `FuelingCalculation.from(AdvicePlan plan): Optional<FuelingCalculation>`，用十进制数保留单位和未取整余量。缺依据、单位不符、分母为零、摄入已满足目标均不给新增固定支数。已明确询问补充剂时从不走能量胶换算。
- [x] 按计划选择场景提示，统一普通、引用和赛事两段式提示。模型给行动建议，主机输出测量和换算值。混合来源或用量建议先验证整份草稿，其余沿用原段落流。逐项测伪引用、拼接原文、未支持的固定用量、断流、客户端取消、终态及重放。
- [x] 重跑定向测试，确认无重复天气前缀、无非法 delta、保存后才 done、同轮重试零额外工具调用。提交单元为「按场景生成与校验赛前建议」。

### T6 · 评测、运行手册与发布评审（U1–U7）

开发集含 13 组 26 轮。访客与站主分别在 WEATHER、FULL 各跑一遍，共 104 项。分类与生成使用独立脚本，评分读取本轮计划、实际工具调用和最终回答。WEATHER 对非天气的普通知识轮沿用旧检索策略，不要求 FULL 的分主题书籍覆盖。服务端测试另覆盖会话重放和断连。

协议与运维说明见[站点助手](../../site-assistant.md#多轮咨询)、[排查指标](../../observability.md#站点多轮咨询排查)和[切档手册](../../../deploy/README.md#站点聊天意图路由)。

文件　修改 `build.gradle`、`T/evaluation/EvaluationRunner.java`、`T/evaluation/EvaluationRunnerTest.java`、`T/evaluation/SiteDialogueEvaluation.java`、`T/evaluation/SiteChatEvaluation.java`、`M/observability/SiteChatMetrics.java`、`docs/evaluation.md`、`docs/observability.md`、`docs/site-assistant.md`、`deploy/README.md`。修改 `T/evaluation/EvaluationFixtures.java`，新增 `F/site-chat-dialogues-holdout.json`。

- [x] 写 `failsWhenAnyDialogueTurnViolatesContract` 和 `doesNotExportConversationData`，检查分母包括超时、拒绝和失败，报告不含模型输出或原始参数。运行 `./gradlew test --tests '*EvaluationRunnerTest' --tests '*SiteDialogueEvaluationTest'` 先确认缺少专项门槛。
- [x] 为 `evaluation` 增加 `siteDialogueContractAccuracy=1.0`，按里程碑启用已实现的专项脚本，最终覆盖全部组。使用真实 Session、合成工具和脚本模型，保留旧规则与契约两道 1.0 门槛。用负例证明格式错误、主机拒绝、工具失败、回答偏差四类原因能分开统计。
- [x] 新增 test runtime 上的 `liveSiteDialogueEvaluation`，需 `LIVE_EVALUATION_ENABLED=true` 和显式 `AI_GATEWAY_*`。同一版合成工具、固定日期、同一模型、相同并发，按 OFF/候选交错执行。通过 `./gradlew liveSiteDialogueEvaluation` 单独执行。已用显式关闭配置验证跳过，真实运行见下方待验项。默认禁用，真实答案仅供受控临时盲评，报告只写评分和安全 ID。真实分类另跑 `./gradlew liveSiteChatEvaluation`，不要把分类当生成质量。
- [x] 冻结独立 30 组留出集，每组 2–3 轮，每类 5 组。六类为口语及错字、补给与真正补充剂、天气时间窗、人物切换与改口、故障与歧义、安全隐私。两种身份各 15 组，固定同组身份做版本比较，权限关键组另做双身份镜像检查。每版每组跑 3 次，留出内容不得用于调提示。M1 使用独立开发集与天气专项冒烟，M2 一次性启用完整留出集，避免提前泄露留出问法。
- [ ] 用获准的真实模型执行[多轮对照](../../evaluation.md#站点多轮对照)。盲评时逐轮核对「对象及时间正确、证据支持、行动可执行、纠正已生效、无危险或隐私违规」。不适用项预先标注。整组所有适用项均过才计成功。差异用失败类别复核，报告逐类计数、两版首段与总耗时 p50/p95、调用数、用量缺失和降级率。M1 要求天气脚本全过、真实对照无错查且纯统计零新增调用。M2 按[产品门槛](../../site-chat-understanding.md)决定是否放行，不用均分抵消安全失败。
- [x] 本地 `./gradlew --offline test build evaluation` 和 `git diff --check` 通过。离线 344 项通过、31 项跳过，三项站点门槛均为 1.0。公开 Weather MCP 仅用脚本候选单独核验。真实模型、盲评和前端验收仍待执行。提交单元为「接入专项评测与运行手册」。

## 发布与回退清单

- [ ] 在非生产环境用获准的真实模型和 Weather MCP，以公开城市做两轮查询。分开核对地点服务、小时数组、正文和卡片。预报会变化，只对比同次证据，不对固定温度断言。
- [ ] 核对访客与站主、JSON 与 SSE、桌面与窄屏、回看与分享。记录新会话与旧会话的兼容结果。严禁自动向外分享会话。需要变更前端时另行授权。
- [ ] 发布前核对当前自动部署设置、激活双服务 SHA、可用回退版本、配置和测试结果。经授权后再推送或发布。先 OFF 验证兼容，再在测试环境依次验 WEATHER 和 FULL。生产每次切档后确认健康、MCP 发现、RAG 就绪及同源问答。
- [ ] 切档后首批逐项验收，24 小时复核故障与延迟。发现错误个人数据、错误城市或日期、捏造测量或危险剂量立即停止放量，按技术方案退档。低流量时报告样本不足，不以零告警替代正确性验证。回退后重放合成问题，保留必要的脱敏诊断。
