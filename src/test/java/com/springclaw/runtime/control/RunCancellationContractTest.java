package com.springclaw.runtime.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.springclaw.common.exception.BusinessException;
import com.springclaw.runtime.bridge.DefaultRunLifecycleBridge;
import com.springclaw.runtime.bridge.RollbackRunContextAdapter;
import com.springclaw.runtime.bridge.RunExecutionDecisionProjector;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.bridge.RunResultProjector;
import com.springclaw.runtime.contract.CompletionDecision;
import com.springclaw.runtime.contract.ContextSnapshot;
import com.springclaw.runtime.contract.ExecutionDecision;
import com.springclaw.runtime.contract.RunEvent;
import com.springclaw.runtime.contract.RunEventType;
import com.springclaw.runtime.contract.RunResult;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.lifecycle.InMemoryRunLifecycleStore;
import com.springclaw.runtime.lifecycle.RunAcceptance;
import com.springclaw.runtime.lifecycle.RunCoordinator;
import com.springclaw.runtime.lifecycle.RunStateRepository;
import com.springclaw.runtime.memory.contract.MemoryFrame;
import com.springclaw.runtime.memory.contract.MemoryScope;
import com.springclaw.service.agent.AgentActionProposalService;
import com.springclaw.service.proposal.ToolInvocationProposalService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 取消契约(spec 2026-11-09-run-cancellation-and-steering §3.2/§3.3/§3.5):
 * 状态机迁移 + 控制服务归属/幂等/转向受理条件 + 全链(真实协调器+内存库)。
 */
class RunCancellationContractTest {

    private final InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
    private final RunCoordinator coordinator = new RunCoordinator(store);
    private final RunLifecycleObserver observer = new RunLifecycleObserver(
            new DefaultRunLifecycleBridge(coordinator),
            new RollbackRunContextAdapter(),
            new RunExecutionDecisionProjector(),
            new RunResultProjector(),
            false);
    private final RunControlHub hub = new RunControlHub();
    private final ToolInvocationProposalService proposalService =
            mock(ToolInvocationProposalService.class);
    private final AgentActionProposalService actionProposalService =
            mock(AgentActionProposalService.class);
    private final RunControlService service =
            new RunControlService(store, hub, observer, proposalService, actionProposalService);

    /** 造一个到达指定状态的 run。 */
    private String runAt(RunStatus target) {
        String runId = "run-" + target + "-" + System.nanoTime();
        coordinator.accept(acceptance(runId));
        if (target == RunStatus.CREATED) {
            return runId;
        }
        coordinator.contextReady(runId, snapshot(runId), Instant.now());
        coordinator.decided(runId, decision(runId), Instant.now());
        if (target == RunStatus.DECIDED) {
            return runId;
        }
        coordinator.running(runId, "test", Instant.now());
        if (target == RunStatus.WAITING_CONFIRMATION) {
            coordinator.waitingConfirmation(runId, "p1", Instant.now());
        }
        return runId;
    }

    @Test
    void cancelRunningRunMigratesToCancelledTerminalWithEvidence() {
        String runId = runAt(RunStatus.RUNNING);

        Map<String, Object> result = service.cancel(runId, "方向错了", "alice", false);

        assertThat(result.get("cancelled")).isEqualTo(true);
        assertThat(result.get("status")).isEqualTo("CANCELLED");
        RunState state = store.requireByRunId(runId);
        assertThat(state.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(RunStatus.CANCELLED.isTerminal()).isTrue();
        assertThat(state.failure().code()).isEqualTo("CANCELLED");
        assertThat(state.failure().message()).isEqualTo("方向错了");
        assertThat(state.finishedAt()).isNotNull();
        assertThat(hub.isCancelled(runId)).isTrue();
        assertThat(store.findEventsByRunId(runId))
                .anySatisfy(event -> assertThat(event.eventType())
                        .isEqualTo(RunEventType.RUN_CANCELLED));
    }

    @Test
    void cancellationClosesTheTurnExactlyOnce() throws Exception {
        String runId = runAt(RunStatus.RUNNING);
        observer.turnStarted(runId, "SIMPLE", Instant.now());

        service.cancel(runId, "不跑了", "alice", false);
        // 取消之后的收尾投影(引擎抛错)不再重复收口 turn
        observer.failed(runId, "LEGACY_EXECUTION_FAILED",
                new IllegalStateException("teardown"), Instant.now());

        List<RunEvent> turnClosures = store.findEventsByRunId(runId).stream()
                .filter(event -> event.eventType() == RunEventType.TURN_COMPLETED)
                .toList();
        assertThat(turnClosures).hasSize(1);
        assertThat(new ObjectMapper().readTree(turnClosures.get(0).payload()).get("outcome").asText())
                .isEqualTo("CANCELLED");
    }

    @Test
    void cancelWaitingConfirmationRunVoidsPendingProposalAndClearsHub() {
        String runId = runAt(RunStatus.WAITING_CONFIRMATION);
        when(proposalService.cancelPending(eq("p1"), anyString())).thenReturn(true);

        Map<String, Object> result = service.cancel(runId, null, "alice", false);

        assertThat(result.get("status")).isEqualTo("CANCELLED");
        verify(proposalService).cancelPending(eq("p1"), anyString());
        assertThat(hub.isCancelled(runId)).isFalse();
    }

    @Test
    void cancelWaitingConfirmationRunVoidsInMemoryActionProposal() {
        String runId = runAt(RunStatus.WAITING_CONFIRMATION);
        when(actionProposalService.cancelPendingForRun("p1")).thenReturn(true);

        Map<String, Object> result = service.cancel(runId, "不建这个任务了", "alice", false);

        assertThat(result.get("status")).isEqualTo("CANCELLED");
        verify(actionProposalService).cancelPendingForRun("p1");
    }

    @Test
    void cancelStillVoidsInMemoryProposalWhenToolProposalLookupThrows() {
        String runId = runAt(RunStatus.WAITING_CONFIRMATION);
        when(proposalService.cancelPending(eq("p1"), anyString()))
                .thenThrow(new IllegalStateException("db down"));

        Map<String, Object> result = service.cancel(runId, null, "alice", false);

        assertThat(result.get("status")).isEqualTo("CANCELLED");
        verify(actionProposalService).cancelPendingForRun("p1");
    }

    @Test
    void cancelStillSucceedsWhenVoidingProposalFails() {
        String runId = runAt(RunStatus.WAITING_CONFIRMATION);
        when(proposalService.cancelPending(eq("p1"), anyString()))
                .thenThrow(new IllegalStateException("db down"));

        Map<String, Object> result = service.cancel(runId, null, "alice", false);

        assertThat(result.get("status")).isEqualTo("CANCELLED");
    }

    @Test
    void cancelTerminalRunIsIdempotent() {
        String runId = runAt(RunStatus.RUNNING);
        coordinator.cancelled(runId, "第一次", Instant.now());

        Map<String, Object> result = service.cancel(runId, "第二次", "alice", false);

        assertThat(result.get("cancelled")).isEqualTo(true);
        assertThat(result.get("status")).isEqualTo("CANCELLED");
        assertThat(store.requireByRunId(runId).failure().message()).isEqualTo("第一次");
    }

    @Test
    void cancelOfRunThatCompletedMeanwhileReportsNotCancelled() {
        String runId = runAt(RunStatus.RUNNING);
        // 控制端点读到 RUNNING 之后、迁移之前,run 先一步完成
        RunStateRepositorySpy spy = new RunStateRepositorySpy(store);
        RunControlService racing = new RunControlService(
                spy, hub, observer, proposalService, actionProposalService);
        spy.onFirstFind = () -> {
            Instant finishedAt = Instant.now();
            coordinator.verifying(runId, finishedAt);
            coordinator.completed(
                    runId,
                    new CompletionDecision(runId, CompletionDecision.Outcome.COMPLETE, "X", "legacy",
                            List.of(), List.of(), false, 0, 0.8, finishedAt),
                    new RunResult(runId, RunStatus.COMPLETED, "answer", RunResult.AnswerKind.FINAL,
                            "legacy", "legacy", List.of("legacy"), List.of(), 0.8, Map.of(), "", "",
                            finishedAt),
                    finishedAt);
        };

        Map<String, Object> result = racing.cancel(runId, "x", "alice", false);

        assertThat(result.get("cancelled")).isEqualTo(false);
        assertThat(result.get("status")).isEqualTo("COMPLETED");
    }

    @Test
    void cancelRejectsNonOwnerUnlessAdmin() {
        String runId = runAt(RunStatus.RUNNING);

        assertThatThrownBy(() -> service.cancel(runId, "x", "bob", false))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40073));
        assertThat(hub.isCancelled(runId)).isFalse();

        // ADMIN 放行
        Map<String, Object> result = service.cancel(runId, "x", "bob", true);
        assertThat(result.get("cancelled")).isEqualTo(true);
    }

    @Test
    void cancelUnknownRunReturnsBusinessError() {
        assertThatThrownBy(() -> service.cancel("absent", null, "alice", false))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40074));
    }

    @Test
    void cancelBeforeExecutionOnlySignalsUntilTheEngineDispatchPoint() {
        String created = runAt(RunStatus.CREATED);

        Map<String, Object> result = service.cancel(created, null, "alice", false);

        // 未起跑:状态机不允许 CREATED→CANCELLED,只受理;引擎分发前(进入 RUNNING 后)统一迁移
        assertThat(result.get("cancelled")).isEqualTo(true);
        assertThat(result.get("status")).isEqualTo("CREATED");
        assertThat(hub.isCancelled(created)).isTrue();

        coordinator.contextReady(created, snapshot(created), Instant.now());
        coordinator.decided(created, decision(created), Instant.now());
        coordinator.running(created, "engine", Instant.now());
        assertThat(observer.cancelled(created, "用户取消(执行前)", Instant.now())).isTrue();
        assertThat(coordinator.statusOf(created)).isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void failureAfterCancellationIsNeitherProjectedNorThrown() {
        String runId = runAt(RunStatus.RUNNING);
        service.cancel(runId, null, "alice", false);

        observer.failed(runId, "LEGACY_EXECUTION_FAILED",
                new IllegalStateException("engine exploded during teardown"), Instant.now());

        RunState state = store.requireByRunId(runId);
        assertThat(state.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(state.failure().code()).isEqualTo("CANCELLED");
    }

    @Test
    void steerIsRejectedUnlessAConsumingLoopIsRegistered() {
        String running = runAt(RunStatus.RUNNING);
        assertThatThrownBy(() -> service.steer(running, "只改 README", "alice", false))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40075));

        hub.openSteering(running);
        assertThat(service.steer(running, "只改 README", "alice", false).get("queued")).isEqualTo(true);

        assertThat(hub.closeSteering(running)).containsExactly("只改 README");
        assertThatThrownBy(() -> service.steer(running, "太晚了", "alice", false))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不接受转向");
    }

    @Test
    void steerRejectedWhileWaitingConfirmationAndForInvalidMessages() {
        String waiting = runAt(RunStatus.WAITING_CONFIRMATION);
        assertThatThrownBy(() -> service.steer(waiting, "x", "alice", false))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅 RUNNING");

        String running = runAt(RunStatus.RUNNING);
        hub.openSteering(running);
        assertThatThrownBy(() -> service.steer(running, "  ", "alice", false))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40075));
        assertThatThrownBy(() -> service.steer(running, "x".repeat(4001), "alice", false))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("过长");
    }

    @Test
    void steerRejectsNonOwner() {
        String running = runAt(RunStatus.RUNNING);
        hub.openSteering(running);

        assertThatThrownBy(() -> service.steer(running, "x", "bob", false))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权操作");
    }

    @Test
    void steeringEventsCarryMessageTextInCanonicalLog() throws Exception {
        String runId = runAt(RunStatus.RUNNING);
        ObjectMapper json = new ObjectMapper();

        coordinator.steeringApplied(runId, List.of("只改 README", "别动测试"), Instant.now());
        coordinator.steeringDropped(runId, List.of("来不及了"), "loop_exited", Instant.now());

        List<RunEvent> events = store.findEventsByRunId(runId);
        RunEvent applied = events.get(events.size() - 2);
        RunEvent dropped = events.get(events.size() - 1);
        assertThat(applied.eventType()).isEqualTo(RunEventType.STEERING_APPLIED);
        JsonNode appliedPayload = json.readTree(applied.payload());
        assertThat(appliedPayload.get("messageCount").asInt()).isEqualTo(2);
        assertThat(appliedPayload.get("messages").get(0).asText()).isEqualTo("只改 README");
        assertThat(dropped.eventType()).isEqualTo(RunEventType.STEERING_DROPPED);
        JsonNode droppedPayload = json.readTree(dropped.payload());
        assertThat(droppedPayload.get("messages").get(0).asText()).isEqualTo("来不及了");
        assertThat(droppedPayload.get("reason").asText()).isEqualTo("loop_exited");
        // observation 不改状态机
        assertThat(coordinator.statusOf(runId)).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void cancelledRunCannotTransitionFurther() {
        String runId = runAt(RunStatus.RUNNING);
        coordinator.cancelled(runId, "x", Instant.now());
        // 终态不可变:后续任何迁移(如 failed)被拒
        assertThatThrownBy(() -> coordinator.failed(runId,
                new RunState.Failure("LATE", "晚到的失败", false),
                Instant.now()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("immutable");
    }

    @Test
    void cancelledStateRequiresFailureAndFinishedAt() {
        String runId = runAt(RunStatus.RUNNING);
        RunState cancelled = coordinator.cancelled(runId, "x", Instant.now());

        assertThatThrownBy(() -> rebuild(cancelled, null, cancelled.finishedAt()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("failure is required for CANCELLED");
        assertThatThrownBy(() -> rebuild(cancelled, cancelled.failure(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finishedAt is required for CANCELLED");
        // 原样重建合法(MySQL store 以 JSON 往返时走同一校验)
        assertThat(rebuild(cancelled, cancelled.failure(), cancelled.finishedAt()).status())
                .isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void transitionTableAllowsCancelFromActiveStatesOnly() {
        assertThat(RunStatus.RUNNING.canTransitionTo(RunStatus.CANCELLED)).isTrue();
        assertThat(RunStatus.WAITING_CONFIRMATION.canTransitionTo(RunStatus.CANCELLED)).isTrue();
        assertThat(RunStatus.VERIFYING.canTransitionTo(RunStatus.CANCELLED)).isTrue();
        assertThat(RunStatus.DECIDED.canTransitionTo(RunStatus.CANCELLED)).isFalse();
        assertThat(RunStatus.COMPLETED.canTransitionTo(RunStatus.CANCELLED)).isFalse();
    }

    private static RunState rebuild(RunState s, RunState.Failure failure, Instant finishedAt) {
        return new RunState(s.runId(), s.requestId(), s.revision(), s.status(), s.sessionKey(),
                s.channel(), s.userId(), s.sessionAccessClaim(), s.roleCodeAtAcceptance(),
                s.originalMessage(), s.responseMode(), s.acceptedAt(), s.startedAt(), s.updatedAt(),
                finishedAt, s.deadlineAt(), s.contextSnapshot(), s.executionDecision(),
                s.strategyId(), s.attempt(), s.pendingProposalId(), s.toolInvocations(),
                s.completionDecision(), s.result(), s.usage(), failure, s.paradigm());
    }

    private static RunAcceptance acceptance(String runId) {
        return new RunAcceptance(
                runId, "s1", "api", "alice",
                SessionAccessClaim.personal(
                        SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                        "api", "s1", "alice"),
                "USER", "问题", "agent", Instant.now(), Instant.now().plusSeconds(60), null);
    }

    private static ContextSnapshot snapshot(String runId) {
        return new ContextSnapshot(
                runId, "s1", "alice", "api", "alice", "USER",
                "问题", "问题", "system", "", List.of(), List.of(),
                List.of(), List.of(), Map.of(), Map.of(),
                memoryFrame(runId), Instant.now(), "snapshot-hash-" + runId
        );
    }

    private static MemoryFrame memoryFrame(String runId) {
        return new MemoryFrame(
                runId,
                MemoryScope.from(
                        SessionAccessClaim.personal(
                                SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                                "api", "s1", "alice")),
                List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), Map.of("source", "cancel-test"),
                List.of(), Instant.now(), "frame-hash-" + runId
        );
    }

    private static ExecutionDecision decision(String runId) {
        return new ExecutionDecision(
                runId, "general", "answer", "agent", "read", List.of(),
                List.of(), Map.of(), List.of(), 1.0,
                "legacy", "legacy", Instant.now()
        );
    }

    /** 第一次 findByRunId 之后执行一个动作,模拟控制端点读取与迁移之间的并发。 */
    private static final class RunStateRepositorySpy implements RunStateRepository {
        private final InMemoryRunLifecycleStore delegate;
        private Runnable onFirstFind;
        private boolean fired;

        private RunStateRepositorySpy(InMemoryRunLifecycleStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public Optional<RunState> findByRunId(String runId) {
            Optional<RunState> state = delegate.findByRunId(runId);
            if (!fired && onFirstFind != null) {
                fired = true;
                onFirstFind.run();
            }
            return state;
        }
    }
}
