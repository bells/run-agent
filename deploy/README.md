# RunAgent 私有部署

[GitHub Actions 自动部署与回滚](production.md)和本地部署共用双服务发布包与服务器锁。自动部署默认关闭。

本地工作站或 GitHub Runner 构建 Git 提交对应的 Java 21 JAR。Linux 主机基于固定的 Temurin 镜像组装容器。RunAgent 的 HTTP 端口只发布到宿主机的 `127.0.0.1:18080`。服务器需要 Docker Engine、支持 `--wait` 的 Compose、Bash 和 `flock`。发布账号通过 Docker 权限或已有的非交互 sudo 操作容器。

## 首次准备

核对 SSH 主机指纹。可用可信的 SSH 别名，或通过 `RUN_AGENT_SSH_KNOWN_HOSTS` 指向经核验的主机指纹文件。在服务器由部署账号创建权限为 0700 的 `~/.local/share/run-agent`，并在其中用 0600 权限保存 `provider.env`。

```dotenv
AI_GATEWAY_BASE_URL=https://api.deepseek.com
AI_GATEWAY_MODEL=deepseek-flash
AI_GATEWAY_API_KEY=<your-provider-key>
```

同机私有 MCP 部署需要 `private-chat.env`，权限为 0600。设置 `RUN_AGENT_PRIVATE_CHAT_ENABLED=true`，并将服务器生成的 48 位十六进制令牌放到 `RUN_AGENT_PRIVATE_CHAT_TOKEN`。可用 `openssl rand -hex 24` 生成令牌。公网代理的默认为 `POST /api/v1/chat` 和 `POST /api/v1/training/stats`，单次复盘配置见本页后文，示例见 [Caddyfile.example](Caddyfile.example)。两条路由使用同一私有令牌，模型密钥只留在服务器。训练统计在同机 MCP 部署中启用，统计查询由服务端完成。

## 发布与回滚

在 RunAgent 工作树用 Java 21 执行。以下命令中的 `run-agent-hk` 为 SSH 目标。

```bash
./deploy/deploy.sh check run-agent-hk
./deploy/deploy.sh deploy run-agent-hk main
./deploy/deploy.sh rollback run-agent-hk
```

脚本从指定提交读取发布脚本、Dockerfile 和 Compose 配置，并构建 JAR 后经 SSH 上传。每次发布目录和镜像标签都记录完整的源提交 SHA。新版本健康后才切换发布状态。启动失败会恢复上一次健康版本，SSH 中断会在下一次发布操作时检查并恢复。单服务更新和回滚会有短暂的服务中断。模型连通性须用独立的真实问答验证。

```bash
ssh -N -L 127.0.0.1:18081:127.0.0.1:18080 run-agent-hk
```

可在本机通过隧道连通性测试 `POST http://127.0.0.1:18081/api/v1/chat`。同机私有部署关闭旧版模型路由，通用问答和训练统计分别使用两条版本化私有路由。`provider.env` 和 `private-chat.env` 的更新在下次容器重建时生效。服务端保存当前与上一次健康发布的引用，可审计的镜像版本保存在 Docker 中。按磁盘余量管理历史镜像。

## 活动数据

输入使用已生成的 Watson Running 活动 JSON。先用合成数据验证，再将已获授权的个人快照同步至服务器。训练统计查询只在服务器端处理。

```bash
./deploy/deploy.sh sync-data run-agent-hk /path/to/activities.json
./deploy/deploy.sh rollback-data run-agent-hk
```

导出器检查日期、移动时长、距离和活动 ID，输出 Run 记录的内部 ID、活动类型、距离、移动时长和本地日期。日期以当天零点写入，兼容旧版本的时间戳格式。内部 ID 由本机密钥派生，密钥默认首次生成到 `~/.local/state/run-agent/export-key`，权限为 0600。需要迁移到另一台发布机器时，可用 `RUN_AGENT_EXPORT_KEY_FILE` 指向同一密钥以保持 ID 稳定。

服务端校验 8 MiB 的快照大小上限和 SHA-256 后原子替换。容器从只读目录读取，更新无需重启。重复同步相同快照保留原回退点。SSH 中断后，下一次快照操作先完成已登记的原子替换。回退恢复上一份快照，首次导入的回退会恢复为未配置数据。私有快照存入私有 MCP 发布专用的 `private-data` 目录。旧版和单服务发布继续挂载原有的 `data` 目录，软件回退可与私有快照回退独立执行。

## 同机 Running MCP Server

```bash
./deploy/deploy.sh deploy-mcp run-agent-hk /path/to/running-mcp-server <run-agent-sha> <mcp-sha>
```

此模式从指定 Running MCP Server 提交构建第二个镜像。两仓均默认使用各自的 `HEAD`。两个进程使用 Linux 主机网络并绑定回环。MCP 在 `127.0.0.1:8090/mcp` 提供工具，独自挂载数据目录。RunAgent API 仍使用 `127.0.0.1:18080`。RunAgent 的启动健康检查需要发现三个 Running MCP 工具。更新 MCP 版本时用同一命令重新发布，以便 RunAgent 在启动时重新发现工具。回滚会按上一次健康发布的配置恢复单服务或双服务。

只发布 RunAgent 业务修复时，仍按生产的双服务模式发布，显式采用当前激活发布目录的 `mcp-revision`。发布后核对激活 ID、两个容器的健康状态和 RunAgent 的 `/actuator/health`。

## 宿主机持久日志

在有 systemd 和 rsyslog 的 Ubuntu 宿主机，将本仓库的 `deploy/host-logs/` 复制到宿主机，再以 root 执行该目录下的 `install.sh`。它安装专用的 `run-agent-logs.service` 和两份 Compose 日志配置。发布与回滚先用短命容器检查 Docker 到日志 socket 的连通性。恢复中断的发布时，可在收集器故障后临时用原 Docker 日志配置恢复上一版服务。首次切换前可把现存的 `docker logs --timestamps` 保留在相应服务的宿主机文件中，避免容器替换时失去可读历史。

每个服务在 `/var/log/run-agent/` 中保留一个当前文件和最多两个历史文件，到约 10 MiB 时轮转。RunAgent 文件名为 `run-agent.log`，Running MCP 为 `running-mcp.log`。历史文件后缀为 `.1` 和 `.2`。排障时使用宿主机文件搜索请求 ID。

```bash
sudo grep -hF -- '<requestId>' /var/log/run-agent/run-agent.log*
sudo journalctl -u run-agent-logs.service
```

## 站点聊天意图路由

在包含[多轮专项](../docs/site-assistant.md#多轮咨询)的版本上，通过 `private-chat.env` 切档。变更需重建 RunAgent 容器，不涉及 SQLite、书籍索引或前端协议迁移。先在非生产环境完成以下检查。

| 配置 | 作用与验收 |
| --- | --- |
| `RUN_AGENT_SITE_CHAT_UNDERSTANDING_MODE=OFF` | 默认档。沿用原链路，已知某些追问会误提取城市。核对旧统计、赛果和会话回放 |
| `RUN_AGENT_SITE_CHAT_UNDERSTANDING_MODE=WEATHER` | 模型一次理解当前问题和有限用户历史。核对同组两轮对话的地点、当地日期、整点范围、天气卡片及两种身份的统计调用 |
| `RUN_AGENT_SITE_CHAT_UNDERSTANDING_MODE=FULL` | 再启用按主题找书、补查和回答校验。检查补给与补充剂纠正、来源及用量。比较相同条件下的首段、总耗时及模型调用数 |
| `RUN_AGENT_SITE_CHAT_FORECAST_PAUSED=true` | 默认 false。独立暂停所有站点天气调用，保留服务不可用说明。仅含该开关的版本生效 |

按[评测手册](../docs/evaluation.md)验收后再决定是否发布。每次切档后核对健康、MCP 工具发现、书籍就绪、同源问答和[分类与天气指标](../docs/observability.md#站点多轮咨询排查)。发现错误用量时从 FULL 退到已验收的 WEATHER。发现错城或错日时先暂停预报，核对版本和地点解析再回退。重建后复测合成问题，次日复核错误与延迟。切回 OFF 会恢复旧地点解析行为。

以下为默认档的分类与历史验证记录。WEATHER、FULL 均停用旧的并行预取，总开关关闭时也不另调独立赛果识别模型。

`RUN_AGENT_SITE_CHAT_INTENT_MODEL_ENABLED` 默认是 `true`，设为 `false` 可恢复纯规则的站点首层路由。分类最多等 3 秒，超时或返回无效结构时继续使用规则结果。`runagent.chat.stage.duration` 和 `runagent.chat.degraded` 的 `site_intent_model` 阶段记录分类的耗时和降级次数。

使用支持 DeepSeek `thinking` 参数的网关时，可将 `RUN_AGENT_SITE_CHAT_INTENT_MODEL_DISABLE_THINKING` 设为 `true`。它只影响站点结构化分类，默认是 `false`。

分类结果经 Java 校验后才采用，校验接受模型的几种等价写法，避免把正确的意图丢掉：非站主意图下字段全为空的 `activity` 对象和多余的 `trainingAdvice` 都按「无」处理；访客询问自己的记录并附带要建议时照常采纳，主机先回答没有个人数据；英文问句里的裸年份（如 `in 2025`）按该年的站主统计查询；赛事需求与意图矛盾时（例如既问赛道又问赛前补给）按需求对齐。2026-12-06 用线上同款模型复测，这些校验让与标签一致的分类调用从 66% 升到 93% 以上。

跑者赛果（「昨天某位跑者拿第一没」「她枪声成绩多少」）由同一次分类一并给出候选，不再为它单独调用模型；候选经 Java 校验后才查证，细节见 [赛果判定](../docs/marathon.md)。把 `RUN_AGENT_SITE_CHAT_INTENT_MODEL_ENABLED` 设为 `false` 时赛果改由独立的一次识别判定，日志里会出现 `athlete_result_route`。

这次合并省掉的是规则无法归类的训练和知识类问题上的一次模型调用：此前它们先过独立的赛果识别，再由站点分类器分类。赛果问题和规则能直接回答的赛况问题此前也只调用一次（独立的赛果识别，线上平均约 0.6 秒），现在换成站点分类器（2026-12-13 线上单次 0.6–1.2 秒），净变化在噪声范围内。可能问赛果的问题先分类、后走赛事规则；其余问题仍然是规则先答、答不了才分类。

容器重启后的第一次分类偏慢，可能超过 3 秒上限。2026-12-13 发布后的第一个请求就因此没有走赛果路径，改由普通回答处理；随后的请求正常。

承接上一句的追问（例如「为什么要练这么慢？」）不按非跑步问题处理：即使规则和分类器都无法归类，也用上一条问题加本句检索书籍。「那去年比呢」这类同比追问在分类之前就由统计快照回答。

规则无法归类的请求在做结构化分类的同时并行读取书籍证据，省去分类之后再检索的一次等待，本机实测一次检索约 50 毫秒。分类结果改判为赛事、非跑步问题或需要天气预报时，预取结果不被采用，按最终路由重新取证据。未被采用而仍在进行的检索不中断，由证据收集自带的 3 秒超时约束：中断会让嵌入调用以失败收场，被记成一次检索失败并留下一条没有接收者的错误日志。请求本身失败或超时时才中断。预取只包含书籍检索，不发起天气查询。

系统提示由三部分组成：核心规则、按需加入的天气规则，以及已校验意图自己的规则（`prompts/site-chat/`）。修改某个意图的回答要求时改对应的文件，不要把多个意图的规则写回核心文件。追问只在缺少会改变答案的事实时提出，且最多一个。

书籍检索的三条规则由 Java 执行。承接上一句的追问（例如「那碳板呢？」）在检索时带上上一条用户问题；送给模型的片段是最多 1200 字的完整开头，重排仍只看每个片段的前 650 字；规则和分类器都无法归类的非跑步问题不检索书籍。分类器不可用或超时，而规则也无法归类时，改用更严格的阈值 `RAG_UNDETERMINED_SIMILARITY_THRESHOLD`（默认 `0.6`，不低于 `RAG_SIMILARITY_THRESHOLD`）。
## 引用回答的长度与降级

启用 `RAG_CITATIONS_ENABLED=true` 后，书籍类回答由模型输出带引用的段落，输出上限为 3000 token，普通回答为 1500。输出被截断时，服务保留其中完整的段落并在回答末尾说明；没有一个可用段落时，剩余请求时间不少于 10 秒才会再生成一次不带编号引用的普通回答，否则返回 `502 AI_SERVICE_ERROR`。只有模型主动返回空段落才显示「书籍依据不足」。伪造的引用编号和模型自写的引用标记仍整段丢弃，降级后的回答同样要先通过原文校验。

使用支持 DeepSeek `thinking` 参数的网关时，可将 `RUN_AGENT_SITE_CHAT_ANSWER_DISABLE_THINKING` 设为 `true`，在回答生成时关闭推理，避免推理占用输出预算。默认是 `false`，不影响分类和赛事抽取各自的开关。

以 SSE 发起的请求，带引用的回答按段落流出：每个段落通过引用校验和原文校验后立即作为 `delta` 发出，有不利天气提示时提示先发出，`done` 里的 `content` 仍是完整回答。被判定为照搬原文的段落不会发出，其后的段落也不再生成，此时返回固定说明并计入 `excerpt_blocked`。首个 `delta` 的耗时见 `runagent_chat_stream_first_delta_seconds`。
`runagent_chat_cited_answer_total` 按 `outcome` 区分 `parsed`、`salvaged`、`declined`、`rejected`、`fallback` 和 `fallback_failed`，除 `parsed` 外都同时计入 `runagent_chat_degraded_total` 的 `model` 阶段。应用日志对每次引用回答生成记录一行 `Site chat answer`，流式和非流式都有，只含结束原因、token 用量和耗时。流式回答在最后一段之后短暂等待供应商的收尾帧，以取得真实的结束原因和用量；供应商没有上报用量时记 `unknown`，不记 0。2026-12-06 的线上探测中，需要长答案的训练类问题都返回了依据不足；发布后用同类问题确认 `fallback` 及以上结果趋近于零。

## 生产指标与任务告警

生产容器将 `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,prometheus` 放在服务器环境文件中。Actuator 保持绑定 `127.0.0.1:9091`。`monitoring/scrape.py` 以具备宿主机日志和定时任务 journal 读取权限的部署用户运行，绑定 Prometheus 所在 Docker 内部网桥地址。从该网桥抓取的目标如下，端口默认 `19091`。

| Prometheus job | 抓取路径 | 内容 |
| --- | --- | --- |
| `runagent` | `/actuator/prometheus` | Spring、JVM、HTTP 及聊天业务指标 |
| `runagent-jobs` | `/jobs/metrics` | 成绩补采、破三快照和赛历快照任务的最近成功时间及最后一次结果 |

`runagent_chat_duration_seconds_count` 按 `intent` 和 `outcome` 区分有来源、部分证据、无证据、待补充及降级。HTTP 状态和请求总耗时仍以 `http_server_requests_seconds_*` 为准。`runagent_chat_stage_duration_seconds_*` 提供各阶段耗时，`runagent_chat_evidence_total` 和 `runagent_chat_degraded_total` 记录证据结果和降级。指标使用固定枚举，不包含请求 ID、问题、姓名或正文。聊天业务时长记录应用执行，可能晚于外层 HTTP 超时。

站点聊天的流式回答用 `runagent_chat_stream_first_delta_seconds` 记录从请求开始到第一个 `delta` 的耗时，按 `intent` 区分，直方图桶为 1、2、3、5 秒；目标是在 2 秒内发出第一段文字。

启用赛事模块后，`runagent_marathon_calendar_snapshot_age_seconds` 是应用当前使用的赛历快照的年龄，`runagent_marathon_calendar_snapshot_file_loaded` 为 `1` 表示读到的是同步文件而不是随 JAR 发布的内置赛历。两项都没有标签。上游 HTTP 403 导致无法采集且当前快照有效时，任务记录 `SKIPPED` 并正常结束，快照年龄继续增长。安装与排查见 [赛历快照定时同步](../docs/marathon-calendar-schedule.md)。

把 `monitoring/run-agent.rules.yml` 的规则组加入现有 Prometheus 配置，保留 Alertmanager 的已有路由。`runagent_job_last_result` 的 `1` 表示成功，`0` 表示失败，`-1` 表示没有观察到历史完成。失败持续两分钟触发告警，最近成功超过 26 小时持续十分钟触发超期告警。候选数为零、快照校验后无需更新都算成功。`RunAgentMarathonCalendarStale` 在赛历快照年龄超过 26 小时持续十分钟后触发，它由应用上报，不依赖任务是否安装。发布前用 `promtool test rules monitoring/run-agent.rules.test.yml` 验证规则。上线后核对两条目标为 `UP`，并检查每项任务的最近成功时间与告警健康状态。

香港使用已有的 `docker_default` 网桥和 `run-agent-metrics-bridge.service`。更改抓取配置前备份 `/home/docker/prometheus.yml` 和 `/home/docker/alerts.rules`，用现有容器中的 `promtool` 校验后热加载。回退时恢复备份并重新加载 Prometheus。桥接服务依赖宿主机持久日志和任务 journal，各任务记录应覆盖至少一个完整运行周期。更新桥接脚本后重启 `run-agent-metrics-bridge.service`。

## 生产探测

`bash deploy/smoke-public.sh` 检查首页、汇总页和两条 API 的访问策略。启用 `RUN_AGENT_PUBLIC_API_ENABLED=true` 时验证匿名统计和聊天参数校验，其余配置验证匿名拒绝。GitHub Actions 定时运行探测。

部署后按变更范围补做真实请求。年度统计检查明确年份及相对年份是否指向同一日期区间，数字与公开训练汇总一致。赛事名单检查届次、赛前名单语义和来源链接。版本化聊天分别核对 JSON 和 SSE，确定性答复允许直接发出 `done`。连续测试聊天时，按同一访问范围至少 4 秒的全局起始间隔发请求，遇到 `429` 等待再试。授权站主的会话与私有统计单独验收，记录请求 ID 和结果状态即可。

用评测集做整批复测，下面三个任务都以匿名访客身份请求，只出报告，不修改任何配置。

```bash
SITE_CHAT_PROBE_BASE_URL=https://run.watsonzhu.cn ./gradlew siteChatProbe
SITE_CHAT_PROBE_BASE_URL=https://run.watsonzhu.cn SITE_CHAT_PROBE_ID_PREFIX=training- ./gradlew siteChatProbe
```

探测器与真实访客共用当日配额，每条用例间隔 4.2 秒；连续三次被限流后，余下用例记为 `RATE_LIMITED`，不继续等待。全部 119 条需要十几分钟，访客日配额默认 40，所以整批复测要先临时提高 `RUN_AGENT_PUBLIC_CHAT_DAILY_LIMIT`，或用前缀分批。报告在 `build/reports/run-agent-evaluation/site-chat/probe/`，控制台列出未达标用例漏掉的期望名称。

2026-12-06 改动前的基线以匿名访客身份对 `https://run.watsonzhu.cn` 探测：107 条中 21 条通过，17 条行为不符（集中在训练类和站主类），其余 69 条在日配额用尽后被限流，没有拿到回答。结果见 [站点聊天评测集](../docs/evaluation.md#站点聊天评测集)。

2026-12-06 的香港发布 `bb1ba96d55df-64f89d9c67d4` 使用 RunAgent `bb1ba96` 与 Running MCP `e5109f3`，两个容器健康。公网核对了「前年」「2024 年」「23 年」和 2026 上马精英名单，覆盖同源 JSON 与 SSE `done`。[RunAgent CI](https://github.com/bells/run-agent/actions/runs/47588106253)

同日第二次发布 `c76bb2d82a50-303ea79c5419` 使用 RunAgent `c76bb2d` 与 Running MCP `e5109f3`，并在 `private-chat.env` 设置 `RUN_AGENT_SITE_CHAT_ANSWER_DISABLE_THINKING=true`，两个容器健康，网关接受该参数。公网以匿名访客复测 6 个请求：4 个此前返回「书籍依据不足」的训练类问题在 3.2–4.8 秒内返回 463–865 字的带引用回答，上海明日天气由 `NO_MATCH` 变为 `READY`。6 次生成都以 `STOP` 结束、输出 296–441 token，`runagent_chat_cited_answer_total` 全部计入 `parsed`。访客日配额全站共享，这次没有重跑全部探测问题。

2026-12-06 的第三次发布 `6cf0dd8f26e9-ed5ade6ac9db` 使用 RunAgent `6cf0dd8` 与 Running MCP `e5109f3`，两个容器健康。同一晚在服务器安装了赛历定时任务 `marathon-calendar-sync`（每天 04:30，独立任务目录），并把桥接脚本和 `run-agent` 规则组更新到新版本，备份在 `~/.local/share/run-agent/monitoring-rollback.calendar-20261206-202906/`。次日核对：三个定时任务最近一次都成功，5 条告警规则已加载、无触发；赛历任务首次定时运行发布 14 场，应用上报 `runagent_marathon_calendar_snapshot_file_loaded` 为 `1`。公网以匿名访客发送 13 个请求，覆盖训练、赛历、天气、装备、追问、非跑步、站主统计、同比追问和英文年份，行为全部符合预期：带引用的回答 3–6 段分段到达，`done` 以已发文本开头，赛历回答写明当天更新。切换容器的十几秒内有两条连接关闭记录，之后 24 小时没有错误日志。

服务端首字延迟（`runagent.chat.stream.first_delta`）：非跑步 1.45 秒、装备 1.65 秒、天气 2.6 秒、训练 4.56 秒，最后一条是当天第一个请求，检索冷启动用了 1.7 秒。分段计时显示带引用的回答要等第一个完整段落通过校验才发出，生成整段 1.7–3.3 秒，其中首字约占一半以上；分类 0.6 秒，只在规则无法归类时发生；生产检索每次 0.27–0.52 秒，高于本机的 54 毫秒。经 Vercel 同源转发比直连源站多约 0.3 秒（热连接，2 次样本）。访客日配额全站共享，当时的 107 条整批复测留到不影响体验的日期，结果见下方 2026-12-13 的记录。

2026-12-09 的两次发布 `830402afef25-dbadf37b2824` 与 `c97807bf7845-34594eee8246`（RunAgent `830402a`、`c97807b`，Running MCP 不变）改动访客的赛果查询：访客问某场比赛成绩而不带年份时，现查补齐最新已过比赛日的一届，与站主一致；查证额度、失败冷却与并发防护不变。回答对缺失结果写明比赛日，未开赛的届次回答带日期的「尚未开赛」。线上冒烟：访客问「昨天上海马拉松的成绩」直接给出 12-07 入库的已核验领奖台（来源 World Athletics）；「昨天广州马拉松的成绩」回答「比赛日（12 月 20 日）尚未开赛」；未登记赛事的问题保持原提示。见 [成绩查证](../docs/marathon.md)。

2026-12-13 的发布 `379b9bf2f1ab-ec234e901b98`（RunAgent `379b9bf`，Running MCP 不变）把跑者赛果判定并入站点分类器的一次调用，独立的赛果识别只在站点分类器关闭时使用。线上冒烟用的是评测集里的自创姓名：「林向川昨天夺冠了吗」「林向川昨晚那场跑得怎样」「昨儿林向川拿第一没」都走到赛果路径，给出固定的「未查到可核验」回复；「我同事张三昨天上马跑得怎么样」没有触发跑者查证。独立的赛果识别调用数为 0，日志里不再出现 `athlete_result_route`。新容器收到的第一个请求遇到了分类超时，见 [站点聊天意图路由](#站点聊天意图路由)。

2026-12-13 中午对同一版本做了整批线上探测：以匿名访客经 `https://run.watsonzhu.cn` 请求评测集全部 116 条，11:52 开始，约 12 分钟跑完，没有出现 `429`。116 条通过 113 条，3 条不达标。回答总耗时中位数 1.86 秒、P90 3.36 秒；65 条流式回答的首字延迟中位数 1.33 秒、P90 1.81 秒，其中 62 条在 2 秒内。窗口内的 60 次引用回答全部一次解析成功，没有截断或降级重答。跑者赛果的 5 条用例全部通过，其中 4 条用了 6.8–7.3 秒，时间主要在外部查证。与 2026-12-06 各项基线的逐条对比见 [站点聊天评测集](../docs/evaluation.md#站点聊天评测集)。

访客日配额默认 40，116 条里 111 条要占名额，所以整批探测这样腾名额，已经 Watson 同意：在 `private-chat.env` 临时加 `RUN_AGENT_PUBLIC_CHAT_DAILY_LIMIT=160`，只重建 run-agent 容器，11:50 生效，12:10 删掉这一行并再次重建，两次重建各 24 秒。发布脚本没有只改环境变量的入口，同一版本重复发布会被拒绝，所以重建用的是按容器上的 Compose 标签还原的同一条 `docker compose up` 命令，期间持有 `deploy.lock`。重建前后用 `docker inspect` 逐字段对比，容器配置只差这一个环境变量；Running MCP 容器和激活的发布没有变。进程内的计数在重建时清零，重建后的第一个请求偏慢，所以探测前先发了 8 条预热请求，不计入评测集。

3 条不达标的原因：

- `weather-and-shoes`（「明天上海会下雨吗？穿哪双跑鞋合适？」）补跑 2 次仍不达标，单独请求 1 次时证据里的天气同样是 `UNAVAILABLE`，稳定复现。主机从问句取城市时得到的是「上海会」：`AdviceContext.FORECAST_CITY` 里城市名是惰性匹配，城市和天气词之间隔着「会」时，「会」被并入城市名。天气服务查不到这个地名，回答写「天气预报暂时无法获取」。同一类问法还有「上海这边明天天气如何」解析成「上海这边」，「北京明天会下雪吗」「上海明天要下雨吗」解析不出城市。同日已在代码里修复（城市名与天气词之间允许过渡词，「我在…」后面可以是活动词），评测集补了 3 条同类问法，发布后复测通过，见下方 12:42 的发布记录。
- `race-registration-deadline`（「重庆半马什么时候报名截止？」，预算 6 秒）首次用了 10.45 秒：这条问题触发了赛事动态的实时查证（`kind=SCHEDULE`），查证耗时 9.6 秒，接近单次 10 秒的预算，结果是没有证据。8 分钟后补跑 3 次都通过：第一次重新查证用了 1.2 秒，后两次命中「查不到」的 5 分钟缓存。外部查证的耗时本身有长尾，整批里 8 次查证的中位数 4.8 秒、P90 7.4 秒。
- `training-race-month-out` 与 2026-12-06 相同：模型草稿的第一段命中书籍原文，按策略不渲染，所以没有分段到达。

评测集的 4 条访客自身记录用例用的都是规则层能直接识别的问法，例如「我今年跑了多少公里」。「我昨天跑得怎么样」这类相对日期的问法不在评测集里，这批结果不覆盖它们。

2026-12-13 12:42 的发布 `e4180db2fbc4-880daad537e4`（RunAgent `e4180db`，Running MCP 不变）修复访客在问句里写城市时的城市解析，评测集增至 119 条。发布后先发 4 条预热，再以匿名访客冒烟：评测集的 10 条天气用例全部通过，此前稳定不达标的 `weather-and-shoes` 这次 2.85 秒、首字 1.54 秒。另问「北京明天会下雪吗」「我在上海跑步，明天天气怎么样」「明天乌鲁木齐会下雪吗」各一次，解析出的城市分别是北京、上海、乌鲁木齐，天气都是 `READY`，回答都披露了天气量；「明天适合跑步吗」照旧不查天气。连同预热共用了 18 个访客名额。

## 单次跑步复盘

复盘读取和生成使用同一条版本化路径，按 HTTP 方法区分。部署前先用合成发布摘要和替身模型验证分段计算、生成去重和回看。在启用真实训练指标的模型调用前，应确认对应字段的用途与授权，再更新服务端配置。

同机 Compose 为报告准备独立的 `run-reviews` 命名卷，挂载到 `/var/lib/run-agent/reviews`。卷由服务 UID 10001 写入，MCP 活动快照继续使用自己的只读目录。回滚到没有复盘接口的版本时保留卷，恢复支持的版本即可读回。

| 配置 | 用途 |
| --- | --- |
| `RUN_AGENT_RUN_REVIEW_ENABLED` | 默认 `false`。启用复盘 API 和已有报告读取。 |
| `RUN_AGENT_RUN_REVIEW_GENERATION_ENABLED` | 默认 `false`。开启后才允许生成新报告。 |
| `RUN_AGENT_RUN_REVIEW_EVIDENCE_BASE_URL` | 开启生成或自动公开复盘时配置 Watson Running 的固定 HTTPS 发布地址。 |
| `RUN_AGENT_RUN_REVIEW_TIMEOUT` | 生成期限，默认 25 秒。应短于客户端和代理超时。 |
| `VITE_RUN_AGENT_RUN_REVIEW` | 前端构建开关，默认关闭。 |

代理按 [Caddyfile 示例](Caddyfile.example) 转发数字活动 ID 的 GET 和 POST。验证浏览器同源请求、匿名 401、跨重启回看与停用生成时仍可读已有报告。[复盘规格](../docs/superpowers/specs/2026-11-19-single-run-review-design.md)

## 公开体验、天气与在线书库

使用现有同机 MCP 发布。准备与当前 Watson Running 发布版本一致的公开活动 JSON。使用
`deploy/deploy.sh sync-public-data <ssh-target> <published-activities.json> [trusted-watson-running-root]`
导出并同步。脚本保留公开 ID、运动类型、日期、距离和移动时长。提供可信的 Watson Running 仓库路径时，会复用网站的地区目录和平台地点解析，仅导出能解析到的城市或省级行政区。原始位置文本、GPS、路线和起点不写入快照。未传目录的旧用法仍生成只有跑步数值的快照。独立的 `public-data` 支持 `rollback-public-data`。

在服务器发布根目录配置以下项目。发布根目录默认为 `~/.local/share/run-agent`。

| 位置 | 设置 |
| --- | --- |
| `runtime.env` | `RUN_AGENT_MCP_PROFILES=mcp,weather-mcp` |
| `provider.env` | `RAG_ENABLED=true`，配置 `RAG_OLLAMA_BASE_URL` 与 `RAG_EMBEDDING_MODEL`。生成继续使用现有 DeepSeek 配置。 |
| `knowledge/` | `vector-store.json` 和 `vector-store.json.manifest`。文件包含书籍片段，限制为部署账号和容器 UID 10001 可读。生产 Compose 只读加载并校验一致性。 |
| `private-chat.env` | `RUN_AGENT_PUBLIC_API_ENABLED=true`、`RUN_AGENT_PUBLIC_REVIEW_ALL_PUBLISHED=true`。可覆盖 `RUN_AGENT_PUBLIC_CHAT_DAILY_LIMIT`、`RUN_AGENT_PUBLIC_TRAINING_ADVICE_DAILY_LIMIT` 和 `RUN_AGENT_PUBLIC_REVIEW_DAILY_LIMIT`。 |
| 前端生产构建 | `VITE_RUN_AGENT_PUBLIC_API=true`、`VITE_RUN_AGENT_RUN_REVIEW=true` 和 `VITE_RUN_AGENT_PUBLIC_REVIEW_ALL_PUBLISHED=true`。 |

首次切换先发布含 `run-review-evidence/index.json` 的网站，核对清单后启用服务端自动模式，再启用前端自动模式并重新构建。之后每次发布活动都自动更新复盘权限，无需重启。自动模式下旧名单不参与授权。两个自动开关默认关闭，回退前核对 `RUN_AGENT_PUBLIC_REVIEW_IDS` 与 `VITE_RUN_AGENT_PUBLIC_REVIEW_IDS` 的逗号分隔 ID，先回退前端，再关闭服务端开关并重建容器。详见[集成说明](../docs/watson-running-integration.md)。

预先用与服务器相同的 Embedding 模型、端点身份和分块配置构建索引。启动前确认 Embedding 服务已加载模型，核查主机内存。应用启动后确认 RAG 输出 `LOADED`，MCP 发现日志包含 `running` 与 `weather`，再配合同源前端检查公开入口。用一条包含城市与时段的问答确认预报时段和书籍来源，随后核对公开统计和指定活动的生成及回看。个人令牌继续访问原数据范围。模型额度与报告存储按访问权限独立处理。

天气服务返回的小时带 UTC 偏移（如 `2026-12-06T00:00+08:00`），RunAgent 同时兼容带偏移和不带偏移的时间。城市无法解析或时间超出预报窗口时返回 `NO_MATCH`；服务成功响应却缺少所请求的小时或数值时返回 `UNAVAILABLE`，并计入 `runagent_chat_degraded_total` 的 `weather` 阶段。第三方端点没有 SLA，响应格式可能再次变化：2026-12-06 核实 0.6.2 的小时带偏移，旧版本不带。每次发布后用一条带城市和时段的问答确认 `evidence.weather.status` 为 `READY`。

部署章节索引时，将新索引和 manifest 放入 `knowledge/` 的独立文件名，例如 `vector-store-section-v3.json`。保留原 `vector-store.json` 供旧发布读取。在 `runtime.env` 设置 `RUN_AGENT_RAG_VECTOR_STORE_PATH=/knowledge/vector-store-section-v3.json`，并在 `provider.env` 配对设置 `RAG_CHUNK_MODE=SECTION`。启用 v1 引用时设置 `RAG_CITATIONS_ENABLED=true`。重排按本机评估结果独立启用。若回退到同样支持路径配置的发布，按需恢复匹配的索引路径和切分模式。

在 GitHub 仓库将 `RUN_AGENT_PUBLIC_API_ENABLED` Actions 变量设为 `true` 后，定时 smoke 检查匿名统计和匿名聊天参数校验。探针发送无效的聊天请求来验证路由，避免触发模型调用。

### 历史对话

先部署支持访客 `history` 字段的 RunAgent，并把新版 `Caddyfile.example` 的会话路由同步到实际 Caddy 配置。在站主私有环境文件启用 `RUN_AGENT_CONVERSATIONS_ENABLED=true`，保留现有站主令牌。SQLite 数据在 `run-conversations` 卷，通过 `RUN_AGENT_CONVERSATIONS_DIR` 指向容器内目录。当前部署由一个 RunAgent 实例管理此卷。 SQLite JDBC 在容器的 `/run/run-agent-sqlite` 私有临时挂载中加载原生库，普通 `/tmp` 继续禁止执行。

验证站主请求可创建、查看和删除会话，未带令牌的请求返回 401。再用 `VITE_RUN_AGENT_CHAT_HISTORY=true` 构建前端。回滚时先移除前端开关，SQLite 卷可保留供恢复使用。备份需要按私有数据管理。

### 赛事动态事实库

启用 `RUN_AGENT_MARATHON_UPDATES_ENABLED=true` 后，已验证且有发布时间的公开事实会异步写入 `RUN_AGENT_MARATHON_FACT_DIR`。Compose 将其挂载在独立的 `run-marathon-facts` 卷。该卷与站主会话及官方领奖台结果独立。若卷暂不可读写，搜索和当前请求中的事实校验仍可运行。回滚应用时可保留该卷。
