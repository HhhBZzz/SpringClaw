package com.springclaw.runtime.lifecycle;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.springclaw.runtime.contract.CompletionDecision;
import com.springclaw.runtime.contract.ContextSnapshot;
import com.springclaw.runtime.contract.ExecutionDecision;
import com.springclaw.runtime.contract.RunEvent;
import com.springclaw.runtime.contract.RunEventType;
import com.springclaw.runtime.contract.RunResult;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public final class RunCoordinator {

    private static final String PAYLOAD_SCHEMA = "springclaw.runtime.lifecycle.v1";
    private static final String OBSERVATION_SCHEMA = "springclaw.runtime.observation.v1";
    private static final ObjectMapper PAYLOAD_JSON = new ObjectMapper();

    private final RunLifecycleStore store;

    public RunCoordinator(RunLifecycleStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public RunState accept(RunAcceptance acceptance) {
        RunState created = new RunState(
                acceptance.runId(), acceptance.runId(), 0, RunStatus.CREATED,
                acceptance.sessionKey(), acceptance.channel(), acceptance.userId(),
                acceptance.sessionAccessClaim(),
                acceptance.roleCodeAtAcceptance(), acceptance.originalMessage(),
                acceptance.responseMode(), acceptance.acceptedAt(), null,
                acceptance.acceptedAt(), null, acceptance.deadlineAt(),
                null, null, "", 1, "", List.of(), null, null, Map.of(), null,
                acceptance.paradigm()
        );
        return store.create(
                created,
                event(created, RunEventType.RUN_CREATED, acceptance.acceptedAt())
        );
    }

    public RunState contextReady(
            String runId,
            ContextSnapshot contextSnapshot,
            Instant at
    ) {
        RunState current = require(runId);
        return commit(
                current,
                copy(current, RunStatus.CONTEXT_READY, at, current.startedAt(), null,
                        contextSnapshot, current.executionDecision(), current.strategyId(),
                        current.pendingProposalId(), current.completionDecision(),
                        current.result(), current.usage(), current.failure()),
                RunEventType.CONTEXT_READY,
                at
        );
    }

    public RunState decided(
            String runId,
            ExecutionDecision executionDecision,
            Instant at
    ) {
        RunState current = require(runId);
        return commit(
                current,
                copy(current, RunStatus.DECIDED, at, current.startedAt(), null,
                        current.contextSnapshot(), executionDecision, "",
                        current.pendingProposalId(), current.completionDecision(),
                        current.result(), current.usage(), current.failure()),
                RunEventType.DECISION_MADE,
                at
        );
    }

    public RunState running(String runId, String strategyId, Instant at) {
        RunState current = require(runId);
        return commit(
                current,
                copy(current, RunStatus.RUNNING, at, at, null,
                        current.contextSnapshot(), current.executionDecision(), strategyId,
                        "", current.completionDecision(), current.result(),
                        current.usage(), current.failure()),
                RunEventType.STRATEGY_STARTED,
                at
        );
    }

    public RunState waitingConfirmation(
            String runId,
            String proposalId,
            Instant at
    ) {
        RunState current = require(runId);
        return commit(
                current,
                copy(current, RunStatus.WAITING_CONFIRMATION, at, current.startedAt(), null,
                        current.contextSnapshot(), current.executionDecision(),
                        current.strategyId(), proposalId, current.completionDecision(),
                        current.result(), current.usage(), current.failure()),
                RunEventType.CONFIRMATION_REQUIRED,
                at
        );
    }

    public RunState confirmationApproved(String runId, Instant at) {
        RunState current = require(runId);
        if (current.status() != RunStatus.WAITING_CONFIRMATION) {
            throw new IllegalStateException(
                    "confirmation approval requires WAITING_CONFIRMATION but was "
                            + current.status()
            );
        }
        return commit(
                current,
                copy(current, RunStatus.RUNNING, at, current.startedAt(), null,
                        current.contextSnapshot(), current.executionDecision(),
                        current.strategyId(), "", current.completionDecision(),
                        current.result(), current.usage(), current.failure()),
                RunEventType.CONFIRMATION_APPROVED,
                at
        );
    }

    public RunState confirmationRejected(
            String runId,
            RunState.Failure failure,
            Instant at
    ) {
        RunState current = require(runId);
        if (current.status() != RunStatus.WAITING_CONFIRMATION) {
            throw new IllegalStateException(
                    "confirmation rejection requires WAITING_CONFIRMATION but was "
                            + current.status()
            );
        }
        RunState next = copy(
                current, RunStatus.FAILED, at, current.startedAt(), at,
                current.contextSnapshot(), current.executionDecision(),
                current.strategyId(), current.pendingProposalId(),
                null, null, current.usage(),
                Objects.requireNonNull(failure, "failure")
        );
        return commit(
                current,
                next,
                RunEventType.CONFIRMATION_REJECTED,
                at
        );
    }

    public RunEvent toolStarted(String runId, Instant at) {
        return appendObservation(runId, RunEventType.TOOL_STARTED, at);
    }

    public RunEvent toolSucceeded(String runId, Instant at) {
        return appendObservation(runId, RunEventType.TOOL_SUCCEEDED, at);
    }

    public RunEvent toolFailed(String runId, Instant at) {
        return appendObservation(runId, RunEventType.TOOL_FAILED, at);
    }

    /** 记录工具开始,payload 携带工具名。 */
    public RunEvent toolStarted(String runId, String toolName, Instant at) {
        return appendStructuredObservation(runId, RunEventType.TOOL_STARTED, at, 0,
                Map.of("toolName", nullToEmpty(toolName)));
    }

    /** 记录工具成功,payload 携带工具名与耗时。 */
    public RunEvent toolSucceeded(String runId, String toolName, long durationMs, Instant at) {
        return appendStructuredObservation(runId, RunEventType.TOOL_SUCCEEDED, at, durationMs,
                Map.of("toolName", nullToEmpty(toolName), "durationMs", durationMs));
    }

    /** 记录工具失败,payload 携带工具名与错误码。 */
    public RunEvent toolFailed(String runId, String toolName, String errorCode, Instant at) {
        return appendStructuredObservation(runId, RunEventType.TOOL_FAILED, at, 0,
                Map.of("toolName", nullToEmpty(toolName),
                        "errorCode", nullToEmpty(errorCode)));
    }

    /**
     * 记录一次模型调用（含 failover 的每次尝试），让"模型调用"这步进 run timeline。
     * MVP 版只发事件本身；provider/model 等载荷可后续通过带 payload 的 observation 扩展。
     */
    public RunEvent modelCalled(String runId, Instant at) {
        return appendObservation(runId, RunEventType.MODEL_CALLED, at);
    }

    /** 记录一次模型调用,payload 携带 provider/model(记录请求的初始 client)。 */
    public RunEvent modelCalled(String runId, String providerId, String model, Instant at) {
        return appendStructuredObservation(runId, RunEventType.MODEL_CALLED, at, 0,
                Map.of("providerId", nullToEmpty(providerId),
                        "model", nullToEmpty(model)));
    }

    /**
     * 记录终态后异步的语义记忆抽取（抽取了哪些候选），让"记忆写"这步进 run timeline。
     * 在 run 已终态后触发，observation 复用终态 revision/status。
     */
    public RunEvent memoryExtracted(String runId, Instant at) {
        return appendObservation(runId, RunEventType.MEMORY_EXTRACTED, at);
    }

    /**
     * 记录终态后异步的反思（产出 EPISODIC meta-knowledge 候选）。
     */
    public RunEvent reflected(String runId, Instant at) {
        return appendObservation(runId, RunEventType.REFLECTED, at);
    }

    /** turn 边界:一次用户输入→最终回答的完整处理开始。observation,不改状态机。 */
    public RunEvent turnStarted(String runId, String responseMode, Instant at) {
        return appendStructuredObservation(runId, RunEventType.TURN_STARTED, at, 0,
                Map.of("responseMode", nullToEmpty(responseMode)));
    }

    /** turn 边界:终态后追加(outcome=COMPLETE/DEGRADE/FAILED)。 */
    public RunEvent turnCompleted(String runId, String outcome, long durationMs, Instant at) {
        return appendStructuredObservation(runId, RunEventType.TURN_COMPLETED, at, durationMs,
                Map.of("outcome", nullToEmpty(outcome), "durationMs", durationMs));
    }

    /** step 边界:引擎循环一步开始(stepIndex 从 0 递增)。 */
    public RunEvent stepStarted(String runId, int stepIndex, String stepKind, Instant at) {
        return appendStructuredObservation(runId, RunEventType.STEP_STARTED, at, 0,
                Map.of("stepIndex", stepIndex, "stepKind", nullToEmpty(stepKind)));
    }

    /** step 边界:一步结束,outcome 标记 ok/terminal/failed 等边界事实。 */
    public RunEvent stepCompleted(String runId, int stepIndex, String stepKind,
                                   String outcome, long durationMs, Instant at) {
        return appendStructuredObservation(runId, RunEventType.STEP_COMPLETED, at, durationMs,
                Map.of("stepIndex", stepIndex, "stepKind", nullToEmpty(stepKind),
                        "outcome", nullToEmpty(outcome), "durationMs", durationMs));
    }

    /**
     * 对话语义:用户问题原文。spec 2026-08-17-canonical-conversation-history §3.1——
     * canonical 成为 LLM 历史事实源的前提是问题原文进事件日志。
     */
    public RunEvent userMessage(String runId, String question, String responseMode, Instant at) {
        return appendStructuredObservation(runId, RunEventType.USER_MESSAGE, at, 0,
                Map.of("question", nullToEmpty(question), "responseMode", nullToEmpty(responseMode)));
    }

    /** 对话语义:最终答案(含 DEGRADED 答案;FINAL/DEGRADED 与 RunResult.answerKind 对齐)。 */
    public RunEvent assistantAnswer(String runId, String answer, String answerKind, Instant at) {
        return appendStructuredObservation(runId, RunEventType.ASSISTANT_ANSWER, at, 0,
                Map.of("answer", nullToEmpty(answer), "answerKind", nullToEmpty(answerKind)));
    }

    /**
     * 上下文压缩(spec 2026-11-09 §3.6):observation 级事件,不改状态机——
     * 压缩发生在步间,run 仍处 RUNNING。
     */
    public RunEvent contextCompacted(String runId, String method, int beforeTokens,
                                     int afterTokens, int droppedMessages, Instant at) {
        return appendStructuredObservation(runId, RunEventType.CONTEXT_COMPACTED, at, 0,
                Map.of("method", nullToEmpty(method),
                        "beforeTokens", Math.max(0, beforeTokens),
                        "afterTokens", Math.max(0, afterTokens),
                        "droppedMessages", Math.max(0, droppedMessages)));
    }

    public RunState verifying(String runId, Instant at) {
        RunState current = require(runId);
        return commit(
                current,
                copy(current, RunStatus.VERIFYING, at, current.startedAt(), null,
                        current.contextSnapshot(), current.executionDecision(),
                        current.strategyId(), current.pendingProposalId(),
                        current.completionDecision(), current.result(),
                        current.usage(), current.failure()),
                RunEventType.VERIFICATION_STARTED,
                at
        );
    }

    public RunState completed(
            String runId,
            CompletionDecision completionDecision,
            RunResult result,
            Instant at
    ) {
        return terminal(
                runId, RunStatus.COMPLETED, completionDecision, result, null,
                RunEventType.RUN_COMPLETED, at
        );
    }

    public RunState degraded(
            String runId,
            CompletionDecision completionDecision,
            RunResult result,
            Instant at
    ) {
        return terminal(
                runId, RunStatus.DEGRADED, completionDecision, result, null,
                RunEventType.RUN_DEGRADED, at
        );
    }

    public RunState failed(String runId, RunState.Failure failure, Instant at) {
        return failed(runId, null, failure, at);
    }

    public RunState failed(
            String runId,
            CompletionDecision completionDecision,
            RunState.Failure failure,
            Instant at
    ) {
        return terminal(
                runId, RunStatus.FAILED, completionDecision, null,
                Objects.requireNonNull(failure, "failure"), RunEventType.RUN_FAILED, at
        );
    }

    /**
     * 用户放弃取消(spec 2026-11-09-run-cancellation-and-steering §3.2):
     * CANCELLED 终态,Failure("CANCELLED", reason) 携带原因。
     * run 已终态时 require() 抛 IllegalStateException——调用方(控制端点)幂等处理。
     */
    public RunState cancelled(String runId, String reason, Instant at) {
        return terminal(
                runId, RunStatus.CANCELLED, null, null,
                new RunState.Failure("CANCELLED",
                        reason == null || reason.isBlank() ? "用户取消" : reason, false),
                RunEventType.RUN_CANCELLED, at
        );
    }

    /** 状态查询(缺席返回 null)——resultReturned 终态守卫与控制端点幂等用。 */
    public RunStatus statusOf(String runId) {
        try {
            return store.requireByRunId(runId).status();
        } catch (RuntimeException absentOrBroken) {
            return null;
        }
    }

    /** steering 入账留痕:消息原文随 observation 进 canonical 事件日志(spec §3.3)。 */
    public RunEvent steeringApplied(String runId, List<String> messages, Instant at) {
        List<String> copy = List.copyOf(messages);
        return appendStructuredObservation(runId, RunEventType.STEERING_APPLIED, at, 0,
                Map.of("messageCount", copy.size(), "messages", copy));
    }

    /** steering 未生效留痕(循环已退出/已取消),reason 说明丢弃原因。 */
    public RunEvent steeringDropped(String runId, List<String> messages, String reason, Instant at) {
        List<String> copy = List.copyOf(messages);
        return appendStructuredObservation(runId, RunEventType.STEERING_DROPPED, at, 0,
                Map.of("messageCount", copy.size(), "messages", copy,
                        "reason", nullToEmpty(reason)));
    }

    private RunState terminal(
            String runId,
            RunStatus status,
            CompletionDecision completionDecision,
            RunResult result,
            RunState.Failure failure,
            RunEventType eventType,
            Instant at
    ) {
        RunState current = require(runId);
        return commit(
                current,
                copy(current, status, at, current.startedAt(), at,
                        current.contextSnapshot(), current.executionDecision(),
                        current.strategyId(), current.pendingProposalId(),
                        completionDecision, result,
                        result == null ? current.usage() : result.usage(), failure),
                eventType,
                at
        );
    }

    private RunState require(String runId) {
        RunState current = store.requireByRunId(runId);
        if (current.status().isTerminal()) {
            throw new IllegalStateException(
                    "terminal run state is immutable: " + current.status()
            );
        }
        return current;
    }

    private RunState commit(
            RunState current,
            RunState next,
            RunEventType eventType,
            Instant at
    ) {
        return store.commit(
                current.revision(),
                next,
                event(next, eventType, at)
        );
    }

    private RunEvent appendObservation(
            String runId,
            RunEventType eventType,
            Instant at
    ) {
        // observation 事件只追加事件日志、不改状态机状态，因此允许在终态后追加
        // （如终态后异步的记忆抽取/反思）；commit 路径仍走 require() 禁止终态改状态。
        RunState current = requireForObservation(runId);
        return store.append(
                current.revision(),
                event(current, eventType, at)
        );
    }

    private RunState requireForObservation(String runId) {
        return store.requireByRunId(runId);
    }

    private RunEvent appendStructuredObservation(
            String runId,
            RunEventType eventType,
            Instant at,
            long durationMs,
            Map<String, Object> payload
    ) {
        // 与无 payload observation 一致:只追加事件日志、不改状态机状态,终态后仍可追加
        RunState current = requireForObservation(runId);
        return store.append(
                current.revision(),
                new RunEvent.Draft(
                        runId, eventType, "lifecycle", current.status(), at,
                        durationMs, OBSERVATION_SCHEMA, writePayload(payload), null,
                        current.requestId(), current.paradigm()
                )
        );
    }

    private static String writePayload(Map<String, Object> payload) {
        try {
            return PAYLOAD_JSON.writeValueAsString(payload);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static RunState copy(
            RunState current,
            RunStatus status,
            Instant updatedAt,
            Instant startedAt,
            Instant finishedAt,
            ContextSnapshot contextSnapshot,
            ExecutionDecision executionDecision,
            String strategyId,
            String pendingProposalId,
            CompletionDecision completionDecision,
            RunResult result,
            Map<String, Long> usage,
            RunState.Failure failure
    ) {
        return new RunState(
                current.runId(), current.requestId(), current.revision() + 1, status,
                current.sessionKey(), current.channel(), current.userId(),
                current.sessionAccessClaim(),
                current.roleCodeAtAcceptance(), current.originalMessage(),
                current.responseMode(), current.acceptedAt(), startedAt, updatedAt,
                finishedAt, current.deadlineAt(), contextSnapshot, executionDecision,
                strategyId, current.attempt(), pendingProposalId,
                current.toolInvocations(), completionDecision, result, usage, failure,
                current.paradigm()
        );
    }

    private static RunEvent.Draft event(
            RunState state,
            RunEventType eventType,
            Instant at
    ) {
        return new RunEvent.Draft(
                state.runId(), eventType, "lifecycle", state.status(), at, 0,
                PAYLOAD_SCHEMA, "{}", null, state.requestId(), state.paradigm()
        );
    }
}
