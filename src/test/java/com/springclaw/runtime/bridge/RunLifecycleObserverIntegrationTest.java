package com.springclaw.runtime.bridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.springclaw.domain.entity.AgentSession;
import com.springclaw.runtime.contract.RunEvent;
import com.springclaw.runtime.contract.RunEventType;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.lifecycle.InMemoryRunLifecycleStore;
import com.springclaw.runtime.lifecycle.RunAcceptance;
import com.springclaw.runtime.lifecycle.RunCoordinator;
import com.springclaw.service.agent.AgentDecision;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.chat.impl.ChatContext;
import com.springclaw.service.chat.impl.ChatExecutionResult;
import com.springclaw.service.context.AssembledContext;
import com.springclaw.service.context.ContextInjection;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

class RunLifecycleObserverIntegrationTest {

    private static final String RUN_ID = "0123456789abcdef0123456789abcdef";
    private static final Instant T0 = Instant.parse("2026-06-22T00:00:00Z");

    @Test
    void classifiesModelAnswerAsCompletedWithTurnBoundaries() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        RunCoordinator coordinator = new RunCoordinator(store);
        coordinator.accept(new RunAcceptance(
                RUN_ID, "session-1", "api", "user-1",
                claim(), "USER", "original",
                "agent", T0, T0.plusSeconds(300),
                null
        ));
        RunLifecycleObserver observer = new RunLifecycleObserver(
                new DefaultRunLifecycleBridge(coordinator),
                new RollbackRunContextAdapter(),
                new RunExecutionDecisionProjector(),
                new RunResultProjector(),
                false
        );
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "plan", "action", "reflect", true
        );

        observer.contextAndDecisionObserved(context, T0.plusSeconds(1));
        observer.executionStarted(context, "agent-runtime", T0.plusSeconds(2));
        observer.turnStarted(RUN_ID, "agent", T0.plusSeconds(3));
        observer.resultReturned(
                context, result, "model answer", T0.plusSeconds(4)
        );

        assertThat(store.requireByRunId(RUN_ID).status())
                .isEqualTo(RunStatus.COMPLETED);
        assertThat(store.findEventsByRunId(RUN_ID))
                .extracting(RunEvent::eventType)
                .containsExactly(
                        RunEventType.RUN_CREATED,
                        RunEventType.CONTEXT_READY,
                        RunEventType.DECISION_MADE,
                        RunEventType.STRATEGY_STARTED,
                        RunEventType.TURN_STARTED,
                        RunEventType.TURN_COMPLETED,
                        RunEventType.VERIFICATION_STARTED,
                        RunEventType.RUN_COMPLETED
                );
        RunEvent turnCompleted = store.findEventsByRunId(RUN_ID).stream()
                .filter(e -> e.eventType() == RunEventType.TURN_COMPLETED)
                .findFirst().orElseThrow();
        assertThat(turnCompleted.payload())
                .contains("\"outcome\":\"COMPLETE\"")
                .contains("\"durationMs\":1000");
    }

    @Test
    void classifiesLocalFallbackAsDegraded() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        RunCoordinator coordinator = new RunCoordinator(store);
        coordinator.accept(new RunAcceptance(
                RUN_ID, "session-1", "api", "user-1",
                claim(), "USER", "original",
                "agent", T0, T0.plusSeconds(300),
                null
        ));
        RunLifecycleObserver observer = new RunLifecycleObserver(
                new DefaultRunLifecycleBridge(coordinator),
                new RollbackRunContextAdapter(),
                new RunExecutionDecisionProjector(),
                new RunResultProjector(),
                false
        );
        ChatContext context = context();
        ChatExecutionResult fallback = new ChatExecutionResult(
                "observe", "plan", "action", "reflect", false
        );

        observer.contextAndDecisionObserved(context, T0.plusSeconds(1));
        observer.executionStarted(context, "agent-runtime", T0.plusSeconds(2));
        observer.resultReturned(
                context, fallback, "local fallback answer", T0.plusSeconds(3)
        );

        assertThat(store.requireByRunId(RUN_ID).status())
                .isEqualTo(RunStatus.DEGRADED);
        assertThat(store.findEventsByRunId(RUN_ID))
                .extracting(RunEvent::eventType)
                .endsWith(
                        RunEventType.TURN_COMPLETED,
                        RunEventType.VERIFICATION_STARTED,
                        RunEventType.RUN_DEGRADED
                );
    }

    @Test
    void confirmationSuspendsTheSameRunningRun() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        RunCoordinator coordinator = new RunCoordinator(store);
        coordinator.accept(new RunAcceptance(
                RUN_ID, "session-1", "api", "user-1",
                claim(), "USER", "original",
                "agent", T0, T0.plusSeconds(300),
                null
        ));
        RunLifecycleObserver observer = new RunLifecycleObserver(
                new DefaultRunLifecycleBridge(coordinator),
                new RollbackRunContextAdapter(),
                new RunExecutionDecisionProjector(),
                new RunResultProjector(),
                false
        );

        observer.contextAndDecisionObserved(context(), T0.plusSeconds(1));
        observer.executionStarted(context(), "agent-runtime", T0.plusSeconds(2));
        observer.confirmationRequired(RUN_ID, "proposal-1", T0.plusSeconds(3));

        assertThat(store.requireByRunId(RUN_ID).status())
                .isEqualTo(RunStatus.WAITING_CONFIRMATION);
    }

    @Test
    void cancelCommittedAfterTheStatusSnapshotDoesNotCloseTheTurnTwice() throws Exception {
        RunningRun run = new RunningRun();
        RacingCancel cancel = new RacingCancel(run.observer);
        cancelRightAfterTheStatusRead(run, cancel);

        run.observer.resultReturned(context(), modelAnswer(), "model answer", T0.plusSeconds(4));

        assertThat(run.turnClosureOutcomes()).containsExactly("COMPLETE");
        assertThat(cancel.result()).isFalse();
        assertThat(run.store.requireByRunId(RUN_ID).status()).isEqualTo(RunStatus.COMPLETED);
    }

    @Test
    void cancelCommittedBetweenTheTurnClosureAndTheTerminalCommitDoesNotCloseTheTurnTwice()
            throws Exception {
        RunningRun run = new RunningRun();
        RacingCancel cancel = new RacingCancel(run.observer);
        doAnswer(invocation -> {
            RunState verifying = (RunState) invocation.callRealMethod();
            // turn 已收口、终态还没提交
            cancel.startUntilSettledOrBlocked();
            return verifying;
        }).when(run.bridge).verificationStarted(eq(RUN_ID), any(Instant.class));

        run.observer.resultReturned(context(), modelAnswer(), "model answer", T0.plusSeconds(4));

        assertThat(run.turnClosureOutcomes()).containsExactly("COMPLETE");
        assertThat(cancel.result()).isFalse();
        assertThat(run.store.requireByRunId(RUN_ID).status()).isEqualTo(RunStatus.COMPLETED);
    }

    @Test
    void cancelCommittedAfterTheFailureStatusSnapshotDoesNotCloseTheTurnTwice() throws Exception {
        RunningRun run = new RunningRun();
        RacingCancel cancel = new RacingCancel(run.observer);
        cancelRightAfterTheStatusRead(run, cancel);

        run.observer.failed(RUN_ID, "LEGACY_EXECUTION_FAILED",
                new IllegalStateException("boom"), T0.plusSeconds(4));

        assertThat(run.turnClosureOutcomes()).containsExactly("FAILED");
        assertThat(cancel.result()).isFalse();
        assertThat(run.store.requireByRunId(RUN_ID).status()).isEqualTo(RunStatus.FAILED);
    }

    /** 状态快照已读到执行态、收口还没发出的那一刻,控制端点线程提交取消。 */
    private static void cancelRightAfterTheStatusRead(RunningRun run, RacingCancel cancel) {
        AtomicBoolean armed = new AtomicBoolean(true);
        doAnswer(invocation -> {
            RunStatus snapshot = (RunStatus) invocation.callRealMethod();
            if (armed.compareAndSet(true, false)) {
                cancel.startUntilSettledOrBlocked();
            }
            return snapshot;
        }).when(run.bridge).currentStatus(RUN_ID);
    }

    private static ChatExecutionResult modelAnswer() {
        return new ChatExecutionResult("observe", "plan", "action", "reflect", true);
    }

    /** 一个 RUNNING 中的 run;桥接层是 spy,可以在终态收口的途中注入并发。 */
    private static final class RunningRun {
        private final InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        private final RunCoordinator coordinator = new RunCoordinator(store);
        private final RunLifecycleBridge bridge = spy(new DefaultRunLifecycleBridge(coordinator));
        private final RunLifecycleObserver observer = new RunLifecycleObserver(
                bridge,
                new RollbackRunContextAdapter(),
                new RunExecutionDecisionProjector(),
                new RunResultProjector(),
                false
        );

        private RunningRun() {
            coordinator.accept(new RunAcceptance(
                    RUN_ID, "session-1", "api", "user-1",
                    claim(), "USER", "original",
                    "agent", T0, T0.plusSeconds(300),
                    null
            ));
            observer.contextAndDecisionObserved(context(), T0.plusSeconds(1));
            observer.executionStarted(context(), "agent-runtime", T0.plusSeconds(2));
            observer.turnStarted(RUN_ID, "agent", T0.plusSeconds(3));
        }

        private List<String> turnClosureOutcomes() {
            ObjectMapper mapper = new ObjectMapper();
            return store.findEventsByRunId(RUN_ID).stream()
                    .filter(event -> event.eventType() == RunEventType.TURN_COMPLETED)
                    .map(event -> {
                        try {
                            return mapper.readTree(event.payload()).get("outcome").asText();
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                    })
                    .toList();
        }
    }

    /**
     * 在终态收口的途中提交取消的「控制端点线程」。它自己跑完就结束;若被终态互斥挡住
     * (持续阻塞在监视器上),当前线程先继续——没有互斥时它会在当前线程继续之前跑完,
     * 重复收口稳定出现;有互斥时它一定等到收口结束之后才轮到。
     */
    private static final class RacingCancel {
        private final CountDownLatch done = new CountDownLatch(1);
        private final Thread thread;
        private volatile boolean cancelled;

        private RacingCancel(RunLifecycleObserver observer) {
            thread = new Thread(() -> {
                cancelled = observer.cancelled(RUN_ID, "用户取消", Instant.now());
                done.countDown();
            }, "racing-cancel");
        }

        private void startUntilSettledOrBlocked() throws InterruptedException {
            thread.start();
            long blockedSince = -1;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (done.getCount() > 0 && System.nanoTime() < deadline) {
                boolean blocked = thread.getState() == Thread.State.BLOCKED;
                if (!blocked) {
                    blockedSince = -1;
                } else if (blockedSince < 0) {
                    blockedSince = System.nanoTime();
                } else if (System.nanoTime() - blockedSince > TimeUnit.MILLISECONDS.toNanos(200)) {
                    return;
                }
                Thread.sleep(1);
            }
        }

        private boolean result() throws InterruptedException {
            thread.join(5000);
            assertThat(thread.isAlive()).isFalse();
            return cancelled;
        }
    }

    private static ChatContext context() {
        AgentSession session = new AgentSession();
        session.setSessionKey("session-1");
        session.setUserId("user-1");
        session.setChannel("api");
        AssembledContext assembled = new AssembledContext(
                "session-1", "api", "user-1", "effective",
                "short-term", "semantic", "observe-prompt"
        );
        return new ChatContext(
                session, "api", "user-1", "USER", "original", "effective",
                RUN_ID, "system", assembled,
                new AiProviderService.ActiveChatClient(
                        "provider", "model", "https://example.test",
                        null, true, ""
                ),
                "simplified", "legacy routing", "agent", "web_research",
                new AgentDecision(
                        "web_research", "agent_tools", List.of("web"),
                        "read", false, "legacy decision"
                ),
                new ContextInjection(
                        "observe-prompt", "", "",
                        Map.of("contextSummary", assembled.sourceSummary())
                )
        );
    }

    private static SessionAccessClaim claim() {
        return SessionAccessClaim.personal(
                SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                "api",
                "session-1",
                "user-1"
        );
    }
}
