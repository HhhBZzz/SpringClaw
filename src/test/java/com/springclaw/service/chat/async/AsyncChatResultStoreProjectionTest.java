package com.springclaw.service.chat.async;

import com.springclaw.domain.entity.AgentSession;
import com.springclaw.runtime.bridge.DefaultRunLifecycleBridge;
import com.springclaw.runtime.bridge.RunExecutionDecisionProjector;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.bridge.RollbackRunContextAdapter;
import com.springclaw.runtime.bridge.RunResultProjector;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.lifecycle.InMemoryRunLifecycleStore;
import com.springclaw.runtime.lifecycle.RunAcceptance;
import com.springclaw.runtime.lifecycle.RunCoordinator;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.agent.AgentDecision;
import com.springclaw.service.chat.impl.ChatContext;
import com.springclaw.service.chat.impl.ChatExecutionResult;
import com.springclaw.service.context.AssembledContext;
import com.springclaw.service.context.ContextInjection;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AsyncChatResultStoreProjectionTest {

    private static final String RUN_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final Instant T0 = Instant.parse("2026-06-22T00:00:00Z");

    @Test
    void markQueuedProjectsAcceptedNonterminalRun() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        RunCoordinator coordinator = new RunCoordinator(store);
        acceptRun(coordinator);
        AsyncChatResultStore resultStore = newStore(store);

        AsyncChatResultPayload payload = resultStore.markQueued(message());

        assertThat(payload.status()).isEqualTo("QUEUED");
        assertThat(payload.requestId()).isEqualTo(RUN_ID);
    }

    @Test
    void markCompletedProjectsDegradedCanonicalRunAsLegacyCompleted() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        RunLifecycleObserver observer = advanceToDegraded(store);

        AsyncChatResultStore resultStore = newStore(store);
        AsyncChatResultPayload payload = resultStore.markCompleted(message(), "answer", "model");

        assertThat(payload.status()).isEqualTo("COMPLETED");
        assertThat(payload.answer()).isEqualTo("answer");
    }

    @Test
    void markFailedProjectsFailedCanonicalRun() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        RunCoordinator coordinator = new RunCoordinator(store);
        acceptRun(coordinator);
        coordinator.failed(RUN_ID,
                new RunState.Failure("LEGACY_EXECUTION_FAILED", "boom", false), T0);

        AsyncChatResultStore resultStore = newStore(store);
        AsyncChatResultPayload payload = resultStore.markFailed(message(), "boom");

        assertThat(payload.status()).isEqualTo("FAILED");
        assertThat(payload.errorMessage()).isEqualTo("boom");
    }

    @Test
    void markCompletedProjectsCancelledRunWithPartialAnswerAndReason() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        advanceToCancelled(store);

        AsyncChatResultStore resultStore = newStore(store);
        AsyncChatResultPayload payload = resultStore.markCompleted(message(), "任务已取消。部分结果", "model");

        assertThat(payload.status()).isEqualTo("CANCELLED");
        assertThat(payload.answer()).isEqualTo("任务已取消。部分结果");
        assertThat(payload.errorMessage()).isEqualTo("方向错了");
        assertThat(resultStore.find(RUN_ID).status()).isEqualTo("CANCELLED");
    }

    @Test
    void markFailedProjectsCancelledRunInsteadOfLeavingItQueued() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        advanceToCancelled(store);
        AsyncChatResultStore resultStore = newStore(store);

        AsyncChatResultPayload payload = resultStore.markFailed(message(), "处理失败，请联系管理员");

        assertThat(payload.status()).isEqualTo("CANCELLED");
        assertThat(payload.errorMessage()).isEqualTo("方向错了");
    }

    @Test
    void markFailedDoesNotOverwriteWhenCanonicalRunIsNotFailed() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        advanceToDegraded(store);
        AsyncChatResultStore resultStore = newStore(store);
        resultStore.markCompleted(message(), "answer", "model");

        AsyncChatResultPayload payload = resultStore.markFailed(message(), "late notification failure");

        assertThat(payload.status()).isEqualTo("COMPLETED");
        assertThat(payload.answer()).isEqualTo("answer");
    }

    @Test
    void markCompletedRejectsNonTerminalCanonicalStatus() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        RunCoordinator coordinator = new RunCoordinator(store);
        acceptRun(coordinator);
        AsyncChatResultStore resultStore = newStore(store);

        assertThatThrownBy(() -> resultStore.markCompleted(message(), "answer", "model"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not one of the required terminal states");
    }

    @Test
    void markQueuedRejectsMissingCanonicalRun() {
        InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        AsyncChatResultStore resultStore = newStore(store);

        assertThatThrownBy(() -> resultStore.markQueued(message()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("canonical run not found");
    }

    private static RunLifecycleObserver advanceToDegraded(InMemoryRunLifecycleStore store) {
        RunCoordinator coordinator = new RunCoordinator(store);
        acceptRun(coordinator);
        RunLifecycleObserver observer = new RunLifecycleObserver(
                new DefaultRunLifecycleBridge(coordinator),
                new RollbackRunContextAdapter(),
                new RunExecutionDecisionProjector(),
                new RunResultProjector(),
                false
        );
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "plan", "action", "reflect", true);
        observer.contextAndDecisionObserved(context, T0.plusSeconds(1));
        observer.executionStarted(context, "simplified", T0.plusSeconds(2));
        observer.resultReturned(context, result, "legacy answer", T0.plusSeconds(3));
        return observer;
    }

    private static void advanceToCancelled(InMemoryRunLifecycleStore store) {
        RunCoordinator coordinator = new RunCoordinator(store);
        acceptRun(coordinator);
        RunLifecycleObserver observer = new RunLifecycleObserver(
                new DefaultRunLifecycleBridge(coordinator),
                new RollbackRunContextAdapter(),
                new RunExecutionDecisionProjector(),
                new RunResultProjector(),
                false
        );
        ChatContext context = context();
        observer.contextAndDecisionObserved(context, T0.plusSeconds(1));
        observer.executionStarted(context, "react", T0.plusSeconds(2));
        coordinator.cancelled(RUN_ID, "方向错了", T0.plusSeconds(3));
    }

    private static void acceptRun(RunCoordinator coordinator) {
        coordinator.accept(new RunAcceptance(
                RUN_ID, "session", "api", "user",
                SessionAccessClaim.personal(
                        SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                        "api",
                        "session",
                        "user"
                ),
                "USER", "hello", "agent",
                T0, T0.plus(Duration.ofMinutes(30)),
                null
        ));
    }

    @SuppressWarnings("unchecked")
    private static AsyncChatResultStore newStore(InMemoryRunLifecycleStore store) {
        ObjectProvider<org.redisson.api.RedissonClient> redissonProvider = mock(ObjectProvider.class);
        when(redissonProvider.getIfAvailable()).thenReturn(null);
        return new AsyncChatResultStore(
                redissonProvider,
                new com.fasterxml.jackson.databind.ObjectMapper(),
                store,
                "results:",
                24
        );
    }

    private static AsyncChatRequestMessage message() {
        return new AsyncChatRequestMessage(
                RUN_ID, "session", "user", "hello", "api", 100L, "agent", null);
    }

    private static ChatContext context() {
        AgentSession session = new AgentSession();
        session.setSessionKey("session");
        session.setUserId("user");
        session.setChannel("api");
        AssembledContext assembled = new AssembledContext(
                "session", "api", "user", "effective",
                "short-term", "semantic", "observe-prompt");
        return new ChatContext(
                session, "api", "user", "USER", "hello", "effective",
                RUN_ID, "system", assembled,
                new AiProviderService.ActiveChatClient(
                        "provider", "model", "https://example.test",
                        null, true, ""
                ),
                "simplified", "legacy routing", "agent", "general",
                new AgentDecision(
                        "general", "agent_tools", List.of("web"),
                        "read", false, "legacy decision"),
                new ContextInjection(
                        "observe-prompt", "", "",
                        Map.of("contextSummary", assembled.sourceSummary()))
        );
    }
}
