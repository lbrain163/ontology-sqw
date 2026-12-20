## ADDED Requirements

### Requirement: 概念层图谱展示
系统 SHALL 从 Fuseki 当前 `schema` 命名图读取对象类型与关系，使用 G6 渲染概念图谱，并支持按对象类型筛选。

#### Scenario: 打开概念图谱
- **WHEN** 用户进入知识图谱页并切换到「概念图谱」
- **THEN** 画布显示当前已发布本体的对象类型节点与关系边

#### Scenario: 按类型筛选
- **WHEN** 用户选择某个对象类型筛选条件
- **THEN** 画布仅高亮或展示该类型相关节点与边

### Requirement: 实例层探索
系统 SHALL 支持在「实例探索」模式下按租户读取 `abox:{tenant}` 实例数据，支持点击节点展开一度邻居、查看节点属性详情。

#### Scenario: 展开一度邻居
- **WHEN** 用户点击某个实例节点并选择「展开一度」
- **THEN** 画布新增该节点直接关联的邻居节点与边

#### Scenario: 查看节点属性
- **WHEN** 用户点击实例节点
- **THEN** 右侧详情面板显示该实例的属性键值对

### Requirement: 拖拽建边与 domain/range 校验
系统 SHALL 支持从节点端口拖拽到另一节点创建实例关系；保存前后端 SHALL 校验起点类型与终点类型是否满足本体关系的 domain/range 定义。

#### Scenario: 合法关系创建成功
- **WHEN** 用户从 Device 实例拖线到 Site 实例，且本体存在 Site 挂载 Device 的合法关系
- **THEN** 关系创建成功并写入 Fuseki，画布出现新边

#### Scenario: 非法关系被拒绝
- **WHEN** 用户拖线创建的关系不符合本体 domain/range 定义
- **THEN** 系统返回 4xxxx 业务错误，画布不新增该边并提示原因

### Requirement: 边回溯本体定义
系统 SHALL 支持点击任意边展示其对应的本体关系定义，包括关系名称、说明、基数、起点/终点类型与可逆性。

#### Scenario: 点击边显示关系定义
- **WHEN** 用户点击画布中的一条关系边
- **THEN** 详情面板显示该边对应的本体关系定义信息

### Requirement: 路径查询与高亮
系统 SHALL 支持指定起点与终点节点进行路径查询，存在路径时在画布高亮展示，不存在时给出明确提示。

#### Scenario: 存在路径时高亮
- **WHEN** 用户选择起点与终点且两点间存在连通路径
- **THEN** 画布高亮路径上的节点与边

#### Scenario: 不存在路径时提示
- **WHEN** 用户选择起点与终点且两点间无连通路径
- **THEN** 页面提示「未找到路径」，画布保持原状

### Requirement: 实例写入幂等
系统 SHALL 按 `subject + predicate` 维度执行幂等写入（先删后插或整图替换），重复写入不得产生重复三元组。

#### Scenario: 重复写入不产生重复边
- **WHEN** 同一关系被连续提交两次
- **THEN** Fuseki 中仅存在一条对应的三元组
