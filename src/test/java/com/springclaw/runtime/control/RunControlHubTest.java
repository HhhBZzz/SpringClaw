package com.springclaw.runtime.control;

import org.junit.jupiter.api.Test;
import reactor.core.Disposable;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RunControlHubTest {

    @Test
    void cancelIsIdempotentAndDisconnectsInFlightStreamOnce() {
        RunControlHub hub = new RunControlHub();
        AtomicBoolean disposed = new AtomicBoolean(false);
        AtomicInteger callbacks = new AtomicInteger();
        hub.registerStream("r1", new AtomicReference<>(disposable(disposed)), callbacks::incrementAndGet);

        assertThat(hub.cancel("r1", "跑偏了")).isTrue();
        assertThat(hub.cancel("r1", "again")).isFalse();
        assertThat(hub.isCancelled("r1")).isTrue();
        assertThat(hub.cancelReason("r1")).isEqualTo("跑偏了");
        assertThat(disposed).isTrue();
        assertThat(callbacks.get()).isEqualTo(1);
    }

    @Test
    void cancelAfterRegistrationButBeforeSubscriptionLeavesCallbackToEngineCompletion() {
        // 同步引擎:登记后在途流从未出现 → 取消只打标记,SSE/会话锁由引擎自己的收尾路径处理
        RunControlHub hub = new RunControlHub();
        AtomicReference<Disposable> streamRef = new AtomicReference<>();
        AtomicInteger callbacks = new AtomicInteger();
        hub.registerStream("r2", streamRef, callbacks::incrementAndGet);

        assertThat(hub.cancel("r2", null)).isTrue();

        assertThat(callbacks.get()).isZero();
        assertThat(hub.cancelReason("r2")).isEmpty();
    }

    @Test
    void cancelLandingBeforeSubscriptionIsDeliveredWhenReRegisteredAfterwards() {
        RunControlHub hub = new RunControlHub();
        AtomicBoolean disposed = new AtomicBoolean(false);
        AtomicReference<Disposable> streamRef = new AtomicReference<>();
        AtomicInteger callbacks = new AtomicInteger();
        hub.registerStream("r2b", streamRef, callbacks::incrementAndGet);

        hub.cancel("r2b", "x");
        // 引擎随后才订阅
        streamRef.set(disposable(disposed));

        hub.registerStream("r2b", streamRef, callbacks::incrementAndGet);
        hub.registerStream("r2b", streamRef, callbacks::incrementAndGet);

        assertThat(disposed).isTrue();
        assertThat(callbacks.get()).isEqualTo(1);
    }

    @Test
    void registeringAnInFlightStreamOnAnAlreadyCancelledRunDisconnectsIt() {
        RunControlHub hub = new RunControlHub();
        AtomicBoolean disposed = new AtomicBoolean(false);
        AtomicInteger callbacks = new AtomicInteger();
        hub.cancel("r2c", "x");

        hub.registerStream("r2c", new AtomicReference<>(disposable(disposed)), callbacks::incrementAndGet);

        assertThat(disposed).isTrue();
        assertThat(callbacks.get()).isEqualTo(1);
    }

    @Test
    void cancelDoesNotTouchStreamThatAlreadyEnded() {
        RunControlHub hub = new RunControlHub();
        AtomicInteger callbacks = new AtomicInteger();
        hub.registerStream("r3", new AtomicReference<>(disposable(new AtomicBoolean(true))),
                callbacks::incrementAndGet);

        hub.cancel("r3", "late");

        assertThat(callbacks.get()).isZero();
    }

    @Test
    void callbackFailureDoesNotBreakCancel() {
        RunControlHub hub = new RunControlHub();
        hub.registerStream("r3b", new AtomicReference<>(disposable(new AtomicBoolean())),
                () -> {
                    throw new IllegalStateException("sse send failed");
                });

        assertThat(hub.cancel("r3b", "x")).isTrue();
        assertThat(hub.isCancelled("r3b")).isTrue();
    }

    @Test
    void steerQueuesFifoWithCapAndDrainClears() {
        RunControlHub hub = new RunControlHub();
        hub.openSteering("r4");
        for (int i = 0; i < RunControlHub.MAX_STEERING_MESSAGES + 3; i++) {
            hub.steer("r4", "msg-" + i);
        }
        List<String> drained = hub.drainSteering("r4");
        assertThat(drained).hasSize(RunControlHub.MAX_STEERING_MESSAGES);
        assertThat(drained.get(0)).isEqualTo("msg-0");
        assertThat(hub.drainSteering("r4")).isEmpty();
    }

    @Test
    void steeringIsOnlyAcceptedWhileAConsumingLoopIsRegistered() {
        RunControlHub hub = new RunControlHub();
        assertThat(hub.acceptsSteering("r5")).isFalse();
        assertThat(hub.steer("r5", "没人消费")).isFalse();

        hub.openSteering("r5");
        assertThat(hub.acceptsSteering("r5")).isTrue();
        assertThat(hub.steer("r5", " 第一条 ")).isTrue();
        assertThat(hub.steer("r5", " 第二条 ")).isTrue();

        // 收口:没赶上步边界的已受理消息交还调用方留痕,之后到达的一律拒绝
        assertThat(hub.closeSteering("r5")).containsExactly("第一条", "第二条");
        assertThat(hub.acceptsSteering("r5")).isFalse();
        assertThat(hub.steer("r5", "太晚了")).isFalse();
        assertThat(hub.closeSteering("r5")).isEmpty();

        hub.openSteering("r5");
        hub.cancel("r5", "x");
        assertThat(hub.acceptsSteering("r5")).isFalse();
        assertThat(hub.steer("r5", "已取消")).isFalse();
    }

    @Test
    void steerRacingLoopExitIsEitherConsumedLaterOrReportedRejected() throws Exception {
        RunControlHub hub = new RunControlHub();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 200; round++) {
                String runId = "race-" + round;
                hub.openSteering(runId);
                CountDownLatch go = new CountDownLatch(1);
                Future<Boolean> accepted = pool.submit(() -> {
                    go.await();
                    return hub.steer(runId, "m");
                });
                Future<List<String>> leftover = pool.submit(() -> {
                    go.await();
                    return hub.closeSteering(runId);
                });
                go.countDown();

                // 受理与收口互斥:返回 true 的那条消息必然出现在收口交还列表里,不会凭空消失
                boolean queued = accepted.get(5, TimeUnit.SECONDS);
                assertThat(queued == leftover.get(5, TimeUnit.SECONDS).contains("m")).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void blankInputsAreRejected() {
        RunControlHub hub = new RunControlHub();
        assertThat(hub.cancel(null, null)).isFalse();
        assertThat(hub.cancel(" ", null)).isFalse();
        assertThat(hub.steer("r6", " ")).isFalse();
        assertThat(hub.steer(null, "x")).isFalse();
        assertThat(hub.isCancelled("absent")).isFalse();
        assertThat(hub.cancelReason("absent")).isEmpty();
        assertThat(hub.drainSteering("absent")).isEmpty();
        assertThat(hub.closeSteering("absent")).isEmpty();
    }

    @Test
    void clearRemovesState() {
        RunControlHub hub = new RunControlHub();
        hub.openSteering("r7");
        hub.steer("r7", "queued");
        hub.cancel("r7", "x");
        hub.clear("r7");
        assertThat(hub.isCancelled("r7")).isFalse();
        assertThat(hub.acceptsSteering("r7")).isFalse();
        assertThat(hub.drainSteering("r7")).isEmpty();
        assertThat(hub.activeCount()).isZero();
    }

    @Test
    void streamCloseReclaimKeepsAnAcceptedCancelAndDropsEverythingElse() {
        RunControlHub hub = new RunControlHub();
        hub.cancel("r8", "跑偏了");
        hub.openSteering("r8b");
        hub.steer("r8b", "还没被消费");

        hub.reclaimIfNotCancelled("r8");
        hub.reclaimIfNotCancelled("r8b");
        hub.reclaimIfNotCancelled("absent");

        // 引擎可能还在执行:受理的取消要留到它在检查点观察到为止
        assertThat(hub.isCancelled("r8")).isTrue();
        assertThat(hub.cancelReason("r8")).isEqualTo("跑偏了");
        assertThat(hub.acceptsSteering("r8b")).isFalse();
        assertThat(hub.drainSteering("r8b")).isEmpty();
        assertThat(hub.activeCount()).isEqualTo(1);
    }

    @Test
    void cancelRacingWithStreamCloseReclaimIsNeverLost() throws Exception {
        RunControlHub hub = new RunControlHub();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 500; round++) {
                String runId = "close-race-" + round;
                hub.openSteering(runId);
                CountDownLatch go = new CountDownLatch(1);
                Future<Boolean> accepted = pool.submit(() -> {
                    go.await();
                    return hub.cancel(runId, "m");
                });
                Future<?> reclaimed = pool.submit(() -> {
                    go.await();
                    hub.reclaimIfNotCancelled(runId);
                    return null;
                });
                go.countDown();

                // 受理成功的取消不会被恰好并发的回收丢掉
                assertThat(accepted.get(5, TimeUnit.SECONDS)).isTrue();
                reclaimed.get(5, TimeUnit.SECONDS);
                assertThat(hub.isCancelled(runId)).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static Disposable disposable(AtomicBoolean disposed) {
        return new Disposable() {
            @Override
            public void dispose() {
                disposed.set(true);
            }

            @Override
            public boolean isDisposed() {
                return disposed.get();
            }
        };
    }
}
