# 生产赛历快照定时同步

部署账号的 systemd 用户定时器在每天北京时间 04:30 运行 `deploy/marathon-calendar-sync.py`。服务器离线错过一次或多次触发时，定时器恢复后补跑一次。首次安装需要由部署账号显式启用。

任务复用 `scripts/sync_marathon_events.py` 的采集、合并、校验和原子写入。候选快照通过结构校验和 2 MiB 上限后，先把当前快照保存为同目录的 `.marathon_events.previous.json`，再替换 `marathon-data/marathon_events.json`。来源不可达、没有任何可核验的赛事详情或候选无效时，当前快照保持不变，任务返回失败。RunAgent 从同一个只读挂载读取新快照，无需重启。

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
# The unit runs the script in Python's isolated mode and writes no bytecode cache, so the checkout stays as exported.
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
  --property="Environment=PYTHONDONTWRITEBYTECODE=1" \
  --property="EnvironmentFile=$HOME/.config/run-agent/marathon-calendar-sync.env" \
  /usr/bin/python3 -I "$job/deploy/marathon-calendar-sync.py" --dry-run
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
  --property="Environment=PYTHONDONTWRITEBYTECODE=1" \
  --property="EnvironmentFile=$HOME/.config/run-agent/marathon-calendar-sync.env" \
  /usr/bin/python3 -I "$job/deploy/marathon-calendar-sync.py" --rollback
```

停用后应用继续读取最后一次发布的快照，年龄会重新开始增长。

## 告警

任务本身与成绩补采、破三快照共用现有规则：`runagent_job_last_result{task="marathon_calendar"}` 为 `0` 持续两分钟触发失败告警，最近成功超过 26 小时持续十分钟触发超期告警。`monitoring/scrape.py` 从该服务的 journal 读取 `Finished` 和 `Failed to start` 两类记录。

赛历是否新鲜以应用实际上报的年龄为准，另有一条独立规则。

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
