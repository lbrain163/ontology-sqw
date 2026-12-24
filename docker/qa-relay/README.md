# 公开演示的受控知识问答

默认关闭。保留前后端的网络隔离和 Java、Python 两端的 `SQW_PUBLIC_SANDBOX=true`。仅专用中继可访问两个预设模型。公网不映射中继端口，不向平台写入供应商密钥。启用前确认外部处理范围、用量和展示告知符合部署要求。

- 硅基流动的 `BAAI/bge-m3` 处理已核准的文本及检索问题。原始向量为 1024 维，两端统一在末尾补 512 个零以适配现有表，余弦相似度保持不变。更换模型需重建索引。
- MiniMax 的 `DeepSeek-Flash` 处理问题、最多 6 条已完成对话中的历史消息和最多 10 个命中片段。无命中时直接返回缺少资料的说明。用户不能替换模型、地址或系统提示。
- 每个问题限 1000 字，每份文档最多 20 个切片，每片上限 1000 字。中继全局并发上限为 4。每滚动分钟、24 小时分别限制对话 12、120 次，向量 36、400 批，每批最多 10 段。用量存放在 `state/usage.db`，只记录时间和端点。

## 配置

1. 在仓库外创建独立部署目录，复制本目录中的 `Dockerfile`、`.dockerignore`、`relay.py`、`compose.yaml`。在该目录的 `.env` 设置 `QA_REVISION` 为已审核的版本标识，`PROVIDER_FILE` 为已有凭据文件的绝对路径。凭据文件只需两行无引号的环境变量，变量名为 `SILICONFLOW_API_KEY` 和 `CHAT_KEY`。由运行用户只读挂载，避免把密钥放入构建目录、镜像或日志。
2. 在此目录用 `umask 077` 创建 `.qa.env`，内容为一行 `SQW_QA_TOKEN=` 加 32 字节安全随机数的小写十六进制表示。将 `state` 目录设为容器用户 1000:1001 可读写。执行 `docker compose up -d --build --wait`，确认内部网络 `sqw-qa-private` 已创建。
3. 保存主部署原有覆盖文件，合并以下片段。假设中继部署目录为 `./qa-models`，主部署的内部网络为 `business`。保留其他服务已有的环境、文件和网络。禁止把通用模型的密钥注入业务服务。

```yaml
services:
  backend:
    environment:
      SQW_QA_MANAGED: "true"
      EMBEDDING_MODEL: BAAI/bge-m3
      SQW_QA_SAMPLE_SHA256: ""  # 填入逐份复核过的文件 SHA-256，用逗号分隔
  ai-service:
    environment:
      EMBEDDING_MODEL: BAAI/bge-m3
    env_file: [./qa-models/.qa.env]
    networks: [business, qa_private]
networks:
  qa_private:
    external: true
    name: sqw-qa-private
```

4. 备份数据库，确认旧向量的来源及模型。执行 `docker compose config --quiet` 后更新主服务。检查内部 AI 健康信息中的 `managed_qa_configured` 和知识库统计的 `managedQa` 均为真。通用 `llm_configured`、`embedding_configured` 仍应为假。检查中继日志中调用状态，健康检查本身不会调用计费接口。

## 索引与验收

逐份审核 [UTF-8 示例](../../docs/qa-samples)，用 `shasum -a 256 docs/qa-samples/*/*.txt` 核对原始字节。子目录 1、2、3 分别对应预置的能源运营、设备手册、政策法规空间。8 份业务说明取材于种子数据、演示图谱及文档，另 3 份目录只说明已发布资料的题名和主题。原有演示记录没有上传原件，不能据此还原全文。

在「知识库」中按空间上传复核通过的样例。也可以由管理员检查文件内容并确认允许公开后再索引。普通上传的其他文件仅在本地解析，处于待复核状态。将示例空间的召回阈值设为 0.35，核对预览中的中文内容及实际向量数。

在「智能问答」中询问 ESS-02 关联工单，核对流式结束事件、引用及历史记录中的 WO2290。再询问缺少原始读数的发电量排名，确认回答说明缺少数据。详见[故障排查](../../docs/qa-troubleshooting.md)。

如需停用，先关闭 Java 的受控开关，移除 AI 服务的令牌和专用网络，恢复覆盖文件并重建这两个容器，再停止中继。保留数据库备份与限额记录。不要在已停用的实例中直接将这些向量与其他模型混用。
