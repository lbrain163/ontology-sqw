package com.ontology.platform.bootstrap;

import com.ontology.platform.client.MinioClientService;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.service.GraphService;
import com.ontology.platform.service.OntologyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 应用启动初始化器（Spring Boot ApplicationRunner）。
 *
 * <p>在 Spring 容器启动完成后按固定顺序执行三类幂等初始化，且每一步都独立 try/catch 容错，
 * 任一外部依赖（MinIO/Fuseki）不可用时仅打印警告，不阻塞应用启动：
 * <ol>
 *   <li>确保 MinIO 所需存储桶存在</li>
 *   <li>将当前本体 schema 发布到 Fuseki（schema 命名图 + 版本命名图）</li>
 *   <li>当 default 租户 ABox 三元组数为 0 时，写入演示用实例层数据（节点与关系）</li>
 * </ol>
 *
 * <p>主要依赖：{@link OntologyService}、{@link GraphService}、{@link MinioClientService}。
 */
@Component
public class GraphBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(GraphBootstrap.class);
    /** 本体服务：用于发布当前本体 schema 到 Fuseki */
    private final OntologyService ontologyService;
    /** 图谱服务：用于统计三元组与写入演示实例数据 */
    private final GraphService graphService;
    /** MinIO 服务：用于初始化存储桶 */
    private final MinioClientService minioService;

    /**
     * 构造注入依赖。
     *
     * @param ontologyService 本体服务
     * @param graphService    图谱服务
     * @param minioService    MinIO 服务
     */
    public GraphBootstrap(OntologyService ontologyService, GraphService graphService, MinioClientService minioService) {
        this.ontologyService = ontologyService;
        this.graphService = graphService;
        this.minioService = minioService;
    }

    /**
     * 应用启动回调：依次执行 MinIO 桶初始化、本体 schema 发布、ABox 演示数据种子。
     *
     * <p>容错策略：三个步骤各自捕获异常并记录 warn 日志，互不影响，保证启动流程不中断。
     *
     * @param args 应用启动参数
     */
    @Override
    public void run(ApplicationArguments args) {
        // 步骤 1：确保 MinIO 存储桶就绪（失败仅告警）
        try {
            minioService.ensureBuckets();
        } catch (Exception e) {
            log.warn("MinIO 初始化失败：{}", e.getMessage());
        }
        // 步骤 2：发布当前本体 schema 到 Fuseki（失败仅告警）
        try {
            ontologyService.publishCurrentToFuseki();
        } catch (Exception e) {
            log.warn("Fuseki 本体 schema 初始化失败：{}", e.getMessage());
        }
        // 步骤 3：仅当 default 租户 ABox 为空时写入演示实例数据，避免重复写入
        try {
            if (graphService.countTriples("default") == 0) {
                seedAbox();
            }
        } catch (Exception e) {
            log.warn("Fuseki 实例层演示数据初始化失败：{}", e.getMessage());
        }
    }

    /**
     * 写入 default 租户的 ABox 演示数据：包含客户、组织、项目、点位、各类设备、
     * 告警、工单、电价方案等节点，以及组织/挂载/告警/工单/电价等关系边。
     *
     * <p>说明：其中 PP-2026-12 与 PP-2026-12-B 为同一 siteId+month 的两条电价方案，
     * 用于触发质量检查中的「电价方案唯一性」规则；部分设备缺少 pointNo 用于触发点号映射规则。
     * 每个节点与边写入失败时仅告警，不影响其余数据写入。
     */
    private void seedAbox() {
        String tenant = "default";
        // 客户与组织节点
        addNode(tenant, "C0031", "Customer", "示例工业园", props("code", "C0031", "name", "示例工业园", "industry", "工业园区"));
        addNode(tenant, "C0042", "Customer", "示例投资集团", props("code", "C0042", "name", "示例投资集团", "industry", "城投运营"));
        addNode(tenant, "ORG-01", "Organization", "总部", props("code", "ORG-01", "name", "总部"));
        addNode(tenant, "ORG-02", "Organization", "华东区域", props("code", "ORG-02", "name", "华东区域", "parent", "总部"));
        // 项目节点
        addNode(tenant, "PR012", "Project", "智慧能源一期", props("code", "PR012", "name", "智慧能源一期", "status", "运营"));
        addNode(tenant, "PR019", "Project", "物流园光储充一体化", props("code", "PR019", "name", "物流园光储充一体化", "status", "运营"));
        // 点位节点
        addNode(tenant, "P0021", "Site", "南京江宁备电点", props("code", "P0021", "name", "南京江宁备电点", "businessType", "备电", "status", "在线", "area", "南京"));
        addNode(tenant, "P0088", "Site", "苏州工业园区光储站", props("code", "P0088", "name", "苏州工业园区光储站", "businessType", "发电", "status", "在线", "area", "苏州"));
        addNode(tenant, "P0102", "Site", "无锡物流园充电站", props("code", "P0102", "name", "无锡物流园充电站", "businessType", "发电", "status", "在线", "area", "无锡"));
        addNode(tenant, "P0115", "Site", "常州换电站", props("code", "P0115", "name", "常州换电站", "businessType", "备电", "status", "在线", "area", "常州"));
        // 设备节点（光伏、储能、油机、换电柜、充电桩、备电设备）
        addNode(tenant, "PV-0088", "PvStation", "光伏逆变器 PV-0088", props("code", "PV-0088", "name", "光伏逆变器 PV-0088", "energyType", "光伏", "capacityKw", "1200", "pointNo", "P0088-PV1", "online", "true"));
        addNode(tenant, "ESS-02", "StorageCabinet", "储能柜 ESS-02", props("code", "ESS-02", "name", "储能柜 ESS-02", "energyType", "储能", "capacityKwh", "215", "soc", "72", "pointNo", "P0088-ESS2", "online", "true"));
        addNode(tenant, "PV-0092", "PvStation", "苏州园区光伏阵列", props("code", "PV-0092", "name", "苏州园区光伏阵列", "energyType", "光伏", "capacityKw", "860", "online", "true"));
        addNode(tenant, "ESS-03", "StorageCabinet", "储能柜 ESS-03", props("code", "ESS-03", "name", "储能柜 ESS-03", "energyType", "储能", "capacityKwh", "180", "soc", "64", "online", "true"));
        addNode(tenant, "DG003", "DieselGen", "云控油机 DG003", props("code", "DG003", "name", "云控油机 DG003", "energyType", "油机", "powerKw", "32", "online", "true"));
        addNode(tenant, "DG004", "DieselGen", "备用油机 DG004", props("code", "DG004", "name", "备用油机 DG004", "energyType", "油机", "powerKw", "30", "pointNo", "P0021-DG4", "online", "true"));
        addNode(tenant, "SC-01", "SwapCabinet", "换电柜 SC-01", props("code", "SC-01", "name", "换电柜 SC-01", "energyType", "换电", "slotCount", "12", "pointNo", "P0115-SC1", "online", "true"));
        addNode(tenant, "CP-01", "ChargePile", "充电桩 CP-01", props("code", "CP-01", "name", "充电桩 CP-01", "energyType", "充电", "powerKw", "120", "pointNo", "P0102-CP1", "online", "true"));
        addNode(tenant, "BP-01", "BackupPower", "备电设备 BP-01", props("code", "BP-01", "name", "备电设备 BP-01", "energyType", "备电", "pointNo", "P0021-BP1", "online", "true"));
        // 告警节点
        addNode(tenant, "A-2307", "Alarm", "散热风扇转速异常", props("alarmId", "A-2307", "severity", "严重", "type", "故障", "occurTime", "2026-12-12 09:40:00", "deviceCode", "PV-0088"));
        addNode(tenant, "A-2290", "Alarm", "储能柜过温告警", props("alarmId", "A-2290", "severity", "重要", "type", "越限", "occurTime", "2026-12-12 08:55:00", "deviceCode", "ESS-02"));
        addNode(tenant, "A-2298", "Alarm", "油机输出功率低", props("alarmId", "A-2298", "severity", "重要", "type", "越限", "occurTime", "2026-12-12 09:12:00", "deviceCode", "DG003"));
        // 工单节点
        addNode(tenant, "WO2291", "WorkOrder", "逆变器过温处置单", props("woId", "WO2291", "source", "Alarm", "assignee", "工程师甲", "priority", "高", "status", "处理中"));
        addNode(tenant, "WO2290", "WorkOrder", "储能柜过温处置单", props("woId", "WO2290", "source", "Alarm", "assignee", "工程师乙", "priority", "高", "status", "待处理"));
        addNode(tenant, "WO2301", "WorkOrder", "换电柜巡检工单", props("woId", "WO2301", "source", "Inspection", "assignee", "工程师丙", "priority", "中", "status", "待处理"));
        // 电价方案节点（同一 siteId+month 两条，用于演示唯一性校验）
        addNode(tenant, "PP-2026-12", "PricePlan", "分时电价 2026-12", props("id", "PP-2026-12", "type", "分时电价", "month", "2026-12", "siteId", "P0088", "valley", "00:00-08:00", "peak", "18:00-21:00"));
        addNode(tenant, "PP-2026-12-B", "PricePlan", "分时电价备选 2026-12", props("id", "PP-2026-12-B", "type", "分时电价", "month", "2026-12", "siteId", "P0088", "valley", "00:00-08:00", "peak", "18:00-21:00"));

        // 项目组织点位关系（organize）
        edge(tenant, "urn:ontology:abox:default:PR012", "urn:ontology:abox:default:P0021", "organize");
        edge(tenant, "urn:ontology:abox:default:PR012", "urn:ontology:abox:default:P0088", "organize");
        edge(tenant, "urn:ontology:abox:default:PR019", "urn:ontology:abox:default:P0102", "organize");
        edge(tenant, "urn:ontology:abox:default:PR019", "urn:ontology:abox:default:P0115", "organize");
        // 项目服务客户关系（serve）
        edge(tenant, "urn:ontology:abox:default:PR012", "urn:ontology:abox:default:C0042", "serve");
        edge(tenant, "urn:ontology:abox:default:PR019", "urn:ontology:abox:default:C0031", "serve");
        // 客户归属组织关系（belong_org）
        edge(tenant, "urn:ontology:abox:default:C0031", "urn:ontology:abox:default:ORG-02", "belong_org");
        edge(tenant, "urn:ontology:abox:default:C0042", "urn:ontology:abox:default:ORG-01", "belong_org");
        // 点位挂载设备关系（mount）
        edge(tenant, "urn:ontology:abox:default:P0088", "urn:ontology:abox:default:PV-0088", "mount");
        edge(tenant, "urn:ontology:abox:default:P0088", "urn:ontology:abox:default:ESS-02", "mount");
        edge(tenant, "urn:ontology:abox:default:P0088", "urn:ontology:abox:default:PV-0092", "mount");
        edge(tenant, "urn:ontology:abox:default:P0088", "urn:ontology:abox:default:ESS-03", "mount");
        edge(tenant, "urn:ontology:abox:default:P0021", "urn:ontology:abox:default:DG003", "mount");
        edge(tenant, "urn:ontology:abox:default:P0021", "urn:ontology:abox:default:DG004", "mount");
        edge(tenant, "urn:ontology:abox:default:P0021", "urn:ontology:abox:default:BP-01", "mount");
        edge(tenant, "urn:ontology:abox:default:P0102", "urn:ontology:abox:default:CP-01", "mount");
        edge(tenant, "urn:ontology:abox:default:P0115", "urn:ontology:abox:default:SC-01", "mount");
        // 设备产生告警关系（generate_alarm）
        edge(tenant, "urn:ontology:abox:default:PV-0088", "urn:ontology:abox:default:A-2307", "generate_alarm");
        edge(tenant, "urn:ontology:abox:default:ESS-02", "urn:ontology:abox:default:A-2290", "generate_alarm");
        edge(tenant, "urn:ontology:abox:default:DG003", "urn:ontology:abox:default:A-2298", "generate_alarm");
        // 告警驱动工单关系（drive_workorder）
        edge(tenant, "urn:ontology:abox:default:A-2307", "urn:ontology:abox:default:WO2291", "drive_workorder");
        edge(tenant, "urn:ontology:abox:default:A-2290", "urn:ontology:abox:default:WO2290", "drive_workorder");
        // 点位关联电价方案关系（link_price）
        edge(tenant, "urn:ontology:abox:default:P0088", "urn:ontology:abox:default:PP-2026-12", "link_price");
        log.info("Fuseki 实例层演示数据初始化完成");
    }

    /**
     * 写入单个演示节点，内部调用 {@link GraphService#addNode}；失败仅打印警告，不中断种子流程。
     *
     * @param tenant 租户标识
     * @param id     节点本地 ID
     * @param type   对象类型编码
     * @param label  节点展示标签
     * @param props  节点属性 Map
     */
    private void addNode(String tenant, String id, String type, String label, Map<String, Object> props) {
        try {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", id);
            node.put("type", type);
            node.put("label", label);
            node.put("props", props);
            graphService.addNode(tenant, node);
        } catch (Exception e) {
            log.warn("seed node {} failed: {}", id, e.getMessage());
        }
    }

    /**
     * 写入单条演示关系边，内部调用 {@link GraphService#createEdge}（会触发本体关系与类型校验）；
     * 失败（如本体尚未定义该关系或类型不兼容）仅打印警告，不中断种子流程。
     *
     * @param tenant      租户标识
     * @param source      起点节点 URI
     * @param target      终点节点 URI
     * @param relationKey 关系标识
     */
    private void edge(String tenant, String source, String target, String relationKey) {
        try {
            Map<String, Object> edge = new LinkedHashMap<>();
            edge.put("source", source);
            edge.put("target", target);
            edge.put("relationKey", relationKey);
            graphService.createEdge(tenant, edge);
        } catch (Exception e) {
            log.warn("seed edge {} -> {} ({}) failed: {}", source, target, relationKey, e.getMessage());
        }
    }

    /**
     * 将交替传入的 key/value 可变参数组装为有序 Map，便于构造节点属性。
     *
     * @param pairs key1, value1, key2, value2, ...（末尾落单的 key 会被忽略）
     * @return 有序属性 Map
     */
    private Map<String, Object> props(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            m.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return m;
    }
}
