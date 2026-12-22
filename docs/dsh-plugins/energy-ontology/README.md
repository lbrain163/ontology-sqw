# 腾讯云 DSH · energy-ontology

[项目首页](../../../README.md) · [DSH 部署与登录](../../dsh.md) · [两个配置的安装清单](../README.md) · [实机加载版本](installed.json) · [验收输出](verification.txt)

**2026-12-22 验收通过，范围为离线 Headless 环境。** 服务器已安装 `energy-ontology`，可以运行自检、导入知识文件和回放审计记录。六步查询已使用模拟 MCP 服务验证。正式知识目录为空，真实 Neo4j、Doris、MySQL 和模型均未接入。

## 在服务器上检查

以下命令由具备 Docker 权限的管理员在腾讯云主机执行。每次调用都会启动一个独立容器，完成后退出。[官方 Headless 运行器](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/bundle/headless/README.zh.md)通过 `dsh --profile energy-ontology` 运行。无需重启 Web，也没有新增监听端口或公网入口。

```bash
cd /opt/deepseek-harness/energy-ontology
./energy check | python3 -m json.tool
./verify
```

- `check` 给出实际加载版本、可调用工具、Hook 数量、知识文件状态、预算及主 DAG。`ok: true` 表示运行环境通过自检，`knowledge: KNOWLEDGE_MISSING` 表示业务文件尚未提供。
- `verify` 先校验安装文件，再运行 29 项模块测试和 18 组集成检查。测试使用独立临时目录，模拟数据不进入正式知识库或业务会话。
- `run` 从标准输入接收单条 JSON。以下是入参示例，未导入本体时返回 `KNOWLEDGE_MISSING`。已导入匹配的目录、但未绑定服务时返回 `MCP_UNCONFIGURED`。请勿把测试值当作业务数据。

```bash
cd /opt/deepseek-harness/energy-ontology
./energy run <<'JSON'
{"tenant":"demo","user":"u1","workspace":"energy","session":"s1","question":"查询 SITE-A 2026-12-20 的发电量"}
JSON
```

将返回的 `runId` 赋给变量 `run_id`，运行 `./energy replay "$run_id"`。回放只读，核对原生会话与审计事件的编号、顺序、类型和结束标记，不会再次调用数据源。运行返回码 `0` 表示成功，`2` 表示工作流拒绝或未就绪，`1` 表示入参、启动或校验失败。命令格式错误返回 `64`。

**身份边界**　这四个身份字段由可信管理员指定，作用是隔离状态。接入应用后须由已认证的后端根据真实身份填写并验证站点权限，不能直接转发浏览器自填值。Web 网关账号不会自动获得此入口的权限。

## 实际安装内容

| 项目 | 版本与配置 |
| --- | --- |
| DSH / Node.js | `0.3.0-rc.4` / `v24.24.0`，复用服务器已有的 `sqw-dsh:0.3.0-rc.4-r1`。[Web 已更新到 r4](../ontology/README.md)，与本配置分别维护 |
| 独立镜像 | `sqw-dsh-energy:0.3.0-rc.4-1.0.0`。运行脚本按 `image.id` 中的 SHA-256 选择镜像，[实机快照](installed.json)可用于比对 |
| 13 个官方组件 | 均属于 `@deepseek-ai/`，版本均为 `0.3.0-rc.4`。精确名称及加载顺序见 [Cordis 配置](cordis.patch.yml) |
| 1 个受限扩展 | `energy-restricted@1.0.0`，只注册 `energy_workflow`。使用 [dsh-defend 0.5.4](https://www.npmjs.com/package/dsh-defend/v/0.5.4) 的 `detect` 库与镜像内的 `yaml@2.9.1`，两者不计作 Cordis 插件 |
| 启动方式 | [profile 清单](package.json)使用空组合包列表，显式装配必需组件。市场功能随该版 DSH 分发，跳过 `dsh-plugin-hub`，本配置不加载市场、通用脚本、终端或文件工具 |
| 隔离方式 | 以 `1000:1001` 运行，根文件系统只读、禁网、无额外能力，限制为 1 CPU、768 MiB 和 128 个进程。不挂载 Web 工作区、配置、凭据、Docker 套接字和 Demo 数据库 |

[安装文件校验清单](SHA256SUMS)中的相对路径以**服务器目录**为准。仓库只保留脱敏配置、样例和验收记录。扩展源码、测试、离线安装包及 Dockerfile 保存在服务器。

| 服务器相对路径 | 用途 |
| --- | --- |
| `profile/` | 构建输入，含 [policy.json](policy.json)、[package.json](package.json) 和 [cordis.patch.yml](cordis.patch.yml)。镜像中的模板位于 `/opt/energy/profiles/energy-ontology`，每次启动复制到独立的临时 `DSH_HOME` |
| `extension/` | 受限扩展源码。镜像安装位置为 `/opt/harness/node_modules/energy-restricted`，主流程在 [dag/dag.json](dag.json) |
| `knowledge/` | 以只读方式挂载到 `/knowledge`。管理员只需在宿主机维护已审核的文件 |
| `data/` | 持久化原生会话 `sessions/`、单次运行轨迹 `<runId>.jsonl`、SQLite 记忆与预算 `state.sqlite`、本地回调 `alerts.jsonl`。后两项在有相应业务请求时创建 |
| `tests/`、`reports/` | 合成样例、模拟服务、验收程序与本次检查结果。正式运行不挂载测试目录 |

## 原始清单与兼容实现

下表按需求顺序列出对应关系。安装采用一次性离线构建，运行时按组件依赖顺序加载。类似名称的社区包不会自动安装。

| 需求 | 本配置采用的实现 | 实测结果 |
| --- | --- | --- |
| ① `dsh-permission-rules` | [官方工具注册与执行](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.3.0-rc.4/packages/core/tools/README.zh.md)加白名单和执行前守卫 | 仅允许固定工作流调用一次。拒绝 Shell、读写文件、通用 workflow、直接 SQL 和额外参数 |
| ② `dsh-defend` | [检测库](https://github.com/PerryLink/dsh-defend)加中文业务口径保护与输出扫描。完整组合包未加载 | 拦截提示注入、篡改口径、敏感字段、手机号及私钥头样例。检测规则有覆盖边界，授权仍由固定流程执行 |
| ③ `dsh-budget` | 官方 `dsh-token-meter` 加 SQLite 原子预留和结算 | 会话与全局超额分别拒绝并写入回调。8 个进程争用 4 份额度，仅 4 个成功 |
| ④ `dsh-context` | 官方上下文估算与受限审计 | 两轮均记录消息角色、字节数、工具大小和上下文估算。各节点记录输入输出字段、字节数、耗时和模型用量 |
| ⑤ `dsh-toolkit` | 官方 `dsh-tools` 与 `dsh-tool-registry-native`。解析、映射、校验在扩展内部运行 | 工具枚举结果只有 `energy_workflow`，外部无法选择内部步骤或指定文件 |
| ⑥ trajectory | 原生会话存储、投影、`dsh-session-persistence-jsonl` 和只读回放 | 正常和拒绝路径均可追溯。逐条比对已启动的原生会话与审计序列 |
| ⑦ `dsh-session-library` | 受限 YAML 和 Markdown 加载器 | 校验知识目录、版本和指标结构。拒绝符号链接、重复键、额外字段、超限文件和写入 |
| ⑧ `dsh-memory` | 仅保存通过校验的上一条结构化结果 | 同一作用域可用“重复上次查询”重新走完整流程。分别更换租户、用户、工作区、会话均返回 `MEMORY_EMPTY` |
| ⑨ `dsh-plan-execute` | `parse` 节点提取站点、日期、指标 | 支持受限中文日指标问题，拒绝日期歧义和无效日期，保持官方 Agent 循环 |
| ⑩ `dsh-agent-teams` | 固定角色仅由 DAG 内部调度 | 语义解析、本体匹配、口径校验按序执行，无后台独立代理或自动组队 |
| ⑪ workflow | 固定拓扑执行器，关闭可运行任意脚本的通用工作流 | 校验节点顺序、分支、超时、有限重试、失败回调及取消信号 |
| ⑫ `mcp-bridge` | 专用只读 MCP 适配器，只实现 `read_metric` | 模拟 Neo4j、Doris、MySQL 均完成握手和结果核验。拒绝重定向、任意查询、非法响应和不匹配的行 |

不兼容点包括社区记忆插件的旧版依赖和跨会话设计、通用权限规则的放行路径、费用预算与 token 预算的差异，以及浏览器仪表盘对 Web 的依赖。通用编排和任意工具发现会扩大权限范围。本配置复用官方 Agent、工具、会话、估算和 Headless 组件，用一个受限扩展实现剩余逻辑。

## 主 DAG 与失败处理

**自然语言解析 → 本体映射 → 业务规则校验 → MCP 查询 → 查询结果校验 → 汇总输出**

| 节点 | 固定角色 | 超时 | 最多重试 | 处理范围 |
| --- | --- | ---: | ---: | --- |
| `parse` | `semantic-parser` | 30 秒 | 1 | 拆解单站点、单日期、单指标 |
| `map` | `ontology-matcher` | 60 秒 | 1 | 匹配 ID、指标名或别名 |
| `validate` | `rule-validator` | 15 秒 | 0 | 校验站点白名单、审批标志与固定模板 |
| `query` | `mcp-bridge` | 60 秒 | 1 | 按指标来源选择 Neo4j 的 Cypher 分支，或 Doris / MySQL 的 SQL 分支 |
| `verify` | `result-validator` | 20 秒 | 0 | 只接受一行，核对指标、站点、日期、单位和有限数值 |
| `summarize` | `summarizer` | 45 秒 | 1 | 按固定格式生成答案，再做输出检查 |

仅超时或短暂 MCP 故障可按表重试。最终失败触发 `audit_failure`，写入本地 `data/alerts.jsonl` 并停止后续节点。未配置外部告警地址。策略拒绝、未知站点、审批不通过和结果不一致均不重试。角色采用确定性处理函数，不会自主生成代码或查询语句。

## 导入本体与后续接入

1. 将审核后的三份 UTF-8 文件一起放入 `knowledge/`。格式见 [ontology.yaml](examples/ontology.yaml)、[metrics.yaml](examples/metrics.yaml)、[rules.md](examples/rules.md)。每份最多 256 KiB，规则说明另限 120,000 字符。示例是合成数据。正式导入前请按业务规则核对站点、别名、单位、来源及 `approved`。
2. 运行 `./energy check`，核实版本、站点数和指标数。`rules.md` 用于加载、扫描与版本隔离。实际强制执行的是结构化白名单和校验代码，新增业务公式需要另行实现并验证。知识内容变化后，旧版记忆不会带入新版本。预算按原业务会话继续累计。
3. 为每个数据源配置独立、只读的 MCP 服务。参照 [MCP 传输规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)和[工具规范](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)。当前支持 `2025-11-25`、`2025-06-18` 的 Streamable HTTP JSON 子集，要求 HTTPS，拒绝 SSE 和重定向，响应上限 64 KiB。
4. 接入真实服务前，需要单独为此容器配置限定目的地址的出站网络和受保护的密钥注入。当前 `./energy` 固定使用 `--network none`，不会继承宿主机的业务变量。仅修改宿主机环境变量不会启用外联。保持 Web 网络和模型转发端口隔离。
5. 当前 `energy-local/fixed-dag` 只驱动工具调用，不调用模型。后续接入真实模型时，需另接受限适配器，对输入和最大输出预留额度，再按提供商的实际用量结算。重新测试超限、注入、数据外发和审计后再启用。不得将模型文本直接作为工具名、查询语句或业务结果。

| 数据源 | 地址变量 | 令牌变量 |
| --- | --- | --- |
| Neo4j | `ENERGY_NEO4J_MCP_URL` | `ENERGY_NEO4J_MCP_TOKEN` |
| Doris | `ENERGY_DORIS_MCP_URL` | `ENERGY_DORIS_MCP_TOKEN` |
| MySQL | `ENERGY_MYSQL_MCP_URL` | `ENERGY_MYSQL_MCP_TOKEN` |

地址和令牌没有写入仓库。远端只允许 `read_metric` 的 `daily_metric_v1` 模板，参数为 `metricId`、`site`、`date`。响应须提供 `structuredContent.rows`，单行只含上述三项及 `unit`、`value`。MCP 服务端必须独立完成租户和站点授权、参数绑定、只读账号限制与查询超时。当前连接按数据源配置，接入多租户之前须先实现身份绑定。

## 预算、日志和 Hook

- **预算**　采用 Demo 默认值，全局累计 1,000,000 token，单业务会话累计 32,768 token。按 DSH 对问题与答案的 token 估算预留并结算，输出预留上限为 1,024 个字符。离线模型实际消耗为 0。没有配置定期重置。中断时保留未结算预留，避免并发透支。
- **记忆与审计**　身份四元组摘要用于预算，记忆键额外包含知识版本摘要。仅持久化最后一次核验通过的指标、站点、日期、单位、来源和数值作为记忆。审计保留原生事件及脱敏节点轨迹，拒绝的原始提示和凭据不入日志。原生会话含业务结果，请限制读取权限。Demo 保留全部正式日志。生产前需确定加密、备份、保留期限和清理策略。
- **Hook**　`tools/pre-execute`、`tools/execute`、`tools/post-execute`、`llm/stream` 均为 0，`tools/result` 为 1。独立执行守卫、工具主体与结果观察均只触发 1 次。`session/event` 有 9 个不同回调，供会话、投影、计量与运行器等共用。重复注册结果监听器的隔离测试返回 `HOOK_CONFLICT`，正常配置无重复执行。

## 部署与复验记录

| 步骤 / 命令 | 返回结果 | 结论 |
| --- | --- | --- |
| `docker image inspect sqw-dsh:0.3.0-rc.4-r1`、`dsh --version` | 基础镜像 ID 以 `f951d499e69d` 开头，DSH 为 `0.3.0-rc.4` | 通过 |
| `openssl dgst -sha512 -binary defend.tgz \| openssl base64 -A` | 与 [npm 发布元数据](https://registry.npmjs.org/dsh-defend/0.5.4)的完整性值一致，只提取库、包清单和许可证 | 通过 |
| `docker build --network none -q -t sqw-energy-check:nkhe .` | 临时目录禁止执行时原生缓存首次加载失败，关闭原生缓存后保持 `noexec` 并通过启动测试 | 已修复 |
| `./verify` 隔离预检 | 初次检测漏掉单独的私钥文件头，补充规则后模块 29/29、集成 18/18 | 已修复 |
| `sha256sum -c SHA256SUMS`，按验证过的 ID 执行 `docker tag` | 29 份部署文件一致，独立目录及数据目录权限 `0700` | 通过 |
| `./energy check` | 14 个组件全部处于活动状态，唯一工具为 `energy_workflow`，六项越权探测均被拒绝 | 通过 |
| `./verify` 正式安装后复验 | [完整输出](verification.txt)中 29 项模块测试无失败、18 组集成检查通过。三个数据源的 42 均为测试值 | 通过 |
| `./energy run`、`./energy replay` | 正式空目录返回 `KNOWLEDGE_MISSING`，拒绝事件可回放，未访问外部数据 | 符合预期 |
| `docker inspect`、HTTPS 鉴权检查 | Web、router、网关容器 ID 和启动时间保持一致，均为 healthy。匿名 401、授权 200、授权 WebSocket 101 | 通过 |

停用时停止调度 `./energy run` 即可，不涉及 Web 回退脚本。需要调整 profile 或 DAG 时，请在隔离目录重新构建并验收新镜像，保留原镜像 ID 与业务数据备份。当前镜像内置配置，修改构建目录不会改变已锁定的运行镜像。
