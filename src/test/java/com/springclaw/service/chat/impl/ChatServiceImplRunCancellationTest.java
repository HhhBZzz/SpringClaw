package com.springclaw.service.chat.impl;

import com.springclaw.domain.entity.AgentSession;
import com.springclaw.dto.chat.ChatRequest;
import com.springclaw.dto.chat.ChatResponse;
import com.springclaw.runtime.bridge.DefaultRunLifecycleBridge;
import com.springclaw.runtime.bridge.RollbackRunContextAdapter;
import com.springclaw.runtime.bridge.RunExecutionDecisionProjector;
import com.springclaw.runtime.bridge.RunLifecycleBridge;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.bridge.RunResultProjector;
import com.springclaw.runtime.contract.AgentParadigm;
import com.springclaw.runtime.contract.RunEvent;
import com.springclaw.runtime.contract.RunEventType;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.control.RunControlHub;
import com.springclaw.runtime.control.RunControlService;
import com.springclaw.runtime.identity.RunIdentityFactory;
import com.springclaw.runtime.lifecycle.InMemoryRunLifecycleStore;
import com.springclaw.runtime.lifecycle.RunAcceptance;
import com.springclaw.runtime.lifecycle.RunCoordinator;
import com.springclaw.service.agent.AgentActionProposalService;
import com.springclaw.service.agent.AgentDecision;
import com.springclaw.service.agent.AgentEngine;
import com.springclaw.service.agent.AgentRuntimeEngine;
import com.springclaw.service.agent.EngineSelector;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.context.AssembledContext;
import com.springclaw.service.guard.ChatGuardService;
import com.springclaw.service.proposal.ToolInvocationProposalService;
import com.springclaw.service.usage.LlmUsageRecordService;
import com.springclaw.tool.runtime.ToolOrchestrator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 取消在 chat 执行链路上的落点(spec 2026-11-09-run-cancellation-and-steering §3.4/§3.6):
 * 引擎分发前、引擎返回后(整理回答前)、流式在途断流,以及取消与完成投影并发。
 * lifecycle 投影用真实协调器 + 内存库,其余协作者为 mock——落库路径的 Hub 条目回收发生在
 * 真实 ChatResultPersister.persist 里(见 ChatResultPersisterTest),这里只断言 persist 被调用。
 */
class ChatServiceImplRunCancellationTest {

    private static final String RUN_ID = "cccccccccccccccccccccccccccccccc";
    private static final ChatRequest REQUEST = new ChatRequest("s1", "u1", "你好", "api");

    @Test
    void cancelAcceptedBeforeDispatchSkipsTheEngineAndKeepsTheAcceptedReason() {
        Fixture f = new Fixture();
        f.cancel("方向跑偏了");
        AgentEngine engine = f.selectReturning(() ->
                new ChatExecutionResult("observe", "PLAN", "ACTION", null, true));

        ChatResponse response = f.service.chat(REQUEST);

        verify(engine, never()).execute(any(), any());
        assertThat(response.answer()).startsWith("任务已取消");
        assertThat(f.persistedResult().plan()).isEqualTo("RUN_CANCELLED: 用户取消(执行前)。");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(f.state().failure().message()).isEqualTo("方向跑偏了");
        assertThat(f.hub.activeCount()).isZero();
        verify(f.chatGuardService).releaseSessionLock("s1", "lock");
        f.assertSingleTurnClosure("CANCELLED");
    }

    @Test
    void cancelObservedAfterTheEngineReturnsCutsTheReflectModelCall() throws Exception {
        Fixture f = new Fixture();
        f.selectReturning(() -> {
            f.cancel("不要继续了");
            return new ChatExecutionResult("observe", "PLAN", "步骤 1 已完成", null, true);
        });

        ChatResponse response = f.service.chat(REQUEST);

        // 取消被观察到之后不再发起模型调用:已执行部分以取消结果收尾
        verify(f.metaGuardExecutor, never()).execute(any(), any(), any());
        assertThat(response.answer()).isEqualTo("任务已取消。以下是取消前已完成的部分：\n步骤 1 已完成");
        assertThat(f.persistedResult().plan()).isEqualTo("RUN_CANCELLED: 用户取消(回答整理前)。");
        assertThat(f.persistedResult().action()).isEqualTo("步骤 1 已完成");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void cancelObservedAfterTheEngineProducedItsAnswerKeepsThatAnswer() throws Exception {
        Fixture f = new Fixture();
        f.selectReturning(() -> {
            f.cancel("不要继续了");
            return new ChatExecutionResult("observe", "PLAN", "ACTION", "这是最终回答", true);
        });

        ChatResponse response = f.service.chat(REQUEST);

        // 回答已就绪,不需要再起模型调用:保留原回答,终态仍是 CANCELLED
        verify(f.metaGuardExecutor, never()).execute(any(), any(), any());
        assertThat(response.answer()).isEqualTo("这是最终回答");
        assertThat(f.persistedResult().plan()).isEqualTo("PLAN");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void engineFailureAfterCancellationStaysCancelledAndStillCleansUp() {
        Fixture f = new Fixture();
        f.selectReturning(() -> {
            f.cancel("不要继续了");
            throw new IllegalStateException("engine blew up during teardown");
        });

        assertThatThrownBy(() -> f.service.chat(REQUEST))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("engine blew up during teardown");

        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(f.state().failure().code()).isEqualTo("CANCELLED");
        verify(f.chatGuardService).releaseSessionLock("s1", "lock");
        assertThat(f.hub.activeCount()).isZero();
        f.assertSingleTurnClosure("CANCELLED");
    }

    @Test
    void cancelRacingWithCompletionProjectionDoesNotFailTheRun() {
        // 完成投影进行到一半(已进入 VERIFYING)时,控制端点先一步把 run 取消
        Fixture f = new Fixture(true);
        f.selectReturning(() ->
                new ChatExecutionResult("observe", "PLAN", "ACTION", "这是最终回答", true));

        ChatResponse response = f.service.chat(REQUEST);

        assertThat(response.answer()).isEqualTo("这是最终回答");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(f.state().failure().message()).isEqualTo("方向跑偏了");
    }

    @Test
    void streamCancelledBeforeDispatchEndsTheSseAsCancelled() {
        Fixture f = new Fixture();
        f.cancel("方向跑偏了");
        AgentEngine engine = f.selectReturning(() ->
                new ChatExecutionResult("observe", "PLAN", "ACTION", null, true));

        SseEmitter emitter = f.service.stream(REQUEST);

        verify(engine, never()).execute(any(), any());
        verify(f.sseEventBridge).sendStatus(emitter, "任务已取消");
        verify(f.sseEventBridge).sendAnswerChunks(eq(emitter),
                argThat((String answer) -> answer.startsWith("任务已取消")));
        assertThat(f.traceSteps(emitter)).contains("已取消/skipped").doesNotContain("完成/success");
        verify(f.sseEventBridge).completeEmitter(emitter);
        assertThat(f.persistedResult().plan()).isEqualTo("RUN_CANCELLED: 用户取消(执行前)。");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
        verify(f.chatGuardService).releaseSessionLock("s1", "lock");
    }

    @Test
    void streamRunCancelledByTheEngineAtAStepBoundaryEndsAsCancelled() {
        Fixture f = new Fixture();
        AgentEngine engine = mock(AgentEngine.class);
        when(engine.name()).thenReturn("react");
        when(engine.execute(any(), any())).thenAnswer(invocation ->
                RunCancelledSupport.cancelledResult(f.observer, invocation.getArgument(0),
                        "步边界", "步骤 1 已完成"));
        f.select(engine);

        SseEmitter emitter = f.service.stream(REQUEST);

        verify(f.sseEventBridge).sendAnswerChunks(eq(emitter),
                argThat((String answer) -> answer.contains("步骤 1 已完成")));
        assertThat(f.traceSteps(emitter)).contains("已取消/skipped").doesNotContain("完成/success");
        verify(f.sseEventBridge).completeEmitter(emitter);
        assertThat(f.persistedResult().plan()).isEqualTo("RUN_CANCELLED: 用户取消(步边界)。");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
        verify(f.chatGuardService).releaseSessionLock("s1", "lock");
    }

    @Test
    void cancellingAnInFlightStreamDisconnectsItAndClosesTheSse() {
        Fixture f = new Fixture();
        InFlightStreamEngine engine = new InFlightStreamEngine();
        f.select(engine);

        SseEmitter emitter = f.service.stream(REQUEST);
        assertThat(engine.disposed).isFalse();

        Map<String, Object> result = f.cancel("方向跑偏了");

        assertThat(result.get("status")).isEqualTo("CANCELLED");
        assertThat(engine.disposed).isTrue();
        verify(f.sseEventBridge).sendStatus(emitter, "任务已取消");
        verify(f.sseEventBridge).sendTrace(emitter, RUN_ID, "已取消", "control", "skipped",
                "任务已被用户取消。", 0L);
        verify(f.sseEventBridge, never()).sendAnswerChunks(any(), anyString());
        verify(f.sseEventBridge).completeEmitter(emitter);
        verify(f.chatGuardService).releaseSessionLock("s1", "lock");
        assertThat(f.hub.activeCount()).isZero();
        f.assertSingleTurnClosure("CANCELLED");
    }

    @Test
    void cancelLandingBetweenDispatchCheckAndSubscriptionStillDisconnectsTheStream() {
        Fixture f = new Fixture();
        InFlightStreamEngine engine = new InFlightStreamEngine();
        engine.onStart = () -> f.cancel("方向跑偏了");
        f.select(engine);

        SseEmitter emitter = f.service.stream(REQUEST);

        assertThat(engine.disposed).isTrue();
        verify(f.sseEventBridge).sendStatus(emitter, "任务已取消");
        verify(f.sseEventBridge).completeEmitter(emitter);
        verify(f.chatGuardService).releaseSessionLock("s1", "lock");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(f.hub.activeCount()).isZero();
    }

    @Test
    void cancelAcceptedBeforeTheClientDisconnectsIsStillObservedAfterTheEngineReturns() throws Exception {
        // 客户端在取消受理后、引擎走到检查点之前断开:容器执行 SSE 收尾回调时,同步引擎还在执行
        Fixture f = new Fixture();
        AtomicReference<Runnable> execution = new AtomicReference<>();
        AtomicReference<Runnable> onSseClosed = new AtomicReference<>();
        f.service.setChatStreamExecutor(execution::set);
        f.selectReturning(() -> {
            f.cancel("方向跑偏了");
            onSseClosed.get().run();
            return new ChatExecutionResult("observe", "PLAN", "步骤 1 已完成", null, true);
        });

        SseEmitter emitter = f.service.stream(REQUEST);
        onSseClosed.set(completionCallback(emitter));
        execution.get().run();

        assertThat(f.traceSteps(emitter)).contains("已取消/skipped").doesNotContain("模型整理/started");
        verify(f.metaGuardExecutor, never()).execute(any(), any(), any());
        assertThat(f.persistedResult().plan()).isEqualTo("RUN_CANCELLED: 用户取消(回答整理前)。");
        assertThat(f.state().status()).isEqualTo(RunStatus.CANCELLED);
        verify(f.chatGuardService).releaseSessionLock("s1", "lock");
    }

    /** 容器在异步请求结束(收尾完成/超时/客户端断开)时执行的 SSE 回调;没有容器时手工触发。 */
    private static Runnable completionCallback(SseEmitter emitter) throws ReflectiveOperationException {
        Field callback = ResponseBodyEmitter.class.getDeclaredField("completionCallback");
        callback.setAccessible(true);
        return (Runnable) callback.get(emitter);
    }

    private static final class Fixture {
        final InMemoryRunLifecycleStore store = new InMemoryRunLifecycleStore();
        final RunCoordinator coordinator = new RunCoordinator(store);
        final RunControlHub hub = new RunControlHub();
        final AiProviderService aiProviderService = mock(AiProviderService.class);
        final ChatGuardService chatGuardService = mock(ChatGuardService.class);
        final OparLoopEngine oparLoopEngine = mock(OparLoopEngine.class);
        final SimplifiedOparEngine simplifiedOparEngine = mock(SimplifiedOparEngine.class);
        final ChatResponsePolicyService chatResponsePolicyService = mock(ChatResponsePolicyService.class);
        final ModelTransportGuardService modelTransportGuardService = mock(ModelTransportGuardService.class);
        final LlmUsageRecordService llmUsageRecordService = mock(LlmUsageRecordService.class);
        final ConversationAdvisorSupport conversationAdvisorSupport = mock(ConversationAdvisorSupport.class);
        final ChatContextFactory chatContextFactory = mock(ChatContextFactory.class);
        final ChatResultPersister chatResultPersister = mock(ChatResultPersister.class);
        final MetaGuardExecutor metaGuardExecutor = mock(MetaGuardExecutor.class);
        final SseEventBridge sseEventBridge = mock(SseEventBridge.class);
        final EngineSelector engineSelector = mock(EngineSelector.class);
        final RunLifecycleObserver observer;
        final ChatServiceImpl service;
        final RunControlService controlService;
        Fixture() {
            this(false);
        }

        Fixture(boolean cancelRightAfterVerificationStarted) {
            RunLifecycleBridge bridge = new DefaultRunLifecycleBridge(coordinator);
            if (cancelRightAfterVerificationStarted) {
                bridge = cancelAfterVerificationStarted(bridge);
            }
            observer = new RunLifecycleObserver(bridge, new RollbackRunContextAdapter(),
                    new RunExecutionDecisionProjector(), new RunResultProjector(), false);
            acceptRun(coordinator);
            AiProviderService.ActiveChatClient activeClient = new AiProviderService.ActiveChatClient(
                    "deepseek", "deepseek-chat", "https://api.deepseek.com",
                    mock(ChatClient.class), true, "");
            when(chatGuardService.acquireSessionLock("s1")).thenReturn("lock");
            when(aiProviderService.activeClient()).thenReturn(activeClient);
            when(modelTransportGuardService.isModelCallEnabled(activeClient)).thenReturn(true);
            RunIdentityFactory runIdentityFactory = mock(RunIdentityFactory.class);
            when(runIdentityFactory.create()).thenReturn(RUN_ID);
            when(runIdentityFactory.accept(anyString()))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            // 先求值再打桩:桩参数求值期间再调用 mock 会被 Mockito 判定为未完成的打桩
            ChatContext context = context();
            when(chatContextFactory.build(any(ChatRequest.class), anyBoolean(), anyString()))
                    .thenReturn(context);
            service = new ChatServiceImpl(
                    aiProviderService, chatGuardService, oparLoopEngine, simplifiedOparEngine,
                    chatResponsePolicyService, modelTransportGuardService, llmUsageRecordService,
                    conversationAdvisorSupport, chatContextFactory, chatResultPersister,
                    metaGuardExecutor, mock(ToolOrchestrator.class),
                    mock(AgentActionProposalService.class), mock(AgentRuntimeEngine.class),
                    engineSelector, null, sseEventBridge, mock(ToolInvocationProposalService.class),
                    observer, runIdentityFactory, null, hub, false, true);
            service.setChatStreamExecutor(Runnable::run);
            controlService = new RunControlService(store, hub, observer,
                    mock(ToolInvocationProposalService.class), mock(AgentActionProposalService.class));
        }

        void select(AgentEngine engine) {
            when(engineSelector.select(any(), any())).thenReturn(engine);
        }

        AgentEngine selectReturning(Supplier<ChatExecutionResult> outcome) {
            AgentEngine engine = mock(AgentEngine.class);
            when(engine.name()).thenReturn("opar");
            when(engine.execute(any(), any())).thenAnswer(invocation -> outcome.get());
            select(engine);
            return engine;
        }

        Map<String, Object> cancel(String reason) {
            return controlService.cancel(RUN_ID, reason, "u1", false);
        }

        RunState state() {
            return store.requireByRunId(RUN_ID);
        }

        ChatExecutionResult persistedResult() {
            ArgumentCaptor<ChatExecutionResult> result = ArgumentCaptor.forClass(ChatExecutionResult.class);
            verify(chatResultPersister).persist(any(), anyString(), result.capture(),
                    eq(ChatPersistenceIntent.TERMINAL_RESULT));
            return result.getValue();
        }

        /** context 重载的 trace,格式 stepName/status。 */
        List<String> traceSteps(SseEmitter emitter) {
            ArgumentCaptor<String> steps = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> statuses = ArgumentCaptor.forClass(String.class);
            verify(sseEventBridge, atLeastOnce()).sendTrace(eq(emitter), any(ChatContext.class),
                    steps.capture(), anyString(), statuses.capture(), anyString(), anyLong());
            List<String> out = new ArrayList<>();
            for (int i = 0; i < steps.getAllValues().size(); i++) {
                out.add(steps.getAllValues().get(i) + "/" + statuses.getAllValues().get(i));
            }
            return out;
        }

        void assertSingleTurnClosure(String outcome) {
            List<RunEvent> closures = store.findEventsByRunId(RUN_ID).stream()
                    .filter(event -> event.eventType() == RunEventType.TURN_COMPLETED)
                    .toList();
            assertThat(closures).hasSize(1);
            assertThat(closures.get(0).payload()).contains("\"outcome\":\"" + outcome + "\"");
        }

        private RunLifecycleBridge cancelAfterVerificationStarted(RunLifecycleBridge delegate) {
            return (RunLifecycleBridge) Proxy.newProxyInstance(
                    RunLifecycleBridge.class.getClassLoader(),
                    new Class<?>[]{RunLifecycleBridge.class},
                    (proxy, method, args) -> {
                        Object out;
                        try {
                            out = method.invoke(delegate, args);
                        } catch (InvocationTargetException ex) {
                            throw ex.getCause();
                        }
                        if ("verificationStarted".equals(method.getName())) {
                            coordinator.cancelled(RUN_ID, "方向跑偏了", Instant.now());
                        }
                        return out;
                    });
        }

        private ChatContext context() {
            AgentSession session = new AgentSession();
            session.setSessionKey("s1");
            session.setUserId("u1");
            session.setChannel("api");
            AssembledContext assembled = new AssembledContext(
                    "s1", "api", "u1", "你好", "- USER: 你好",
                    "（暂无长期语义记忆）", "# 当前问题\n你好");
            return new ChatContext(
                    session, "api", "u1", "USER", "你好", "你好", RUN_ID, "system",
                    assembled, aiProviderService.activeClient(), "simplified", "默认", "agent", "general",
                    AgentDecision.general("默认"));
        }

        private static void acceptRun(RunCoordinator coordinator) {
            Instant now = Instant.now();
            coordinator.accept(new RunAcceptance(
                    RUN_ID, "s1", "api", "u1",
                    SessionAccessClaim.personal(
                            SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API, "api", "s1", "u1"),
                    "USER", "你好", "agent",
                    now, now.plusSeconds(1800),
                    null
            ));
        }
    }

    /** 模拟 BasicStream/ModelLedStream:订阅后把在途流放进引用,之后一直挂着。 */
    private static final class InFlightStreamEngine implements AgentEngine.StreamableAgentEngine {
        private final AtomicBoolean disposed = new AtomicBoolean(false);
        private Runnable onStart = () -> {
        };

        @Override
        public String name() {
            return "model-led";
        }

        @Override
        public AgentParadigm paradigm() {
            return AgentParadigm.SINGLE_TURN;
        }

        @Override
        public int priority() {
            return 1;
        }

        @Override
        public boolean supports(ChatContext ctx) {
            return true;
        }

        @Override
        public ChatExecutionResult execute(ChatContext ctx, AgentEngine.FallbackResponder fallbackResponder) {
            throw new AssertionError("streaming engine must not be executed synchronously");
        }

        @Override
        public Disposable stream(ChatContext context,
                                  SseEmitter emitter,
                                  String lockToken,
                                  AtomicBoolean lockReleased,
                                  AtomicReference<Disposable> disposableRef,
                                  AgentEngine.OnStreamFailure fallbackHandler) {
            onStart.run();
            Disposable inFlight = new Disposable() {
                @Override
                public void dispose() {
                    disposed.set(true);
                }

                @Override
                public boolean isDisposed() {
                    return disposed.get();
                }
            };
            disposableRef.set(inFlight);
            return inFlight;
        }
    }
}
