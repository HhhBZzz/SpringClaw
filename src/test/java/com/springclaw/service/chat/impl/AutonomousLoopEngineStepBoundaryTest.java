package com.springclaw.service.chat.impl;

import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.contract.AgentParadigm;
import com.springclaw.runtime.control.RunControlHub;
import com.springclaw.service.agent.kernel.AgentLoopKernel;
import com.springclaw.service.agent.AgentEngine;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.context.AssembledContext;
import com.springclaw.service.guard.ChatGuardService;
import com.springclaw.tool.runtime.ToolOrchestrator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * AutonomousLoopEngine 循环 step 边界埋点单测(Phase 1 Task 6):
 * 每步循环体包 {@code beginStep(requestId, stepNo - 1, "autonomous")}。
 * AutonomousLoop 此前无循环驱动级测试(prompt 渲染在 PromptInjectionTest),此处补最小闭环。
 * 取消用例:kernel 在步边界观察到取消后,引擎把它映射成取消结果,不产出成功收尾。
 */
class AutonomousLoopEngineStepBoundaryTest {

    private static final String STEP_ONE_OUTPUT = "正在分析问题";
    private static final String CANCELLED_ANSWER =
            "任务已取消。以下是取消前已完成的部分：\nStep 1: " + STEP_ONE_OUTPUT;

    @Test
    void autonomousLoopEmitsStepBoundaryPerIteration() throws Exception {
        Fixture f = new Fixture();
        // 第1步输出中间结果,第2步 read 任务 TASK_COMPLETE 直接完成
        when(f.executor.<String>executeChat(any(), anyString(), any(), anyBoolean(), any()))
                .thenReturn(f.textResult(STEP_ONE_OUTPUT), f.textResult("TASK_COMPLETE\n结果:X"));

        f.engine.execute(f.autonomousCtx(), (reason, ctx) -> "fallback");

        // 每步循环体包 beginStep step 边界(kind="autonomous",index 从 0 起)
        verify(f.lifecycleObserver, times(2)).beginStep(anyString(), anyInt(), eq("autonomous"));
    }

    @Test
    void autonomousLoopStopsAtTheNextStepBoundaryAfterTheUserCancels() throws Exception {
        Fixture f = new Fixture();
        f.cancelsDuringTheFirstModelCall();

        ChatExecutionResult result = f.engine.execute(f.autonomousCtx(), (reason, ctx) -> "fallback");

        // 在途调用不被打断;下一个步边界看到取消 → 不再调用模型
        verify(f.executor, times(1)).executeChat(any(), anyString(), any(), anyBoolean(), any());
        verify(f.lifecycleObserver, times(1)).beginStep(anyString(), anyInt(), eq("autonomous"));
        assertThat(RunCancelledSupport.isCancelled(result)).isTrue();
        assertThat(result.plan()).isEqualTo("RUN_CANCELLED: 用户取消(步边界)。");
        assertThat(result.modelEnabled()).isFalse();
        assertThat(result.action()).isEqualTo("Step 1: " + STEP_ONE_OUTPUT);
        assertThat(result.reflect()).isEqualTo(CANCELLED_ANSWER);
        // 用户填的原因已由控制端点写入 canonical;引擎在步边界只做幂等的再次断言
        verify(f.lifecycleObserver).cancelled(eq("req-1"), eq("用户取消(步边界)"), any(Instant.class));
    }

    @Test
    void autonomousStreamEndsAsCancelledWithoutCompletionTraces() throws Exception {
        Fixture f = new Fixture();
        f.cancelsDuringTheFirstModelCall();
        SseEmitter emitter = new SseEmitter();
        AgentEngine.OnStreamFailure fallbackHandler = mock(AgentEngine.OnStreamFailure.class);

        f.engine.stream(f.autonomousCtx(), emitter, "lock-1", new AtomicBoolean(),
                new AtomicReference<>(), fallbackHandler);

        ArgumentCaptor<String> stepNames = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> statuses = ArgumentCaptor.forClass(String.class);
        verify(f.sseEventBridge, atLeastOnce()).sendTrace(
                eq(emitter), any(ChatContext.class), stepNames.capture(), anyString(),
                statuses.capture(), anyString(), anyLong());
        int cancelledAt = stepNames.getAllValues().indexOf("已取消");
        assertThat(cancelledAt).isNotNegative();
        assertThat(statuses.getAllValues().get(cancelledAt)).isEqualTo("skipped");
        assertThat(stepNames.getAllValues()).doesNotContain("完成");
        verify(f.sseEventBridge, never()).sendTrace(
                eq(emitter), any(ChatContext.class), eq("自主循环"), eq("agent"), eq("success"),
                anyString(), anyLong());
        verify(f.sseEventBridge).sendAnswerChunks(emitter, CANCELLED_ANSWER);
        verify(f.chatResultPersister).persist(any(), eq(CANCELLED_ANSWER),
                argThat(RunCancelledSupport::isCancelled), eq(ChatPersistenceIntent.TERMINAL_RESULT));
        verify(f.lifecycleObserver).resultReturned(
                any(), argThat(RunCancelledSupport::isCancelled), anyString(), any(Instant.class));
        verify(f.chatGuardService).releaseSessionLock("sess-1", "lock-1");
        verify(f.sseEventBridge).completeEmitter(emitter);
        verifyNoInteractions(fallbackHandler);
    }

    private static final class Fixture {
        final ModelCallExecutor executor = mock(ModelCallExecutor.class);
        final ToolOrchestrator toolOrchestrator = mock(ToolOrchestrator.class);
        final ModelTransportGuardService guard = mock(ModelTransportGuardService.class);
        final RunLifecycleObserver lifecycleObserver = mock(RunLifecycleObserver.class);
        final SseEventBridge sseEventBridge = mock(SseEventBridge.class);
        final ChatGuardService chatGuardService = mock(ChatGuardService.class);
        final ChatResultPersister chatResultPersister = mock(ChatResultPersister.class);
        final RunControlHub hub = new RunControlHub();
        final AiProviderService.ActiveChatClient client = new AiProviderService.ActiveChatClient(
                "openai", "gpt-4o", "https://example.test", null, true, "");
        final AutonomousLoopEngine engine = new AutonomousLoopEngine(
                mock(AiProviderService.class),
                toolOrchestrator,
                guard,
                executor,
                mock(ConversationAdvisorSupport.class),
                new LedgerPromptSupport(false),
                mock(LocalExecutionSupport.class),
                mock(ChatResponsePolicyService.class),
                sseEventBridge,
                chatResultPersister,
                chatGuardService,
                lifecycleObserver,
                new AgentLoopKernel(executor, lifecycleObserver, null, hub),
                true,
                5
        );

        Fixture() {
            when(guard.isModelCallEnabled(client)).thenReturn(true);
            when(toolOrchestrator.selectAutonomousTools(any(), any(), any())).thenReturn(new Object[0]);
        }

        /** 第 1 步模型调用在途时用户取消;该调用照常返回中间结果。 */
        void cancelsDuringTheFirstModelCall() throws Exception {
            when(executor.<String>executeChat(any(), anyString(), any(), anyBoolean(), any()))
                    .thenAnswer(invocation -> {
                        hub.cancel("req-1", "方向跑偏了");
                        return textResult(STEP_ONE_OUTPUT);
                    });
        }

        ModelCallExecutor.ModelCallResult<String> textResult(String value) {
            return new ModelCallExecutor.ModelCallResult<>(value, client, List.of(), false);
        }

        ChatContext autonomousCtx() {
            AssembledContext assembled = new AssembledContext(
                    "sess-1", "test", "user-1", "请分析 X", "", "", "observe");
            return new ChatContext(
                    null, "test", "user-1", null,
                    "请分析 X", "请分析 X", "req-1", "system",
                    assembled, client,
                    "autonomous", "autonomous-paradigm", "agent", "general",
                    null, null, null, AgentParadigm.AUTONOMOUS_LOOP);
        }
    }
}
