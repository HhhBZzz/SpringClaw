package com.springclaw.service.chat.impl;

import com.springclaw.common.util.TextUtils;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;

/**
 * 取消的统一映射(spec 2026-11-09-run-cancellation-and-steering §3.4):状态迁移(幂等)
 * + 取消结果构造 + 收尾 trace。引擎分发前的检查与 kernel 步边界的检查命中后走同一条
 * 收尾路径——persist / 会话锁 / SSE 由调用方原有收尾代码完成。
 */
final class RunCancelledSupport {

    private static final String CANCELLED_PLAN_PREFIX = "RUN_CANCELLED";
    private static final String CANCELLED_TRACE_DETAIL = "任务已被用户取消,保留取消前已完成的部分。";

    private RunCancelledSupport() {
    }

    /** @param stage 取消被观察到的位置(执行前 / 步边界 / 回答整理前),进入 PLAN trace */
    static ChatExecutionResult cancelledResult(RunLifecycleObserver observer,
                                               ChatContext ctx,
                                               String stage,
                                               String progressSummary) {
        return cancelledResult(observer, ctx, stage, progressSummary, null);
    }

    /**
     * @param cancelReason 控制端点受理的取消原因(未起跑的 run 尚未迁移,原因要在这里补上);
     *                     缺席时用「用户取消(stage)」
     */
    static ChatExecutionResult cancelledResult(RunLifecycleObserver observer,
                                               ChatContext ctx,
                                               String stage,
                                               String progressSummary,
                                               String cancelReason) {
        String reason = TextUtils.safe(cancelReason).isBlank()
                ? "用户取消(" + stage + ")" : cancelReason.strip();
        String plan = CANCELLED_PLAN_PREFIX + ": 用户取消(" + stage + ")。";
        if (observer != null && ctx != null && ctx.requestId() != null) {
            // 幂等:控制端点已迁移过 → 此处静默 false
            observer.cancelled(ctx.requestId(), reason, Instant.now());
        }
        String summary = progressSummary == null || progressSummary.isBlank()
                ? "（尚无已执行步骤）" : progressSummary;
        return new ChatExecutionResult(
                ctx == null || ctx.assembled() == null ? "" : ctx.assembled().observePrompt(),
                plan,
                summary,
                "任务已取消。以下是取消前已完成的部分：\n" + summary,
                false
        );
    }

    static boolean isCancelled(ChatExecutionResult result) {
        return result != null
                && TextUtils.safe(result.plan()).startsWith(CANCELLED_PLAN_PREFIX + ":");
    }

    /**
     * run 结束的收尾 trace。已取消时只发「已取消 / skipped」,不发引擎 success。
     * status 复用 skipped:前端只把 started/success/failed/skipped 识别为已知状态。
     */
    static void sendCompletionTraces(SseEventBridge sseEventBridge,
                                     SseEmitter emitter,
                                     ChatContext ctx,
                                     ChatExecutionResult result,
                                     String engineStep,
                                     String engineType,
                                     String engineSuccessDetail) {
        if (isCancelled(result)) {
            sendCancelledTrace(sseEventBridge, emitter, ctx);
            return;
        }
        sseEventBridge.sendTrace(emitter, ctx, engineStep, engineType, "success",
                engineSuccessDetail, 0L);
        sseEventBridge.sendTrace(emitter, ctx, "完成", "final", "success",
                "已生成最终回答。", 0L);
    }

    static void sendCancelledTrace(SseEventBridge sseEventBridge, SseEmitter emitter, ChatContext ctx) {
        sseEventBridge.sendTrace(emitter, ctx, "已取消", "control", "skipped",
                CANCELLED_TRACE_DETAIL, 0L);
    }
}
