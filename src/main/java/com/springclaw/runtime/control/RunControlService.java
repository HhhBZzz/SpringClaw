package com.springclaw.runtime.control;

import com.springclaw.common.exception.BusinessException;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import com.springclaw.runtime.lifecycle.RunStateRepository;
import com.springclaw.service.agent.AgentActionProposalService;
import com.springclaw.service.proposal.ToolInvocationProposalService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Run 控制服务(spec 2026-11-09-run-cancellation-and-steering §3.5):cancel/steer 的
 * 归属校验 + 状态机迁移 + Hub 信号写入,供控制端点调用。
 *
 * <p>取消语义:RUNNING/WAITING_CONFIRMATION/VERIFYING → 立即迁移 CANCELLED;
 * CREATED/CONTEXT_READY/DECIDED(尚未起跑)→ 仅打 Hub 标记,引擎分发前统一检查并迁移;
 * 已终态 → 幂等返回当前状态。</p>
 *
 * <p>转向语义:只对「有循环会消费」的 run 放行(kernel 在 native 账本下登记),
 * 其余一律拒绝——不返回不会被消费的 queued=true。</p>
 */
@Service
public class RunControlService {

    private static final Logger log = LoggerFactory.getLogger(RunControlService.class);

    static final int MAX_STEERING_MESSAGE_CHARS = 4000;

    private final RunStateRepository runStateRepository;
    private final RunControlHub controlHub;
    private final RunLifecycleObserver lifecycleObserver;
    private final ToolInvocationProposalService proposalService;
    private final AgentActionProposalService actionProposalService;

    public RunControlService(RunStateRepository runStateRepository,
                             RunControlHub controlHub,
                             RunLifecycleObserver lifecycleObserver,
                             ToolInvocationProposalService proposalService,
                             AgentActionProposalService actionProposalService) {
        this.runStateRepository = runStateRepository;
        this.controlHub = controlHub;
        this.lifecycleObserver = lifecycleObserver;
        this.proposalService = proposalService;
        this.actionProposalService = actionProposalService;
    }

    /**
     * 取消 run。返回 {runId, status, cancelled}:cancelled=true 表示取消已生效或已受理
     * (未起跑的 run 在引擎分发前迁移,status 暂为原状态)。
     * 归属不符 40073;run 缺席 40074。
     */
    public Map<String, Object> cancel(String runId, String reason, String username, boolean admin) {
        RunState state = requireOwnedRun(runId, username, admin);
        if (state.status().isTerminal()) {
            return cancelResult(runId, state.status());
        }
        if (state.status() == RunStatus.WAITING_CONFIRMATION) {
            voidPendingProposal(state, reason);
        }
        controlHub.cancel(runId, reason);
        boolean migrated = isBeforeExecution(state.status()) ? false
                : lifecycleObserver.cancelled(runId, reason, Instant.now());
        if (migrated && state.status() == RunStatus.WAITING_CONFIRMATION) {
            // 挂起的 run 没有引擎收尾 persist,Hub 条目由控制侧清理
            controlHub.clear(runId);
        }
        RunStatus latest = runStateRepository.findByRunId(runId)
                .map(RunState::status)
                .orElse(state.status());
        log.info("run 取消请求: runId={}, requester={}, before={}, migrated={}, after={}",
                runId, username, state.status(), migrated, latest);
        return cancelResult(runId, latest);
    }

    /**
     * 排队 steering 消息(下一个步边界入账本)。非 RUNNING 或该 run 无循环消费 → 40075。
     * 返回 {runId, queued}:queued 仅表示已入队,是否生效以 steering.applied 事件为准。
     */
    public Map<String, Object> steer(String runId, String message, String username, boolean admin) {
        RunState state = requireOwnedRun(runId, username, admin);
        if (state.status() != RunStatus.RUNNING) {
            throw new BusinessException(40075,
                    "仅 RUNNING 状态的 run 可转向,当前: " + state.status());
        }
        if (!StringUtils.hasText(message)) {
            throw new BusinessException(40075, "message 不能为空");
        }
        if (message.length() > MAX_STEERING_MESSAGE_CHARS) {
            throw new BusinessException(40075,
                    "message 过长,上限 " + MAX_STEERING_MESSAGE_CHARS + " 字符");
        }
        boolean queued = controlHub.steer(runId, message);
        if (!queued) {
            throw new BusinessException(40075,
                    "当前 run 不接受转向:仅原生账本下的多步引擎在执行中可转向");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runId", runId);
        result.put("queued", queued);
        return result;
    }

    private static Map<String, Object> cancelResult(String runId, RunStatus status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runId", runId);
        result.put("status", status.name());
        result.put("cancelled", !status.isTerminal() || status == RunStatus.CANCELLED);
        return result;
    }

    private static boolean isBeforeExecution(RunStatus status) {
        return status == RunStatus.CREATED
                || status == RunStatus.CONTEXT_READY
                || status == RunStatus.DECIDED;
    }

    /**
     * 挂起态取消:作废待确认的授权单,确认入口随之关闭。
     * 工具授权单(落库)与内存型确认单按 id 各试一次;并发下已确认的工具授权单由 gateway 执行前守卫兜底。
     */
    private void voidPendingProposal(RunState state, String reason) {
        if (!StringUtils.hasText(state.pendingProposalId())) {
            return;
        }
        String proposalId = state.pendingProposalId();
        String note = "run 已被用户取消" + (StringUtils.hasText(reason) ? ": " + reason : "");
        voidQuietly(state, proposalId, () -> proposalService.cancelPending(proposalId, note));
        voidQuietly(state, proposalId, () -> actionProposalService.cancelPendingForRun(proposalId));
    }

    private void voidQuietly(RunState state, String proposalId, Supplier<Boolean> attempt) {
        try {
            if (Boolean.TRUE.equals(attempt.get())) {
                log.info("run 取消,已作废待确认授权单: runId={}, proposalId={}", state.runId(), proposalId);
            }
        } catch (RuntimeException ex) {
            log.warn("作废待确认授权单失败,run 取消继续: runId={}, proposalId={}, reason={}",
                    state.runId(), proposalId, ex.getMessage());
        }
    }

    private RunState requireOwnedRun(String runId, String username, boolean admin) {
        if (!StringUtils.hasText(runId)) {
            throw new BusinessException(40074, "runId 不能为空");
        }
        RunState state = runStateRepository.findByRunId(runId.trim())
                .orElseThrow(() -> new BusinessException(40074, "run 不存在: " + runId));
        if (!admin && (username == null
                || !username.trim().equalsIgnoreCase(state.userId()))) {
            throw new BusinessException(40073, "无权操作该 run");
        }
        return state;
    }
}
