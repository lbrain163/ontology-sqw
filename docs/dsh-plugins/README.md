# 腾讯云 DSH 插件清单与配置

[项目首页](../../README.md) · [DSH 登录与部署](../dsh.md) · [文档中心](../README.md)

**2026-12-23 实机复核**　两个配置均使用 DSH `0.3.0-rc.4` 和 Node.js `v24.24.0`，各自保有独立的配置、镜像和数据目录。

| 配置 | 已核实的清单 | 验证范围 |
| --- | --- | --- |
| `web` | [11 个组合包声明](web-profile.example.json)，含 7 个锁版直接依赖。统计视图单独插入 | [本体工作台与图谱](ontology/README.md)、[社区市场](market/README.md)、台账工具、时间线、统计和 Office 依赖。公网入口需要授权 |
| [`energy-ontology`](energy-ontology/README.md) | [13 个官方组件、1 个受限扩展](energy-ontology/installed.json)。`dsh-defend/detect` 作为检测库使用 | [逐项验收](energy-ontology/verification.txt)覆盖工具权限、预算、会话、Hook、六步流程和 3 个模拟 MCP 数据源。仅服务器端可用 |

**独立 Java 环境**　[DSH-Java 与本体插件 0.2.2](ontology/README.md)使用单独的宿主、数据库和认证，不计入上表的 Node.js 配置。

## Web 实例

当前镜像为 `sqw-dsh:0.3.0-rc.4-r4`。沿用 r3 的插件市场和离线目录，增加 MonSp 的两个组合包和 zbb233 的只读适配包。保留原有模型配置、连接器、时间线、统计视图和 Office 环境。`@deepseek-ai/dsh-client-ui-connectors@0.3.0-rc.4` 和 `llm-deepseek` 的配置存在，未对连接器或该模型发起外部调用。

## Web 使用方法

按[登录指南](../dsh.md)打开 Web，刷新页面并在 `/workspace` 新建标准（`standard`）会话。需要调用工具时请选择带工具的预设。纯聊天（`chat`）预设有自己的工具白名单。

| 功能 | 来源和安装版本 | 如何使用 |
| --- | --- | --- |
| 本体建模 | [MonSp/dsh-onto 0.2.3](ontology/README.md) | **dsh-onto** 打开包管理。工作台和后端均已启用，未加载全局对话代理 |
| 只读图谱 | [zbb233/dsh-ontology 0.1.0-sqw.1](ontology/README.md) | **本体图谱** 演示对象、实例、搜索和口径问答。只使用合成样例 |
| 可视化插件市场 | 社区 [dshmarket 1.88.8](market/README.md) | **插件 → 插件市场**。支持离线搜索、已安装项和冲突诊断。Web 容器不直接下载公网插件 |
| JSON 规范化 | 社区 [dsh-json-tools 0.1.0](https://www.npmjs.com/package/dsh-json-tools/v/0.1.0) | 用 `json_sort` 递归整理对象键，或用 `json_format` 缩进和压缩 JSON。适合对比两份对象定义 |
| CSV 转换 | 社区 [dsh-json-csv 0.1.0](https://www.npmjs.com/package/dsh-json-csv/v/0.1.0) | `csv_to_json` 解析带表头的台账，`json_to_csv` 把对象数组转为 CSV 文本 |
| Markdown 表格复制 | 社区 [dsh-markdown-table-to-clipboard 0.1.1](https://www.npmjs.com/package/dsh-markdown-table-to-clipboard/v/0.1.1) | 在助手回答的 Markdown 表格右上角点复制按钮，得到整张表的 Markdown 文本。桌面浏览器先将鼠标移到表格上 |
| 时间线 | 官方 [@deepseek-ai/dsh-timeline 0.3.0-rc.4](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/experimental/timeline/README.zh.md) | 输入 `/timeline` 打开任务树。保留 Todo，关闭自动展开和定时生成报告，避免额外后台模型调用 |
| 会话统计 | 官方 [@deepseek-ai/dsh-experimental-client-ui-stats 0.3.0-rc.4](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/experimental/client-ui-stats/README.zh.md) | 在会话的「统计」页签查看各轮的上下文大小、首 token 延迟、模型与工具耗时。可用指标取决于模型返回值 |

时间线和统计视图均为实验功能。时间线属于组合包，统计视图单独加载，不启用抓取请求的完整调试器。表格复制需要浏览器允许写入剪贴板。

### 用一份脱敏台账试用

在标准会话中发送以下内容。使用真实模型会占用订阅额度。

```text
请调用 csv_to_json 解析下面的台账，再用 json_sort 整理键顺序。
按原始行序输出 Markdown 表格，并列出两条记录的告警编号。
设备编号,站点,告警编号
ESS-02,"北京,一站",A-2290
ESS-03,北京二站,A-2291
```

应得到两条记录，第一行的「北京,一站」保留为一个字段。可在回答里试用表格复制，再到「统计」查看工具耗时。

这两个数据插件只处理传入的值和文本，不会自行读写工作区。转 CSV 时使用第一条记录的键作为列名，请先统一各行字段。CSV 解析默认按字符串返回，工具展示较长结果时可能截断。大批量数据、长编号、复杂引号或公式请使用工作区脚本处理，导出后校验行数和字段。

## Office 与已有能力

原有 [Web 组合包](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/bundle/web-app/README.zh.md)已经提供文件、终端、技能和 MCP 管理入口。本次没有添加外部 MCP 服务或新的模型账号。

输入 `/office` 加载[官方 Office 技能](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/skill/skill-office/README.zh.md)。例如请它把上面的两行台账保存为 `/workspace/告警清单.xlsx`，重新打开并检查行数。Web 使用 `pythonEnvironment: user`，容器内直接调用 `python3`。使用模型读取图片时仍受当前纯文本模型配置限制。

| 组件 | 本次验收的版本与用途 |
| --- | --- |
| 随附 Office 组件 | `@deepseek-ai/dsh-skill-office`、`@deepseek-ai/dsh-office-kit`、`@deepseek-ai/dsh-tool-document` 均为 `0.3.0-rc.4`。LibreOffice Kit API `0.2.5`，Linux x64 原生引擎 `0.2.4` |
| 新增 Python 库 | [python-docx](https://pypi.org/project/python-docx/) `1.2.0`、[openpyxl](https://pypi.org/project/openpyxl/) `3.1.5`、[python-pptx](https://pypi.org/project/python-pptx/) `1.0.2`、[pypdf](https://pypi.org/project/pypdf/) `7.4.2`。共 10 个 Python 包，详见[依赖锁文件](requirements.lock) |
| 新增中文字体 | Ubuntu `fonts-noto-cjk` 字体包 `1:20230817+repack1-3`，中文模板建议使用 `Noto Sans CJK SC`。样例转换仍报告缺少 Courier 与 Calibri，依赖这些字体的文件请复核排版 |

## Web 配置与安装位置

以下路径以服务器 `/opt/deepseek-harness/deploy/` 为根目录。GitHub 只保存脱敏配置与校验值。插件包和离线构建材料保存在服务器。

| 文件或目录 | 内容 |
| --- | --- |
| `compose.yaml` | `harness.image` 选用 `sqw-dsh:0.3.0-rc.4-r4`。仅重建 Web 容器 |
| `state/profiles/web/package.json` | [Web 配置快照](web-profile.example.json)列出 7 个精确版本依赖和 11 个组合包声明 |
| `state/profiles/web/cordis.patch.yml` | [r2 片段](extra.yml)配置时间线与统计视图，[r3 片段](market/market.yml)配置插件市场，[r4 片段](ontology/ontology.yml)隔离本体工作台并关闭图谱提示注入。保留已有模型、提供商和界面设置，切勿用片段覆盖整个文件 |
| `state/profiles/web/node_modules/` | 7 个直接依赖分别链接至容器的 `/opt/harness/node_modules/<包名>`。链接目标在镜像内，宿主机直接查看时可能显示为失效 |
| `extensions/20261222-r2/` | Dockerfile、3 份 npm 安装包、解包目录、Python wheels、字体、校验值、测试和回退脚本 |
| `extensions/20261222-r3/` | [市场离线包与策略](market/README.md)、[校验清单](market/SHA256SUMS)、`check-market` 和回退脚本 |
| `extensions/20261223-r4/` | [本体安装清单](ontology/README.md)、[校验清单](ontology/SHA256SUMS)、当前验收与回退脚本 |
| `extensions/20261223-r4/backup-path` | 记录安装本体插件前的备份位置，包含原配置、会话和工作区。不要分享或提交 |

r2 的 [14 份下载文件校验值](SHA256SUMS)覆盖原有三个社区插件、Python wheels 和中文字体。r3 保留这些依赖，另行核对 4 份 npm 包和 2 份配置文件。r4 使用指定版本的上游源码和本地适配脚本。三次部署均采用离线镜像构建，启动时无需从网络安装依赖。

选型参照[同版官方组合包目录](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/util/official-bundles/src/bundles.ts)和[插件管理说明](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/boot/plugin-manager/README.zh.md)。插件对整个 Web 配置生效，服务端插件可以使用进程权限。共享实例的插件变更会影响全部 Web 用户。不要向模型提供密钥和未脱敏的业务资料。

## Web 运维验证与回退

有 Docker 权限的管理员可在服务器运行以下检查。脚本使用临时样例，无需模型额度。

```bash
cd /opt/deepseek-harness/deploy
docker compose ps
docker compose -f web-edge/compose.yaml ps
./extensions/20261222-r2/check-extensions
./extensions/20261223-r4/check-market
./access --check
./check-routing
```

- **插件市场**　实际加载 `dshmarket@1.88.8`，所有依赖满足要求。已在外网授权 Chrome 会话中验证市场入口、65 页目录、关键词搜索与已安装项。
- **插件与数据**　原有 5 个增补配置条目均保留，JSON 格式化、排序和 CSV 双向转换通过中文、逗号、引号和换行样例。
- **文档**　生产容器完成 DOCX、XLSX、PPTX 读写，中文 DOCX 转 PDF 后可提取原文，Excel 公式重算结果正确。
- **访问**　外网匿名访问三个前端模块均返回 `401`，授权后均返回 `200`，WebSocket 握手返回 `101`。7 个模拟模型路由用例通过。未实际发送模型对话或在各浏览器逐一验证剪贴板操作。

当前回退目标为安装本体插件前的 r3 实例，保留插件市场。管理员可运行以下只读检查。

```bash
cd /opt/deepseek-harness/deploy/extensions/20261223-r4
./rollback --check
```

2026-12-23 实测返回 `r4 rollback inputs valid`，未执行回退。脚本会核对本次上线后的文件摘要。若有后续修改，请先比对和备份。旧脚本面向各自的历史版本。当前回退的范围见[本体插件说明](ontology/README.md)。
