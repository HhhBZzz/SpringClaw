package com.springclaw.runtime.bridge;

import com.springclaw.runtime.contract.CompletionDecision;
import com.springclaw.runtime.contract.ContextSnapshot;
import com.springclaw.runtime.contract.ExecutionDecision;
import com.springclaw.runtime.contract.RunResult;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import com.springclaw.runtime.lifecycle.RunAcceptance;

import java.time.Instant;
import java.util.List;

public interface RunLifecycleBridge {

    RunState accepted(RunAcceptance acceptance);

    RunState contextObserved(String runId, ContextSnapshot snapshot, Instant at);

    RunState decisionObserved(String runId, ExecutionDecision decision, Instant at);

    RunState executionStarted(String runId, String strategyId, Instant at);

    RunState confirmationRequired(String runId, String proposalId, Instant at);

    RunState confirmationApproved(String runId, Instant at);

    RunState confirmationRejected(
            String runId,
            RunState.Failure failure,
            Instant at
    );

    void toolStarted(String runId, Instant at);

    void toolSucceeded(String runId, Instant at);

    void toolFailed(String runId, Instant at);

    void toolStarted(String runId, String toolName, Instant at);

    void toolSucceeded(String runId, String toolName, long durationMs, Instant at);

    void toolFailed(String runId, String toolName, String errorCode, Instant at);

    void turnStarted(String runId, String responseMode, Instant at);

    void turnCompleted(String runId, String outcome, long durationMs, Instant at);

    void stepStarted(String runId, int stepIndex, String stepKind, Instant at);

    void stepCompleted(String runId, int stepIndex, String stepKind, String outcome,
                       long durationMs, Instant at);

    void userMessage(String runId, String question, String responseMode, Instant at);

    void assistantAnswer(String runId, String answer, String answerKind, Instant at);

    RunState verificationStarted(String runId, Instant at);

    RunState completed(
            String runId,
            CompletionDecision decision,
            RunResult result,
            Instant at
    );

    RunState degraded(
            String runId,
            CompletionDecision decision,
            RunResult result,
            Instant at
    );

    RunState failed(String runId, RunState.Failure failure, Instant at);

    RunState failed(
            String runId,
            CompletionDecision decision,
            RunState.Failure failure,
            Instant at
    );

    /** 用户取消终态(spec 2026-11-09-run-cancellation §3.2);已终态抛 IllegalStateException。 */
    default RunState cancelled(String runId, String reason, Instant at) {
        return null;
    }

    /** steering 入账 / 未生效留痕(spec 2026-11-09-run-cancellation §3.3)。 */
    default void steeringApplied(String runId, List<String> messages, Instant at) {
    }

    default void steeringDropped(String runId, List<String> messages, String reason, Instant at) {
    }

    /** run 当前状态查询(缺席/不支持返回 null)——终态投影守卫用。 */
    default RunStatus currentStatus(String runId) {
        return null;
    }
}
