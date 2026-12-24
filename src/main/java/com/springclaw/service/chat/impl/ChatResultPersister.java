package com.springclaw.service.chat.impl;

import com.springclaw.common.util.TextUtils;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.service.event.MessageEventReceipt;
import com.springclaw.service.event.MessageEventService;
import com.springclaw.service.event.MessageEventWrite;
import com.springclaw.service.memory.ShortTermMemoryWriter;
import com.springclaw.service.memory.evaluation.MemoryUsageTrace;
import com.springclaw.service.memory.evaluation.MemoryUsageTraceEvaluator;
import com.springclaw.service.memory.extraction.MemoryExtractionTrigger;
import com.springclaw.service.prompt.SoulPromptService;
import com.springclaw.service.session.AgentSessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 对话结果持久化组件，负责保存对话结果到会话、记忆和事件流。
 */
@Component
public class ChatResultPersister {

    private static final Logger log = LoggerFactory.getLogger(ChatResultPersister.class);

    private final AgentSessionService agentSessionService;
    private final MessageEventService messageEventService;
    private final SoulPromptService soulPromptService;
    private final ShortTermMemoryWriter shortTermMemoryWriter;
    private final MemoryExtractionTrigger memoryExtractionTrigger;
    private final MemoryUsageTraceEvaluator memoryUsageTraceEvaluator;
    private final RunLifecycleObserver lifecycleObserver;
    /**
     * 写侧双轨收口开关(spec 2026-08-18-message-event-chat-write-closure §3.5):
     * true(默认)=USER/ASSISTANT CHAT 行双写 message_event;false=停写,canonical
     * 事件日志成为对话语义唯一事实源。SYSTEM/TRACE/TOOL/审计/TASK 行不受影响。
     * 翻转前置条件见 spec §3.6。
     */
    private final boolean messageEventChatWriteEnabled;
    private final com.springclaw.runtime.control.RunControlHub runControlHub;

    public ChatResultPersister(AgentSessionService agentSessionService,
                               MessageEventService messageEventService,
                               SoulPromptService soulPromptService,
                               ShortTermMemoryWriter shortTermMemoryWriter) {
        this(agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, null, null, null);
    }

    public ChatResultPersister(AgentSessionService agentSessionService,
                               MessageEventService messageEventService,
                               SoulPromptService soulPromptService,
                               ShortTermMemoryWriter shortTermMemoryWriter,
                               MemoryExtractionTrigger memoryExtractionTrigger) {
        this(agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger, null, null);
    }

    public ChatResultPersister(AgentSessionService agentSessionService,
                               MessageEventService messageEventService,
                               SoulPromptService soulPromptService,
                               ShortTermMemoryWriter shortTermMemoryWriter,
                               MemoryExtractionTrigger memoryExtractionTrigger,
                               MemoryUsageTraceEvaluator memoryUsageTraceEvaluator) {
        this(agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger, memoryUsageTraceEvaluator, null);
    }

    public ChatResultPersister(AgentSessionService agentSessionService,
                               MessageEventService messageEventService,
                               SoulPromptService soulPromptService,
                               ShortTermMemoryWriter shortTermMemoryWriter,
                               MemoryExtractionTrigger memoryExtractionTrigger,
                               MemoryUsageTraceEvaluator memoryUsageTraceEvaluator,
                               RunLifecycleObserver lifecycleObserver) {
        this(agentSessionService, messageEventService, soulPromptService,
                shortTermMemoryWriter, memoryExtractionTrigger, memoryUsageTraceEvaluator,
                lifecycleObserver, null, true);
    }

    @Autowired
    public ChatResultPersister(AgentSessionService agentSessionService,
                               MessageEventService messageEventService,
                               SoulPromptService soulPromptService,
                               ShortTermMemoryWriter shortTermMemoryWriter,
                               MemoryExtractionTrigger memoryExtractionTrigger,
                               MemoryUsageTraceEvaluator memoryUsageTraceEvaluator,
                               RunLifecycleObserver lifecycleObserver,
                               com.springclaw.runtime.control.RunControlHub runControlHub,
                               @org.springframework.beans.factory.annotation.Value(
                                       "${springclaw.runtime.message-event-chat-write-enabled:true}")
                               boolean messageEventChatWriteEnabled) {
        this.agentSessionService = agentSessionService;
        this.messageEventService = messageEventService;
        this.soulPromptService = soulPromptService;
        this.shortTermMemoryWriter = shortTermMemoryWriter;
        this.memoryExtractionTrigger = memoryExtractionTrigger;
        this.memoryUsageTraceEvaluator = memoryUsageTraceEvaluator;
        this.lifecycleObserver = lifecycleObserver;
        this.runControlHub = runControlHub;
        this.messageEventChatWriteEnabled = messageEventChatWriteEnabled;
    }

    public void persist(ChatContext context,
                        String assistantMessage,
                        ChatExecutionResult executionResult,
                        ChatPersistenceIntent intent) {
        // run 离开执行态(终态或挂起):取消标记/转向队列/流钩子使命完成,清理防泄漏。
        // 挂起后取消走 canonical 状态(作废授权单),不再依赖 Hub 条目。
        if (runControlHub != null) {
            runControlHub.clear(context.requestId());
        }
        if (intent == ChatPersistenceIntent.CONFIRMATION_SUSPENSION) {
            persistSuspension(context, assistantMessage, executionResult);
            return;
        }
        persistTerminal(context, assistantMessage, executionResult);
    }

    private void persistTerminal(ChatContext context,
                                 String assistantMessage,
                                 ChatExecutionResult executionResult) {
        String sessionKey = context.session().getSessionKey();
        String channel = context.channel();
        String userId = context.userId();
        String requestId = context.requestId();
        agentSessionService.persistConversation(
                context.session(),
                context.effectiveUserMessage(),
                assistantMessage,
                soulPromptService.soulVersion()
        );
        String assistantForMemory = normalizeAssistantForMemory(assistantMessage);
        String assistantEventContent = "[REFLECT] " + TextUtils.truncate(assistantForMemory, 1600);
        // 对话语义:最终答案进 canonical 事件日志(双轨写:message_event 照写;
        // spec 2026-08-17-canonical-conversation-history §3.1)
        if (lifecycleObserver != null) {
            lifecycleObserver.assistantAnswer(requestId, assistantForMemory,
                    "FINAL", java.time.Instant.now());
        }
        MessageEventReceipt userReceipt = null;
        MessageEventReceipt assistantReceipt = null;
        if (messageEventChatWriteEnabled) {
            userReceipt = messageEventService.append(new MessageEventWrite(
                    "chat:" + requestId + ":user", sessionKey, channel, userId,
                    "USER", "CHAT", context.effectiveUserMessage(), requestId));
            assistantReceipt = messageEventService.append(new MessageEventWrite(
                    "chat:" + requestId + ":assistant:terminal", sessionKey, channel, userId,
                    "ASSISTANT", "CHAT",
                    assistantEventContent,
                    requestId));
        }
        // 开关关闭时 receipt 为 null,shadow 写既有 null 守卫自然跳过
        // (Redis 短期层由 MemoryCoordinator canonical 对账维持温度)
        shadowTerminal(context, userReceipt, context.effectiveUserMessage(), assistantReceipt, assistantEventContent);
        messageEventService.recordSingle(
                sessionKey, channel, userId, "SYSTEM", "OPAR",
                "ROUTING=mode=%s, role=%s, reason=%s".formatted(
                        context.executionMode(),
                        context.roleCode(),
                        TextUtils.truncate(context.routingReason(), 300)
                ),
                requestId
        );
        messageEventService.recordSingle(
                sessionKey, channel, userId, "SYSTEM", "OPAR",
                "PLAN=" + TextUtils.truncate(executionResult.plan(), 1200),
                requestId
        );
        messageEventService.recordSingle(
                sessionKey, channel, userId, "SYSTEM", "OPAR",
                "ACT=" + TextUtils.truncate(executionResult.action(), 1200),
                requestId
        );
        recordMemoryUsageTrace(context, assistantForMemory);
        triggerMemoryExtraction(requestId, userId);
    }

    private void persistSuspension(ChatContext context,
                                   String assistantMessage,
                                   ChatExecutionResult executionResult) {
        String sessionKey = context.session().getSessionKey();
        String channel = context.channel();
        String userId = context.userId();
        String requestId = context.requestId();
        // 挂起：更新用户消息与会话状态，保留 lastAssistantMessage，不写语义记忆，
        // 不写终端 assistant 事件。
        agentSessionService.persistUserMessage(
                context.session(),
                context.effectiveUserMessage(),
                soulPromptService.soulVersion()
        );
        // 对话语义:挂起提示语也进 canonical 事件日志(answerKind=SUSPENDED)——
        // 消除"挂起 run 只有 USER 没有 ASSISTANT"的双源不对称
        // (spec 2026-08-18-message-event-chat-write-closure §3.1)
        if (lifecycleObserver != null) {
            lifecycleObserver.assistantAnswer(requestId, assistantMessage,
                    "SUSPENDED", java.time.Instant.now());
        }
        MessageEventReceipt userReceipt = null;
        if (messageEventChatWriteEnabled) {
            userReceipt = messageEventService.append(new MessageEventWrite(
                    "chat:" + requestId + ":user", sessionKey, channel, userId,
                    "USER", "CHAT", context.effectiveUserMessage(), requestId));
            messageEventService.append(new MessageEventWrite(
                    "chat:" + requestId + ":suspension", sessionKey, channel, userId,
                    "ASSISTANT", "CHAT",
                    TextUtils.truncate(assistantMessage, 1600),
                    requestId));
        }
        shadowSuspension(context, userReceipt, context.effectiveUserMessage());
    }

    private void shadowTerminal(ChatContext context,
                                MessageEventReceipt userReceipt,
                                String userContent,
                                MessageEventReceipt assistantReceipt,
                                String assistantContent) {
        if (shortTermMemoryWriter == null || userReceipt == null || assistantReceipt == null) {
            return;
        }
        try {
            shortTermMemoryWriter.appendTerminal(
                    context, userReceipt, userContent, assistantReceipt, assistantContent);
        } catch (Exception ex) {
            log.warn("短期记忆 terminal shadow 写入失败，继续使用 MySQL 恢复源。requestId={}, reason={}",
                    context.requestId(), ex.getMessage());
        }
    }

    private void shadowSuspension(ChatContext context,
                                  MessageEventReceipt userReceipt,
                                  String userContent) {
        if (shortTermMemoryWriter == null || userReceipt == null) {
            return;
        }
        try {
            shortTermMemoryWriter.appendSuspension(context, userReceipt, userContent);
        } catch (Exception ex) {
            log.warn("短期记忆 suspension shadow 写入失败，继续使用 MySQL 恢复源。requestId={}, reason={}",
                    context.requestId(), ex.getMessage());
        }
    }

    private String normalizeAssistantForMemory(String answer) {
        if (!StringUtils.hasText(answer)) {
            return "";
        }
        if (answer.startsWith("当前已进入降级模式")) {
            return "系统处于降级模式，返回了兜底响应。";
        }
        return answer;
    }

    private void triggerMemoryExtraction(String requestId, String userId) {
        if (memoryExtractionTrigger == null) {
            return;
        }
        try {
            memoryExtractionTrigger.afterTerminalPersistence(requestId, userId);
        } catch (RuntimeException ex) {
            log.warn("终态记忆抽取触发失败，忽略。requestId={}, reason={}",
                    requestId, ex.getMessage());
        }
    }

    private void recordMemoryUsageTrace(ChatContext context, String assistantForMemory) {
        if (memoryUsageTraceEvaluator == null || context.contextSnapshot() == null) {
            return;
        }
        try {
            MemoryUsageTrace trace = memoryUsageTraceEvaluator.evaluate(
                    context.contextSnapshot().memoryFrame(),
                    assistantForMemory
            );
            messageEventService.recordSingle(
                    context.session().getSessionKey(),
                    context.channel(),
                    context.userId(),
                    "SYSTEM",
                    "OPAR",
                    TextUtils.truncate(renderMemoryUsageTrace(trace), 1200),
                    context.requestId()
            );
        } catch (RuntimeException ex) {
            log.warn("记忆使用 trace 记录失败，忽略。requestId={}, reason={}",
                    context.requestId(), ex.getMessage());
        }
    }

    private static String renderMemoryUsageTrace(MemoryUsageTrace trace) {
        return "MEMORY_USAGE=memoryInjected=%s, memoryReferencedInAnswer=%s, kind=%s, judgedBy=%s, refs=%s"
                .formatted(
                        trace.memoryInjected(),
                        trace.memoryReferencedInAnswer(),
                        trace.memoryReferenceKind(),
                        trace.memoryUseJudgedBy(),
                        trace.referencedSourceIds()
                );
    }

}
