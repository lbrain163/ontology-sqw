# DSH Web 插件市场

[项目首页](../../../README.md) · [登录与证书核验](../../dsh.md) · [插件清单](../README.md) · [Web 配置快照](../web-profile.example.json)

**2026-12-22 实机验收**　腾讯云 Web 已启用 `dshmarket@1.88.8`。在 [DSH Web](https://82.157.60.170:3080/) 登录后打开 **插件 → 插件市场**。首次访问请先核验服务器证书。已打开的页面可以刷新后再进入。

## 可以做什么

1. 在搜索框输入 `dsh-market-peek`。实测可找到同名条目，无需发送模型对话。该插件仅用作搜索样例。
2. 打开市场内的 **已安装**，可看到原有 JSON、CSV 和 Markdown 表格三个社区插件。市场自身的启用开关在 DSH 的 **插件 → 已安装** 中。两处计数范围不同。
3. 使用市场诊断查看兼容性和加载顺序。当前部署的 4 个社区包都处于 `live` 状态，未发现未满足的依赖、重复项、孤立项或顺序冲突。

**下载范围**　Web 容器保留原有内网隔离。社区目录是随镜像发布的只读快照，包含条目说明和版本信息。它不包含其他插件的安装包，也不会实时刷新。界面可显示安装、更新或外部链接，直接下载公网 npm 或 GitHub 包不可用。需要新增插件时，请由管理员核对来源、权限和依赖，在独立环境验证后更新镜像。不要在共享 Web 中尝试批量更新或停用插件。

## 实际安装版本

| 项目 | 版本或位置 |
| --- | --- |
| 主机、配置 | 腾讯云 `/opt/deepseek-harness/deploy`，仅 `web`。独立 [energy-ontology](../energy-ontology/README.md) 维持原运行方式 |
| DSH、Node.js、镜像 | `0.3.0-rc.4`、`v24.24.0`、`sqw-dsh:0.3.0-rc.4-r3` |
| 市场 | [npm dshmarket 1.88.8](https://www.npmjs.com/package/dshmarket/v/1.88.8) · [上游源码](https://github.com/dsh-market/dsh-market/tree/v1.88.8)。npm 名称没有连字符，Cordis ID 为 `dsh-market` |
| 依赖 | 专用 `undici@7.30.5`，复用镜像内 `js-yaml@4.3.3` 与 `argparse@2.0.1`。`pnpm@10.34.10` 安装在 `/opt/pnpm`，命令链接位于 `/usr/local/bin/pnpm` |
| 宿主依赖 | `@deepseek-ai/cordis@4.2.1`、`@deepseek-ai/schemastery@3.20.1`、`@deepseek-ai/dsh-settings@0.3.0-rc.4`，市场诊断均显示满足要求 |
| 目录 | [社区目录数据](https://github.com/awesome-dsh-plugin/awesome-dsh-plugin)包 `dsh-plugin-catalog@2026.1220.38020` 中的 `plugins.json`。数据标注 `2026-12-19`，源文件 16,552 条，市场合并后 16,551 条，共 65 页 |
| 构建与备份 | 主机 `extensions/20261222-r3/`，包含安装包、Dockerfile、[文件摘要](SHA256SUMS)、安装与回退脚本。`backup-path` 指向受限备份 |
| 容器安装路径 | `/opt/harness/node_modules/dshmarket`，主机 `state/profiles/web/node_modules/dshmarket` 是指向该容器路径的链接 |
| 配置与数据 | [Web 依赖声明](../web-profile.example.json)、[市场配置片段](market.yml)、[组织策略](policy.json)。主机的 `state/profiles/web/.dsh-market/` 保存市场状态和日志 |

[上游常规安装](https://github.com/dsh-market/dsh-market/blob/main/README.zh.md)使用 `dsh plugin --profile web add dshmarket`，随后重启 Web。**本机已完成安装，不要重复运行。** 本次按现有容器部署方式，校验 npm 发布包、锁定版本，离线构建 r3 并将市场加入 Web 组合包。未在生产容器内运行联网安装或插件构建脚本，没有启用另一套官方实验市场。

## 配置边界

- [market.yml](market.yml) 追加到 `state/profiles/web/cordis.patch.yml`，配置 `allowRestart: false` 和 `findPluginCommand: false`，关闭由市场重启宿主及额外的 `/find-plugin` 命令。原有模型、连接器和统计配置保持不变。
- 按[上游组织策略说明](https://github.com/dsh-market/dsh-market/blob/main/ENTERPRISE.md)，镜像内的 `/etc/dsh-market/policy.json` 只启用 `/etc/dsh-market/plugins.json` 这一份目录，关闭公共在线源、用户添加源、匿名统计、市场自更新、评论、外部图片与赞助内容。
- Web 仍由独立 HTTPS 网关授权，没有新增端口。网关账号共享同一 Web 配置，获授权的操作者应视为可信用户。组织策略不会把账号变成只读角色。插件可以使用宿主进程权限。
- 远程浏览器请求 `/dsh-market/local-backup` 会收到 `403`。上游仅允许同源的本机请求访问本地文件夹备份，页面可能记录这一条错误。服务器端备份由管理员维护。

## 管理员复验

```bash
cd /opt/deepseek-harness/deploy
docker compose ps
docker compose exec -T harness dsh --version
docker compose exec -T harness pnpm --version
(cd extensions/20261222-r3 && sha256sum -c SHA256SUMS)
./extensions/20261222-r3/check-market
./extensions/20261222-r2/check-extensions
./access --check
./check-routing
./extensions/20261222-r3/rollback --check
```

| 检查 | 2026-12-22 结果 | 结论 |
| --- | --- | --- |
| 4 份 npm 包和 2 份配置 | npm 包的 SHA-512 与发布元数据一致，`sha256sum` 对 6 份文件均返回 `OK` | 通过 |
| Web 运行与插件诊断 | `dshmarket 1.88.8`、`pnpm 10.34.10`，市场 `compatible`、`live`，诊断无警告和错误 | 通过 |
| `check-market` | 读取全部 65 页，确认 16,551 个合并条目。验证匿名统计关闭且锁定、市场页签可见 | 通过 |
| 外网 Chrome | 已授权用户能打开市场、搜索样例、查看三个原有社区插件，原有开关均处于启用状态 | 通过 |
| HTTPS 鉴权 | 市场状态、安装列表、目录首页、诊断、入口接口匿名和仅带 Cookie 均返回 `401`，完整授权返回 `200`。跨站请求返回 `403`，授权 WebSocket 返回 `101` | 通过 |
| 既有功能 | JSON、CSV、Office 读写、中文 PDF、公式重算及 7 组模拟模型路由通过。独立能源配置仍只注册 `energy_workflow` | 通过 |
| 回退预检 | `r3 rollback inputs valid`，未执行回退 | 通过 |
| 新增第三方插件 | 未向共享 Web 安装其他插件，也未放开下载网络 | 未执行 |

**更新目录**　管理员应从固定版本的目录包提取 `plugins.json`，核对完整性，更新策略标签与构建校验值，在临时实例复验搜索和诊断后发布新镜像。仅编辑主机构建目录不会修改当前运行镜像。

**回退**　安装前已备份 Web 配置、状态和工作区。如需撤销市场，先确认 `rollback --check` 通过，并核实没有正在运行的任务。管理员可在 `extensions/20261222-r3/` 下执行 `./rollback --apply`，恢复安装市场前的 r2 镜像和 Web 配置。此操作会短暂中断 Web 连接，随后刷新网关登录配置。后续修改会触发校验保护，请勿跳过检查。不要运行旧版 r2 到 r1 的回退脚本。
