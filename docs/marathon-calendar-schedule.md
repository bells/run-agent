# 生产赛历快照定时同步

部署账号的 systemd 用户定时器在每天北京时间 04:30 运行 `deploy/marathon-calendar-sync.py`。服务器离线错过一次或多次触发时，定时器恢复后补跑一次。首次安装需要由部署账号显式启用。

任务复用 `scripts/sync_marathon_events.py` 的采集、合并、校验和原子写入。候选快照通过结构校验和 2 MiB 上限后，先把当前快照保存为同目录的 `.marathon_events.previous.json`，再替换 `marathon-data/marathon_events.json`。RunAgent 从同一个只读挂载读取新快照，无需重启。

## 选择赛历来源

`scripts/marathon_sources.json` 的 `source_mode` 决定访问哪些网站。切换时将配置与脚本一起部署到独立任务目录，试跑后再切换软链接。无需重启应用。

| 模式 | 行为 |
| --- | --- |
| `aims_only` | 当前配置。只读 [AIMS 中国目录](https://aims-worldrunning.org/countries/22.html)及已登记的赛事详情，完全跳过原站。 |
| `primary_with_aims` | 原站恢复访问许可后可用。原站被拒、网络失败或没有可核验的详情时才访问 AIMS。原站部分成功时沿用已核验结果。 |
| `primary_only` | 只读原站。未指定模式的旧配置沿用该行为。 |

AIMS 只核对北京、上海、广州、厦门和重庆五个全马系列。程序按 `aims_id` 构造固定域名的详情地址，在目录中匹配 `aims_name` 和未来三个月的已确认日期，再核对详情页的名称、中国地区、全马项目及未来场次日期。历史场次、暂定日期和页面提供的其他链接不参与采集。

新收录的届次标为 `PLANNED` 并附 AIMS 链接。与本地日期冲突、已延期、已取消或已完赛的记录不计为通过。已有官方来源及其核验时间不会因 AIMS 确认相同日期而改写。只有至少一场通过才可发布，日志中的 `source=AIMS verified=… selected=…` 为本轮通过数和待核验数。发布会更新快照时间，未覆盖的赛事沿用旧数据，AIMS 不延长整份赛历的覆盖期。没有可核验的赛事时应检查来源和收录范围。

## 上游拒绝访问时的处理

启用原站时先请求首页。若 Cloudflare 返回 HTTP 403、错误码 1008 并明确说明 IP 被封禁，本轮停止访问该站。普通 403 只跳过受影响的列表页或详情页。还有可核验的详情时，按原有合并规则发布，保留缺失条目，不因本次不完整采集延长覆盖期。配置备用来源后，以下状态以最终使用的来源为准。

| 日志 | 对快照和任务的影响 |
| --- | --- |
| `Published` | 至少一条详情通过核验，已备份并发布。部分页面被拒绝时另有警告。 |
| `SKIPPED: HTTP 403` | 整站拒绝、被拒的列表导致无候选，或全部详情被拒绝。仅当当前文件通过校验时，定时任务才正常结束。当前文件、发布时间及回滚备份均保持不变。 |
| `Calendar snapshot operation failed` | 没有可用快照时遇到整站拒绝、列表网络故障、无可核验详情且存在其他错误、候选无效等仍会失败。 |

`--dry-run` 和独立采集 CLI 在无法获取可核验详情时仍返回非零。排查来源是否恢复时使用只读试跑。遇到 1008 应联系来源方申请解除限制或改用获准的数据源。

没有这个任务时，应用只能读取随 JAR 发布的内置赛历。2026-12-06 排查线上「赛历停在 11-21」时的实际情况是：`marathon-data` 里没有 `marathon_events.json`，线上一直在用内置种子，11-21 是种子的发布日期。

## 安装与验收

在 Linux 宿主机使用已有 RunAgent 部署账号。赛历任务使用自己的已审阅宿主机任务目录 `~/.local/share/run-agent/marathon-calendar-sync-job`，不与破三任务共用目录：任一任务升级、回滚或删除都不影响另一个。任务只需要系统的 Python 3.10+ 和时区数据库，不需要虚拟环境。

任务目录是已提交版本中下面这几个文件的导出，其中 JAR 内置的赛历是首次同步时的合并基线。服务器上沿用现有任务布局：解压到 `marathon-jobs/<版本标识>/source`，写入 `revision`，再把任务目录做成指向它的软链接。

```bash
# 在仓库根目录执行，<commit> 为已审阅的提交
git archive <commit> deploy/marathon-calendar-sync.py deploy/marathon-calendar-sync.service \
  deploy/marathon-calendar-sync.timer deploy/marathon-calendar-sync.env.example \
  scripts/sync_marathon_events.py scripts/marathon_sources.json \
  src/main/resources/marathon/marathon_events.json | tar -x -C <任务目录>
```

```bash
job="$HOME/.local/share/run-agent/marathon-calendar-sync-job"
test -f "$job/deploy/marathon-calendar-sync.py" || echo "任务目录尚未安装"
install -d -m 700 "$HOME/.config/run-agent" "$HOME/.config/systemd/user"
install -m 600 "$job/deploy/marathon-calendar-sync.env.example" "$HOME/.config/run-agent/marathon-calendar-sync.env"
# The unit runs the script with -I -B: isolated mode, and no bytecode cache, so the checkout stays as exported.
install -m 644 "$job/deploy/marathon-calendar-sync.service" "$job/deploy/marathon-calendar-sync.timer" \
  "$HOME/.config/systemd/user/"
```

| 配置项 | 用途 |
| --- | --- |
| `RUN_AGENT_DEPLOY_DIR` | 可选。默认 `~/.local/share/run-agent`。使用自定义部署根目录时，设为与应用发布一致的绝对路径，与破三任务 env 中的取值相同。其下的 `marathon-data` 由应用发布创建，须归此部署账号所有。 |

先用只读检查确认能从上游取得可核验的赛事，再手动发布并查看日志。只读检查只输出一行摘要，不输出快照内容。

```bash
systemctl --user daemon-reload
systemd-analyze --user verify "$HOME/.config/systemd/user/marathon-calendar-sync.service" \
  "$HOME/.config/systemd/user/marathon-calendar-sync.timer"

systemd-run --user --wait --pipe --collect \
  --property="EnvironmentFile=$HOME/.config/run-agent/marathon-calendar-sync.env" \
  /usr/bin/python3 -I -B "$job/deploy/marathon-calendar-sync.py" --dry-run
systemctl --user start marathon-calendar-sync.service
journalctl --user -u marathon-calendar-sync.service -n 30 --no-pager

systemctl --user enable --now marathon-calendar-sync.timer
systemctl --user list-timers --all marathon-calendar-sync.timer
```

首次发布后，确认应用读到了同步文件，并且快照年龄回到一天以内。这两项由应用根据自己实际使用的快照上报。

```bash
curl -s http://127.0.0.1:9091/actuator/prometheus | grep '^runagent_marathon_calendar'
```

| 指标 | 含义 |
| --- | --- |
| `runagent_marathon_calendar_snapshot_age_seconds` | 当前使用的快照发布至今的秒数。每天同步一次时小于 86400。 |
| `runagent_marathon_calendar_snapshot_file_loaded` | `1` 表示读到的是配置的快照文件，`0` 表示仍在使用随 JAR 发布的内置赛历。 |

两项指标都没有标签，不包含问题、地点或标识。同步正常而年龄持续增长，说明定时任务没有安装或连续失败；年龄增长且 `file_loaded` 为 `0`，说明应用没有读到同步文件，应先核对 Compose 的 `RUN_AGENT_MARATHON_SNAPSHOT` 与任务输出路径是否指向同一个 `marathon-data`。

## 停用与恢复上一份快照

停用定时器后，等待正在运行的服务结束，或停止该次运行。恢复命令与同步共用锁，原子替换当前文件并保留备份文件。只发布过一份快照时，恢复命令会提示暂无备份。

```bash
systemctl --user disable --now marathon-calendar-sync.timer
systemctl --user stop marathon-calendar-sync.service
systemd-run --user --wait --pipe --collect \
  --property="EnvironmentFile=$HOME/.config/run-agent/marathon-calendar-sync.env" \
  /usr/bin/python3 -I -B "$job/deploy/marathon-calendar-sync.py" --rollback
```

停用后应用继续读取最后一次发布的快照，年龄会重新开始增长。

## 告警

任务本身与成绩补采、破三快照共用现有规则：`runagent_job_last_result{task="marathon_calendar"}` 为 `0` 持续两分钟触发失败告警，最近成功超过 26 小时持续十分钟触发超期告警。`monitoring/scrape.py` 从该服务的 journal 读取 `Finished` 和 `Failed to start` 两类记录。

监控桥将正常结束的 `SKIPPED` 计为本轮任务执行成功。判断是否真正更新要看 `Published` 和应用上报的快照年龄。连续跳过仍会触发下列独立告警。

| 规则 | 条件 | 含义 |
| --- | --- | --- |
| `RunAgentMarathonCalendarStale` | `runagent_marathon_calendar_snapshot_age_seconds > 93600` 持续 10 分钟 | 网站助手正在使用超过 26 小时的赛历。没有安装定时任务、任务连续失败或应用没有读到同步文件时都会触发。 |

新增规则后，更新服务器上的 `/home/docker/alerts.rules` 并热加载 Prometheus，步骤见 [deploy/README](../deploy/README.md#生产指标与任务告警)。

## 回答中的新鲜度提示

赛历回答在末尾写明数据更新日期。快照超过三天未更新时，回答会追加一句提示，请访客以赛事官网为准。被拒绝的查询和赛历不可用时不显示这些说明。

仓库内的离线测试可在 macOS 或 Linux 执行，不访问公开赛历站点。

```bash
python3 deploy/test/marathon-calendar-sync-test.py
python3 deploy/test/monitoring-test.py
cd deploy && promtool test rules monitoring/run-agent.rules.test.yml
```
