-- ============================================================
-- 初始演示数据（与原型 P0~P12 口径对齐）
-- 账号默认不可登录。首次启动后使用 docker/init-admin.py 设置管理员口令。
-- ============================================================

INSERT INTO sys_user (username, password_hash, name, org, role_code, data_scope, status) VALUES
('admin', '!uninitialized', '系统管理员', '总部', 'system', '全部数据', '正常'),
('energy01', '!uninitialized', '工程师甲', '能源公司', 'om_engineer', '江苏区域点位', '正常'),
('ops02', '!uninitialized', '工程师乙', '运维部', 'ops_analyst', '储能项目', '正常'),
('pv03', '!uninitialized', '工程师丙', '光伏事业部', 'biz_user', '光伏发电项目', '正常'),
('guest01', '!uninitialized', '访客', '外部', 'readonly', '授权知识库', '停用');

INSERT INTO sys_role (code, name, menus, data_scope, scope_level, description) VALUES
('system', '系统管理员', '全部菜单', '全部', '全部', '平台最高权限'),
('om_engineer', '本体工程师', '本体建模/知识图谱/质量中心', '全部', '全部', '负责本体与图谱治理'),
('ops_analyst', '运维分析师', '知识图谱/智能问答/本体应用', '能源运营项目', '区域级', '面向运维分析场景'),
('biz_user', '业务用户', '智能问答/我的应用', '授权项目', '项目级', '按项目授权使用'),
('readonly', '只读访客', '知识库浏览', '公开知识', '无', '只读访问公开知识');

INSERT INTO sys_param (param_key, param_value, description) VALUES
('platform.name', '能源 Ontology 智能平台', '平台展示名称'),
('platform.tenant', 'default', '默认租户标识'),
('llm.default_model', 'deepseek-chat', '默认大模型（由 ai-service 读取环境变量）'),
('embedding.default_model', 'text-embedding-3-small', '默认向量模型'),
('kb.default_top_k', '5', '知识库默认召回 TopK'),
('kb.default_threshold', '0.30', '知识库默认相似度阈值'),
('graph.max_nodes', '300', '图谱探索单次最多返回节点数'),
('security.jwt_expire_hours', '24', '登录令牌有效期（小时）');

-- ============ 本体版本 ============
INSERT INTO ont_version (version, status, release_date, note, operator, is_current) VALUES
('V1.4', '已发布', '2026-11-18', '新增储能运行策略与点号映射', '工程师甲', 1),
('V1.3', '已发布', '2026-10-22', '补充换电柜月度统计对象', '工程师乙', 0),
('V1.2', '已归档', '2026-09-30', '增加项目-客户-合同关系', '工程师丙', 0),
('V1.5', '草稿', '2026-12-12', '拟新增碳资产管理对象', '工程师甲', 0);

-- ============ 对象类型 ============
INSERT INTO ont_object_type (id, code, name, parent, source, status, term, description) VALUES
(1, 'Site', '点位', '物理对象', '本体建模', '已发布', '点位', '空间锚点，运营基本单元'),
(2, 'Device', '设备', '物理对象', '本体建模', '已发布', '设备', '数据采集与控制载体'),
(3, 'Project', '项目', '业务对象', '本体建模', '已发布', '项目', '组织资源形成可运营场景'),
(4, 'Customer', '客户', '组织对象', '本体建模', '已发布', '客户', '服务接受方与授权主体'),
(5, 'PvStation', '光伏站点', 'Device', '业务特化', '已发布', '多能设备', 'Device 特化：光伏发电站点'),
(6, 'StorageCabinet', '储能柜', 'Device', '业务特化', '已发布', '多能设备', 'Device 特化：储能柜'),
(7, 'DieselGen', '油机', 'Device', '业务特化', '已发布', '多能设备', 'Device 特化：柴油发电机'),
(8, 'SwapCabinet', '换电柜', 'Device', '业务特化', '已发布', '多能设备', 'Device 特化：换电柜'),
(9, 'ChargePile', '充电桩', 'Device', '业务特化', '已发布', '多能设备', 'Device 特化：充电桩'),
(10, 'BackupPower', '备电设备', 'Device', '业务特化', '草稿', '多能设备', 'Device 特化：备电设备'),
(11, 'Alarm', '告警', '运营事件', '本体建模', '已发布', '告警', '设备采集触发的运营事件'),
(12, 'WorkOrder', '工单', '运营事件', '本体建模', '已发布', '工单', '告警或巡检驱动的处置任务'),
(13, 'Inspection', '巡检', '运营事件', '本体建模', '已发布', '巡检', '周期性设备检查记录'),
(14, 'Maintenance', '维保', '运营事件', '本体建模', '已发布', '维保', '设备维护保养记录'),
(15, 'PricePlan', '电价方案', '配置对象', '业务配置', '已发布', '电价', '按点位与月份配置计价方式'),
(16, 'Settlement', '结算单', '业务对象', '本体建模', '已发布', '结算', '基于电表与电价的结算凭证'),
(17, 'MultiEnergyDevice', '多能设备', 'Device', '本体建模', '已发布', '多能设备', '光伏/储能/油机/换电/充电/备电的统一抽象'),
(18, 'Organization', '组织', '组织对象', '本体建模', '已发布', '组织', '租户、部门与区域组织');

-- ============ 对象属性 ============
INSERT INTO ont_attribute (object_type_id, attr_key, name, base_type, required_flag, cardinality, rule_expr, description, sort_order) VALUES
(1,'code','点位编码','String','是','1:1','唯一','点位业务编码，如 P0021',1),
(1,'name','点位名称','String','是','1:1','非空','运营站点名称',2),
(1,'businessType','业务类型','Enum','是','1:1','备电/发电/保电','枚举：点位业务类型',3),
(1,'status','运行状态','Enum','是','1:1','在线/离线/检修','枚举：设备状态',4),
(1,'area','行政区域','String','否','N:1','—','所属区域',5),
(1,'tenantId','所属租户','String','是','N:1','外键 Customer','数据权限隔离依据',6),
(2,'code','设备编码','String','是','1:1','唯一','设备唯一编号',1),
(2,'name','设备名称','String','是','1:1','非空','设备显示名称',2),
(2,'model','型号','String','否','1:1','—','设备型号',3),
(2,'vendor','厂商','String','否','1:1','—','设备厂商',4),
(2,'online','在线状态','Boolean','是','1:1','true/false','由时序库同步',5),
(2,'pointNo','点号映射','String','否','N:1','关联测点','对接 IoT 测点',6),
(3,'code','项目编码','String','是','1:1','唯一','项目编号',1),
(3,'name','项目名称','String','是','1:1','非空','项目名称',2),
(3,'status','项目状态','Enum','是','1:1','筹备/运营/结束','枚举：项目状态',3),
(3,'startDate','开始日期','Date','否','1:1','yyyy-MM-dd','项目启动日',4),
(3,'customerId','客户','String','是','N:1','外键 Customer','服务对象',5),
(4,'code','客户编码','String','是','1:1','唯一','客户编号',1),
(4,'name','客户名称','String','是','1:1','非空','客户名称',2),
(4,'industry','行业','Enum','否','1:1','枚举','客户行业',3),
(4,'tenant','租户','String','是','1:1','—','多租户隔离',4),
(4,'scope','授权范围','String','是','N:N','点位/项目列表','数据权限范围',5),
(11,'alarmId','告警编号','String','是','1:1','唯一','告警唯一 ID',1),
(11,'severity','严重级别','Enum','是','1:1','严重/重要/一般/提示','枚举：告警级别',2),
(11,'type','告警类型','Enum','是','1:1','—','故障/越限/离线',3),
(11,'occurTime','发生时间','DateTime','是','1:1','—','事件发生时间',4),
(11,'deviceCode','关联设备','String','是','N:1','外键 Device','触发设备',5),
(11,'diagnosis','诊断结果','String','否','1:1','—','Agent 诊断结论',6),
(12,'woId','工单编号','String','是','1:1','唯一','工单唯一 ID',1),
(12,'source','来源','Enum','是','1:1','Alarm/Inspection','来源合法性规则',2),
(12,'assignee','指派人','String','是','N:1','外键 User','处理责任人',3),
(12,'priority','优先级','Enum','是','1:1','高/中/低','派单优先级',4),
(12,'status','状态','Enum','是','1:1','待处理/处理中/已完成','工单状态',5),
(12,'created','创建时间','DateTime','是','1:1','—','自动生成',6),
(15,'id','方案编号','String','是','1:1','唯一','电价方案 ID',1),
(15,'type','计价方式','Enum','是','1:1','单一电价/分时电价','枚举：计价方式',2),
(15,'month','生效月份','String','是','1:1','yyyy-MM','按月份配置',3),
(15,'valley','谷段','String','否','1:1','00:00-08:00','谷时电价时段',4),
(15,'peak','峰段','String','否','1:1','18:00-21:00','峰时电价时段',5),
(15,'siteId','关联点位','String','是','N:1','外键 Site','生效点位',6),
(16,'id','结算单号','String','是','1:1','唯一','结算单 ID',1),
(16,'period','账单周期','String','是','1:1','yyyy-MM','账单周期',2),
(16,'meterNo','电表编号','String','是','1:1','—','计量依据',3),
(16,'reading','电表示数','Decimal','是','1:1','≥0','结算基数',4),
(16,'rate','倍率','Decimal','否','1:1','≥1','互感器倍率',5),
(16,'amount','结算金额','Decimal','是','1:1','≥0','计算结果',6),
(5,'code','设备编码','String','是','1:1','唯一','光伏站点编码',1),
(5,'name','站点名称','String','是','1:1','非空','光伏站点名称',2),
(5,'capacityKw','装机容量','Decimal','是','1:1','≥0','单位 kW',3),
(5,'gridYear','并网年份','String','否','1:1','yyyy','并网时间',4),
(6,'code','设备编码','String','是','1:1','唯一','储能柜编码',1),
(6,'name','设备名称','String','是','1:1','非空','储能柜名称',2),
(6,'capacityKwh','额定容量','Decimal','是','1:1','≥0','单位 kWh',3),
(6,'soc','当前 SOC','Number','否','1:1','0~100','当前荷电状态',4),
(7,'code','设备编码','String','是','1:1','唯一','油机编码',1),
(7,'name','设备名称','String','是','1:1','非空','油机名称',2),
(7,'powerKw','输出功率','Decimal','否','1:1','≥0','单位 kW',3),
(8,'code','设备编码','String','是','1:1','唯一','换电柜编码',1),
(8,'name','设备名称','String','是','1:1','非空','换电柜名称',2),
(8,'slotCount','仓位数量','Number','否','1:1','≥0','换电仓位数',3),
(9,'code','设备编码','String','是','1:1','唯一','充电桩编码',1),
(9,'name','设备名称','String','是','1:1','非空','充电桩名称',2),
(9,'powerKw','额定功率','Decimal','否','1:1','≥0','单位 kW',3),
(10,'code','设备编码','String','是','1:1','唯一','备电设备编码',1),
(10,'name','设备名称','String','是','1:1','非空','备电设备名称',2),
(13,'code','巡检编号','String','是','1:1','唯一','巡检记录编号',1),
(13,'name','巡检名称','String','是','1:1','非空','巡检任务名称',2),
(13,'status','状态','Enum','是','1:1','待巡检/已完成','巡检状态',3),
(14,'code','维保编号','String','是','1:1','唯一','维保记录编号',1),
(14,'name','维保名称','String','是','1:1','非空','维保任务名称',2),
(17,'code','设备编码','String','是','1:1','唯一','多能设备编码',1),
(17,'name','设备名称','String','是','1:1','非空','多能设备名称',2),
(17,'energyType','能源形态','Enum','是','1:1','光伏/储能/油机/换电/充电/备电','能源形态枚举',3),
(18,'code','组织编码','String','是','1:1','唯一','组织编码',1),
(18,'name','组织名称','String','是','1:1','非空','组织名称',2),
(18,'parent','上级组织','String','否','N:1','—','组织层级',3);

UPDATE ont_attribute SET dtype_name='设备编码' WHERE object_type_id=2 AND attr_key='code';
UPDATE ont_attribute SET dtype_name='告警级别' WHERE object_type_id=11 AND attr_key='severity';
UPDATE ont_attribute SET dtype_name='生效月份' WHERE object_type_id=15 AND attr_key='month';
UPDATE ont_attribute SET dtype_name='结算单号' WHERE object_type_id=16 AND attr_key='id';
UPDATE ont_attribute SET dtype_name='电量' WHERE object_type_id=16 AND attr_key='reading';
UPDATE ont_attribute SET dtype_name='结算金额' WHERE object_type_id=16 AND attr_key='amount';

-- ============ 业务数据类型 ============
INSERT INTO ont_dtype (code, name, base_type, unit, total_digits, precision_num, min_val, max_val, min_len, max_len, regex_expr, date_format, format_name, enum_type, enum_source, status, description) VALUES
('DT-01','电量','Decimal','kWh','12','2','0','','','','','','无校验','','当前项目','启用','发电/用电计量，统一以千瓦时计'),
('DT-02','结算金额','Decimal','元','12','2','0','','','','','','无校验','','当前项目','启用','结算金额，两位小数，不可为负'),
('DT-03','电池SOC','Number','%','3','0','0','100','','','','','无校验','','当前项目','启用','储能荷电状态，0~100'),
('DT-04','设备温度','Number','℃','5','1','-40','150','','','','','无校验','','当前项目','启用','设备运行温度，越限触发告警'),
('DT-05','设备编码','String','','','','','','6','20','^[A-Z]{2,4}-?[0-9]{3,6}$','','自定义正则表达式','','当前项目','启用','设备唯一编号，如 PV-0088、ESS021'),
('DT-06','联系人邮箱','String','','','','','','','','','','电子邮箱','','当前项目','启用','联系人邮箱，按电子邮箱格式校验'),
('DT-07','告警级别','Enum','','','','','','','','','','无校验','告警级别','当前项目','启用','引用当前项目枚举：告警级别'),
('DT-08','生效月份','Date','','','','','','','','','yyyy-MM','无校验','','当前项目','启用','电价方案生效月份，格式 yyyy-MM'),
('DT-09','油机输出功率','Decimal','kW','8','1','0','2000','','','','','无校验','','当前项目','停用','油机实时输出功率，单位 kW'),
('DT-10','结算单号','String','','','','','','8','16','^ST-[0-9]{4}$','','自定义正则表达式','','全局','启用','结算单编号格式，全局共享');

-- ============ 对象关系 ============
INSERT INTO ont_relation (relation_key, name, subject_type, object_type, cardinality, reversible, reverse_name, description, target, status) VALUES
('mount','挂载于','Site','Device','1:N',1,'被挂载于','点位下挂载若干设备','能源运营建模目标','已发布'),
('specialize','特化为','Device','MultiEnergyDevice','1:1',1,'特化自','按能源形态特化','能源运营建模目标','已发布'),
('organize','组织为','Project','Site','N:N',1,'隶属于','项目组织点位形成运营场景','能源运营建模目标','已发布'),
('serve','服务于','Project','Customer','N:1',1,'接受服务','项目向客户交付服务','能源运营建模目标','已发布'),
('generate_alarm','产生告警','Device','Alarm','1:N',1,'由设备产生','设备实时采集触发告警','告警诊断建模目标','已发布'),
('drive_workorder','驱动工单','Alarm','WorkOrder','1:1',1,'来源于告警','告警驱动运维处置','运维处置建模目标','已发布'),
('link_price','关联电价','Site','PricePlan','N:1',1,'适用于','按点位与月份配置电价','电价结算建模目标','已发布'),
('belong_org','归属组织','Customer','Organization','N:1',1,'拥有客户','租户/行业/区域归属','组织权限建模目标','已发布');

-- ============ 约束规则 ============
INSERT INTO ont_rule (name, rule_type, expression, level, enabled, ax_type, domain_type, range_type, dr_cond, join_type, fail_msg, description) VALUES
('点位必须挂载设备','模型公理','Site.hasDevice >= 1','error',1,'基数约束','Site','Device','','AND','','每个点位至少挂载一台设备'),
('设备必须归属点位','数据规则','Device.siteId != null','error',1,'','','','siteId 为空','AND','设备必须归属点位后才能入库','数据完整性校验'),
('电价方案唯一生效','数据规则','PricePlan.activeCount = 1','warn',1,'','','','生效方案数 > 1','AND','同一月份仅允许一个生效方案','业务唯一性校验'),
('项目状态与点位状态一致','模型公理','Project.status <-> Site.status','warn',1,'状态一致性','Project','Site','','AND','','项目与点位状态需保持一致'),
('工单必须由告警或巡检生成','模型公理','WorkOrder.source in {Alarm,Inspection}','error',1,'枚举约束','WorkOrder','Alarm/Inspection','','AND','','工单来源合法性');

-- ============ 术语与枚举 ============
INSERT INTO ont_term (name, definition, synonyms, related_object) VALUES
('点位','空间锚点，运营基本单元','站址、站','Site'),
('设备','数据采集与控制载体','终端、装置','Device'),
('多能设备','光伏/储能/油机/换电/充电/备电设备','能源设备','PvStation 等'),
('项目','组织资源形成可运营场景','工程、场景','Project'),
('电价','按点位与月份配置的计价方式','资费、价格方案','PricePlan'),
('结算','基于电表示数与电价计算的费用凭证','账单','Settlement');

INSERT INTO ont_enum (id, name, description) VALUES
(1,'设备状态','设备生命周期与在线状态'),
(2,'点位业务类型','点位业务类型分类'),
(3,'能源形态','六类能源形态'),
(4,'告警级别','告警严重程度分级');

INSERT INTO ont_enum_item (enum_id, item_value, sort_order) VALUES
(1,'工程',1),(1,'交维',2),(1,'检修',3),(1,'退网',4),(1,'在线',5),(1,'离线',6),
(2,'备电',1),(2,'发电',2),(2,'保电',3),
(3,'光伏',1),(3,'储能',2),(3,'油机',3),(3,'换电',4),(3,'充电',5),(3,'备电',6),
(4,'严重',1),(4,'重要',2),(4,'一般',3),(4,'提示',4);

-- ============ 知识库 ============
INSERT INTO kb_space (id, name, description, color, top_k, threshold_val, embedding_model, rerank) VALUES
(1,'能源运营知识库','制度 · 手册 · 项目报告','#7C5CFC',5,0.720,'bge-large-zh','开启'),
(2,'设备手册知识库','储能 · 光伏 · 油机 · 换电','#2E7CF6',6,0.680,'bge-large-zh','开启'),
(3,'政策法规知识库','电价 · 结算 · 合规 · 安全','#22A06B',4,0.780,'text-embedding-3','开启');

INSERT INTO kb_doc (space_id, name, category, version, status, description, object_name, chunk_count, owner, updated_at) VALUES
(1,'能源运营管理制度汇编.pdf','运维制度','V3.2','已发布','总部能源运营管理制度、审批流程与岗位职责汇编。','Site,WorkOrder',2140,'工程师甲','2026-12-08 14:20:00'),
(1,'储能系统运维手册.docx','设备手册','V2.1','已发布','储能柜巡检、SOC 管理、分时电价策略与故障处置流程。','StorageCabinet,PricePlan',1086,'工程师乙','2026-12-06 09:15:00'),
(1,'光伏并网技术分析.pdf','项目报告','V1.0','已发布','光伏站点并网方案、发电预测模型与典型故障诊断。','PvStation,Device',864,'工程师丙','2026-12-03 16:42:00'),
(1,'换电柜运营规范.pdf','运维制度','V1.4','已发布','换电柜日常运营、仓位调度、月度统计与安全规范。','Device',732,'工程师甲','2026-11-28 11:08:00'),
(1,'备电保障应急预案.docx','运维制度','V2.0','待复核','市电中断场景下的备电保障、告警响应与升级预案。','BackupPower,Alarm',508,'工程师乙','2026-11-25 17:30:00'),
(1,'充电服务结算规则.pdf','政策法规','V1.1','已发布','充电服务分时计价、结算周期与对账规则。','PricePlan,Customer',390,'系统','2026-11-20 10:05:00'),
(2,'储能柜硬件手册.pdf','设备手册','V2.3','已发布','储能柜硬件组成、BMS 通信协议、温控与消防系统说明。','StorageCabinet,Device',1260,'工程师乙','2026-12-09 11:20:00'),
(2,'光伏逆变器运维指南.docx','设备手册','V1.2','已发布','逆变器启停、故障码释义、清洗与巡检周期建议。','PvStation,Device',640,'工程师丙','2026-12-01 15:40:00'),
(2,'柴油发电机保养规程.pdf','设备手册','V1.0','草稿','油机定期保养、燃油与机油更换、应急启动操作步骤。','DieselGen,Device',312,'工程师甲','2026-11-22 09:30:00'),
(3,'分时电价政策汇编.pdf','政策法规','V4.0','已发布','各省分时电价时段划分、峰谷浮动比例与政策有效期。','PricePlan',820,'系统','2026-12-10 08:00:00'),
(3,'电力安全工作规程.docx','政策法规','V2.2','已发布','电力作业安全组织措施、技术措施与票证管理要求。','WorkOrder',560,'系统','2026-11-18 14:12:00');

-- ============ 编排定义 ============
INSERT INTO wf_def (id, code, name, type, description, status, graph_json) VALUES
(1,'alarm_diagnose','告警诊断 → 自动派单','工作流','告警接入后匹配本体、检索知识、诊断分级并自动派单','已发布',
'{"nodes":[{"id":"a1","type":"start","label":"告警接入","position":{"x":40,"y":140},"config":{"description":"接收告警事件输入"}},{"id":"a2","type":"ontology","label":"本体匹配","position":{"x":260,"y":140},"config":{"description":"查询本体对象与关系","sparql":"SELECT ?s ?p ?o WHERE { GRAPH <urn:ontology:schema> { ?s ?p ?o } } LIMIT 20"}},{"id":"a3","type":"kb","label":"知识检索","position":{"x":480,"y":140},"config":{"query":"{{question}}","topK":5,"threshold":0.0,"description":"召回运维手册与历史工单"}},{"id":"a4","type":"llm","label":"Agent 诊断","position":{"x":700,"y":140},"config":{"systemPrompt":"你是能源设备故障诊断专家，请结合本体与知识给出诊断结论和处置建议。","userPrompt":"告警信息：{{input}}","description":"结合本体关系与知识切片生成诊断结论"}},{"id":"a5","type":"condition","label":"严重级别判断","position":{"x":920,"y":140},"config":{"branches":[{"condition":"severity in [严重, 重要]","target":"a6"}],"defaultTarget":"a7","description":"仅严重/重要告警自动派单"}},{"id":"a6","type":"tool","label":"创建工单","position":{"x":1140,"y":60},"config":{"tool":"create_workorder","priority":"高","assignee":"工程师甲","description":"调用工单接口创建工单并回写本体"}},{"id":"a7","type":"end","label":"结束","position":{"x":1140,"y":240},"config":{"description":"输出处理结果"}}],"edges":[{"id":"e1","source":"a1","target":"a2"},{"id":"e2","source":"a2","target":"a3"},{"id":"e3","source":"a3","target":"a4"},{"id":"e4","source":"a4","target":"a5"},{"id":"e5","source":"a5","target":"a6"},{"id":"e6","source":"a5","target":"a7"}]}'),
(2,'pv_forecast','光伏出力预测日报','工作流','结合天气与历史发电量预测光伏出力并生成日报','已发布',
'{"nodes":[{"id":"p1","type":"start","label":"气象数据接入","position":{"x":60,"y":160},"config":{"description":"接收站点与日期输入"}},{"id":"p2","type":"llm","label":"预测 Agent","position":{"x":320,"y":160},"config":{"systemPrompt":"你是光伏发电预测专家，请根据输入生成次日 24 小时出力预测与置信度。","userPrompt":"输入：{{input}}"}},{"id":"p3","type":"end","label":"日报生成","position":{"x":600,"y":160},"config":{"description":"输出预测日报"}}],"edges":[{"id":"e1","source":"p1","target":"p2"},{"id":"e2","source":"p2","target":"p3"}]}'),
(3,'ess_strategy','储能策略生成','工作流','依据分时电价与 SOC 生成充放电策略并经人工审核后下发','已发布',
'{"nodes":[{"id":"e1","type":"start","label":"电价读取","position":{"x":60,"y":160},"config":{"description":"接收点位与月份输入"}},{"id":"e2","type":"kb","label":"知识检索","position":{"x":260,"y":160},"config":{"query":"储能运行策略 分时电价 {{question}}","topK":3,"threshold":0.0}},{"id":"e3","type":"llm","label":"策略 Agent","position":{"x":480,"y":160},"config":{"systemPrompt":"你是储能运行策略专家，请给出充放电窗口、SOC 限制与风险提示。","userPrompt":"输入：{{input}}\n参考资料：{{input}}"}},{"id":"e4","type":"human","label":"人工审核","position":{"x":700,"y":160},"config":{"message":"请审核储能充放电策略，通过后下发执行"}},{"id":"e5","type":"end","label":"策略下发","position":{"x":920,"y":160},"config":{"description":"输出最终策略"}}],"edges":[{"id":"e1","source":"e1","target":"e2"},{"id":"e2","source":"e2","target":"e3"},{"id":"e3","source":"e3","target":"e4"},{"id":"e4","source":"e4","target":"e5"}]}');

INSERT INTO wf_version (def_id, version, graph_json, status, note)
SELECT id, 'V1.0', graph_json, '已发布', '初始发布版本' FROM wf_def;

INSERT INTO wf_run (run_code, def_id, version_id, thread_id, status, trigger_type, input_json, output_json, elapsed_ms, input_count, output_count, started_at, finished_at) VALUES
('WF-20261212-102', 1, 1, 'seed-run-102', '成功', '定时触发', '{"question":"光伏逆变器直流侧过压如何处理","severity":"严重","alarmId":"A1024"}', '{"content":"建议检查组串绝缘并更换接插件","workOrder":{"woCode":"WO2291"}}', 6700, 128, 35, '2026-12-12 10:02:12', '2026-12-12 10:02:18'),
('WF-20261212-091', 1, 1, 'seed-run-091', '成功', '告警触发', '{"question":"储能柜过温告警","severity":"重要","alarmId":"A1023"}', '{"content":"建议检查散热系统"}', 5900, 96, 28, '2026-12-12 09:12:05', '2026-12-12 09:12:11'),
('WF-20261211-184', 1, 1, 'seed-run-184', '部分成功', '手动触发', '{"question":"油机输出电压过高","severity":"严重","alarmId":"A1022"}', '{"content":"数据不足，建议人工复核"}', 8200, 142, 39, '2026-12-11 18:42:31', '2026-12-11 18:42:39'),
('WF-20261212-080', 2, 2, 'seed-run-080', '成功', '定时触发', '{"siteId":"P0021","date":"2026-12-13"}', '{"forecastKwh":4210,"confidence":0.88}', 4100, 12, 1, '2026-12-12 08:00:31', '2026-12-12 08:00:36'),
('WF-20261212-073', 3, 3, 'seed-run-073', '成功', '定时触发', '{"siteId":"P0088","month":"2026-12"}', '{"charge":"00:00-08:00","discharge":"18:00-21:00"}', 3200, 6, 5, '2026-12-12 07:30:19', '2026-12-12 07:30:22');

INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json)
SELECT id, 'a1', '告警接入', 'start', 'completed', 400, 128, 128, '{"count":128}' FROM wf_run WHERE run_code='WF-20261212-102';
INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json)
SELECT id, 'a2', '本体匹配', 'ontology', 'completed', 1200, 128, 121, '{"count":121}' FROM wf_run WHERE run_code='WF-20261212-102';
INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json)
SELECT id, 'a3', '知识检索', 'kb', 'completed', 800, 121, 121, '{"hits":5,"bestScore":0.91}' FROM wf_run WHERE run_code='WF-20261212-102';
INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json)
SELECT id, 'a4', 'Agent 诊断', 'llm', 'completed', 3600, 121, 118, '{"confidence":0.93}' FROM wf_run WHERE run_code='WF-20261212-102';
INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json)
SELECT id, 'a5', '严重级别判断', 'condition', 'completed', 100, 118, 36, '{"matched":"a6"}' FROM wf_run WHERE run_code='WF-20261212-102';
INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json)
SELECT id, 'a6', '创建工单', 'tool', 'completed', 600, 36, 35, '{"created":35}' FROM wf_run WHERE run_code='WF-20261212-102';
INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json)
SELECT id, 'a7', '结束', 'end', 'completed', 0, 117, 117, '{"status":"done"}' FROM wf_run WHERE run_code='WF-20261212-102';

-- ============ 工具 / MCP / Skills / 模型 ============
INSERT INTO agent_tool (name, category, description, connection, permission, quota, enabled) VALUES
('SQL 查询工具','数据库','执行受控 SQL 查询','能源运营主库','只读','1000 行',1),
('本体查询工具','Ontology','SPARQL 风格查询','能源运营本体 V1.4','只读','500 条',1),
('工单创建工具','业务系统','创建运维工单','工单系统 API','读写','—',1),
('图表生成工具','分析','生成 ECharts 配置','本地渲染','执行','—',1),
('通知发送工具','消息','短信/站内通知','消息中心','发送','10 条/次',0);

INSERT INTO agent_mcp (name, description, transport, endpoint, auth_type, secret, tools, status) VALUES
('文件系统 MCP','读写授权目录','stdio','/data/agent-workspace','无需鉴权','','read_file / write_file / list_dir','connected'),
('数据库 MCP','能源运营库只读','SSE','http://db.example.invalid:8080/sse','API Key','','query / describe / schema','connected'),
('地图 MCP','GIS 点位定位','Streamable HTTP','http://map.example.invalid/mcp','Bearer Token','','geocode / route / nearby','disconnected'),
('业务系统 MCP','工单/结算接口','SSE','http://orders.example.invalid/mcp/sse','API Key','','create_order / get_settlement','connected');

INSERT INTO agent_skill (name, description, trigger_cond, prompt, tools, enabled) VALUES
('本体建模 Skill','根据业务描述生成对象与关系建议','当我描述一个业务场景时','你是能源领域本体建模专家，根据描述输出对象、关系、属性建议并给出可信度。','本体查询工具',1),
('数据口径 Skill','解释指标定义与计算逻辑','当用户问指标怎么算时','你是能源运营数据口径专家，解释指标定义、计算公式、数据来源与口径差异。','SQL 查询工具',1),
('报告生成 Skill','输出诊断/预测报告初稿','当需要生成报告时','你是能源运维报告撰写助手，按现状-原因-建议-风险结构输出报告初稿。','图表生成工具, 知识检索',1),
('制度对标 Skill','比对文档与制度库并标注出处','当需要核对制度条款时','你是合规审查助手，比对输入文档与制度库，输出差异点并标注出处与条款编号。','知识检索',0);

INSERT INTO agent_model (name, description, role_type, provider, endpoint, api_key, temperature, context_len, enabled) VALUES
('deepseek-chat','通用推理','默认','DeepSeek','https://api.deepseek.com/v1','sk-****3f2a','0.3','64K',1),
('qwen-max','中文理解','备用','阿里云百炼','https://dashscope.aliyuncs.com/v1','sk-****8b91','0.5','32K',1),
('text-embedding-3-small','向量嵌入','检索','OpenAI 兼容','https://api.openai.com/v1','sk-****','0','8K',1),
('能源领域精调模型','专业问答','已接入','自建','http://model.example.invalid:9000/v1','internal','0.2','128K',1);

INSERT INTO biz_agent (name, category, description, color, status, icon, system_prompt, call_count) VALUES
('设备 AI 健康诊断','运维','基于告警、运行数据与设备知识评估健康度并预测故障','#7C5CFC','运行中','诊','你是设备健康诊断专家，请结合告警、运行数据与设备知识评估健康度并给出处置建议。',2840),
('光伏发电预测','经营','结合天气、历史发电与并网数据预测出力曲线','#2E7CF6','运行中','光','你是光伏发电预测专家，请结合天气与历史发电数据预测出力曲线并说明置信区间。',1960),
('储能运行策略','优化','依据分时电价与荷电状态给出削峰填谷策略','#22A06B','运行中','储','你是储能运行策略专家，请依据分时电价与 SOC 给出削峰填谷策略与风险提示。',1402),
('智能调度助手','运营','跨点位/项目生成资源调度建议','#0EA5A5','运行中','调','你是能源运营调度专家，请跨点位与项目生成资源调度建议并评估影响。',1180),
('结算稽核助手','经营','比对计量、电价与结算单，识别差异','#F2A93B','运行中','稽','你是结算稽核专家，请比对计量、电价与结算单，识别差异并给出核对步骤。',986),
('知识问答助手','通用','基于本体与知识库回答业务问题并标注出处','#E5484D','运行中','问','你是能源业务知识问答助手，请基于本体与知识库回答并标注依据。',642);

-- ============ 数据源与同步 ============
INSERT INTO ds_datasource (id, name, type, connection_url, username, status, last_sync_at, description) VALUES
(1,'能源运营主库','MySQL','jdbc:mysql://db.example.invalid:3306/energy','sample_reader','在线','2026-12-12 10:05:00','点位、设备、项目、客户主数据'),
(2,'设备时序库','TDengine','http://telemetry.example.invalid:6041','','在线','2026-12-12 10:08:00','设备遥测与发电量时序数据'),
(3,'IoT 消息总线','MQTT','mqtt://mqtt.example.invalid:1883','','在线','2026-12-12 10:08:00','实时告警与遥测消息'),
(4,'知识文件存储','MinIO','http://minio:9000','minioadmin','在线','2026-12-12 09:56:00','知识库原始文件存储'),
(5,'客户主数据 API','REST API','https://api.example.com/customer','','异常','2026-12-11 22:10:00','客户与合同主数据'),
(6,'运维文档库','文件系统','/data/ops-docs','','在线','2026-12-12 08:40:00','运维手册与项目报告');

INSERT INTO ds_mapping (name, datasource_id, source_table, target_object, mappings_json, status) VALUES
('点位设备主数据映射',1,'energy_site_device','Site', '[{"source":"site_code","target":"code"},{"source":"site_name","target":"name"},{"source":"biz_type","target":"businessType"},{"source":"run_status","target":"status"}]','启用'),
('设备台账映射',1,'energy_device','Device', '[{"source":"dev_code","target":"code"},{"source":"dev_name","target":"name"},{"source":"dev_model","target":"model"},{"source":"vendor","target":"vendor"}]','启用'),
('告警事件映射',3,'iot_alarm','Alarm', '[{"source":"alarm_id","target":"alarmId"},{"source":"level","target":"severity"},{"source":"type","target":"type"},{"source":"occur_time","target":"occurTime"}]','启用'),
('客户合同映射',5,'crm_customer','Customer', '[{"source":"cust_code","target":"code"},{"source":"cust_name","target":"name"},{"source":"industry","target":"industry"}]','启用');

INSERT INTO ds_sync_task (id, name, datasource_id, mapping_id, source_desc, target_desc, frequency, status, last_run_at, last_result) VALUES
(1,'点位设备主数据同步',1,1,'运营主库','Site/Device','每 10 分钟','启用','2026-12-12 10:05:00','成功'),
(2,'设备实时遥测接入',2,2,'IoT 总线','时序库','实时','启用','2026-12-12 10:08:00','成功'),
(3,'告警事件接入',3,3,'告警中心','Alarm','实时','启用','2026-12-12 10:08:00','成功'),
(4,'客户与合同同步',5,4,'客户 API','Customer','每日 02:00','启用','2026-12-12 02:00:00','失败'),
(5,'知识文件增量索引',4,1,'MinIO','知识库','每小时','启用','2026-12-12 10:00:00','成功');

INSERT INTO ds_sync_log (task_id, status, records_count, message, started_at, finished_at) VALUES
(1,'成功',12804,'点位设备主数据同步完成',DATE_SUB(NOW(), INTERVAL 20 MINUTE),DATE_SUB(NOW(), INTERVAL 19 MINUTE)),
(2,'成功',48206,'实时遥测批量写入完成',DATE_SUB(NOW(), INTERVAL 15 MINUTE),DATE_SUB(NOW(), INTERVAL 14 MINUTE)),
(3,'成功',1286,'告警事件同步完成',DATE_SUB(NOW(), INTERVAL 10 MINUTE),DATE_SUB(NOW(), INTERVAL 9 MINUTE)),
(4,'失败',0,'客户主数据 API 连接超时',DATE_SUB(NOW(), INTERVAL 6 HOUR),DATE_SUB(NOW(), INTERVAL 6 HOUR)),
(5,'成功',86,'知识文件增量索引完成',DATE_SUB(NOW(), INTERVAL 40 MINUTE),DATE_SUB(NOW(), INTERVAL 38 MINUTE));

-- ============ 知识抽取 ============
INSERT INTO ext_task (id, name, task_type, source_id, source_name, target_entities, status, last_run_at, records_count, config_json) VALUES
(1,'光伏设备台账抽取','结构化',1,'能源运营库','PvStation,Device','成功','2026-12-12 09:20:00',1286,'{"sampleRows":[{"code":"PV-0088","name":"南京江宁光伏逆变器","model":"SG-50K","vendor":"阳光电源"},{"code":"PV-0092","name":"苏州园区光伏阵列","model":"SG-100K","vendor":"华为"}]}'),
(2,'储能运行日志抽取','非结构化',6,'运维文档库','StorageCabinet,Alarm','成功','2026-12-12 08:45:00',842,'{"sampleText":"储能柜 ESS-02 单体电压越限，单体最高电压 3.71V，SOC 61%，同点位曾出现储能柜过温告警，建议触发 BMS 主动均衡并复核采样线束。"}'),
(3,'告警工单关系抽取','结构化',3,'告警中心','Alarm,WorkOrder','待执行',NULL,0,'{"sampleRows":[{"alarmId":"A-2298","severity":"严重","type":"越限","deviceCode":"PV-0088","woId":"WO2291","source":"Alarm","assignee":"工程师甲"}]}'),
(4,'项目合同要素抽取','非结构化',6,'项目报告','Project,Customer','待复核','2026-12-11 17:30:00',318,'{"sampleText":"智慧能源一期项目由示例投资集团投资建设，项目编号 PR012，合同金额 1280 万元，运营期 5 年，服务覆盖物流园光储充一体化站点。"}'),
(5,'客户行业标签抽取','结构化',5,'客户主数据','Customer','成功','2026-12-11 15:12:00',466,'{"sampleRows":[{"code":"C0031","name":"示例工业园","industry":"工业园区"},{"code":"C0042","name":"示例投资集团","industry":"城投运营"}]}');

INSERT INTO ext_log (task_id, event, message, records_count, created_at) VALUES
(1,'抽取完成','光伏设备台账抽取完成，生成候选实体 1286 条',1286,DATE_SUB(NOW(), INTERVAL 2 HOUR)),
(2,'实体写入','储能运行日志抽取完成，实体写入候选池 842 条',842,DATE_SUB(NOW(), INTERVAL 3 HOUR)),
(3,'任务启动','告警工单关系抽取等待执行',0,DATE_SUB(NOW(), INTERVAL 1 HOUR)),
(4,'抽取完成','项目合同要素抽取完成，待人工复核',318,DATE_SUB(NOW(), INTERVAL 20 HOUR));

INSERT INTO ext_candidate (task_id, candidate_type, name, object_type, subject, predicate, object_name, attributes_json, confidence, status, source_text) VALUES
(1,'entity','PV-0088','Device','','','','{"code":"PV-0088","name":"南京江宁光伏逆变器","model":"SG-50K","vendor":"阳光电源"}',0.950,'待复核','光伏设备台账第 88 行'),
(1,'entity','PV-0092','Device','','','','{"code":"PV-0092","name":"苏州园区光伏阵列","model":"SG-100K","vendor":"华为"}',0.930,'待复核','光伏设备台账第 92 行'),
(2,'entity','ESS-02','StorageCabinet','','','','{"code":"ESS-02","name":"储能柜 ESS-02","soc":"61"}',0.910,'已通过','储能运行日志 2026-12-12'),
(2,'relation','','','ESS-02','产生告警','单体电压越限','{}',0.880,'待复核','储能运行日志 2026-12-12'),
(4,'entity','智慧能源一期','Project','','','','{"code":"PR012","name":"智慧能源一期","customerId":"C0042"}',0.920,'待复核','项目报告合同要素'),
(4,'entity','示例投资集团','Customer','','','','{"code":"C0042","name":"示例投资集团","industry":"城投运营"}',0.940,'已通过','项目报告合同要素'),
(5,'relation','','','C0031','服务','智慧能源一期','{}',0.760,'已驳回','客户行业标签抽取');

-- ============ 质量中心 ============
INSERT INTO quality_rule (id, name, category, target_type, expression, level, enabled, description, last_score) VALUES
(1,'点位-设备挂载完整性','本体模型','object','Site.hasDevice >= 1','高',1,'每个点位至少挂载一台设备',0),
(2,'电价方案唯一性','知识数据','instance','PricePlan.activeCount = 1','高',1,'同一月份仅允许一个生效电价方案',0),
(3,'项目状态一致性','本体模型','object','Project.status <-> Site.status','中',1,'项目与点位状态保持一致',0),
(4,'设备点号映射','数据接入','instance','Device.pointNo != null','中',1,'设备需完成点号映射',0),
(5,'工单来源合法性','抽取结果','candidate','WorkOrder.source in {Alarm,Inspection}','低',1,'工单必须由告警或巡检生成',0),
(6,'术语同义词冲突','本体模型','term','term.synonyms unique','低',1,'同一同义词不得指向多个对象',0);

INSERT INTO quality_issue (rule_id, rule_name, target_name, issue_desc, level, status, created_at) VALUES
(1,'点位-设备挂载完整性','点位 P0021','点位 P0021 无挂载设备','高','待处理',DATE_SUB(NOW(), INTERVAL 3 HOUR)),
(2,'电价方案唯一性','点位 P0088','点位 P0088 存在 2 个生效方案','高','处理中',DATE_SUB(NOW(), INTERVAL 5 HOUR)),
(3,'项目状态一致性','项目 PR012','项目 PR012 与点位状态冲突','中','待处理',DATE_SUB(NOW(), INTERVAL 7 HOUR)),
(4,'设备点号映射','油机 DG003','油机 DG003 缺少点号映射','中','已修复',DATE_SUB(NOW(), INTERVAL 1 DAY)),
(5,'工单来源合法性','工单 WO2291','工单 WO2291 来源为空','低','已修复',DATE_SUB(NOW(), INTERVAL 2 DAY)),
(6,'术语同义词冲突','站址','“站址”同时指向点位与项目','低','待处理',DATE_SUB(NOW(), INTERVAL 2 HOUR));

-- ============ 本体应用 ============
INSERT INTO app_def (name, category, description, status, call_count, icon, kind, prompt) VALUES
('设备健康诊断','运维类','调用设备本体+告警知识','已发布',2840,'诊','chat','你是设备健康诊断应用助手，请结合设备本体、告警与运维知识回答设备健康问题。'),
('发电量预测','经营类','调用光伏对象与时序数据','已发布',1960,'光','chat','你是发电量预测应用助手，请基于光伏对象与时序数据回答发电预测问题。'),
('储能策略推荐','优化类','调用储能运行策略本体','已发布',1402,'储','chat','你是储能策略推荐应用助手，请给出削峰填谷与安全边界建议。'),
('站点收益分析','经营类','调用结算与电价本体','已发布',1180,'收','chat','你是站点收益分析应用助手，请基于结算与电价本体分析收益。'),
('智能巡检助手','运维类','调用巡检本体与知识库','测试中',986,'巡','chat','你是智能巡检应用助手，请给出巡检项与周期建议。'),
('碳排分析看板','分析类','调用能效与碳对象','草稿',642,'碳','chat','你是碳排分析应用助手，请基于能效与碳对象给出分析思路。'),
('设备告警研判','研判类','调用告警本体+设备性能数据+标准规则','已发布',1286,'警','judge','你是设备告警研判应用，按六步时间轴输出研判结论与建议动作。');

INSERT INTO app_scene (name, object_name, fields, config_json) VALUES
('电价策略配置','PricePlan','单一电价/分时电价，按点位与月份生效','{"object":"PricePlan","fields":["type","month","valley","peak","siteId"]}'),
('告警诊断阈值','Alarm','严重级别、压制规则、通知模板','{"object":"Alarm","fields":["severity","type","deviceCode"]}'),
('工单生成规则','WorkOrder','来源、指派策略、超时时限','{"object":"WorkOrder","fields":["source","assignee","priority","status"]}'),
('巡检项配置','Inspection','巡检项、图片要求、周期','{"object":"Inspection","fields":["name","status"]}'),
('结算口径配置','Settlement','账单周期、电表编号、倍率','{"object":"Settlement","fields":["period","meterNo","reading","rate","amount"]}'),
('问答提示词','Agent','角色设定、回答风格、引用策略','{"object":"Agent","fields":["role","style","citation"]}');

INSERT INTO app_api (name, method, path, depends_ontology, status, description) VALUES
('查询点位下设备','GET','/api/ontology/site/{id}/devices','Site/Device','已发布','按点位查询挂载设备'),
('查询项目关联指标','GET','/api/ontology/project/{id}/metrics','Project/Metric','已发布','按项目查询关联指标'),
('诊断故障原因','POST','/api/agent/alarm/diagnose','Alarm/Device','已发布','调用告警诊断智能体'),
('生成调度策略','POST','/api/agent/storage/strategy','Storage','测试中','生成储能充放电策略'),
('知识检索','POST','/api/kb/recall','Knowledge','已发布','知识库向量召回测试'),
('写入工单','POST','/api/workflow/tools/workorder','WorkOrder','已发布','创建运维工单并回写图谱');

-- ============ 审计日志（相对当前时间，便于看板展示） ============
INSERT INTO audit_log (trace_id, user_id, username, action, target, result, detail, ip, created_at) VALUES
('seed-trace-001','1','系统管理员','登录平台','控制台','成功','JWT 登录成功','127.0.0.1',DATE_SUB(NOW(), INTERVAL 12 MINUTE)),
('seed-trace-002','2','工程师甲','更新本体对象','储能柜','成功','更新属性与约束','127.0.0.1',DATE_SUB(NOW(), INTERVAL 25 MINUTE)),
('seed-trace-003','0','系统','知识库增量索引','运维制度','成功','索引 86 个切片','127.0.0.1',DATE_SUB(NOW(), INTERVAL 40 MINUTE)),
('seed-trace-004','3','工程师乙','执行智能问答','结算规则','成功','检索命中 5 条，模型回答完成','127.0.0.1',DATE_SUB(NOW(), INTERVAL 55 MINUTE)),
('seed-trace-005','4','工程师丙','导出图谱子图','光伏站点','成功','导出 24 个节点','127.0.0.1',DATE_SUB(NOW(), INTERVAL 75 MINUTE)),
('seed-trace-006','0','系统','数据源同步','客户主数据','失败','连接超时','127.0.0.1',DATE_SUB(NOW(), INTERVAL 6 HOUR)),
('seed-trace-007','1','系统管理员','试运行工作流','告警诊断 → 自动派单','成功','运行实例 WF-20261212-102','127.0.0.1',DATE_SUB(NOW(), INTERVAL 1 DAY)),
('seed-trace-008','2','工程师甲','发布本体版本','V1.4','成功','发布到 schema 命名图','127.0.0.1',DATE_SUB(NOW(), INTERVAL 2 DAY));
