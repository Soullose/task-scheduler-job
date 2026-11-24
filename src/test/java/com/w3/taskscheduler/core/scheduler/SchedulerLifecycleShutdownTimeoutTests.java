package com.w3.taskscheduler.core.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.w3.taskscheduler.config.SchedulerProperties;
import com.w3.taskscheduler.core.history.ExecutionPersistExecutor;

/**
 * {@link SchedulerLifecycle} 停机等待时长取自 {@code scheduler.shutdown-timeout}，
 * 不再写死 30 秒。
 */
class SchedulerLifecycleShutdownTimeoutTests {

    private ExecutionPersistExecutor persist;

    @AfterEach
    void tearDown() {
        if (persist != null) {
            persist.drain(Duration.ofSeconds(1));
        }
    }

    @Test
    void stopWaitsConfiguredTimeoutThenInterrupts() {
        RecordingExecutor executor = new RecordingExecutor(false);
        SchedulerLifecycle lifecycle = lifecycle(executor, Duration.ofSeconds(45));

        lifecycle.start();
        lifecycle.stop();

        assertEquals(45_000L, executor.firstAwaitMillis);
        assertTrue(executor.shutdownNowCalled, "超时后应强制中断");
        assertEquals(5_000L, executor.secondAwaitMillis);
        assertFalse(lifecycle.isRunning());
    }

    @Test
    void stopDoesNotInterruptWhenTasksFinishWithinTimeout() {
        RecordingExecutor executor = new RecordingExecutor(true);
        SchedulerLifecycle lifecycle = lifecycle(executor, Duration.ofMillis(250));

        lifecycle.start();
        lifecycle.stop();

        assertEquals(250L, executor.firstAwaitMillis);
        assertFalse(executor.shutdownNowCalled, "在途任务已在超时前结束，不应强制中断");
    }

    @Test
    void zeroTimeoutDoesNotWait() {
        RecordingExecutor executor = new RecordingExecutor(false);
        SchedulerLifecycle lifecycle = lifecycle(executor, Duration.ZERO);

        lifecycle.start();
        lifecycle.stop();

        assertEquals(0L, executor.firstAwaitMillis);
        assertTrue(executor.shutdownNowCalled);
    }

    @Test
    void negativeTimeoutFallsBackToThirtySeconds() {
        RecordingExecutor executor = new RecordingExecutor(true);
        SchedulerLifecycle lifecycle = lifecycle(executor, Duration.ofSeconds(-1));

        lifecycle.start();
        lifecycle.stop();

        assertEquals(30_000L, executor.firstAwaitMillis);
        assertFalse(executor.shutdownNowCalled);
    }

    @Test
    void nullTimeoutFallsBackToThirtySeconds() {
        RecordingExecutor executor = new RecordingExecutor(true);
        SchedulerLifecycle lifecycle = lifecycle(executor, null);

        lifecycle.start();
        lifecycle.stop();

        assertEquals(30_000L, executor.firstAwaitMillis);
    }

    private SchedulerLifecycle lifecycle(RecordingExecutor executor, Duration shutdownTimeout) {
        persist = new ExecutionPersistExecutor();
        SchedulerProperties properties = new SchedulerProperties();
        properties.setShutdownTimeout(shutdownTimeout);
        return new SchedulerLifecycle(new NopScheduler(), executor, persist, properties);
    }

    private static final class NopScheduler implements SchedulerService {
        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public void reload() {
        }

        @Override
        public void unregisterTask(String taskId) {
        }

        @Override
        public void enableTask(String taskId) {
        }

        @Override
        public void disableTask(String taskId) {
        }

        @Override
        public void triggerTask(String taskId) {
        }
    }

    /** 记录 awaitTermination 收到的超时，不真正阻塞。 */
    private static final class RecordingExecutor extends AbstractExecutorService {
        private final boolean finishOnFirstAwait;
        private final AtomicInteger awaits = new AtomicInteger();
        private volatile long firstAwaitMillis = -1;
        private volatile long secondAwaitMillis = -1;
        private volatile boolean shutdownNowCalled;

        RecordingExecutor(boolean finishOnFirstAwait) {
            this.finishOnFirstAwait = finishOnFirstAwait;
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdownNowCalled = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            long millis = unit.toMillis(timeout);
            if (awaits.incrementAndGet() == 1) {
                firstAwaitMillis = millis;
                return finishOnFirstAwait;
            }
            secondAwaitMillis = millis;
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }
}
