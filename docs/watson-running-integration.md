# Watson Running 集成边界

[Watson Running](https://github.com/bells/watson-running) 提供跑步页面和助手。RunAgent 负责站点 API、模型和证据编排。[Running MCP Server](https://github.com/bells/running-mcp-server) 提供只读跑步统计。三个项目各自构建，站点在 Vercel，两个 Java 服务在香港同机运行。

```text
浏览器 → Watson Running 同源路由 → Caddy → RunAgent
                                                  ↓
                                     Running MCP Server（回环）
                                                  ↓
                                          公开与私有快照
```

聊天和站主轮次可从同源转发请求读取单个 `X-Vercel-IP-Country` 两字母国家码，帮助解释赛事问题里的“国内”。它只能提示网络出口所在地区，可能受代理影响，不能用于鉴权或认定用户国籍。缺失、重复或无效时忽略，无需浏览器提交 IP 或坐标。详见[国籍与成绩来源](marathon.md#国籍与成绩来源)。

## 聊天天气与分享

普通问答和站主轮次在 JSON、SSE `done` 与历史记录中沿用 `evidence.weather`。多日查询可带 `dailyForecasts`，按当地日期升序返回 1–2 项，每项有 `date`，可选 `minTemperatureC`、`maxTemperatureC`、`maxPrecipitationProbability` 和 `maxWindKph`。部分缺失时保留对应日期，仅有日期的项表示当天无可用数据。全部缺失时返回 `UNAVAILABLE`。日预报不填 `validAt`。既有小时预报、赛事准备内部证据和旧会话不增加该数组。

前端分享单轮和整段会话时，逐轮附上页面显示的书籍来源及天气依据，保留无匹配或暂不可用提示，跳过缺失和 `NOT_REQUESTED` 的依据。分享只读取现有记录，不重新查询天气。普通复制回答只取正文。

## 当前站点 API

| 接口 | 协议 | 用途 |
| --- | --- | --- |
| `POST /api/v1/chat` | JSON 或 UTF-8 SSE | 访客与站主问答。访客可提交有界历史 |
| `GET /api/v1/conversations`、`GET /api/v1/conversations/{id}`、`DELETE /api/v1/conversations/{id}` | HTTP | 站主列出、回看、删除会话 |
| `POST /api/v1/conversations/{id}/turns` | JSON 或 UTF-8 SSE | 保存站主轮次。同一轮次重试复用 `clientTurnId` |
| `POST /api/v1/training/stats` | JSON | 含首尾最多 366 天的日期汇总，或标准距离的近似 PB |
| `GET /api/v1/runs/{runId}/review`、`POST /api/v1/runs/{runId}/review` | JSON | 读取或生成复盘，按服务端访问范围校验 |

站主发送 Bearer 令牌。启用公开访问后，访客省略 `Authorization`。站点透过同源路由访问后端。开发用的未版本化端点保持各自的契约，其中 `GET /api/chat/stream` 使用 `token` 和 `error` 事件。

## 公开跑步复盘

`RUN_AGENT_PUBLIC_REVIEW_ALL_PUBLISHED=true` 时，访客 GET 和 POST 均先校验网站发布的 `run-review-evidence/index.json`，例如 `{"schemaVersion":1,"runIds":[42,43]}`。清单只含与单次复盘证据对应的唯一正安全整数 ID。RunAgent 从固定的 `RUN_AGENT_RUN_REVIEW_EVIDENCE_BASE_URL` 读取，限 256 KiB、3 秒且不跟随重定向。成功缓存 15 秒，刷新失败缓存错误 2 秒并返回 503，过期名单和静态名单都不兜底。未列出的活动返回 404。站主读取独立报告，生成仍需校验单条证据。站点数据发布不会自动消耗模型额度。

### 分段复盘

报告兼容原有 v1 字段。`pacing` 可选，至少五个有效整公里时提供。每段 `sections[]` 包含起止公里序号 `fromKm/toKm`（从 1 开始，含两端）、移动时间区间 `[startSecond, endSecond)`、每公里均配 `paceSecondsPerKm` 和区间内最快、最慢单公里配速 `fastest/slowest`，配速均为秒。尾段只计入设备总量。连续变化要求相对前 3–5 公里的中位数变化至少 6% 且至少 15 秒，连续三公里并覆盖剩余距离的至少四分之三。没有明显变化时按整公里分组。

仅在单一内部分段不超过 180 秒、比中位数快至少 90 秒、用时不超过中位数和左右邻段的 65%，且邻段差不超过中位数的 15% 时标记 `suspectKm` 和 `caution`。这是保守的异常提示，不能确认 GPS 原因。此时 `mode=SUMMARY` 保留设备总量，分段另见 `pacing`，不提供受异常影响的前后半程均配。原始采样留在站点，模型只接收原有白名单指标、训练提示与可用书籍依据。

新生成报告使用证据算法版本 2。读取或重复提交已有旧报告时，在生成服务可用、活动 ID 和总量匹配的条件下，依据当前发布分段只读重算，标记 `pacing.reanalyzed=true`。保留原生成时间，不消耗模型额度、不覆盖原文件，不把旧书籍来源标作新分析依据。读取失败或没有足够分段时仍可回看原报告。

## v1 聊天流式契约

两个聊天 POST 路径沿用 JSON 请求、身份校验和限额。客户端发送 `Accept: text/event-stream, application/json`，按响应 Content-Type 选择解析方式。JSON 客户端可发送 `Accept: application/json`。

| SSE 事件 | JSON data |
| --- | --- |
| `delta` | `{"text":"…"}`，按顺序追加的临时文本 |
| `done` | 与 JSON 成功响应同形。聊天返回 `{requestId,content,evidence?}`，站主会话返回已保存的轮次 |
| `error` | `{status,requestId,code,message}`，安全错误及对应状态码 |

鉴权和参数校验失败以 HTTP JSON 返回。SSE 首个注释可刷新响应头，`X-Request-Id` 用于排查。带书籍引用的回答按段落生成：每个段落先通过引用校验和原文校验，再作为一个或多个 `delta` 发出，天气提示先于正文发出；命中书籍原文的段落及其后内容不发出，已发出的段落保留，所以 `done` 始终以已发出的文本开头；最终 `done` 里的 `content` 是完整回答，客户端用它整体替换临时文本即可。赛事赛报可有一次受限的结构化提取，Java 校验后排版。赛报和纯统计仍直接发出 `done`。服务器执行时限为 30 秒，浏览器等待上限为 60 秒。连接取消或缺少终态时，界面丢弃临时文本。站主轮次以成功写入为准，若写入后连接中断，用相同会话 ID 和 `clientTurnId` 重试可读回原轮次及原请求 ID。详见 [会话历史与模型上下文](memory.md)。

## 统计和赛事证据

- 「前年」以北京时间请求日计算。「2024 年」「23 年」等明确历史年份查询对应自然年，当年查询截至当天。规则可解析的请求直接向 Running MCP 查询，模型可补全改写或追问，Java 负责校验原文中的日期、对象及访问范围。历史答复数字不会替代本次工具结果。
- 访客统计使用 `scope=PUBLIC`，站主可按权限查私有快照。回答地点时使用公开聚合。RunAgent 用总移动秒数和总公里数计算汇总配速，`dataThrough` 表示所选快照最新活动日。
- 明确的赛事问题优先走赛事事实链路。精英阵容以当前届次为范围，可核对中文报道及世界田联赛前名单，并按男女组列出主要选手和来源。赛前名单、参赛确认及实际成绩按来源语义展示。[赛事证据规则](marathon.md)

## 仓库职责与隐私

- Watson Running 管理 Python 数据同步与公开静态资产，经 React/TypeScript 呈现两套主题、对话与复盘。浏览器负责展示流式草稿、取消、错误状态和访客本地存储。前端提交范围限定为接口约定的正文、有限历史、可选城市及时间或活动 ID。
- RunAgent 拥有鉴权、查询范围、证据筛选、模型调用和站主持久会话。模型密钥只留在服务端。
- Running MCP Server 按 Host 明确选择的范围读取隔离的公开和私有导出。轨迹、精确起终点和原始活动数据不进入聊天请求、模型上下文或日志。[快照同步与回滚](../deploy/README.md#活动数据)

改动跨仓库契约时同时检查 Java record、TypeScript 类型、同源转发、访问范围、错误码和兼容行为。验证优先使用合成数据，生产验收另行记录实际环境和覆盖范围。[前端 JSON 与 SSE 契约](https://github.com/bells/watson-running/blob/main/docs/contracts/runagent-v1/README.md)

### 排名行与赛报照片

沿用 Markdown 正文，JSON、SSE `done` 和历史接口不新增字段。服务端只为已采信且图注匹配的总榜行追加可选图片。下面是合成示例。

```markdown
2027-01-01 青溪女子半程马拉松成绩（公开报道，完整官方榜单待核实）

**女子半程**

- 总榜第一名：林甲，1:14:23（净成绩） 〔1〕 ![赛报照片·林甲](https://cdn.xkb.com.cn/webpic/W0202701/W020270101/W020270101123456789012.jpg)

来源 〔1〕[www.xkb.com.cn](<https://www.xkb.com.cn/articleDetail/123>)
```

Classic 和 Dashboard 只对上述排名行启用照片。姓名、来源编号、原文和图片地址必须匹配新快网的 HTTPS 规则。浏览器直接向该 CDN 请求照片，采用懒加载和 `no-referrer`。点击照片打开报道原文，缺图或加载失败保留名次和成绩。官方领奖台可展示排名样式。普通 Markdown 图片仍不加载。
