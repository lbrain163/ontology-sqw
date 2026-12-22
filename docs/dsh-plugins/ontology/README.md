# 腾讯云 DSH 本体插件与独立 Java 环境

[项目首页](../../../README.md) · [Web 登录与证书核验](../../dsh.md) · [全部插件](../README.md) · [Web 版本快照](../web-profile.example.json)

**2026-12-23 验收**　建模工作台和只读图谱运行在现有 DSH Web 内。Java 版使用独立宿主和专用数据库。三者没有自动同步数据，也没有接入正式能源库。

| 要做的事 | 入口 | 安装版本与边界 |
| --- | --- | --- |
| 新建本体包，管理模型和知识 | [DSH Web](https://82.157.60.170:3080/) → **dsh-onto** → **包管理** | [MonSp/dsh-onto v0.2.3](https://github.com/MonSp/dsh-onto/tree/v0.2.3)，本地 Cordis 适配，保留人工确认 |
| 搜索节点、查看关系和问答 | DSH Web → **本体图谱** | [zbb233/dsh-ontology](https://github.com/zbb233/dsh-ontology/tree/53b1142300a8269b289c0bef7466ef410b342670/ontology-plugin) 上游 0.1.0，本机只读构建 `@zbb233/dsh-ontology@0.1.0-sqw.1` |
| 使用 Java 研究工作区和建模预览 | [建立 SSH 隧道](#java-access)后在本机浏览器登录 | [linlannet/dsh-java-ontology 0.2.2](https://github.com/linlannet/dsh-java-ontology/tree/0.2.2)，独立 [DSH-Java 0.2.2](https://github.com/linlannet/dsh-java/tree/0.2.2) |
| 执行六步能源查询 | 服务器端 [energy-ontology](../energy-ontology/README.md) | 原有独立配置，本次没有向它增加工具或改动 DAG |

## 使用 Web 工作台和图谱

首次访问先[核对证书](../../dsh.md)，用独立网关账号登录。已打开的页面请刷新，窄屏可从侧栏 **更多** 查找入口。工作台的数据属于共享 Web 配置，请勿导入未经授权的业务资料。

1. 在 **dsh-onto** 打开 **包管理**。按业务需要填写名称、版本和域。只想试用时，可以直接进入下一个入口，避免在共享工作区建立测试包。
2. 在 **本体图谱** 搜索“电表”，选择“示例电表”，核对详情中的 `meter_id`。点击示例问题查看卡片与出处。对象图有 5 个节点、4 条边，切换到实例图后有 3 个节点、2 条边。
3. 在 **插件 → 插件市场 → 已安装** 可看到 6 项。加上市场自身，Web 共声明 7 个锁版直接依赖、11 个组合包。下表两个项目对应其中 3 个组合包。

| 项目 | 加载与适配 | 数据和权限 |
| --- | --- | --- |
| MonSp | `@dsh-onto/backend` 和 `@dsh-onto/workbench` 各 0.2.3。内部库 `@dsh-onto/core`、`@dsh-onto/runtime` 同版。基于 [ad525a4](https://github.com/MonSp/dsh-onto/commit/ad525a4f1fd7118ad4249035128cd975bed16587)，适配 Cordis 4.2.1 的 `Context.root` 符号并锁定宿主依赖 | 数据在 `state/profiles/web/dsh-onto/`。隔离后端的 `tools` 和 `skills`，避免注册全局回答处理 Hook。保留工作台的 7 项后端服务 |
| zbb233 | 以 [53b1142](https://github.com/zbb233/dsh-ontology/commit/53b1142300a8269b289c0bef7466ef410b342670) 为准。修复工具输出渲染、JSON 值和客户端注册名。与 [tancheng33](https://github.com/tancheng33/dsh-ontology) 同名，按选型仅部署 zbb233。不要从 npm 安装裸名 `dsh-ontology` 覆盖它 | 前端以沙箱内嵌页加载，禁用原始 HTTP 路由和全局提示词。只使用镜像内的合成示例，没有导入汽车业务原始样本或 SQL。聊天工具和页面读取同一份示例，修改工作台的包不会改变这里的数据 |

可在支持工具的预设中使用下列只读工具。演示问答按节点名或 ID 匹配卡片，结果不能作为生产指标定义。接入正式数据前需要审核来源和业务口径，更新构建中的示例和读取逻辑，再单独验收。

| 工具 | 验收输入 | 实际结果 |
| --- | --- | --- |
| `onto_summary` | `{}` 和 `{"view":"instance"}` | 两个视图分别返回 5 和 3 个节点 |
| `onto_search` | `{"keyword":"电表"}` | 包含 `meter` |
| `onto_explain` | `{"id":"meter"}` | 卡片包含主键 `meter_id` |
| `onto_neighbors` | `{"id":"meter","depth":2}` | 4 个邻居 |
| `onto_validate` | `{}` | 0 个问题 |
| `onto_ask` | `{"question":"示例电表是什么"}` | 返回示例定义。问汽车业务时提示未覆盖 |

<a id="java-access"></a>

## 访问独立 Java 环境

仅有 DSH Web 账号无法使用 Java 环境。先按[SSH 配置说明](../../dsh.md)取得主机授权。以下命令在自己的电脑上运行，监听地址仅为本机回环地址。

```bash
ssh -N -o ExitOnForwardFailure=yes -o ServerAliveInterval=25 \
  -L 127.0.0.1:18100:172.23.0.3:8100 tencent-demo
```

保持终端开启，在同一台电脑上打开 [Java 本体管理台](http://127.0.0.1:18100/#/login)。使用管理员分配的 Java 研究员账号登录。实测浏览器登录后进入概览页，显示 25 个聚合根、200 个字段和 16 个枚举。管理员可在服务器受限目录 `/opt/deepseek-harness/java-ontology/secrets/login.json` 获取初始登录信息。登录口令、宿主 API 密钥与 Web 网关密码相互独立，不要粘贴到仓库、聊天或工单。完成后在隧道终端按 `Ctrl+C`。

| 服务 | 内部地址 | 访问限制 |
| --- | --- | --- |
| 本体应用 | `172.23.0.3:8100` | 静态登录页可打开，受保护 API 要求 JWT。关闭自助注册、默认主任身份和建表确认 |
| Java 宿主 | `172.23.0.4:8090` | 管理接口要求 `X-API-Key`。仅加载 `dsh-onto-plugin 0.2.2`。管理端目标固定，禁用调用参数覆盖 |
| MySQL 8.0.46 | `172.23.0.2:3306` | 独立数据卷，仅在隔离网络内使用 |

Java 目录为 `/opt/deepseek-harness/java-ontology/`。三个服务使用 Docker 内部网络，宿主机端口映射为空。未修改云防火墙，也没有为 Java 配置外部模型。运行时为 Temurin 17.0.21.1。为兼容 0.2.2，宿主构建从同版本 Maven 源码包补齐缺失的会话日志类，插件适配 `isConcurrencySafe(Object)`。安装的插件位于 `host-data/plugins/dsh-onto-plugin.jar`。脚本和 JAR 留在服务器，见[二进制校验值](JAVA-SHA256SUMS)。

研究员可使用 `workspace_overview` 和 `model_preview`。工作区返回记录，预览返回 26 张表的设计和 draw.io XML。权限检查中，研究员调用 `knowledge_aggregate` 的日志操作及 `director_overview` 均被拒绝，返回 `403`。未注册建表工具 `model_confirm`，没有为验收创建业务表。

**样例限制**　上游 `m7-report-model.yaml` 引用了未定义的 `AGG-TRK-KG-NODE-001` 和 `AGG-TRK-KG-EDGE-001`。预览可以运行，这两处引用仍需要业务方确定定义。不要将该样例直接用于生产建模。

## 服务器复验

Web 镜像为 `sqw-dsh:0.3.0-rc.4-r4`，运行在 `/opt/deepseek-harness/deploy/`。镜像内包位于 `/opt/harness/node_modules/`，通过 Web 配置目录中的链接加载。[配置片段](ontology.yml)只包含追加项。[校验清单](SHA256SUMS)按服务器 r4 构建目录的相对路径记录上游文件和适配脚本，凭据、会话和完整配置不入库。

```bash
cd /opt/deepseek-harness/deploy/extensions/20261223-r4
sha256sum -c SHA256SUMS
sha256sum -c release.sha256
./recheck-build
./unit
./smoke
./check-market
./rollback --check
cd /opt/deepseek-harness/deploy
./access --check
./extensions/20261222-r2/check-extensions
./check-routing
cd ../energy-ontology
./energy check
cd ../java-ontology
docker compose ps
sha256sum -c BINARY_SHA256
python3 verify.py --probe
```

| 步骤 | 返回结果 | 结论 |
| --- | --- | --- |
| `./recheck-build`、`./unit` | 独立离线重建产物一致。核心 307、后端 328、运行时 69，合计 704 项通过。测试夹具适配根上下文和相对时间。CLI 样例给出 3 个候选，要求人工复核 | 通过 |
| `./smoke` | 两次隔离启动均加载 3 个新增组合包、6 个只读工具和 7 项后端服务。重复工具为 0，未出现 MonSp 全局回答 Hook | 通过 |
| `./install-r4`、`./check-market` | 安装前备份，重建 Web 后健康检查通过。7 个依赖均为 `live` 和 `compatible`，未发现顺序冲突、缺失依赖、重复或孤立项。原始图谱接口返回 `404` | 通过 |
| 浏览器和网关 | 临时实例成功建包并列出。公网实测工作台、搜索、节点详情、示例问答、双视图、市场 65 页。匿名和错误口令 `401`，授权页面 `200`，WebSocket `101`，跨站请求 `403` | 通过 |
| 原功能 | JSON、CSV、Office、7 个模拟模型路由用例通过。独立能源配置检查 `ok=true`，仅有 `energy_workflow`。未向正式模型发送业务请求 | 通过 |
| `python3 verify.py --probe` | 宿主清单仅 1 个插件，`JAVA_NATIVE ACTIVE`、`running=true`。两个受保护 API 匿名均为 `401`，研究员登录、查询、建模预览均为 `200`。插件 JAR 实测注册 4 个不同名工具、1 个 `PRE_TOOL_USE` Hook 和 1 个提示段，工具功能或权限检查通过 | 通过，保留上述样例警告 |

## 回退与停用

- **Web**　在 `extensions/20261223-r4/` 下运行 `./rollback --check`，本次返回 `r4 rollback inputs valid`。备份索引为 `backup-path`。实际回退会短暂中断 Web，仅在核对后续变更、备份当前数据并确认没有活动任务后，由管理员执行 `./rollback --apply`。它恢复上一个 r3 镜像及配置，保留市场和数据目录。本次只执行了预检。
- **Java**　在独立 Java 目录中运行 `docker compose stop` 可停止这套环境，`docker compose start` 可重新启动。保留数据库卷、应用数据和密钥。Web 回退不影响 Java。
