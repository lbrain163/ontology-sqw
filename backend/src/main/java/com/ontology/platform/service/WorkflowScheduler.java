package com.ontology.platform.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 工作流定时调度轮询器：每 15 秒扫描一次到期的工作流并异步触发。
 * <p>
 * 职责：作为 Spring {@link Scheduled} 定时任务的入口，周期性驱动 {@link WorkflowService#runDueSchedules()}
 * 扫描 {@code wf_def} 表中启用定时调度（{@code schedule_enabled = 1}）且已到执行时间
 * （{@code next_run_at IS NULL OR next_run_at <= NOW()}）的工作流定义，并按 Cron 计算下一次调度时间。
 * 真正的执行、重试、并发去重均由 {@link WorkflowService} 完成，本类只负责“按固定延迟触发轮询”。
 * <p>
 * 主要依赖：
 * <ul>
 *   <li>{@link WorkflowService}：提供到期调度扫描与异步触发能力，内部会访问 {@code wf_def}、{@code wf_run}、
 *       {@code wf_node_run}、{@code wf_approval} 等表，并通过 {@code AiServiceClient} 调用 ai-service 的
 *       {@code /api/ai/workflow/run} SSE 接口。</li>
 * </ul>
 * 涉及数据表/外部服务：本类不直接访问数据库或外部服务，仅间接通过 {@link WorkflowService} 触发；
 * 轮询本身会读取 {@code wf_def} 的调度字段。
 * 调度线程：Spring 默认调度线程；固定延迟 15 秒，应用启动后延迟 10 秒开始首次轮询。
 */
@Component
public class WorkflowScheduler {

    /** 日志记录器，用于记录调度轮询失败等异常信息。 */
    private static final Logger log = LoggerFactory.getLogger(WorkflowScheduler.class);
    /** 工作流服务，承担到期调度扫描、Cron 计算与异步执行。 */
    private final WorkflowService workflowService;

    /**
     * 构造调度轮询器。
     *
     * @param workflowService 工作流核心服务（由 Spring 注入）
     */
    public WorkflowScheduler(WorkflowService workflowService) {
        this.workflowService = workflowService;
    }

    /**
     * 定时轮询入口：按固定延迟（上次执行结束后 15 秒）扫描并触发到期的工作流调度。
     * <p>
     * 执行流程：
     * <ol>
     *   <li>调用 {@link WorkflowService#runDueSchedules()} 查询到期的定时工作流；</li>
     *   <li>对每个到期定义重新计算下一次 {@code next_run_at} 并异步提交执行（由 WorkflowService 内部完成）；</li>
     *   <li>任何异常仅记录警告日志，不向外抛出，避免中断 Spring 调度线程的后续轮询。</li>
     * </ol>
     * 副作用：通过 WorkflowService 间接写入 {@code wf_def.next_run_at/last_run_at}，并异步创建
     * {@code wf_run}/{@code wf_node_run} 记录、调用 ai-service 工作流执行接口。
     * 异常：内部捕获所有异常并记录 {@code warn} 日志，不向上抛出。
     */
    @Scheduled(fixedDelay = 15000, initialDelay = 10000)
    public void pollSchedules() {
        try {
            // 驱动 WorkflowService 扫描到期定时工作流；异常在此吞掉并记录，保证调度线程持续运行
            workflowService.runDueSchedules();
        } catch (Exception e) {
            log.warn("workflow schedule poll failed: {}", e.getMessage());
        }
    }
}
