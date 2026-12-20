# 站点助手多轮语义理解与证据编排 · 技术方案

2026-12-19 · 本地实现，基于 `f3596b4`　|　[产品方案与 U1–U7](../../site-chat-understanding.md)　|　[实施计划](../plans/2026-12-19-site-chat-understanding.md)

## 1. 一次理解，多处使用

保留两条站点执行路径和已有的主意图。把「用户希望做什么」与「服务端可以执行什么」分开。模型提出候选及其原文依据，Java 决定可用的字段、权限、日期、工具、检索预算和展示方式。结果只活在本次 `SiteChatEngine.Session`，下一轮从有界用户历史重新推导。

```mermaid
flowchart TD
  A[请求和有限历史] --> B{Java 鉴权、配额和安全检查}
  B -->|危险症状或明确快捷请求| C[原有确定性处理]
  B -->|需要理解| D[一次 SiteChatIntentRouter 结构化调用]
  D --> E[校验原文出处、对象、时间和任务关系]
  E -->|缺失或冲突| F[保留安全部分或追问]
  E -->|可用| G[生成本轮执行计划]
  G --> H[已核验赛事与授权统计]
  G --> I[Weather MCP]
  G --> J[按主题检索书籍及受控补查]
  H --> K[事实和建议分开组织]
  I --> K
  J --> K
  F --> K
  K --> L[校验引用与正文后发 JSON 或 SSE]
```

### 现状决定了改动位置

| 现行实现 | 症结 | 设计选择 |
| --- | --- | --- |
| [SiteChatEngine](../../../src/main/java/cn/watsonzhu/runagent/controller/SiteChatEngine.java) 的 `route/race/local` | 规则命中天气后通常不分类，部分赛事追问会提前返回。站主建议可能自动附自己的基线 | 先处理必要的安全与快捷分支。其余咨询先得到共享判断，再让赛事与普通问答消费。朋友场景禁止站主基线 |
| [SiteChatIntentRouter](../../../src/main/java/cn/watsonzhu/runagent/service/SiteChatIntentRouter.java) | 仅在正则认为是追问时送前两条用户问题，天气仅有布尔值 | 在同一次分类扩展可选语义字段。专项请求始终提供最近至多两条脱敏用户问题，由模型判断关系 |
| [AdviceContext](../../../src/main/java/cn/watsonzhu/runagent/evidence/AdviceContext.java) | 从当前句取首个匹配，缺小时默认用当前小时 | 专项用校验后的时间类型。保留历史规则作兼容，禁止在新路径二次解析覆盖校验结果 |
| [SiteResearch](../../../src/main/java/cn/watsonzhu/runagent/evidence/SiteResearch.java) 与 [RunningEvidenceService](../../../src/main/java/cn/watsonzhu/runagent/evidence/RunningEvidenceService.java) | 单一主题和单一检索串。查到半马就可能判定已覆盖，公开报告还可能替换原证据 | 按需求分配证据，显式记录每个主题是否命中。补查只填缺口，保留已有书籍与天气 |
| [SiteChatCase](../../../src/test/java/cn/watsonzhu/runagent/evaluation/SiteChatCase.java) | 评测独立复制了一套是否分类的判断 | 线上和评测共用分类准入策略，记录模型候选、校验、执行三层结果的差异 |

**取舍**　只加前缀正则无法覆盖省略、纠正与语义歧义。让生成模型自由选工具又会扩大权限面和调用成本。选择在已有分类调用内扩展类型，保留确定性快捷路径。代价是部分过去跳过分类的问答多一次短调用，需要实际测首段延迟和并发拒绝率。

## 2. 输入和输出契约

### 输入

- 不变的 HTTP 请求含 `message`、可选 `context.city/runningAt/goal` 和 `history`。访客历史最多四轮，每条 750 UTF-8 字节。站主沿用服务端历史和私有占位符。身份、快照范围、当前时钟和 deadline 来自主机。
- 分类输入包含当前问题及最近至多两条可用的用户问题，按顺序编号 `2/1/0`，0 为当前。内容作为不可信数据传入。移除精确位置、凭据和私有占位内容，保留原编号。截断、脱敏处不可拼出新证据。助手文本、工具结果、站主数据、用户轨迹及 IP 不参与槽位取值。
- 需要解决「他要跑多久」「改下午了」一类省略时，只在同一任务内继承。超过两条用户历史或缺少可靠依据时，允许问一次。首期不落新表、不改客户端、不把模型推断写回用户原话。

### 分类输出，内部版本 V2

保留 `Decision` 原字段与原校验，增加一个可空 `AdviceCandidate advice`。下面两条是同一对话的模型输出示例。第一次请求输入为「明早朋友跑南山半马，给点建议，补剂咋吃？」，下一次请求输入为「还有明天的天气 深圳气温好像比较低」，此时前一问的编号变为 1。其他来源由 Java 合并。示例中的原文须能在对应轮次逐字找到。

```json
{
  "intent": "PERSONAL_TRAINING_DECISION",
  "activity": null,
  "trainingAdvice": false,
  "forecast": false,
  "publicRaceNeed": "RACE_WEEK_PREPARATION",
  "athleteResult": null,
  "advice": {
    "relation": "NEW",
    "person": "OTHER",
    "personRef": {"turn": 0, "text": "朋友"},
    "event": {"turn": 0, "text": "南山半马"},
    "day": {"turn": 0, "text": "明早"},
    "time": {"turn": 0, "text": "明早"},
    "topics": ["FUELING", "RACE_PREP"],
    "nutrition": "AMBIGUOUS",
    "nutritionRef": {"turn": 0, "text": "补剂"}
  }
}
```

```json
{
  "intent": "PERSONAL_TRAINING_DECISION",
  "activity": null,
  "trainingAdvice": false,
  "forecast": true,
  "publicRaceNeed": null,
  "athleteResult": null,
  "advice": {
    "relation": "CONTINUE",
    "person": "OTHER",
    "personRef": {"turn": 1, "text": "朋友"},
    "event": {"turn": 1, "text": "南山半马"},
    "city": {"turn": 0, "text": "深圳"},
    "day": {"turn": 0, "text": "明天"},
    "time": {"turn": 1, "text": "明早"},
    "topics": ["WEATHER", "FUELING", "RACE_PREP"],
    "nutrition": "AMBIGUOUS",
    "nutritionRef": {"turn": 1, "text": "补剂"}
  }
}
```

| 内部字段 | 候选限制与消费语义 |
| --- | --- |
| `relation` | `NEW / CONTINUE / CORRECT / SWITCH / UNCERTAIN`。只有 CONTINUE 和 CORRECT 允许历史引用。缺失按 UNCERTAIN |
| `person`、`personRef` | `SELF / OTHER / UNKNOWN` 只描述建议对象。OTHER 包括朋友。没有原文依据按 UNKNOWN，绝不能授予统计权限。与既有 `Activity.subject` 隔离 |
| `event / city / day / time` | 各为可空 `TextRef(int turn, String text)`。原文为连续片段，去首尾空格后 1–48 个码点，无控制字符。地点限定 1–40 个码点，禁止地址、坐标、链接和整句。赛事名允许作为用户场景，官方事实必须另验 |
| `topics` | 有序去重，最多 3 个。首期 `RACE_PREP / FUELING / SUPPLEMENT / WEATHER / PACING / GEAR / RECOVERY`。继承的主题只指导回答衔接，默认不重新检索。健康与紧急规则优先 |
| `nutrition / nutritionRef` | `FUELING / SUPPLEMENT / AMBIGUOUS / NONE`。明确补铁、肌酸等保留原义。有比赛语境的歧义可给普通途中补给原则，影响剂量或健康决策时不猜。明确纠正立即覆盖 |
| `duration / carbPerServing` | 可选 TextRef。只接受带明确单位的预计完赛时长和每份碳水含量。由 Java 解析正数并核对单位。净重、配速、发枪时间均不能当作这些值。未校验不得参与计算 |
| `trainedCarbRate / drinkCarbs` | 可选 TextRef。前者必须有平时练过的每小时碳水克数，后者为饮料碳水总克数，明确只喝水可记 0。只有目标或只有饮料体积时不换算 |

训练建议标记 `trainingAdvice` 沿用站主统计附加建议的原语义，普通赛前咨询保持 false。保留 `BeanOutputConverter`、重复键/尾随/未知字段拒绝、禁止 Tool Call、4000 字符输出上限。可选字段允许省略和 null。V2 不能使 `normalized/aligned/keepLocationPublic` 丢失合法字段或保留与主意图冲突的字段。分类超时、格式非法和语义拒绝分别计数。模型不得输出权限、URL、工具名、坐标、天气值或最终调用参数。

### 模型和主机怎样分工

同一个字词可以产生不同计划。以下是合成验收样例。主机不维护「补剂 → 补给」这种无条件替换表。

| 输入 | 模型应提出的含义 | 主机执行 |
| --- | --- | --- |
| 「半马路上怎么吃补剂」 | FUELING 主题，营养含义 AMBIGUOUS | 先说明按途中补给理解，只给原则 |
| 「半马途中能量胶咋安排」 | FUELING，含义明确 | 检索补给证据，缺时长时优先询问 |
| 「我指的是肌酸」 | CORRECT，SUPPLEMENT | 撤销胶计划，按健康边界查证 |
| 「赛前要不要加点东西」且无可用历史 | UNCERTAIN | 只问是早餐、途中补给还是特定补充剂 |
| 「明天我说的那边冷不冷」且上轮明确城市 | CONTINUE，WEATHER | 重查天气。不得因缺少「天气」二字跳过模型 |

每新增一个可执行主题都要说明允许的来源、调用上限、降级文案和反例。新增口语表达优先补评测。只在时间、单位、身份、隐私等可验证约束上增加确定性规则。

### 主机校验与合并

1. 保留鉴权、危险症状、站点功能、明确无关、明确纯统计和受限个人记录的确定性路径。任何站主私有读取仍需原有身份和查询对象检查。普通自然语言咨询即使规则已判为天气、营养或装备，也进入同一个分类入口，不能靠新增触发词决定是否理解。原赛果候选共享该次调用，失败不补第二次识别。
2. 逐项检查原文出处。当前轮明确修正优先，同场景历史可补空，界面城市只作无冲突兜底。当前有矛盾、多个无主次城市或候选被拒时不静默切到界面默认城市。新的跑者或活动清空无关字段。缺失可选字段只影响相应能力，非法整体 Schema 走安全降级。
3. 角色、日期、数量、地点分别做类型和业务校验。原文命中只证明出现过这个词，不能证明它是城市。拒绝连接词、时间短语、含地址的片段和地点冲突。保留原文地名，须由 MCP 返回与候选规范名一致且可消歧的结果，单一不匹配结果也不采纳。无明确城市时只接受已核验赛事城市或有效界面城市，不能从昵称、IP、历史 GPS 推测地点。工具仅收到必要的公开城市名和地理服务返回的预报参数。
4. 日期与时刻分开。当前「明天」可与前一轮「上午」组合，旧「明早」只取早晨含义。无可信历史时间戳时不把旧「明天」重新锚定到今天。绝对日期需含完整年月日或来自已核验赛历。已明确换日时不沿用旧发枪时刻。手动选择的 `runningAt` 只有在日期和场景一致且无冲突时使用。
5. 产出不可变 `AdvicePlan`，含已确认对象、赛事描述、主题、营养含义、可用数量、时间请求、呈现方式、待澄清项和固定原因码。保留来源类型 `CURRENT/HISTORY/UI/VERIFIED_RACE` 供内存内诊断。用户自述的时间与官方时间有冲突时短问确认，可按明确的个人计划时间标注参考，不改写官方事实。
6. 禁止旁路。检查 `preparationFollowUp`、`countryFollowUp`、`resolvePublicRace`、`answerMarathon`、`answerRacePreparation` 与 `answerOwner`。同一请求只生成一份计划，已知时间不得被后续 `withChatHints` 或默认赛事日预报覆盖。赛事未匹配时仍能给通用准备建议。只有请求赛事事实才查公告，单问天气不触发公告补查。

## 3. P0 天气执行契约

`ForecastRequest` 区分 `NOW / HOUR / WINDOW / DAY / RANGE`，先解析公开城市，按结果时区和服务端 Clock 计算当地日期。沿用当地今天至第 6 天的小时限制、现有跨周末日预报及赛事准备边界。未明确请求天气时不因出现城市自动查询，既有已核验赛事准备所需的日预报保持原契约。

| 输入 | 取证与展示 |
| --- | --- |
| 现在、明确小时、已核验且相关的发枪时间 | 用 NOW 或 HOUR。非整点明确写「参考该小时的整点预报」，按现有向下取整，不能编造分钟观测值。用户明确问整个上午仍用 WINDOW |
| 只有比赛上午 | WINDOW。首期采用当地 07、08、09、10 时四个参考点，标明参考范围。普通上午 08–11 时，下午 14–17 时，晚上 18–21 时，均只代表取样时刻。今日剔除已过小时 |
| 只有明天、无活动时段 | DAY，返回一天 `dailyForecasts`。不把提问时刻移到次日。无日期的当前实况用 NOW，不能把未来比赛当成当前实况 |
| 明后天、周末 | RANGE，复用现有日预报。逐日列出，最大风速或最高降水概率不得说成发枪时测量值 |
| 缺地点、含糊或日期不确定 | 未调用时用 NOT_REQUESTED 加正文澄清。有明确但越界时间或无匹配地点用 NO_MATCH。调用异常或窗口完全缺测用 UNAVAILABLE 并给条件式建议 |

**小时窗口**　一次地点搜索、一次小时预报，复用返回的数组按时区选点，禁止逐小时请求。按字段分别统计有效时刻和 min/max，空值不补零，缺测标出时刻。有且仅有一个有效点就只说该点。所有点缺失不取窗口外数据。空气质量仍为可选，最多一次，缺失不影响气温。小时阶段共用现有 5 秒，空气质量上限 900 ms。保留带 UTC 偏移的时刻解析。遇夏令时重复小时，保留能区分的偏移，否则标记该点不确定，禁止拼接两条测量。

**兼容选择**　窗口明细是内部 `ForecastWindow`，由 Java 在正文前生成带当地日期、实际取样时刻、单位及缺测说明的摘要。现有 `evidence.weather` 只放窗口内一个真实小时，优先用户指定的覆盖点，否则最早有测量的点。正文写明「天气卡片显示其中的 07 时」，不把区间值塞进 `validAt`。旧记录、分享、JSON、SSE 形状不变，完整窗口卡片留给另行授权的跨仓库迭代。若摘要和卡片可能不一致，阻止该回答进入发布。

**合成验收示例**　服务端时钟为 12 月 19 日北京时间 13:21，选中的界面城市为北京。第 2 节第二份候选应生成 `OTHER + 深圳 + TOMORROW + WINDOW + WEATHER_DELTA`，不访问站主记录。若本地时区确认是 Asia/Shanghai，则查询 12 月 20 日。假设四点温度依次为 8、缺失、10、11°C，摘要只能说「07、09、10 时预报 8–11°C，08 时缺测」，天气卡片为 07 时 8°C。禁止拿 13 时补齐缺测。

**失败处理**　分类关闭、超时、并发拒绝、无效输出时，保留原有明确单意图、显式时间和受控 UI 输入。复杂追问缺可信参数则询问，不能把首个正则命中当高置信度地名。区分 `CITY_REJECTED / AMBIGUOUS_CITY / DATE_UNRESOLVED` 等调用前原因与现有 `SEARCH_FAILED / FORECAST_FAILED / HOUR_MISSING / TIMEOUT`。上游失败不等于城市缺失，不自动重试，不拿搜索网页、上轮数据或模型常识填补天气。

## 4. P1 主题证据与回答

- **检索计划**　从有序主题中选最多两个当轮知识需求，具体问法优先于泛化赛事主题。首轮选 FUELING 和 RACE_PREP。次轮只取天气，沿用补给主题说明变化，不重复拉取整套知识。纯统计、明确无关、危险症状和未授权情况保持零无关检索。
- **预算**　两个本机查询共享原书籍阶段 3 秒，沿用相似度、重排和阈值。按 chunk ID 去重，优先每个有效主题一段，再按排名补到总计 3 段，每段最多 1200 字。投机预取也计入两次上限，专项多主题路径默认停用旧的无差别预取。保留非专项未分类严格阈值。
- **证据覆盖**　每个主题记录 `SUPPORTED / PARTIAL / MISSING / UNAVAILABLE` 与可用证据编号。章节题名或词命中仅代表相关性，不能单独确认剂量。支持一般补给原则的材料可以支撑原则，不能支撑特定产品粒数。模型不得把他人的训练例子当成用户经历。
- **补查**　未覆盖的最高优先级知识主题最多补查一次。Java 将枚举映射为固定公开词，营养和补充剂采用可信健康域名白名单，与主意图无关。复用原开关、访客/站主额度和超时。只问天气、指定书籍、私有记录、危险症状时不补查。网页失败不丢书籍、天气或已核验事实。
- **呈现**　主机选择 `DIRECT / RACE_CHECKLIST / FUELING_GUIDE / WEATHER_DELTA / CLARIFY`。由 PromptCatalog 按需拼入场景规则，统一普通与赛事准备提示，移除互相冲突的固定分段要求。沿用引用回答最多 8 段、每段 600 字符和原文保护。简单问题直答，复杂建议按行动顺序，追问最多一个。
- **数字边界**　首期不生成个性化药物、铁剂、咖啡因或盐丸处方。普通碳水只在用户提供已练过的目标和产品每份含量时由 Java 换算。示例为用户自述每小时 40 g、预计 2 h、饮料共 30 g、每包胶 25 g，剩余量为 50 g，折合 2 包。饮料摄入未知不能默认为零，非整数不向上取整强迫吃完。保留原始时长和包、袋、支、份等单位，按分钟输入时先用分数求整份与余量。每份含量不能当成每包，饮料每瓶含量不能当成全程总量。同轮明确提到补充剂又改口问途中补给时，只给定性建议，停用历史数量。该算例是单位换算，不构成目标推荐。数值依据不足时保留条件式建议。
- **输出校验**　天气数字和换算结果由 Java 渲染。模型只给行动含义，禁止补造数字、引用或赛事事实。涉及剂量及跨来源的专项答案先缓冲校验再发正文，校验失败丢弃违规段，必要时只留已核验事实和安全提示。混合证据中书籍走 E 编号，网页由主机独立绑定公开来源，禁止将网页伪装为书籍。其余路径保留逐段校验。自动校验不能证明全部语义蕴含，仍需人工核对。
- **流式一致性**　阶段开始前检查 deadline 和取消。已发正文后不得改口、二次补查或重放前缀。沿用 `delta/done/error`，站主保存成功后才发 done。重试同一 `clientTurnId` 不重复调工具。回看不重新取天气。

## 5. 性能、观测与回退

- **预算**　继续使用 30 秒请求限制、站点分类上限 3 秒、并发许可 2、输出上限先沿用 640 tokens。分类最多一次，禁止失败后再加一次模型纠错。先测截断和排队再讨论调整。总时间不足时优先天气和主问题，跳过次要补查。统计所有实际模型调用，区分分类、站主审核、回答和原有引用降级。
- **配置**　新增 `RUN_AGENT_SITE_CHAT_UNDERSTANDING_MODE=OFF|WEATHER|FULL`，默认 OFF。OFF 保留原链路，WEATHER 启用共享理解与时段天气，FULL 再启用分主题检索和回答策略。两档均服从现有 `RUN_AGENT_SITE_CHAT_INTENT_MODEL_ENABLED` 总开关。总开关关闭时禁止分类，专项仅保留可安全确定的输入及澄清。另设独立离线比较入口，不对真实用户静默双调用。
- **排障**　保留原 requestId、天气失败计数与首段计时。新增 `runagent.chat.understanding` 按固定 outcome 统计通过、降级及原因，`runagent.chat.forecast.plan` 按 kind 与 outcome，`runagent.chat.topic.coverage` 按 topic 与 status。指标与日志均不存问题、原文片段、地点、精确日期、模型原始输出、工具实参、站主数据或异常正文。requestId 仅作日志关联。
- **回退**　按 FULL → WEATHER → OFF 缩小影响。环境变量变更按现行部署流程重建后生效。若回到 OFF 会重现已知误查，优先保留通过验收的 WEATHER 版本。若故障来自 WEATHER，提供配置 `RUN_AGENT_SITE_CHAT_FORECAST_PAUSED=true`（默认 false），直接跳过站点天气工具并明示不可用，再排查或回滚。该开关仅在含此实现的版本生效。无索引格式、SQLite 或 HTTP Schema 迁移。生产变更须单独授权。
