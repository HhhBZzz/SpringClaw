package com.springclaw.service.chat.impl;

import com.springclaw.domain.entity.AgentSession;
import com.springclaw.runtime.contract.ContextSnapshot;
import com.springclaw.runtime.memory.contract.MemoryFrame;
import com.springclaw.runtime.memory.contract.MemoryFrameItem;
import com.springclaw.runtime.memory.contract.MemoryFrameLayer;
import com.springclaw.runtime.memory.contract.MemoryFrameOmission;
import com.springclaw.runtime.memory.contract.MemoryFrameSourceKind;
import com.springclaw.runtime.memory.contract.MemoryScope;
import com.springclaw.runtime.memory.contract.MemoryScopeType;
import com.springclaw.runtime.memory.contract.MemoryType;
import com.springclaw.service.event.MessageEventReceipt;
import com.springclaw.service.event.MessageEventService;
import com.springclaw.service.event.MessageEventWrite;
import com.springclaw.service.memory.ShortTermMemoryWriter;
import com.springclaw.service.memory.evaluation.MemoryUsageTraceEvaluator;
import com.springclaw.service.memory.extraction.MemoryExtractionTrigger;
import com.springclaw.service.prompt.SoulPromptService;
import com.springclaw.service.session.AgentSessionService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3A1 Task 5：ChatResultPersister 按 intent 区分终端写与挂起写。
 *
 * 守住不变量：
 *   - TERMINAL_RESULT：写 user/assistant 消息、事件流和 Redis short-term shadow；
 *   - CONFIRMATION_SUSPENSION：只写 user 消息 + chat:&lt;runId&gt;:user 事件，
 *     不写终端 assistant 事件。
 */
class ChatResultPersisterTest {

    private final AgentSessionService agentSessionService = mock(AgentSessionService.class);
    private final MessageEventService messageEventService = mock(MessageEventService.class);
    private final SoulPromptService soulPromptService = mock(SoulPromptService.class);
    private final ShortTermMemoryWriter shortTermMemoryWriter =
            mock(ShortTermMemoryWriter.class);
    private final MemoryExtractionTrigger memoryExtractionTrigger =
            mock(MemoryExtractionTrigger.class);

    private ChatResultPersister persister() {
        when(soulPromptService.soulVersion()).thenReturn("v1");
        return new ChatResultPersister(
                agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter);
    }

    private ChatResultPersister persisterWithExtractionTrigger() {
        when(soulPromptService.soulVersion()).thenReturn("v1");
        return new ChatResultPersister(
                agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger);
    }

    private ChatResultPersister persisterWithUsageTrace() {
        when(soulPromptService.soulVersion()).thenReturn("v1");
        return new ChatResultPersister(
                agentSessionService,
                messageEventService,
                soulPromptService,
                shortTermMemoryWriter,
                memoryExtractionTrigger,
                new MemoryUsageTraceEvaluator()
        );
    }

    private static ChatContext context() {
        return context(null);
    }

    private static ChatContext context(ContextSnapshot snapshot) {
        AgentSession session = new AgentSession();
        session.setSessionKey("s1");
        session.setUserId("u1");
        session.setChannel("api");
        return new ChatContext(
                session, "api", "u1", "USER", "你好", "你好", "req-1", "system",
                null, null, "simplified", "默认", "agent", "general", null, null,
                snapshot, null);
    }

    @Test
    void terminalResultDoesNotWriteDirectSemanticTurnMemory() {
        ChatResultPersister persister = persister();
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "PLAN", "ACT", "answer", true);

        persister.persist(context, "answer", result, ChatPersistenceIntent.TERMINAL_RESULT);

        verify(agentSessionService).persistConversation(
                eq(context.session()), eq("你好"), eq("answer"), eq("v1"));
    }

    @Test
    void terminalResultEmitsCanonicalAssistantAnswerAlongsideMessageEvents() {
        // spec 2026-08-17-canonical-conversation-history §3.1:双轨写——
        // 终端持久化时最终答案同时进 canonical 事件日志(observer 可选,null 时跳过)。
        com.springclaw.runtime.bridge.RunLifecycleObserver observer =
                mock(com.springclaw.runtime.bridge.RunLifecycleObserver.class);
        ChatResultPersister persister = new ChatResultPersister(
                agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger,
                new MemoryUsageTraceEvaluator(), observer);
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "PLAN", "ACT", "answer", true);

        persister.persist(context, "answer", result, ChatPersistenceIntent.TERMINAL_RESULT);

        verify(observer).assistantAnswer(
                eq("req-1"), eq("answer"), eq("FINAL"), any());
    }

    @Test
    void terminalResultShadowWritesUserAndAssistantWithStableReceipts() {
        ChatResultPersister persister = persister();
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "PLAN", "ACT", "answer", true);
        MessageEventReceipt userReceipt = new MessageEventReceipt(
                10L, "chat:req-1:user", Instant.parse("2026-06-23T00:00:00Z"));
        MessageEventReceipt assistantReceipt = new MessageEventReceipt(
                11L, "chat:req-1:assistant:terminal", Instant.parse("2026-06-23T00:00:01Z"));
        when(messageEventService.append(argThat((MessageEventWrite write) ->
                write != null && write.eventKey().endsWith(":user")))).thenReturn(userReceipt);
        when(messageEventService.append(argThat((MessageEventWrite write) ->
                write != null && write.eventKey().endsWith(":assistant:terminal")))).thenReturn(assistantReceipt);

        persister.persist(context, "answer", result, ChatPersistenceIntent.TERMINAL_RESULT);

        verify(shortTermMemoryWriter).appendTerminal(
                context, userReceipt, "你好", assistantReceipt, "[REFLECT] answer");
    }

    @Test
    void terminalResultDoesNotFailWhenShadowWriteFails() {
        ChatResultPersister persister = persister();
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "PLAN", "ACT", "answer", true);
        MessageEventReceipt userReceipt = new MessageEventReceipt(
                10L, "chat:req-1:user", Instant.parse("2026-06-23T00:00:00Z"));
        MessageEventReceipt assistantReceipt = new MessageEventReceipt(
                11L, "chat:req-1:assistant:terminal", Instant.parse("2026-06-23T00:00:01Z"));
        when(messageEventService.append(argThat((MessageEventWrite write) ->
                write != null && write.eventKey().endsWith(":user")))).thenReturn(userReceipt);
        when(messageEventService.append(argThat((MessageEventWrite write) ->
                write != null && write.eventKey().endsWith(":assistant:terminal")))).thenReturn(assistantReceipt);
        doThrow(new IllegalStateException("redis down"))
                .when(shortTermMemoryWriter)
                .appendTerminal(context, userReceipt, "你好", assistantReceipt, "answer");

        persister.persist(context, "answer", result, ChatPersistenceIntent.TERMINAL_RESULT);

        verify(agentSessionService).persistConversation(
                eq(context.session()), eq("你好"), eq("answer"), eq("v1"));
    }

    @Test
    void terminalResultQueuesMemoryExtractionAfterTerminalEventsArePersisted() {
        ChatResultPersister persister = persisterWithExtractionTrigger();
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "PLAN", "ACT", "answer", true);

        persister.persist(context, "answer", result, ChatPersistenceIntent.TERMINAL_RESULT);

        verify(memoryExtractionTrigger).afterTerminalPersistence(
                context.requestId(),
                context.userId()
        );
    }

    @Test
    void terminalResultRecordsMemoryUsageTraceWhenSnapshotIsAvailable() {
        ChatResultPersister persister = persisterWithUsageTrace();
        ChatContext context = context(snapshotWithSemanticMemory());
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "PLAN", "ACT", "answer", true);

        persister.persist(
                context,
                "我会用中文简短同步进展。",
                result,
                ChatPersistenceIntent.TERMINAL_RESULT
        );

        verify(messageEventService).recordSingle(
                eq("s1"),
                eq("api"),
                eq("u1"),
                eq("SYSTEM"),
                eq("OPAR"),
                argThat(content -> content != null
                        && content.contains("MEMORY_USAGE=")
                        && content.contains("memoryInjected=true")
                        && content.contains("memoryReferencedInAnswer=true")
                        && content.contains("kind=PARAPHRASE")),
                eq("req-1")
        );
    }

    @Test
    void confirmationSuspensionDoesNotWriteAssistantSemanticMemory() {
        ChatResultPersister persister = persister();
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "ACTION_REQUIRED", "reason", "请确认", false);

        persister.persist(
                context, "请确认", result, ChatPersistenceIntent.CONFIRMATION_SUSPENSION);

        verify(agentSessionService).persistUserMessage(
                eq(context.session()), eq(context.effectiveUserMessage()), anyString());
        verify(messageEventService).append(argThat((MessageEventWrite write) ->
                write.eventKey().equals("chat:" + context.requestId() + ":user")
                        && context.effectiveUserMessage().equals(write.content())));
        // suspension legacy 行内容钉住: 原文(截断 1600 内),无 [REFLECT] 前缀——
        // 与 canonical SUSPENDED 载荷(answer=原文)的对账基准
        verify(messageEventService).append(argThat((MessageEventWrite write) ->
                write.eventKey().equals("chat:" + context.requestId() + ":suspension")
                        && "请确认".equals(write.content())));
        verify(memoryExtractionTrigger, never()).afterTerminalPersistence(anyString(), anyString());
    }

    @Test
    void confirmationSuspensionEmitsCanonicalSuspendedAnswer() {
        // T5a(spec 2026-08-18 §3.1):挂起提示语也进 canonical 事件日志,
        // 消除"挂起 run 只有 USER 没有 ASSISTANT"的双源不对称。
        com.springclaw.runtime.bridge.RunLifecycleObserver observer =
                mock(com.springclaw.runtime.bridge.RunLifecycleObserver.class);
        ChatResultPersister persister = new ChatResultPersister(
                agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger,
                new MemoryUsageTraceEvaluator(), observer);
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "ACTION_REQUIRED", "reason", "请确认", false);

        persister.persist(
                context, "请确认", result, ChatPersistenceIntent.CONFIRMATION_SUSPENSION);

        verify(observer).assistantAnswer(
                eq("req-1"), eq("请确认"), eq("SUSPENDED"), any());
    }

    @Test
    void terminalResultSkipsChatRowWritesWhenWriteClosureDisabled() {
        // T5e(spec 2026-08-18 §3.5): write-enabled=false → 停写 USER/ASSISTANT CHAT 行,
        // canonical 发射与 SYSTEM 诊断行不受影响,shadow 写随 receipt 为空自然跳过
        com.springclaw.runtime.bridge.RunLifecycleObserver observer =
                mock(com.springclaw.runtime.bridge.RunLifecycleObserver.class);
        when(soulPromptService.soulVersion()).thenReturn("v1");
        ChatResultPersister persister = new ChatResultPersister(
                agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger,
                new MemoryUsageTraceEvaluator(), observer, null, false);
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "PLAN", "ACT", "answer", true);

        persister.persist(context, "answer", result, ChatPersistenceIntent.TERMINAL_RESULT);

        verify(messageEventService, never()).append(any());
        verify(observer).assistantAnswer(eq("req-1"), eq("answer"), eq("FINAL"), any());
        verify(messageEventService, org.mockito.Mockito.times(3)).recordSingle(
                eq("s1"), eq("api"), eq("u1"), eq("SYSTEM"), eq("OPAR"), anyString(), eq("req-1"));
        verify(shortTermMemoryWriter, never()).appendTerminal(
                any(), any(), anyString(), any(), anyString());
        verify(agentSessionService).persistConversation(
                eq(context.session()), eq("你好"), eq("answer"), eq("v1"));
    }

    @Test
    void suspensionSkipsChatRowWritesWhenWriteClosureDisabled() {
        com.springclaw.runtime.bridge.RunLifecycleObserver observer =
                mock(com.springclaw.runtime.bridge.RunLifecycleObserver.class);
        when(soulPromptService.soulVersion()).thenReturn("v1");
        ChatResultPersister persister = new ChatResultPersister(
                agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger,
                new MemoryUsageTraceEvaluator(), observer, null, false);
        ChatContext context = context();
        ChatExecutionResult result = new ChatExecutionResult(
                "observe", "ACTION_REQUIRED", "reason", "请确认", false);

        persister.persist(
                context, "请确认", result, ChatPersistenceIntent.CONFIRMATION_SUSPENSION);

        verify(messageEventService, never()).append(any());
        verify(observer).assistantAnswer(eq("req-1"), eq("请确认"), eq("SUSPENDED"), any());
        verify(shortTermMemoryWriter, never()).appendSuspension(any(), any(), anyString());
        verify(agentSessionService).persistUserMessage(
                eq(context.session()), eq("你好"), anyString());
    }

    @Test
    void persistClearsRunControlSignalsOnTerminalAndSuspension() {
        when(soulPromptService.soulVersion()).thenReturn("v1");
        com.springclaw.runtime.control.RunControlHub hub = new com.springclaw.runtime.control.RunControlHub();
        ChatResultPersister persister = new ChatResultPersister(
                agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger,
                new MemoryUsageTraceEvaluator(), null, hub, true);
        ChatContext context = context();

        hub.cancel("req-1", "x");
        hub.openSteering("req-1");
        hub.steer("req-1", "late");
        persister.persist(context, "answer",
                new ChatExecutionResult("observe", "PLAN", "ACT", "answer", true),
                ChatPersistenceIntent.TERMINAL_RESULT);
        assertThat(hub.activeCount()).isZero();

        hub.cancel("req-1", "x");
        persister.persist(context, "请确认",
                new ChatExecutionResult("observe", "ACTION_REQUIRED", "reason", "请确认", false),
                ChatPersistenceIntent.CONFIRMATION_SUSPENSION);
        assertThat(hub.activeCount()).isZero();
    }

    private static ContextSnapshot snapshotWithSemanticMemory() {
        MemoryScope scope = MemoryScope.user("api", "s1", "u1");
        MemoryFrame frame = new MemoryFrame(
                "req-1",
                scope,
                List.of(),
                List.of(),
                List.of(),
                List.of(new MemoryFrameItem(
                        "pref-1",
                        MemoryFrameSourceKind.MEMORY_RECORD,
                        MemoryFrameLayer.SEMANTIC_FACT,
                        "pref-1",
                        "pref-1:v1",
                        MemoryType.SEMANTIC,
                        MemoryScopeType.USER,
                        "u1",
                        "User prefers short Chinese summaries.",
                        "pref-hash",
                        List.of("message_event:req-0:user"),
                        0.9,
                        0.9,
                        0.9,
                        1,
                        Instant.parse("2026-06-29T00:00:00Z")
                )),
                List.of(),
                List.of(),
                Map.of("schema", "test"),
                List.<MemoryFrameOmission>of(),
                Instant.parse("2026-06-29T00:00:00Z"),
                "frame-hash"
        );
        return new ContextSnapshot(
                "req-1",
                "s1",
                "u1",
                "api",
                "u1",
                "USER",
                "你好",
                "你好",
                "system",
                "",
                List.of(),
                List.of("User prefers short Chinese summaries."),
                List.of(),
                List.of(),
                Map.of(),
                Map.of("schema", "test"),
                frame,
                Instant.parse("2026-06-29T00:00:00Z"),
                "snapshot-hash"
        );
    }
}
