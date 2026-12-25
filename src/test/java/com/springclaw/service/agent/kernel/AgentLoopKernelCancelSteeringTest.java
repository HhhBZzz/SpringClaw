package com.springclaw.service.agent.kernel;

import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.control.RunControlHub;
import com.springclaw.service.chat.impl.ChatContext;
import com.springclaw.service.chat.impl.ModelCallExecutor;
import com.springclaw.service.context.TokenMeter;
import com.springclaw.service.context.ledger.RunMessageLedger;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * kernel 步前取消短路 + steering 入账(spec 2026-11-09-run-cancellation-and-steering §3.3)。
 */
class AgentLoopKernelCancelSteeringTest {

    private static final String RUN_ID = "rid-cancel";

    private final ModelCallExecutor executor = mock(ModelCallExecutor.class);
    private final RunLifecycleObserver observer = mock(RunLifecycleObserver.class);
    private final RunControlHub hub = new RunControlHub();

    private ChatContext chatContext(RunMessageLedger ledger) {
        return new ChatContext(
                null, null, null, null, null, null, RUN_ID, null,
                null, null, null, null, null, null, null, null, null, null, ledger
        );
    }

    private AgentLoopKernel kernelWithHub() {
        return new AgentLoopKernel(executor, observer, null, hub);
    }

    /** 每步 nextStep 开头回调 stepIndex(用于在循环进行中注入 steering/取消)。 */
    private LoopSpec<List<String>, String> spec(IntConsumer onStepStart, int failAtStep) {
        return new LoopSpec<>() {
            @Override public int maxSteps() { return 3; }
            @Override public String stepKind() { return "test"; }
            @Override public List<String> initState(ChatContext ctx) { return new ArrayList<>(); }
            @Override public List<String> nextStep(LoopContext ctx, List<String> s, int i) {
                onStepStart.accept(i);
                if (i == failAtStep) {
                    throw new IllegalStateException("model call failed at step " + i);
                }
                s.add("step-" + i);
                return s;
            }
            @Override public KernelResult<String> evaluate(List<String> s, int i) {
                return KernelResult.continuing(new ModelCallExecutor.ModelCallResult<>(
                        s.get(s.size() - 1), null, List.of(), false));
            }
            @Override public String composeAnswer(ChatContext ctx, List<String> s,
                                                  List<KernelResult<String>> steps) {
                return String.join("|", s);
            }
        };
    }

    @Test
    void preCancelledRunShortCircuitsBeforeAnyStep() {
        hub.cancel(RUN_ID, "跑偏了");

        AgentLoopKernel.LoopOutcome<String> outcome = kernelWithHub().runLoop(
                spec(i -> { }, -1), new LoopContext(chatContext(null), kernelWithHub()));

        assertThat(outcome.cancelled()).isTrue();
        assertThat(outcome.endReason()).isEqualTo("CANCELLED");
        assertThat(outcome.steps()).isEmpty();
        verify(observer, never()).beginStep(anyString(), anyInt(), anyString());
    }

    @Test
    void steeringQueuedMidLoopEntersLedgerAtNextStepBoundary() {
        RunMessageLedger ledger = new RunMessageLedger(RUN_ID, new TokenMeter());
        AtomicBoolean steerableDuringLoop = new AtomicBoolean();
        AgentLoopKernel kernel = kernelWithHub();

        AgentLoopKernel.LoopOutcome<String> outcome = kernel.runLoop(
                spec(i -> {
                    if (i == 0) {
                        steerableDuringLoop.set(hub.acceptsSteering(RUN_ID));
                        hub.steer(RUN_ID, "只改 README,别动别的");
                    }
                }, -1),
                new LoopContext(chatContext(ledger), kernel));

        assertThat(steerableDuringLoop).isTrue();
        assertThat(hub.acceptsSteering(RUN_ID)).isFalse();
        assertThat(outcome.cancelled()).isFalse();
        assertThat(outcome.steps()).hasSize(3);
        assertThat(ledger.view().get(0).getText()).isEqualTo("[用户补充] 只改 README,别动别的");
        verify(observer).steeringApplied(eq(RUN_ID), eq(List.of("只改 README,别动别的")), any(Instant.class));
        verify(observer, never()).steeringDropped(anyString(), anyList(), anyString(), any());
    }

    @Test
    void steeringIsNotOpenedOnLegacyPathSoMessagesAreRejectedUpfront() {
        // legacy 文本路径没有账本可入:循环期间不开放受理,入队直接被拒(端点据此返回 40075)
        AtomicBoolean steerableDuringLoop = new AtomicBoolean(true);
        AtomicBoolean accepted = new AtomicBoolean(true);
        AgentLoopKernel kernel = kernelWithHub();

        kernel.runLoop(
                spec(i -> {
                    if (i == 0) {
                        steerableDuringLoop.set(hub.acceptsSteering(RUN_ID));
                        accepted.set(hub.steer(RUN_ID, "补充"));
                    }
                }, -1),
                new LoopContext(chatContext(null), kernel));

        assertThat(steerableDuringLoop).isFalse();
        assertThat(accepted).isFalse();
        verify(observer, never()).steeringApplied(anyString(), anyList(), any());
        verify(observer, never()).steeringDropped(anyString(), anyList(), anyString(), any());
    }

    @Test
    void steeringArrivingAfterTheLastStepBoundaryIsRecordedAsDropped() {
        AgentLoopKernel kernel = kernelWithHub();

        AgentLoopKernel.LoopOutcome<String> outcome = kernel.runLoop(
                spec(i -> {
                    if (i == 2) {
                        hub.steer(RUN_ID, "太晚了");
                    }
                }, -1),
                new LoopContext(chatContext(new RunMessageLedger(RUN_ID, new TokenMeter())), kernel));

        assertThat(outcome.endReason()).isEqualTo("MAX_STEPS_REACHED");
        verify(observer, never()).steeringApplied(anyString(), anyList(), any());
        verify(observer).steeringDropped(eq(RUN_ID), eq(List.of("太晚了")), eq("loop_exited"), any());
    }

    @Test
    void steeringQueuedThenCancelledIsRecordedAsDroppedNotApplied() {
        AgentLoopKernel kernel = kernelWithHub();

        AgentLoopKernel.LoopOutcome<String> outcome = kernel.runLoop(
                spec(i -> {
                    if (i == 0) {
                        hub.steer(RUN_ID, "先别动手");
                        hub.cancel(RUN_ID, "跑偏了");
                    }
                }, -1),
                new LoopContext(chatContext(new RunMessageLedger(RUN_ID, new TokenMeter())), kernel));

        // 步 0 期间排队又取消:下一个步边界先看到取消,已受理的 steering 不会被应用
        assertThat(outcome.cancelled()).isTrue();
        assertThat(outcome.steps()).hasSize(1);
        verify(observer, never()).steeringApplied(anyString(), anyList(), any());
        verify(observer).steeringDropped(eq(RUN_ID), eq(List.of("先别动手")), eq("run_cancelled"), any());
    }

    @Test
    void loopFailureStillClosesSteeringAndRecordsLeftover() {
        AgentLoopKernel kernel = kernelWithHub();

        assertThatThrownBy(() -> kernel.runLoop(
                spec(i -> hub.steer(RUN_ID, "补充"), 0),
                new LoopContext(chatContext(new RunMessageLedger(RUN_ID, new TokenMeter())), kernel)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("model call failed");

        assertThat(hub.acceptsSteering(RUN_ID)).isFalse();
        verify(observer).steeringDropped(eq(RUN_ID), eq(List.of("补充")), eq("loop_exited"), any());
    }

    @Test
    void uncancelledRunWithoutHubRunsToMaxSteps() {
        when(observer.beginStep(anyString(), anyInt(), anyString())).thenReturn(null);
        AgentLoopKernel kernel = new AgentLoopKernel(executor, observer);

        AgentLoopKernel.LoopOutcome<String> outcome = kernel.runLoop(
                spec(i -> { }, -1), new LoopContext(chatContext(null), kernel));

        assertThat(outcome.cancelled()).isFalse();
        assertThat(outcome.endReason()).isEqualTo("MAX_STEPS_REACHED");
        verify(observer, never()).steeringApplied(anyString(), anyList(), any());
        verify(observer, never()).steeringDropped(anyString(), anyList(), anyString(), any());
    }
}
