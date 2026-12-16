# 香港双服务持续部署

## 发布契约

RunAgent 统一管理生产队列。两个仓库各自保留 CI 和 Git 历史，MCP 的工具契约、回环监听和数据同步方式保持不变。只在已有健康双服务发布的主机上启用。首次安装仍使用 [本地发布流程](README.md#同机-running-mcp-server)。

| 入口 | RunAgent 版本 | Running MCP 版本 |
| --- | --- | --- |
| RunAgent CI 的 main push 成功 | 该次提交 | 当前激活版本 |
| Running MCP CI 的 main push 成功后跨仓库通知 | 当前激活版本 | 该次提交 |
| 手动 deploy | 指定完整 SHA 或保留当前版本 | 指定完整 SHA 或保留当前版本，至少指定一个服务 |
| 手动 rollback | 上一个健康双服务发布 | 同一发布 |
| 手动 check | 读取当前及上一发布 ID、当前两个 SHA | 不切换容器 |

自动发布只接受仍位于对应 main 顶端的提交。手动指定的提交必须在对应 main 历史中。变更版本须有对应 SHA 的 main push CI 成功记录。两版本均未变化时跳过切换，保留原回滚点。

远端在发布锁下返回一行 `当前发布ID RunAgent完整SHA MCP完整SHA 上一发布ID或-`。发布前在同一把锁下核对预期 ID。缺失版本、单服务状态或版本漂移应中止。激活失败沿用原有恢复逻辑。激活后核对版本并运行公网探针，探针失败只将工作流标红，避免外部网络问题引起二次切换。应用回滚不回退快照、配置和持久卷。

## 启用前配置

两个仓库的 Actions 仓库变量 `PRODUCTION_AUTO_DEPLOY` 默认未设置。未启用时，push 只执行 CI，后续自动任务会显示为跳过。RunAgent 的手动入口仍可使用。

1. 在 [RunAgent Environments](https://github.com/bells/run-agent/settings/environments) 创建 `production`，Deployment branches and tags 选择 Selected branches and tags，只添加 **Branch main**。按需要开启人工审批。限制 main 的写入权限，审核两仓的工作流、构建脚本和发布脚本变更。
2. 让 GitHub 托管的 Ubuntu Runner 可以通过 SSH 连接部署账号，账号应能访问已有发布根目录和 Docker。单独生成部署密钥，服务端只安装公钥。核对已知主机指纹，不在流水线内即时信任扫描结果。部署账号能执行容器管理命令，应按高权限管理。无需开放 MCP、Actuator 或数据库端口。
3. 设置下表中的 Secrets。跨仓库凭据建议使用各自限定单个仓库、带有效期的 fine-grained PAT。GitHub 自动提供的 `GITHUB_TOKEN` 限于本仓库。不要将本地 gh 登录凭据复制到 Actions。

| 保存位置 | Secret | 值或最小授权 |
| --- | --- | --- |
| RunAgent 的 production 环境 | `DEPLOY_HOST`、`DEPLOY_USER` | 主机名或 IPv4、已有部署账号，不能用 Mac 的 SSH 别名 |
| 同上 | `DEPLOY_PORT` | 可选，默认 22 |
| 同上 | `DEPLOY_SSH_KEY` | 专用 SSH 私钥全文，需支持非交互登录 |
| 同上 | `DEPLOY_KNOWN_HOSTS` | 已核验的 OpenSSH known_hosts 行，非默认端口使用 `[host]:port` |
| 同上 | `MCP_READ_TOKEN` | 仅 bells/running-mcp-server，Contents 读取和 Actions 读取 |
| Running MCP 的 Actions 仓库 Secret | `RUN_AGENT_DISPATCH_TOKEN` | 仅 bells/run-agent，Actions 读写，用于触发 workflow_dispatch。此权限可触发其他工作流，须限制仓库写入者 |

RunAgent 仓库变量 `RUN_AGENT_PUBLIC_API_ENABLED` 需与公网访问策略一致。保持模型密钥、站主令牌、SQLite、书籍索引和活动快照在服务器上。生产任务会把私有 MCP 的 main 历史拉取到临时 Runner，并在本次任务内构建。构建输出和 SSH 诊断不写入公开日志，不上传发布包或缓存。公开的工作流摘要包含两个提交 SHA、发布 ID、时间和验证结果。

## 首次验收与运维

从 [Hong Kong production](https://github.com/bells/run-agent/actions/workflows/production.yml) 的 Run workflow 入口选择 main。也可用下列命令，后两项会切换生产版本，应在对应操作获准后单独执行。

```bash
# 只读检查当前双服务版本、MCP 仓库权限和公网访问策略
gh workflow run production.yml -R bells/run-agent --ref main -f operation=check

# 手动发布，两个 SHA 可以只传一个，使用对应的 40 位提交
gh workflow run production.yml -R bells/run-agent --ref main -f operation=deploy \
  -f run_agent_sha="$AGENT_SHA" -f mcp_sha="$MCP_SHA"

# 恢复上一健康双服务组合。防止重复切换，回滚工作流不能用 Re-run 重复执行
gh workflow run production.yml -R bells/run-agent --ref main -f operation=rollback
```

首次先执行 check，核对两个提交都还在相应 main 历史中。再用已通过 CI 的版本手动发布，核对两个容器、版本摘要和公网探针。探针沿用 [smoke-public.sh](smoke-public.sh)，不会生成模型回答。单机 Compose 切换期间可能短暂中断。

验收通过后，先将 RunAgent、再将 Running MCP 仓库的 `PRODUCTION_AUTO_DEPLOY` 设为 `true`。变量变更不会补发历史提交。分别验证两仓下一次成功的 main push。MCP 的通知成功仅表示 GitHub 已接收，最终结果查看 RunAgent 工作流。GitHub.com 的 [并发队列](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency) 使用 `queue: max`，防止两个仓库相继请求时覆盖等待中的发布。

关闭自动发布时，先关闭 RunAgent 的开关，再关闭 MCP 的开关。已排队或执行中的任务需要单独核对，避免在容器切换中强行取消。若版本过期、CI 记录不可用、SSH 或发布锁失败，先用 check 和服务器端发布状态核查。若已激活但公网检查失败，排查入口和访问策略后再决定是否回滚。仍可从可信工作站使用 [本地双服务命令](README.md#同机-running-mcp-server)。
