package com.springclaw.service.agent.kernel;

import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.control.RunControlHub;
import com.springclaw.service.chat.impl.ChatContext;
import com.springclaw.service.chat.impl.ModelCallExecutor;
import com.springclaw.service.context.ledger.LedgerCompactor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 共享循环核:步进骨架 + step 边界事件(唯一发射点) + max-steps 兜底 + 假完成守护。
 * 引擎重叠段 A/C/D/G/H/K 的下沉目标(spec §3.2)。
 *
 * <p>已迁移引擎(Phase 2):ReAct/Reflexion/PlanExecute/AutonomousLoop/OparLoop,
 * 各以私有内部类实现 {@link LoopSpec} 表达差异;step 事件的唯一发射点在本类
 * runLoop(引擎不再内联 beginStep)。</p>
 *
 * <p>账本压缩(spec 2026-11-09 §3.6)挂在步进前——所有 kernel 引擎单点受益;
 * compactor 缺席(测试/关停)时跳过。</p>
 *
 * <p>取消与转向(spec 2026-11-09-run-cancellation-and-steering §3.3)是合作式的:
 * 每步开始前查询取消标记、把排队的 steering 以 user 消息入账本;在途模型调用不被打断。
 * 转向只在 native 账本路径开放——消息必须有账本可入,否则控制端点直接拒绝。</p>
 */
@Slf4j
@Component
public class AgentLoopKernel {

    private final ModelCallExecutor modelCallExecutor;
    private final RunLifecycleObserver lifecycleObserver;
    private final ObjectProvider<LedgerCompactor> ledgerCompactorProvider;
    private final RunControlHub runControlHub;

    @Autowired
    public AgentLoopKernel(ModelCallExecutor modelCallExecutor,
                           RunLifecycleObserver lifecycleObserver,
                           ObjectProvider<LedgerCompactor> ledgerCompactorProvider,
                           RunControlHub runControlHub) {
        this.modelCallExecutor = modelCallExecutor;
        this.lifecycleObserver = lifecycleObserver;
        this.ledgerCompactorProvider = ledgerCompactorProvider;
        this.runControlHub = runControlHub;
    }

    /** 独立构造(测试/无控制信号):无压缩器、无 Run 控制信号。 */
    public AgentLoopKernel(ModelCallExecutor modelCallExecutor,
                           RunLifecycleObserver lifecycleObserver) {
        this(modelCallExecutor, lifecycleObserver, null, null);
    }

    /** D 段:模型调用骨架(failover/事件富化已由 ModelCallExecutor 承担)。 */
    public <T> ModelCallExecutor.ModelCallResult<T> callModel(KernelCall<T> call)
            throws Exception {
        return modelCallExecutor.executeChat(
                call.activeClient(),
                call.source(),
                call.requestContext(),
                call.allowFailover(),
                call.operation()
        );
    }

    /**
     * 步进循环骨架。step 事件唯一发射点——引擎不再自己 beginStep。
     * <p>异常路径:nextStep/evaluate 抛出的 RuntimeException 先给当前 step 标记
     * failed outcome 再原样上抛(由引擎层 A 段壳捕获降级)。</p>
     */
    public <S, T> LoopOutcome<T> runLoop(LoopSpec<S, T> spec, LoopContext ctx) {
        ChatContext chat = ctx.chatContext();
        String requestId = chat == null ? null : chat.requestId();
        RunControlHub hub = runControlHub;
        S state = spec.initState(chat);
        List<KernelResult<T>> steps = new ArrayList<>();
        if (hub != null && chat != null && chat.messageLedger() != null) {
            hub.openSteering(requestId);
        }
        try {
            for (int stepIndex = 0; stepIndex < spec.maxSteps(); stepIndex++) {
                if (isCancelled(hub, chat)) {
                    return new LoopOutcome<>(steps, false, "CANCELLED", false, state, true);
                }
                applySteering(hub, chat);
                compactLedgerIfNeeded(chat);
                RunLifecycleObserver.StepScope scope =
                        lifecycleObserver.beginStep(requestId, stepIndex, spec.stepKind());
                try (scope) {
                    state = spec.nextStep(ctx, state, stepIndex);
                    KernelResult<T> stepResult = spec.evaluate(state, stepIndex);
                    // G 段假完成守护:空产出即终止并标记
                    if (stepResult.call() != null
                            && stepResult.call().value() instanceof String text
                            && !StringUtils.hasText(text)) {
                        if (scope != null) scope.outcome("empty_model_output");
                        steps.add(stepResult);
                        return new LoopOutcome<>(steps, true, "EMPTY_MODEL_OUTPUT", false, state, false);
                    }
                    steps.add(stepResult);
                    if (stepResult.terminal()) {
                        if (scope != null) scope.outcome("terminal");
                        return new LoopOutcome<>(steps, false,
                                stepResult.terminalReason(), true, state, false);
                    }
                } catch (RuntimeException ex) {
                    if (scope != null) scope.outcome("failed");
                    throw ex;
                }
            }
            // H 段 max-steps 兜底:非异常退出,按已达上限返回
            return new LoopOutcome<>(steps, false, "MAX_STEPS_REACHED", false, state, false);
        } finally {
            closeSteering(hub, chat);
        }
    }

    private boolean isCancelled(RunControlHub hub, ChatContext chat) {
        return hub != null && chat != null && hub.isCancelled(chat.requestId());
    }

    /** 步前 steering:排队消息以 user 消息入账本,原文随 steering.applied 留痕。 */
    private void applySteering(RunControlHub hub, ChatContext chat) {
        if (hub == null || chat == null) {
            return;
        }
        List<String> messages = hub.drainSteering(chat.requestId());
        if (messages.isEmpty()) {
            return;
        }
        for (String message : messages) {
            chat.messageLedger().appendUser("[用户补充] " + message);
        }
        lifecycleObserver.steeringApplied(chat.requestId(), messages, Instant.now());
    }

    /** 循环收口:之后到达或没赶上步边界的 steering 不会被消费,如实留痕为未生效。 */
    private void closeSteering(RunControlHub hub, ChatContext chat) {
        if (hub == null || chat == null) {
            return;
        }
        List<String> leftover = hub.closeSteering(chat.requestId());
        if (!leftover.isEmpty()) {
            String reason = hub.isCancelled(chat.requestId()) ? "run_cancelled" : "loop_exited";
            log.info("steering 消息未生效({}): runId={}, count={}", reason, chat.requestId(), leftover.size());
            lifecycleObserver.steeringDropped(chat.requestId(), leftover, reason, Instant.now());
        }
    }

    /** 步前账本压缩(spec 2026-11-09 §3.6);compactor 缺席或异常均不阻塞步进。 */
    private void compactLedgerIfNeeded(ChatContext chat) {
        if (ledgerCompactorProvider == null) {
            return;
        }
        LedgerCompactor compactor = ledgerCompactorProvider.getIfAvailable();
        if (compactor == null) {
            return;
        }
        try {
            compactor.compactIfNeeded(chat);
        } catch (RuntimeException ex) {
            log.warn("步前账本压缩异常(忽略,继续步进): reason={}", ex.getMessage());
        }
    }

    /** N 段:终局答案组装(基于终局 state)。 */
    @SuppressWarnings("unchecked")
    public <S, T> String composeAnswer(LoopSpec<S, T> spec, ChatContext ctx,
                                       LoopOutcome<T> outcome) {
        return spec.composeAnswer(ctx, (S) outcome.finalState(), outcome.steps());
    }

    /**
     * 循环产出:逐步结果 + 终局方式。
     * finalState 为 spec 的终局状态(nextStep 最后演化值),供 composeAnswer 使用;
     * cancelled=true 表示用户在步边界取消(spec 2026-11-09-run-cancellation)。
     */
    public record LoopOutcome<T>(List<KernelResult<T>> steps,
                                 boolean degraded,
                                 String endReason,
                                 boolean terminalBySpec,
                                 Object finalState,
                                 boolean cancelled) {
    }
}
