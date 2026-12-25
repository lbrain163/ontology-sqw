package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.SseUtil;
import com.ontology.platform.service.AgentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 智能体管理接口控制器。
 *
 * <p>职责：管理智能体的工具（Tool）、MCP 服务、技能（Skill）、模型（Model）与业务智能体（Biz Agent）配置，
 * 提供会话与消息持久化接口，以及智能体流式对话接口。</p>
 *
 * <p>主要依赖：{@link AgentService}。</p>
 *
 * <p>接口路径前缀：{@code /api/agent}；均需登录鉴权。</p>
 *
 * <p>SSE 说明：{@code POST /api/agent/chat} 与 {@code POST /api/agent/biz/{id}/chat} 返回 SSE 流式响应，
 * 统一由私有方法 {@link #sse(Map)} 包装。</p>
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    /** 日志记录器，用于记录流式对话中的未预期异常。 */
    private static final Logger log = LoggerFactory.getLogger(AgentController.class);
    /** 智能体业务服务。 */
    private final AgentService agentService;

    /**
     * 构造器注入智能体服务。
     *
     * @param agentService 智能体业务服务
     */
    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    /**
     * 查询工具列表。
     *
     * <p>接口：{@code GET /api/agent/tools}。</p>
     *
     * @return 工具列表的统一成功响应
     */
    @GetMapping("/tools")
    public ApiResponse<Object> listTools() {
        return ApiResponse.ok(agentService.listTools());
    }

    /**
     * 新建工具。
     *
     * <p>接口：{@code POST /api/agent/tools}；id=0 表示新增。</p>
     *
     * @param body 工具配置请求体
     * @return 保存后工具数据的统一成功响应
     */
    @PostMapping("/tools")
    public ApiResponse<Map<String, Object>> saveTool(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveTool(0, body));
    }

    /**
     * 更新工具。
     *
     * <p>接口：{@code PUT /api/agent/tools/{id}}。</p>
     *
     * @param id   工具 ID
     * @param body 工具配置请求体
     * @return 更新后工具数据的统一成功响应
     */
    @PutMapping("/tools/{id}")
    public ApiResponse<Map<String, Object>> updateTool(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveTool(id, body));
    }

    /**
     * 删除工具。
     *
     * <p>接口：{@code DELETE /api/agent/tools/{id}}。</p>
     *
     * @param id 工具 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/tools/{id}")
    public ApiResponse<Void> deleteTool(@PathVariable long id) {
        agentService.deleteTool(id);
        return ApiResponse.ok();
    }

    /**
     * 切换工具启用/禁用状态。
     *
     * <p>接口：{@code POST /api/agent/tools/{id}/toggle}。</p>
     *
     * @param id 工具 ID
     * @return 切换后工具数据的统一成功响应
     */
    @PostMapping("/tools/{id}/toggle")
    public ApiResponse<Map<String, Object>> toggleTool(@PathVariable long id) {
        return ApiResponse.ok(agentService.toggleTool(id));
    }

    /**
     * 查询 MCP 服务列表。
     *
     * <p>接口：{@code GET /api/agent/mcps}。</p>
     *
     * @return MCP 列表的统一成功响应
     */
    @GetMapping("/mcps")
    public ApiResponse<Object> listMcps() {
        return ApiResponse.ok(agentService.listMcps());
    }

    /**
     * 新建 MCP 服务。
     *
     * <p>接口：{@code POST /api/agent/mcps}；id=0 表示新增。</p>
     *
     * @param body MCP 配置请求体
     * @return 保存后 MCP 数据的统一成功响应
     */
    @PostMapping("/mcps")
    public ApiResponse<Map<String, Object>> saveMcp(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveMcp(0, body));
    }

    /**
     * 更新 MCP 服务。
     *
     * <p>接口：{@code PUT /api/agent/mcps/{id}}。</p>
     *
     * @param id   MCP ID
     * @param body MCP 配置请求体
     * @return 更新后 MCP 数据的统一成功响应
     */
    @PutMapping("/mcps/{id}")
    public ApiResponse<Map<String, Object>> updateMcp(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveMcp(id, body));
    }

    /**
     * 删除 MCP 服务。
     *
     * <p>接口：{@code DELETE /api/agent/mcps/{id}}。</p>
     *
     * @param id MCP ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/mcps/{id}")
    public ApiResponse<Void> deleteMcp(@PathVariable long id) {
        agentService.deleteMcp(id);
        return ApiResponse.ok();
    }

    /**
     * 测试 MCP 服务连通性。
     *
     * <p>接口：{@code POST /api/agent/mcps/{id}/test}。</p>
     *
     * @param id MCP ID
     * @return 测试结果的统一成功响应
     */
    @PostMapping("/mcps/{id}/test")
    public ApiResponse<Map<String, Object>> testMcp(@PathVariable long id) {
        return ApiResponse.ok(agentService.testMcp(id));
    }

    /**
     * 查询技能列表。
     *
     * <p>接口：{@code GET /api/agent/skills}。</p>
     *
     * @return 技能列表的统一成功响应
     */
    @GetMapping("/skills")
    public ApiResponse<Object> listSkills() {
        return ApiResponse.ok(agentService.listSkills());
    }

    /**
     * 新建技能。
     *
     * <p>接口：{@code POST /api/agent/skills}；id=0 表示新增。</p>
     *
     * @param body 技能配置请求体
     * @return 保存后技能数据的统一成功响应
     */
    @PostMapping("/skills")
    public ApiResponse<Map<String, Object>> saveSkill(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveSkill(0, body));
    }

    /**
     * 更新技能。
     *
     * <p>接口：{@code PUT /api/agent/skills/{id}}。</p>
     *
     * @param id   技能 ID
     * @param body 技能配置请求体
     * @return 更新后技能数据的统一成功响应
     */
    @PutMapping("/skills/{id}")
    public ApiResponse<Map<String, Object>> updateSkill(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveSkill(id, body));
    }

    /**
     * 删除技能。
     *
     * <p>接口：{@code DELETE /api/agent/skills/{id}}。</p>
     *
     * @param id 技能 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/skills/{id}")
    public ApiResponse<Void> deleteSkill(@PathVariable long id) {
        agentService.deleteSkill(id);
        return ApiResponse.ok();
    }

    /**
     * 切换技能启用/禁用状态。
     *
     * <p>接口：{@code POST /api/agent/skills/{id}/toggle}。</p>
     *
     * @param id 技能 ID
     * @return 切换后技能数据的统一成功响应
     */
    @PostMapping("/skills/{id}/toggle")
    public ApiResponse<Map<String, Object>> toggleSkill(@PathVariable long id) {
        return ApiResponse.ok(agentService.toggleSkill(id));
    }

    /**
     * 测试 Skill 触发匹配（规则匹配 + 打分，不调用大模型）。
     *
     * <p>接口：{@code POST /api/agent/skills/test-match}。</p>
     *
     * @param body 测试请求体：question、skillIds（可选）、maxHits（可选）、minScore（可选）
     * @return 包含 matched（最终命中）与 details（逐 Skill 诊断明细）的统一成功响应
     */
    @PostMapping("/skills/test-match")
    public ApiResponse<Map<String, Object>> testSkillMatch(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.testSkillMatch(body));
    }

    /**
     * 查询模型列表。
     *
     * <p>接口：{@code GET /api/agent/models}。</p>
     *
     * @return 模型列表的统一成功响应
     */
    @GetMapping("/models")
    public ApiResponse<Object> listModels() {
        return ApiResponse.ok(agentService.listModels());
    }

    /**
     * 新建模型配置。
     *
     * <p>接口：{@code POST /api/agent/models}；id=0 表示新增。</p>
     *
     * @param body 模型配置请求体
     * @return 保存后模型数据的统一成功响应
     */
    @PostMapping("/models")
    public ApiResponse<Map<String, Object>> saveModel(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveModel(0, body));
    }

    /**
     * 更新模型配置。
     *
     * <p>接口：{@code PUT /api/agent/models/{id}}。</p>
     *
     * @param id   模型 ID
     * @param body 模型配置请求体
     * @return 更新后模型数据的统一成功响应
     */
    @PutMapping("/models/{id}")
    public ApiResponse<Map<String, Object>> updateModel(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveModel(id, body));
    }

    /**
     * 删除模型配置。
     *
     * <p>接口：{@code DELETE /api/agent/models/{id}}。</p>
     *
     * @param id 模型 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/models/{id}")
    public ApiResponse<Void> deleteModel(@PathVariable long id) {
        agentService.deleteModel(id);
        return ApiResponse.ok();
    }

    /**
     * 测试模型连通性。
     *
     * <p>接口：{@code POST /api/agent/models/{id}/test}。</p>
     *
     * @param id 模型 ID
     * @return 测试结果的统一成功响应
     */
    @PostMapping("/models/{id}/test")
    public ApiResponse<Map<String, Object>> testModel(@PathVariable long id) {
        return ApiResponse.ok(agentService.testModel(id));
    }

    /**
     * 查询业务智能体列表。
     *
     * <p>接口：{@code GET /api/agent/biz}。</p>
     *
     * @return 业务智能体列表的统一成功响应
     */
    @GetMapping("/biz")
    public ApiResponse<Object> listBizAgents() {
        return ApiResponse.ok(agentService.listBizAgents());
    }

    /**
     * 新建业务智能体。
     *
     * <p>接口：{@code POST /api/agent/biz}；id=0 表示新增。</p>
     *
     * @param body 业务智能体配置请求体
     * @return 保存后业务智能体数据的统一成功响应
     */
    @PostMapping("/biz")
    public ApiResponse<Map<String, Object>> saveBizAgent(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveBizAgent(0, body));
    }

    /**
     * 更新业务智能体。
     *
     * <p>接口：{@code PUT /api/agent/biz/{id}}。</p>
     *
     * @param id   业务智能体 ID
     * @param body 业务智能体配置请求体
     * @return 更新后业务智能体数据的统一成功响应
     */
    @PutMapping("/biz/{id}")
    public ApiResponse<Map<String, Object>> updateBizAgent(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.saveBizAgent(id, body));
    }

    /**
     * 删除业务智能体。
     *
     * <p>接口：{@code DELETE /api/agent/biz/{id}}。</p>
     *
     * @param id 业务智能体 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/biz/{id}")
    public ApiResponse<Void> deleteBizAgent(@PathVariable long id) {
        agentService.deleteBizAgent(id);
        return ApiResponse.ok();
    }

    // ==================== 会话与消息持久化 ====================

    /**
     * 查询会话列表。
     *
     * <p>接口：{@code GET /api/agent/sessions}，可按智能体类型与智能体 ID 过滤。</p>
     *
     * @param agentType 智能体类型过滤条件（可选）
     * @param agentId   智能体 ID 过滤条件（可选）
     * @return 会话列表的统一成功响应
     */
    @GetMapping("/sessions")
    public ApiResponse<Object> listSessions(@RequestParam(required = false) String agentType,
                                            @RequestParam(required = false) Long agentId) {
        return ApiResponse.ok(agentService.listSessions(agentType, agentId));
    }

    /**
     * 创建会话。
     *
     * <p>接口：{@code POST /api/agent/sessions}。</p>
     *
     * @param body 会话创建请求体
     * @return 新建会话数据的统一成功响应
     */
    @PostMapping("/sessions")
    public ApiResponse<Map<String, Object>> createSession(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.createSession(body));
    }

    /**
     * 查询指定会话的消息列表。
     *
     * <p>接口：{@code GET /api/agent/sessions/{id}/messages}。</p>
     *
     * @param id 会话 ID
     * @return 会话消息数据的统一成功响应
     */
    @GetMapping("/sessions/{id}/messages")
    public ApiResponse<Map<String, Object>> sessionMessages(@PathVariable long id) {
        return ApiResponse.ok(agentService.getSessionMessages(id));
    }

    /**
     * 重命名会话（或更新会话信息）。
     *
     * <p>接口：{@code PUT /api/agent/sessions/{id}}。</p>
     *
     * @param id   会话 ID
     * @param body 更新请求体（如新标题）
     * @return 更新后会话数据的统一成功响应
     */
    @PutMapping("/sessions/{id}")
    public ApiResponse<Map<String, Object>> renameSession(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.renameSession(id, body));
    }

    /**
     * 删除会话。
     *
     * <p>接口：{@code DELETE /api/agent/sessions/{id}}。</p>
     *
     * @param id 会话 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/sessions/{id}")
    public ApiResponse<Void> deleteSession(@PathVariable long id) {
        agentService.deleteSession(id);
        return ApiResponse.ok();
    }

    /**
     * 智能体流式对话（SSE）。
     *
     * <p>接口：{@code POST /api/agent/chat}，直接以请求体调用 {@link #sse(Map)}。</p>
     *
     * @param body 对话请求体
     * @return SSE 流式响应实体
     */
    @PostMapping("/chat")
    public ResponseEntity<StreamingResponseBody> chat(@RequestBody Map<String, Object> body) {
        return sse(body);
    }

    /**
     * 业务智能体流式对话（SSE）。
     *
     * <p>接口：{@code POST /api/agent/biz/{id}/chat}；将路径中的智能体 ID 写入请求体副本的
     * {@code agentId} 字段后调用 {@link #sse(Map)}。</p>
     *
     * @param id   业务智能体 ID
     * @param body 对话请求体
     * @return SSE 流式响应实体
     */
    @PostMapping("/biz/{id}/chat")
    public ResponseEntity<StreamingResponseBody> bizChat(@PathVariable long id, @RequestBody Map<String, Object> body) {
        // 复制请求体并补充 agentId，避免直接修改原请求体
        Map<String, Object> payload = new LinkedHashMap<>(body);
        payload.put("agentId", id);
        payload.put("agentType", "biz");
        return sse(payload);
    }

    /**
     * 构造智能体对话的 SSE 响应。
     *
     * <p>将 {@link AgentService#chatStream} 的流式输出包装为 {@link StreamingResponseBody}：
     * 业务异常以 {@code error} 事件写回（保留原错误码与消息），其它异常记录日志后以错误码 50000 写回。</p>
     *
     * @param payload 对话请求载荷
     * @return SSE 流式响应实体
     */
    private ResponseEntity<StreamingResponseBody> sse(Map<String, Object> payload) {
        StreamingResponseBody stream = out -> {
            try {
                agentService.chatStream(payload, out);
            } catch (BusinessException e) {
                // 业务异常转换为 SSE error 事件
                SseUtil.writeError(out, e.getCode(), e.getMessage());
            } catch (Exception e) {
                log.error("agent chat failed", e);
                SseUtil.writeError(out, 50000, "智能体对话失败：" + e.getMessage());
            }
        };
        return SseUtil.response(stream);
    }
}
