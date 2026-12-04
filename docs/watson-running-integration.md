# Watson Running Integration Boundary

## 项目关系

[Watson Running](https://github.com/bells/watson-running) 是 RunAgent 对应的前端和跑步数据展示项目，生产站点为 <https://run.watsonzhu.cn/>。RunAgent 是独立的 Java AI 后端。

```text
watson-running                           run-agent
React / TypeScript                      Java 21 / Spring Boot
地图、图表、统计、历史展示       REST    Spring AI / ChatClient
RunAgent 对话与分析界面        <----->   AI 分析与服务端安全边界
浏览器流式交互                  SSE     Running Tool / 未来 Memory / RAG / MCP
```

两个项目不是 monorepo，也不共享构建系统或运行时密钥。

## 当前状态

站点使用版本化问答和会话接口，开发环境另有未版本化 API。

| API | 协议 | 当前作用 |
| --- | --- | --- |
| `POST /api/v1/chat` | JSON 或 UTF-8 SSE | 访客或站主问答，可返回书籍、天气及赛事依据 |
| `POST /api/v1/conversations/{id}/turns` | JSON 或 UTF-8 SSE | 站主保存轮次，通过 `clientTurnId` 幂等重试 |
| `POST /api/chat` | JSON | 普通跑步问答，可调用 Running Tool |
| `GET /api/chat/stream` | UTF-8 SSE | 流式跑步问答，可调用 Running Tool；事件名为 `token` / `error` |
| `POST /api/intent` | JSON | 把自然语言映射为 `RunningIntent` |

### v1 聊天流式契约

两个 POST 路径沿用现有 JSON 请求、身份校验和限额。客户端发送 `Accept: text/event-stream, application/json` 请求 SSE，并按响应 Content-Type 读取。JSON 客户端可继续发送 `Accept: application/json`。

| SSE 事件 | JSON data |
| --- | --- |
| `delta` | `{"text":"…"}`，按顺序追加的临时文本 |
| `done` | 与原 JSON 成功响应相同。普通聊天返回 `{requestId,content,evidence?}`，站主会话返回已保存的轮次 |
| `error` | `{status,requestId,code,message}`，安全错误及对应的状态码 |

鉴权和请求校验失败仍返回 HTTP JSON 错误。SSE 首个注释刷新响应头，`X-Request-Id` 可用于排查。站主重放以最终轮次中的原始请求 ID 为准。书籍引用、赛事证据和训练统计等需要完整验证的结果可直接发送 `done`。服务端沿用 30 秒执行时限。浏览器取消时关闭连接，丢弃临时文本。站主轮次以成功写入为准，写入后若连接中断，可用同一 `clientTurnId` 重试读取结果。

## 职责划分

### Watson Running

- React/TypeScript 页面、响应式交互、地图、图表、统计和历史展示。
- RunAgent 对话入口、流式内容呈现、取消、重连和错误反馈。
- REST/SSE 对应的 TypeScript 类型与浏览器请求生命周期。
- 现有 Python 同步、清洗和静态资产生成流程。

### RunAgent

- Java 21 / Spring Boot 服务端运行时。
- Spring AI 模型接入和 System Prompt。
- 请求校验、服务端错误语义和敏感配置保护。
- 当前阶段的只读 Tool Calling，以及后续 Agent Loop、Memory、RAG、MCP 和 Evaluation。

模型密钥、平台凭据、Memory 和 Agent 编排只能存在于 RunAgent 服务端，不能打包进前端。

## 正式接入前的契约要求

当前 `/api/*` 接口可以继续用于 v0.2 学习和 smoke test。正式让 Watson Running 调用时，应先定义版本化 `/api/v1/*` 契约，并完成以下事项：

1. Java record 与 TypeScript interface/union 一一对应。
2. 给 SSE 定义稳定的 event name、typed data、request id 和明确的 complete/error/cancelled 终态。
3. 明确超时、取消、有限重试、重复事件与断线重连语义。
4. 使用结构化错误码，前端不得解析异常字符串判断业务状态。
5. 通过环境变量配置 RunAgent base URL；本地和生产环境不能硬编码为同一个地址。
6. 按实际部署域名配置受限 CORS；默认不开放 `*`。
7. 为两仓库维护相同的 JSON/SSE contract fixtures 或契约测试。

在出现经过验证的双向实时需求前，保持 REST + SSE，不提前增加 WebSocket。

## 跑步数据与隐私

Watson Running 的数据生成流程会产生 SQLite、GPX/TCX/FIT、`activities.json` 和 SVG 等相互关联的资产，其中轨迹可能暴露精确位置。

当前及未来 Running Data Tool 应遵循：

- 默认只读；v0.2 使用显式配置的本地生成文件，正式集成再评审 API 或受控导出，不直接修改前端仓库数据库。
- 只向模型发送完成问题所需的最少字段和最小时间范围。
- 在进入 RunAgent 或 LLM 前复用/强化 Watson Running 的轨迹隐私过滤。
- 默认不发送原始 GPX、精确起终点、平台凭据、仓库 Secret 或未脱敏备注。
- 对里程、配速、时间、PB 和聚合结果增加确定性计算与测试，不能完全依赖模型心算。
- 所有 Tool 输出都视为不可信输入，进入 Prompt 前进行大小、类型和权限校验。

## 不属于当前接入范围

- 把两个仓库合并成 monorepo。
- 把 Python 数据同步管道迁移到 Java。
- 让浏览器或模型直接读取 SQLite/原始轨迹。
- 从 RunAgent 写入、删除或批量修复活动记录。
- 在 v0.2 中提前实现更多 Tool、Memory、RAG、MCP 或复杂认证。
