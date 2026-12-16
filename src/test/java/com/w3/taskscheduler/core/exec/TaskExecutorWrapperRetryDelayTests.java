package com.w3.taskscheduler.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.ExecutionRecord;
import com.w3.taskscheduler.core.model.ExecutionStatus;
import com.w3.taskscheduler.core.model.TaskDefinition;

/**
 * {@link TaskExecutorWrapper} 在失败重试之间等待 {@code retryDelay}。
 * 未配置、0 或负数则立即重试；等待可被本次触发的 timeout 打断。
 */
class TaskExecutorWrapperRetryDelayTests {

    private ExecutorService executor;
    private TaskInvoker invoker;
    private ExecutionHistoryStore history;
    private TaskExecutorWrapper wrapper;
    private final List<ExecutionRecord> records = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("retry-delay-", 0).factory());
        invoker = mock(TaskInvoker.class);
        history = mock(ExecutionHistoryStore.class);
        doAnswer(inv -> {
            records.add(inv.getArgument(0));
            return null;
        }).when(history).add(any(ExecutionRecord.class));
        wrapper = new TaskExecutorWrapper(executor, invoker, history);
    }

    @AfterEach
    void tearDown() {
        if (wrapper != null) {
            wrapper.destroy();
        }
        executor.shutdownNow();
    }

    @Test
    void waitsConfiguredDelayBeforeNextAttempt() throws Exception {
        Duration delay = Duration.ofMillis(200);
        AtomicInteger calls = new AtomicInteger();
        List<Long> nanos = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            nanos.add(System.nanoTime());
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("boom");
            }
            return null;
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        wrapper.submit(def("delayed", Duration.ofSeconds(5), 1, delay));

        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.SUCCESS), 3000));
        assertEquals(2, calls.get(), "maxRetries=1 应再执行一次");
        long gapMs = TimeUnit.NANOSECONDS.toMillis(nanos.get(1) - nanos.get(0));
        assertTrue(gapMs >= 180, "两次尝试间隔应接近 retry-delay，实际 " + gapMs + "ms");
        ExecutionRecord success = records.stream()
                .filter(r -> r.status() == ExecutionStatus.SUCCESS)
                .findFirst()
                .orElseThrow();
        assertEquals(2, success.attempts());
    }

    @Test
    void retriesImmediatelyWhenDelayMissingZeroOrNegative() throws Exception {
        for (Duration delay : new Duration[] {null, Duration.ZERO, Duration.ofMillis(-5)}) {
            records.clear();
            AtomicInteger calls = new AtomicInteger();
            List<Long> nanos = new CopyOnWriteArrayList<>();
            doAnswer(inv -> {
                nanos.add(System.nanoTime());
                if (calls.incrementAndGet() == 1) {
                    throw new IllegalStateException("boom");
                }
                return null;
            }).when(invoker).invoke(any(TaskDefinition.class), any());

            long started = System.nanoTime();
            wrapper.submit(def("immediate-" + delay, Duration.ofSeconds(5), 1, delay));
            assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.SUCCESS), 3000), "delay=" + delay);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertEquals(2, calls.get());
            assertTrue(elapsedMs < 1000, "delay=" + delay + " 时应立即重试，实际 " + elapsedMs + "ms");
            long gapMs = TimeUnit.NANOSECONDS.toMillis(nanos.get(1) - nanos.get(0));
            assertTrue(gapMs < 1000, "delay=" + delay + " 的尝试间隔应可忽略，实际 " + gapMs + "ms");
        }
    }

    @Test
    void doesNotDelayAfterFinalFailure() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        long started = System.nanoTime();
        wrapper.submit(def("no-retry", Duration.ofSeconds(5), 0, Duration.ofSeconds(5)));
        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.FAILED), 3000));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertEquals(1, calls.get(), "没有剩余重试时不应再执行");
        assertEquals(1, recordOf(ExecutionStatus.FAILED).attempts(), "FAILED 记录应写入真实尝试次数");
        assertTrue(elapsedMs < 1000, "最后一次失败后不应再等待 retry-delay，实际 " + elapsedMs + "ms");
    }

    @Test
    void exhaustedRetriesRecordRealAttemptCount() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        wrapper.submit(def("exhausted", Duration.ofSeconds(5), 2, null));
        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.FAILED), 3000));

        assertEquals(3, calls.get(), "maxRetries=2 应共尝试 3 次");
        assertEquals(3, recordOf(ExecutionStatus.FAILED).attempts(), "FAILED 记录应写入真实尝试次数");
    }

    @Test
    void timeoutInterruptsRetryDelayAndReleasesGate() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        TaskDefinition def = def("delay-timeout", Duration.ofMillis(150), 3, Duration.ofSeconds(5));
        wrapper.submit(def);
        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.TIMEOUT), 3000));
        assertEquals(1, calls.get(), "超时应打断重试等待，不再开始下一次尝试");
        assertEquals(1, recordOf(ExecutionStatus.TIMEOUT).attempts(), "TIMEOUT 记录应写入截至超时的真实尝试次数");

        assertTrue(waitUntil(() -> {
            if (calls.get() < 2) {
                wrapper.submit(def);
            }
            return calls.get() >= 2;
        }, 3000), "重试等待被超时打断后应归还闸门");
    }

    private boolean hasStatus(ExecutionStatus status) {
        return records.stream().anyMatch(r -> r.status() == status);
    }

    private ExecutionRecord recordOf(ExecutionStatus status) {
        return records.stream().filter(r -> r.status() == status).findFirst().orElseThrow();
    }

    private static boolean waitUntil(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }

    private static TaskDefinition def(String taskId, Duration timeout, int maxRetries, Duration retryDelay) {
        return new TaskDefinition(
                taskId, "task-" + taskId, true, "cron", "0 0 0 1 1 ?",
                "com.w3.taskscheduler.jobs.handler.TestHandler",
                timeout, maxRetries, retryDelay, false, false, null, null, Map.of()
        );
    }
}
