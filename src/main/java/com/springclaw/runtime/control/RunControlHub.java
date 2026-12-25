package com.springclaw.runtime.control;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Run 控制信号注册表(spec 2026-11-09-run-cancellation-and-steering §3.1):
 * 合作式取消标记 + steering 消息队列 + 单发流式 Disposable 钩子。
 *
 * <p>进程内实现(单实例边界,与默认 InMemory lifecycle store 同边界);
 * 多实例部署需 Redis 化(登记 spec §4)。kernel 每步前查询取消并 drain
 * steering;控制端点异步写入——两条路径经本 Hub 解耦,不互相阻塞。</p>
 */
@Component
public class RunControlHub {

    private static final Logger log = LoggerFactory.getLogger(RunControlHub.class);

    /** steering 队列上限(防刷;超出丢弃并记日志)。 */
    static final int MAX_STEERING_MESSAGES = 8;

    private final Map<String, ControlState> states = new ConcurrentHashMap<>();

    /** 标记取消并断开已登记的在途流;幂等。返回是否本次生效(首次)。 */
    public boolean cancel(String runId, String reason) {
        if (runId == null || runId.isBlank()) {
            return false;
        }
        boolean[] first = {false};
        ControlState state = states.compute(runId, (key, existing) -> {
            ControlState target = existing == null ? new ControlState() : existing;
            first[0] = target.cancelled.compareAndSet(false, true);
            if (first[0]) {
                target.cancelReason = reason == null ? "" : reason;
            }
            return target;
        });
        if (!first[0]) {
            return false;
        }
        disconnectStream(state);
        return true;
    }

    public boolean isCancelled(String runId) {
        ControlState state = runId == null ? null : states.get(runId);
        return state != null && state.cancelled.get();
    }

    /** 取消原因(未取消返回空串)。 */
    public String cancelReason(String runId) {
        ControlState state = runId == null ? null : states.get(runId);
        return state == null ? "" : state.cancelReason;
    }

    /** 登记 run 可被转向(kernel 循环入口调用;仅 native 账本路径)。 */
    public void openSteering(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        states.computeIfAbsent(runId, key -> new ControlState()).steeringOpen = true;
    }

    /** 当前是否有在跑的循环会消费 steering。 */
    public boolean acceptsSteering(String runId) {
        ControlState state = runId == null ? null : states.get(runId);
        return state != null && state.steeringOpen && !state.cancelled.get();
    }

    /**
     * 受理一条 steering 消息。与循环收口互斥:循环已退出或 run 已取消则拒绝——
     * 不返回一个永远不会被消费的 true。超上限丢弃。返回是否入队。
     */
    public boolean steer(String runId, String message) {
        if (runId == null || runId.isBlank() || message == null || message.isBlank()) {
            return false;
        }
        ControlState state = states.get(runId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            if (!state.steeringOpen || state.cancelled.get()) {
                return false;
            }
            if (state.steering.size() >= MAX_STEERING_MESSAGES) {
                log.warn("steering 队列已满,丢弃: runId={}", runId);
                return false;
            }
            state.steering.add(message.strip());
            return true;
        }
    }

    /** 取走全部 steering 消息(kernel 步前调用;先进先出)。 */
    public List<String> drainSteering(String runId) {
        ControlState state = runId == null ? null : states.get(runId);
        if (state == null) {
            return List.of();
        }
        synchronized (state) {
            return takeSteering(state);
        }
    }

    /** 循环收口:之后到达的 steering 不再受理;返回已受理但没赶上步边界的消息。 */
    public List<String> closeSteering(String runId) {
        ControlState state = runId == null ? null : states.get(runId);
        if (state == null) {
            return List.of();
        }
        synchronized (state) {
            state.steeringOpen = false;
            return takeSteering(state);
        }
    }

    /**
     * 登记在途流的持有引用:取消时 dispose 断流,随后执行收尾回调(关 SSE、释放会话锁)。
     * 须在流订阅前登记——persist 会清理条目,事后登记会留下无人回收的条目。
     * 登记时流尚未订阅(引用为空)而取消已到达:回调被取走但不执行,调用方在订阅建立后
     * 重新登记即可补投递。
     */
    public void registerStream(String runId,
                               AtomicReference<Disposable> streamRef,
                               Runnable onCancelled) {
        if (runId == null || runId.isBlank() || streamRef == null) {
            return;
        }
        ControlState state = states.computeIfAbsent(runId, key -> new ControlState());
        synchronized (state) {
            state.streamRef = streamRef;
            state.streamCancelled = onCancelled;
        }
        if (state.cancelled.get()) {
            disconnectStream(state);
        }
    }

    /** 清理(run 终态后调用,防泄漏)。 */
    public void clear(String runId) {
        if (runId != null) {
            states.remove(runId);
        }
    }

    /**
     * SSE 结束(超时/客户端断开)时的兜底回收:只回收没有已受理取消的条目。引擎此时可能仍在执行,
     * 取消要留到它在检查点观察到为止,再由执行收尾路径 {@link #clear}。与 {@link #cancel} 在同一把
     * 键锁内判定,受理成功的取消不会被恰好并发的回收丢掉。
     */
    public void reclaimIfNotCancelled(String runId) {
        if (runId != null) {
            states.computeIfPresent(runId, (key, state) -> state.cancelled.get() ? state : null);
        }
    }

    /** 活跃控制条目数(运维/测试)。 */
    public int activeCount() {
        return states.size();
    }

    private static List<String> takeSteering(ControlState state) {
        if (state.steering.isEmpty()) {
            return List.of();
        }
        List<String> drained = List.copyOf(state.steering);
        state.steering.clear();
        return drained;
    }

    /**
     * 断开登记的在途流:同一次登记至多断流一次、收尾回调至多执行一次。
     * 引用内没有在途流(尚未订阅、同步引擎、流已结束)时什么都不做,收尾由引擎完成路径负责。
     * 「判活 + dispose」在监视器内完成——并发的两次补登记不会对同一个流各执行一次回调。
     */
    private void disconnectStream(ControlState state) {
        AtomicReference<Disposable> streamRef;
        Runnable onCancelled;
        synchronized (state) {
            streamRef = state.streamRef;
            onCancelled = state.streamCancelled;
            state.streamRef = null;
            state.streamCancelled = null;
            if (streamRef == null) {
                return;
            }
            Disposable hook = streamRef.get();
            if (hook == null || hook.isDisposed()) {
                return;
            }
            try {
                hook.dispose();
            } catch (RuntimeException ex) {
                log.warn("取消断流 dispose 异常(忽略): reason={}", ex.getMessage());
            }
        }
        if (onCancelled == null) {
            return;
        }
        try {
            onCancelled.run();
        } catch (RuntimeException ex) {
            log.warn("流式取消收尾回调异常(取消已生效): reason={}", ex.getMessage());
        }
    }

    private static final class ControlState {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final List<String> steering = new ArrayList<>();
        private volatile String cancelReason = "";
        private volatile boolean steeringOpen;
        private AtomicReference<Disposable> streamRef;
        private Runnable streamCancelled;
    }
}
