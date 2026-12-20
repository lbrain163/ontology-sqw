## ADDED Requirements

### Requirement: 13 页导航与路由
前端 SHALL 复刻原型侧边栏分组导航，包含平台总览、AI 工作台、业务智能体、知识图谱、本体模型构建、知识抽取、知识库、智能问答、本体应用、运营与审计、数据源配置与接入、质量中心、系统管理共 13 个页面路由，并显示当前激活项与面包屑。

#### Scenario: 点击导航切换页面
- **WHEN** 用户点击侧边栏「本体模型构建」
- **THEN** 主内容区切换到 P2 页面，导航项高亮，面包屑显示「本体模型构建」

#### Scenario: 直接访问路由刷新不丢失
- **WHEN** 用户在浏览器直接访问 `/ontology-modeling` 并刷新页面
- **THEN** Nginx 返回 SPA 入口，前端路由渲染对应页面而非 404

### Requirement: 顶栏与全局搜索占位
前端 SHALL 提供顶栏，包含面包屑、全局搜索框、Agent 服务状态、立即问答入口与用户头像；全局搜索在 PoC 阶段返回占位提示或调用检索接口。

#### Scenario: 空搜索不发起请求
- **WHEN** 用户在全局搜索框为空时按回车
- **THEN** 不发起请求，不出现错误提示

#### Scenario: 搜索提交给出反馈
- **WHEN** 用户输入关键词并回车
- **THEN** 页面显示检索结果提示或跳转到对应结果页

### Requirement: 登录与 JWT 认证
系统 SHALL 提供登录页与 JWT 认证。登录页不预填账号或密码，并提示用户联系管理员。未登录访问业务页面 SHALL 跳转到登录页。后端校验 Token 后向下游透传 `X-Tenant-Id`、`X-User-Id`、`X-Data-Scope`。

#### Scenario: 未登录被拦截
- **WHEN** 未携带 Token 访问 `/api/ontology/objects`
- **THEN** 返回 401 错误码，前端跳转登录页

#### Scenario: 登录成功进入平台
- **WHEN** 用户使用有效账号和密码登录成功
- **THEN** 前端保存 Token 并进入平台总览页，后续请求携带 Authorization 头

### Requirement: 平台总览真实健康数据
平台总览页（P0）SHALL 调用 `GET /api/health` 展示 mysql、redis、fuseki、ai-service 等组件真实状态，不得仅展示 Mock 固定值。

#### Scenario: 总览页展示服务状态
- **WHEN** 用户进入平台总览页且后端健康接口返回 UP
- **THEN** 页面展示各组件为在线状态

#### Scenario: 组件异常可见
- **WHEN** 某个组件健康状态为 DOWN
- **THEN** 总览页对应组件显示异常状态标识
