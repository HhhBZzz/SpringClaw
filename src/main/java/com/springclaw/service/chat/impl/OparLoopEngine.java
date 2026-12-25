package com.springclaw.service.chat.impl;

import com.springclaw.common.util.TextUtils;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.agent.AgentDecision;
import com.springclaw.service.agent.AgentEngine;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.contract.AgentParadigm;
import com.springclaw.service.chat.LocalSkillFallbackService;
import com.springclaw.service.context.AssembledContext;
import com.springclaw.service.context.ledger.LedgerToolRecorder;
import com.springclaw.tool.runtime.ToolExecutionContext;
import com.springclaw.tool.runtime.ToolExecutionContextHolder;
import com.springclaw.tool.runtime.ToolOrchestrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 负责 OPAR 中 Observe/Plan/Act 三段的执行主循环。
 */
@Service
public class OparLoopEngine implements AgentEngine {

    private static final Logger log = LoggerFactory.getLogger(OparLoopEngine.class);

    private final AiProviderService aiProviderService;
    private final ToolOrchestrator toolOrchestrator;
    private final LocalSkillFallbackService localSkillFallbackService;
    private final LocalExecutionNarrator localExecutionNarrator;
    private final ModelTransportGuardService modelTransportGuardService;
    private final ModelCallExecutor modelCallExecutor;
    private final OparContextAwareSupport contextAwareSupport;
    private final OparPromptSupport promptSupport;
    private final ConversationAdvisorSupport conversationAdvisorSupport;
    private final LedgerPromptSupport ledgerPromptSupport;
    private final LocalExecutionSupport localExecutionSupport;
    private final RunLifecycleObserver lifecycleObserver;
    private final com.springclaw.service.agent.kernel.AgentLoopKernel loopKernel;
    private final BeanOutputConverter<PlanResult> planOutputConverter = new BeanOutputConverter<>(PlanResult.class);
    private final boolean localFallbackEnabled;
    private final boolean localFallbackFirst;
    private final int maxAgentSteps;

    /** native 账本路径的 run briefing(legacy 等价物在 OparPromptSupport 全量渲染内)。 */
    static final String OPAR_BRIEFING = """
            你将以 OPAR(Observe-Plan-Act-Reflect)方式完成本次任务：
            每一步先判断是否已有足够信息直接回答(READY)，否则继续收集(CONTINUE)并按计划调用工具行动。
            会话历史、项目记忆与工具结果都在消息历史中，按需引用，不要编造。""";

    public OparLoopEngine(AiProviderService aiProviderService,
                          ToolOrchestrator toolOrchestrator,
                          LocalSkillFallbackService localSkillFallbackService,
                          LocalExecutionNarrator localExecutionNarrator,
                          ModelTransportGuardService modelTransportGuardService,
                          ModelCallExecutor modelCallExecutor,
                          OparContextAwareSupport contextAwareSupport,
                          OparPromptSupport promptSupport,
                          ConversationAdvisorSupport conversationAdvisorSupport,
                          LedgerPromptSupport ledgerPromptSupport,
                          LocalExecutionSupport localExecutionSupport,
                          RunLifecycleObserver lifecycleObserver,
                          com.springclaw.service.agent.kernel.AgentLoopKernel loopKernel,
                          @Value("${springclaw.chat.local-fallback-enabled:true}") boolean localFallbackEnabled,
                          @Value("${springclaw.chat.local-fallback-first:true}") boolean localFallbackFirst,
                          @Value("${springclaw.chat.max-steps:3}") int maxAgentSteps) {
        this.aiProviderService = aiProviderService;
        this.toolOrchestrator = toolOrchestrator;
        this.localSkillFallbackService = localSkillFallbackService;
        this.localExecutionNarrator = localExecutionNarrator;
        this.modelTransportGuardService = modelTransportGuardService;
        this.modelCallExecutor = modelCallExecutor;
        this.contextAwareSupport = contextAwareSupport;
        this.promptSupport = promptSupport;
        this.conversationAdvisorSupport = conversationAdvisorSupport;
        this.ledgerPromptSupport = ledgerPromptSupport;
        this.localExecutionSupport = localExecutionSupport;
        this.lifecycleObserver = lifecycleObserver;
        this.loopKernel = loopKernel;
        this.localFallbackEnabled = localFallbackEnabled;
        this.localFallbackFirst = localFallbackFirst;
        this.maxAgentSteps = Math.max(1, Math.min(maxAgentSteps, 6));
    }

    @Override
    public String name() {
        return "opar-loop";
    }

    @Override
    public AgentParadigm paradigm() {
        return AgentParadigm.OPAR;
    }

    @Override
    public int priority() {
        return 3;
    }

    @Override
    public boolean supports(ChatContext ctx) {
        if (ctx == null) return false;
        return "opar".equals(ctx.executionMode())
                || (ctx.routingReason() != null && ctx.routingReason().contains("自动升级"));
    }

    @Override
    public ChatExecutionResult execute(ChatContext ctx, AgentEngine.FallbackResponder fallbackResponder) {
        return runLoop(
                ctx.activeClient(),
                ctx.systemPrompt(),
                ctx.assembled(),
                ctx.requestId(),
                fallbackResponder,
                ctx.decision(),
                ctx
        );
    }

    public ChatExecutionResult runLoop(AiProviderService.ActiveChatClient activeClient,
                                       String systemPrompt,
                                       AssembledContext assembled,
                                       String requestId,
                                       AgentEngine.FallbackResponder fallbackResponder) {
        return runLoop(activeClient, systemPrompt, assembled, requestId, fallbackResponder, null);
    }

    public ChatExecutionResult runLoop(AiProviderService.ActiveChatClient activeClient,
                                       String systemPrompt,
                                       AssembledContext assembled,
                                       String requestId,
                                       AgentEngine.FallbackResponder fallbackResponder,
                                       AgentDecision decision) {
        return runLoop(activeClient, systemPrompt, assembled, requestId, fallbackResponder, decision, null);
    }

    private ChatExecutionResult runLoop(AiProviderService.ActiveChatClient activeClient,
                                        String systemPrompt,
                                        AssembledContext assembled,
                                        String requestId,
                                        AgentEngine.FallbackResponder fallbackResponder,
                                        AgentDecision decision,
                                        ChatContext chatContext) {
        AiProviderService.ActiveChatClient currentClient = activeClient;
        // 本地短路四件套（decision-bound / control-plane / context-aware / priority structured）
        // 最终会通过 Spring AOP 反射调用 @Tool 方法（例如 SystemToolPack.now()）。
        // ToolRuntimeAspect 在拦截时读 ToolExecutionContextHolder，但本地短路路径之前没有 open()，
        // 导致 audit JSON 里 requestId/sessionKey/userId 是占位值。
        // 这里打开一个 LOCAL-SHORTCUT scope，让 audit 拿到真实上下文。
        // 见 docs/TURN_CONTRACT.md §2.4 known-gap #2。
        ToolExecutionContext localShortcutCtx = new ToolExecutionContext(
                assembled.sessionKey(),
                assembled.channel(),
                assembled.userId(),
                requestId,
                "LOCAL-SHORTCUT",
                requestId,
                null
        );
        try (ToolExecutionContextHolder.Scope localScope = ToolExecutionContextHolder.open(localShortcutCtx)) {
            LocalSkillFallbackService.LocalSkillResult decisionBoundResult = tryDecisionBoundLocalResult(assembled.question(), decision);
            if (decisionBoundResult != null) {
                return buildLocalExecutionResult(
                        systemPrompt,
                        assembled,
                        decisionBoundResult,
                        "命中已决策能力的本地执行路线，跳过模型自由规划阶段。",
                        "已由 AgentDecision 约束的受控能力完成执行。"
                );
            }
            // control-plane 确定性查询始终优先于模型调用，不受 localFallbackFirst 影响
            LocalSkillFallbackService.LocalSkillResult controlPlaneResult = tryControlPlaneLocalResult(assembled.question());
            if (controlPlaneResult != null) {
                return buildLocalExecutionResult(
                        systemPrompt,
                        assembled,
                        controlPlaneResult,
                        "命中控制面确定性查询，始终优先于模型调用。",
                        controlPlaneResult.fallbackAnswer()
                );
            }
            // 上下文感知本地能力（确认词承接、历史时间查询等）始终优先于模型调用
            LocalSkillFallbackService.LocalSkillResult contextAwareResult = contextAwareSupport.tryContextAwareLocalResult(assembled);
            if (contextAwareResult != null) {
                return buildLocalExecutionResult(
                        systemPrompt,
                        assembled,
                        contextAwareResult,
                        "命中上下文感知本地执行路线，始终优先于模型调用。",
                        "已基于当前会话真实状态生成答复。"
                );
            }
            if (localFallbackFirst) {
                LocalSkillFallbackService.LocalSkillResult priorityStructuredResult = tryPriorityStructuredLocalResult(assembled.question());
                if (priorityStructuredResult != null) {
                    return buildLocalExecutionResult(
                            systemPrompt,
                            assembled,
                            priorityStructuredResult,
                            "命中高置信度结构化技能，跳过模型计划阶段。",
                            "已由受控本地技能完成执行。"
                    );
                }
            }
        }

        if (!modelTransportGuardService.isModelCallEnabled(currentClient)) {
            LocalSkillFallbackService.LocalSkillResult localResult = tryLocalFallbackResult(assembled.question());
            return new ChatExecutionResult(
                    assembled.observePrompt(),
                    modelTransportGuardService.disabledModelPlanReason(currentClient),
                    localResult != null
                            ? localResult.executionDetails()
                            : modelTransportGuardService.disabledModelActionReason(currentClient),
                    localResult != null
                            ? localResult.fallbackAnswer()
                            : fallbackResponder.respond(modelTransportGuardService.disabledModelReason(currentClient), assembled),
                    false
            );
        }

        String observePrompt = assembled.observePrompt();
        List<AgentStep> steps = new ArrayList<>();
        if (chatContext != null) {
            ledgerPromptSupport.initRun(chatContext, OPAR_BRIEFING);
        }
        // 循环骨架(步进/step 边界事件/max-steps 兜底)下沉 AgentLoopKernel,
        // 引擎只表达 OPAR 差异:每步 Plan+Act 双模型调用与 ready/降级终止判定。
        com.springclaw.service.agent.kernel.AgentLoopKernel.LoopOutcome<String> outcome =
                loopKernel.runLoop(
                        new OparSpec(systemPrompt, assembled, requestId, fallbackResponder,
                                decision, chatContext, activeClient, steps),
                        new com.springclaw.service.agent.kernel.LoopContext(chatContext, loopKernel));

        if (outcome.cancelled()) {
            return RunCancelledSupport.cancelledResult(lifecycleObserver, chatContext, "步边界",
                    buildActionTrace(steps));
        }

        // 降级终局(plan/act 失败)由 state 携带取回,保持原 return-in-loop 语义
        OparState finalState = (OparState) outcome.finalState();
        if (finalState != null && finalState.degradedResult != null) {
            return finalState.degradedResult;
        }

        return new ChatExecutionResult(
                observePrompt,
                buildPlanTrace(steps),
                buildActionTrace(steps),
                "",
                true
        );
    }

    /** OPAR 循环的可变步进状态(在 spec 的 nextStep 间演化)。 */
    private static final class OparState {
        AiProviderService.ActiveChatClient activeClient;
        /** 降级终局(plan/act 失败时构造),非 null 即 terminal。 */
        ChatExecutionResult degradedResult;
        /** plan.ready() 已满足(信息足够,直接进入总结)。 */
        boolean planReady;
    }

    /**
     * OPAR 范式策略(Phase 2 Task 14):每步 Plan(结构化 PlanResult)+ Act(工具执行)
     * 双模型调用。plan.ready() → terminal READY;plan/act 降级 → terminal DEGRADED
     * (终局结果由 state 携带,runLoop 返回后引擎取回);否则继续下一轮(带历史重渲染)。
     */
    private final class OparSpec
            implements com.springclaw.service.agent.kernel.LoopSpec<OparState, String> {

        private final String systemPrompt;
        private final AssembledContext assembled;
        private final String requestId;
        private final AgentEngine.FallbackResponder fallbackResponder;
        private final AgentDecision decision;
        private final ChatContext chatContext;
        private final AiProviderService.ActiveChatClient initialClient;
        private final List<AgentStep> steps;

        OparSpec(String systemPrompt, AssembledContext assembled, String requestId,
                 AgentEngine.FallbackResponder fallbackResponder, AgentDecision decision,
                 ChatContext chatContext, AiProviderService.ActiveChatClient initialClient,
                 List<AgentStep> steps) {
            this.systemPrompt = systemPrompt;
            this.assembled = assembled;
            this.requestId = requestId;
            this.fallbackResponder = fallbackResponder;
            this.decision = decision;
            this.chatContext = chatContext;
            this.initialClient = initialClient;
            this.steps = steps;
        }

        @Override public int maxSteps() { return maxAgentSteps; }
        @Override public String stepKind() { return "opar"; }

        @Override
        public OparState initState(ChatContext ctx) {
            OparState s = new OparState();
            s.activeClient = initialClient;
            return s;
        }

        @Override
        public OparState nextStep(com.springclaw.service.agent.kernel.LoopContext loopCtx,
                                  OparState s, int stepIndex) {
            int stepNo = stepIndex + 1;
            PlanCallResult planCall = runPlan(s.activeClient, systemPrompt, assembled,
                    requestId, steps, stepNo, chatContext);
            s.activeClient = planCall.client();
            PlanResult plan = planCall.plan();
            if (planCall.degraded()) {
                s.degradedResult = buildDegradedResult(
                        systemPrompt,
                        s.activeClient,
                        assembled,
                        buildPlanTrace(List.of(new AgentStep(stepNo, plan,
                                new ActionResult("计划阶段失败，未进入工具执行。", true)))),
                        "模型计划阶段失败，已切换到本地技能/降级输出。",
                        fallbackResponder
                );
                return s;
            }
            if (plan.ready()) {
                steps.add(new AgentStep(
                        stepNo,
                        plan,
                        new ActionResult("规划判断当前信息已足够，直接进入总结。", false)
                ));
                s.planReady = true;
                return s;
            }

            ActionCallResult actionCall = runAction(s.activeClient, systemPrompt, assembled,
                    plan, requestId, steps, stepNo, decision, chatContext);
            s.activeClient = actionCall.client();
            steps.add(new AgentStep(stepNo, plan, actionCall.action()));
            if (actionCall.action().degraded()) {
                s.degradedResult = buildDegradedResult(
                        systemPrompt,
                        s.activeClient,
                        assembled,
                        buildPlanTrace(steps),
                        buildActionTrace(steps),
                        fallbackResponder
                );
            }
            return s;
        }

        @Override
        public com.springclaw.service.agent.kernel.KernelResult<String> evaluate(
                OparState s, int stepIndex) {
            if (s.degradedResult != null) {
                return com.springclaw.service.agent.kernel.KernelResult.terminal(null, "DEGRADED");
            }
            if (s.planReady) {
                return com.springclaw.service.agent.kernel.KernelResult.terminal(null, "PLAN_READY");
            }
            return com.springclaw.service.agent.kernel.KernelResult.continuing(null);
        }

        @Override
        public String composeAnswer(ChatContext ctx, OparState s,
                                    List<com.springclaw.service.agent.kernel.KernelResult<String>> kernelSteps) {
            // 终局结果由引擎 runLoop 后统一构造,spec 不承担组装
            return "";
        }
    }

    public String renderReflectPrompt(AssembledContext context, String plan, String action) {
        return promptSupport.renderReflectPrompt(context, plan, action);
    }

    public String renderReflectPrompt(ChatContext context, String plan, String action) {
        return promptSupport.renderReflectPrompt(context, plan, action);
    }

    /** native:Reflect 阶段指令(各步产物与工具结果已在账本历史中)。 */
    public String renderNativeReflectBriefing() {
        return promptSupport.renderReflectBriefing();
    }

    public String renderMetaRepairPrompt(AssembledContext context, String plan, String action, String badAnswer) {
        return promptSupport.renderMetaRepairPrompt(context, plan, action, badAnswer);
    }

    public String renderMetaRepairPrompt(ChatContext context, String plan, String action, String badAnswer) {
        return promptSupport.renderMetaRepairPrompt(context, plan, action, badAnswer);
    }

    public String narrateLocalExecution(String systemPrompt,
                                        AssembledContext assembled,
                                        LocalSkillFallbackService.LocalSkillResult localResult) {
        return localExecutionSupport.narrate(systemPrompt, assembled, localResult);
    }

    public LocalSkillFallbackService.LocalSkillResult tryLocalFallbackResult(String question) {
        return localExecutionSupport.tryFallback(question, localFallbackEnabled);
    }

    private LocalSkillFallbackService.LocalSkillResult tryControlPlaneLocalResult(String question) {
        return localExecutionSupport.tryControlPlane(question, localFallbackEnabled);
    }

    private LocalSkillFallbackService.LocalSkillResult tryPriorityStructuredLocalResult(String question) {
        return localExecutionSupport.tryPriorityStructured(question, localFallbackEnabled);
    }

    private PlanCallResult runPlan(AiProviderService.ActiveChatClient activeClient,
                                   String systemPrompt,
                                   AssembledContext assembled,
                                   String requestId,
                                   List<AgentStep> history,
                                   int stepNo,
                                   ChatContext chatContext) {
        try {
            String renderedHistory = renderHistory(history);
            String planPrompt = chatContext == null
                    ? promptSupport.renderPlanPrompt(
                            assembled,
                            renderedHistory,
                            stepNo,
                            planOutputConverter.getFormat()
                    )
                    : promptSupport.renderPlanPrompt(
                            chatContext,
                            renderedHistory,
                            stepNo,
                            planOutputConverter.getFormat()
                    );
            // native:phase 指令入账本,历史由账本承载(legacy 全量渲染仅作回退)
            nativeAppendPlanPhase(chatContext, stepNo, planOutputConverter.getFormat());
            ModelCallExecutor.ModelCallResult<PlanResult> callResult = modelCallExecutor.executeChat(
                    activeClient,
                    "plan",
                    new ModelCallExecutor.ChatRequestContext(
                            requestId,
                            assembled.sessionKey(),
                            assembled.channel(),
                            assembled.userId()
                    ),
                    true,
                    client -> {
                        var response = conversationAdvisorSupport.apply(
                                        ledgerPromptSupport.applyPrompt(
                                                client.chatClient().prompt(),
                                                systemPrompt,
                                                chatContext,
                                                planPrompt),
                                        assembled.sessionKey(),
                                        assembled.userId())
                                .call()
                                .responseEntity(PlanResult.class);
                        return new ModelCallExecutor.ChatOperationResult<>(
                                response.entity(),
                                response.response()
                        );
                    }
            );
            nativeAppendPlanResult(chatContext, stepNo, callResult.value());
            return new PlanCallResult(normalizePlanResult(callResult.value(), !history.isEmpty()), callResult.client(), false);
        } catch (Exception ex) {
            log.warn("Plan 阶段失败，sessionKey={}, reason={}", assembled.sessionKey(), ex.getMessage());
            PlanResult degraded = new PlanResult();
            degraded.setStatus("CONTINUE");
            degraded.setSummary("计划降级：模型调用失败，转本地技能或降级回答。");
            return new PlanCallResult(degraded, activeClient, true);
        }
    }

    private ActionCallResult runAction(AiProviderService.ActiveChatClient activeClient,
                                       String systemPrompt,
                                       AssembledContext assembled,
                                       PlanResult plan,
                                       String requestId,
                                       List<AgentStep> history,
                                       int stepNo,
                                       AgentDecision decision,
                                       ChatContext chatContext) {
        Object[] tools = toolOrchestrator.selectTools(
                assembled.channel(),
                assembled.userId(),
                assembled.question(),
                plan.planText(),
                decision
        );
        boolean allowFailover = isSafeToRetry(tools);
        ToolExecutionContext context = new ToolExecutionContext(
                assembled.sessionKey(),
                assembled.channel(),
                assembled.userId(),
                requestId,
                "ACT-" + stepNo,
                requestId,
                null
        );

        try (ToolExecutionContextHolder.Scope ignored = ToolExecutionContextHolder.open(context)) {
            String renderedHistory = renderHistory(history);
            String actionPrompt = chatContext == null
                    ? promptSupport.renderActionPrompt(assembled, plan.planText(), renderedHistory, stepNo)
                    : promptSupport.renderActionPrompt(chatContext, plan.planText(), renderedHistory, stepNo);
            // native:act phase 指令入账本 + 工具记录器挂载(步末伪造 tool_use/result 消息对)
            LedgerToolRecorder actRecorder = nativeBeginActPhase(chatContext, stepNo, plan.planText());
            ModelCallExecutor.ModelCallResult<String> callResult = modelCallExecutor.executeChat(
                    activeClient,
                    "action",
                    new ModelCallExecutor.ChatRequestContext(
                            requestId,
                            assembled.sessionKey(),
                            assembled.channel(),
                            assembled.userId()
                    ),
                    allowFailover,
                    client -> {
                        var requestSpec = ledgerPromptSupport.applyPrompt(
                                client.chatClient().prompt(),
                                systemPrompt,
                                chatContext,
                                actionPrompt);
                        if (tools != null && tools.length > 0) {
                            requestSpec = requestSpec.tools(tools);
                        }
                        var response = conversationAdvisorSupport.apply(
                                        requestSpec,
                                        assembled.sessionKey(),
                                        assembled.userId())
                                .call()
                                .chatResponse();
                        return new ModelCallExecutor.ChatOperationResult<>(
                                ModelCallExecutor.extractText(response),
                                response
                        );
                    }
            );
            nativeEndActPhase(chatContext, actRecorder, callResult.value());
            return new ActionCallResult(new ActionResult(safe(callResult.value()), false), callResult.client());
        } catch (Exception ex) {
            log.warn("Act 阶段失败，sessionKey={}, reason={}", assembled.sessionKey(), ex.getMessage());
            return new ActionCallResult(
                    new ActionResult(
                            "行动降级：工具执行失败或不可用。reason=" + safe(ex.getMessage()),
                            true
                    ),
                    activeClient
            );
        }
    }

    // === native 账本 phase 助手(spec 2026-11-09 §3.5):legacy 路径下全部 no-op ===

    private void nativeAppendPlanPhase(ChatContext chatContext, int stepNo, String structuredFormat) {
        if (chatContext == null || !ledgerPromptSupport.nativeAvailable(chatContext)) {
            return;
        }
        chatContext.messageLedger().appendUser(promptSupport.renderPlanBriefing(stepNo, structuredFormat));
    }

    private void nativeAppendPlanResult(ChatContext chatContext, int stepNo, PlanResult plan) {
        if (chatContext == null || !ledgerPromptSupport.nativeAvailable(chatContext) || plan == null) {
            return;
        }
        chatContext.messageLedger().appendAssistant("[PLAN · Step " + stepNo + "] "
                + safe(plan.getStatus()) + " " + safe(plan.getSummary()) + "\n" + safe(plan.planText()));
    }

    /** native:act phase 开始——phase 指令入账本 + 工具记录器挂载;legacy 返回 null。 */
    private LedgerToolRecorder nativeBeginActPhase(ChatContext chatContext, int stepNo, String planText) {
        if (chatContext == null || !ledgerPromptSupport.nativeAvailable(chatContext)) {
            return null;
        }
        chatContext.messageLedger().appendUser(promptSupport.renderActionBriefing(stepNo, planText));
        LedgerToolRecorder recorder = new LedgerToolRecorder();
        ToolExecutionContextHolder.setLedgerRecorder(recorder);
        return recorder;
    }

    /** native:act phase 结束——工具记录伪造入账 + 行动文本入账;recorder 为 null 时 no-op。 */
    private void nativeEndActPhase(ChatContext chatContext, LedgerToolRecorder recorder, String actionText) {
        if (recorder == null) {
            return;
        }
        ToolExecutionContextHolder.clearLedgerRecorder();
        java.util.List<com.springclaw.service.context.ledger.ToolRecord> records =
                new ArrayList<>(recorder.drain());
        if (recorder.isOverflowed()) {
            chatContext.messageLedger().appendUser(
                    "（本步工具调用超出账本记录上限，部分调用未入历史。）");
            recorder.resetOverflow();
        }
        chatContext.messageLedger().appendAssistantOutput(records, actionText);
    }

    private PlanResult normalizePlanResult(PlanResult rawResult, boolean hasHistory) {
        PlanResult result = rawResult == null ? new PlanResult() : rawResult;
        if (!StringUtils.hasText(result.getStatus())) {
            result.setStatus(hasHistory ? "READY" : "CONTINUE");
        }
        if (!StringUtils.hasText(result.getSummary())
                && (result.getSteps() == null || result.getSteps().isEmpty())) {
            result.setSummary("READY".equalsIgnoreCase(result.getStatus())
                    ? "当前信息已足够，总结回答即可。"
                    : "继续围绕用户问题收集信息并行动。");
        }
        return result;
    }

    private String renderHistory(List<AgentStep> history) {
        if (history == null || history.isEmpty()) {
            return "（暂无历史步骤）";
        }
        StringBuilder builder = new StringBuilder();
        for (AgentStep step : history) {
            builder.append("Step ").append(step.stepNo()).append('\n')
                    .append("PLAN: ").append(TextUtils.truncate(step.plan().planText(), 220)).append('\n')
                    .append("ACTION: ").append(TextUtils.truncate(step.action().output(), 260)).append('\n');
        }
        return builder.toString().trim();
    }

    private String buildPlanTrace(List<AgentStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return "（无计划轨迹）";
        }
        StringBuilder builder = new StringBuilder();
        for (AgentStep step : steps) {
            builder.append("[STEP ").append(step.stepNo()).append("] ")
                    .append(step.plan().ready() ? "READY" : "CONTINUE")
                    .append('\n')
                    .append(step.plan().planText())
                    .append("\n\n");
        }
        return builder.toString().trim();
    }

    private String buildActionTrace(List<AgentStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return "（无行动轨迹）";
        }
        StringBuilder builder = new StringBuilder();
        for (AgentStep step : steps) {
            builder.append("[STEP ").append(step.stepNo()).append("]");
            if (step.action().degraded()) {
                builder.append(" DEGRADED");
            }
            builder.append('\n')
                    .append(step.action().output())
                    .append("\n\n");
        }
        return builder.toString().trim();
    }

    private ChatExecutionResult buildDegradedResult(String systemPrompt,
                                                    AiProviderService.ActiveChatClient activeClient,
                                                    AssembledContext assembled,
                                                    String plan,
                                                    String action,
                                                    AgentEngine.FallbackResponder fallbackResponder) {
        LocalSkillFallbackService.LocalSkillResult localResult = tryLocalFallbackResult(assembled.question());
        String reflect = localResult != null
                ? narrateLocalExecution(systemPrompt, assembled, localResult)
                : fallbackResponder.respond(modelTransportGuardService.disabledModelReason(activeClient), assembled);
        return new ChatExecutionResult(
                assembled.observePrompt(),
                safe(plan),
                localResult != null ? localResult.executionDetails() : safe(action),
                reflect,
                false
        );
    }

    private ChatExecutionResult buildLocalExecutionResult(String systemPrompt,
                                                          AssembledContext assembled,
                                                          LocalSkillFallbackService.LocalSkillResult localResult,
                                                          String plan,
                                                          String action) {
        String reflect = narrateLocalExecution(systemPrompt, assembled, localResult);
        return new ChatExecutionResult(
                assembled.observePrompt(),
                safe(plan) + "\n执行路线: " + localResult.route(),
                safe(action) + "\n真实执行结果:\n" + localResult.executionDetails(),
                reflect,
                false
        );
    }

    private LocalSkillFallbackService.LocalSkillResult tryDecisionBoundLocalResult(String question, AgentDecision decision) {
        if (!shouldUseDecisionBoundLocalResult(decision)) {
            return null;
        }
        LocalSkillFallbackService.LocalSkillResult priorityStructuredResult = tryPriorityStructuredLocalResult(question);
        if (priorityStructuredResult != null) {
            return priorityStructuredResult;
        }
        return tryLocalFallbackResult(question);
    }

    private boolean shouldUseDecisionBoundLocalResult(AgentDecision decision) {
        if (decision == null || decision.isGeneral() || decision.requiresConfirmation() || decision.isDangerous()) {
            return false;
        }
        String executionPath = decision.executionPath() == null ? "" : decision.executionPath().trim();
        return "agent_tools".equalsIgnoreCase(executionPath)
                || "skill_direct".equalsIgnoreCase(executionPath);
    }

    private static String safe(String text) {
        return text == null ? "" : text;
    }

    private boolean isSafeToRetry(Object[] tools) {
        return com.springclaw.service.agent.kernel.ModelCallSafety.isSafeToRetry(tools);
    }

    private record ActionResult(String output, boolean degraded) {
    }

    private record PlanCallResult(PlanResult plan, AiProviderService.ActiveChatClient client, boolean degraded) {
    }

    private record ActionCallResult(ActionResult action, AiProviderService.ActiveChatClient client) {
    }

    private record AgentStep(int stepNo, PlanResult plan, ActionResult action) {
    }
}
