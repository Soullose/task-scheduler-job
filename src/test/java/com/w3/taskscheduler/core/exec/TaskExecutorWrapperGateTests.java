package com.w3.taskscheduler.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.ExecutionRecord;
import com.w3.taskscheduler.core.model.ExecutionStatus;
import com.w3.taskscheduler.core.model.TaskDefinition;
import com.w3.taskscheduler.monitor.CountingExecutorService;

/**
 * {@link TaskExecutorWrapper} 并发闸门生命周期测试。
 *
 * <p>
 * 核心不变量：{@code allowConcurrent=false} 的任务，同一时刻最多只有一份执行在跑——
 * 包括「已按 timeout 记了 TIMEOUT、但业务不响应中断仍在后台收尾」的那一份。
 * 旧实现会在超时点归还闸门，导致慢任务被反复触发、每份都占着一份完整对象图（内存成倍堆积），
 * 本用例钉住修复后的语义。
 * </p>
 */
class TaskExecutorWrapperGateTests {

    private ExecutorService executor;
    private TaskInvoker invoker;
    private ExecutionHistoryStore history;
    private TaskExecutorWrapper wrapper;
    private final List<ExecutionRecord> records = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("test-vt-", 0).factory());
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

    // ---------- 超时后业务仍在跑：闸门必须保持占用，不再放行同一任务的第二份执行 ----------

    @Test
    void stuckExecutionKeepsGateAndBlocksNextTrigger() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        AtomicBoolean releaseStuck = new AtomicBoolean(false);
        AtomicInteger handlerCalls = new AtomicInteger();

        doAnswer(inv -> {
            if (handlerCalls.incrementAndGet() == 1) {
                firstEntered.countDown();
                // 故意忽略中断：模拟不可中断的 IO/锁等待（超时取消对它无效）
                while (!releaseStuck.get()) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException ignored) {
                        // 吞掉中断，继续跑
                    }
                }
            }
            return null;
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        TaskDefinition def = def("stuck-task", Duration.ofMillis(200), false);

        wrapper.submit(def);
        assertTrue(firstEntered.await(3, TimeUnit.SECONDS), "业务应已开始执行");
        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.TIMEOUT), 3000), "超时应写入 TIMEOUT 记录");

        // 关键断言：超时后闸门仍被占用 → 第二次触发被跳过，且不会真的进入 handler
        wrapper.submit(def);
        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.SKIPPED), 3000), "闸门被占用时应记 SKIPPED");
        assertEquals(1, handlerCalls.get(), "超时后仍在运行的执行不得被同一任务的新触发并发叠加");

        // 业务真正结束后闸门归还，后续触发恢复正常
        releaseStuck.set(true);
        assertTrue(waitUntil(() -> {
            if (handlerCalls.get() < 2) {
                wrapper.submit(def);
            }
            return handlerCalls.get() >= 2;
        }, 5000), "业务结束后应重新可以执行（闸门已归还）");
        assertEquals(
                1, records.stream().filter(r -> r.status() == ExecutionStatus.TIMEOUT).count(),
                "卡死任务超时只应产生一条 TIMEOUT 记录，业务最终返回也不得补写"
        );
    }

    // ---------- 业务响应中断：中断使其结束，闸门由业务线程归还，任务不会被永久卡死 ----------

    @Test
    void cooperativeInterruptReleasesGateEventually() throws Exception {
        AtomicInteger handlerCalls = new AtomicInteger();
        doAnswer(inv -> {
            handlerCalls.incrementAndGet();
            Thread.sleep(10_000); // 可中断阻塞：cancel(true) 后抛 InterruptedException
            return null;
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        TaskDefinition def = def("interruptible-task", Duration.ofMillis(200), false);
        wrapper.submit(def);
        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.TIMEOUT), 3000), "超时应写入 TIMEOUT 记录");

        assertTrue(waitUntil(() -> {
            if (handlerCalls.get() < 2) {
                wrapper.submit(def);
            }
            return handlerCalls.get() >= 2;
        }, 5000), "被中断结束后闸门应归还，任务应能再次执行");
    }

    // ---------- allowConcurrent=true：不加闸门，允许同一任务重叠执行（回归保护） ----------

    @Test
    void concurrentTaskStillAllowsOverlap() throws Exception {
        CountDownLatch bothEntered = new CountDownLatch(2);
        doAnswer(inv -> {
            bothEntered.countDown();
            bothEntered.await(3, TimeUnit.SECONDS);
            return null;
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        TaskDefinition def = def("concurrent-task", Duration.ofSeconds(5), true);
        wrapper.submit(def);
        wrapper.submit(def);

        assertTrue(bothEntered.await(3, TimeUnit.SECONDS), "allow-concurrent=true 应允许两份执行同时在跑");
    }

    // ---------- gates 映射清理：空闲条目可遗忘，被占用的条目必须保留 ----------

    @Test
    void forgetGateRemovesIdleEntryAndKeepsBusyEntry() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicBoolean release = new AtomicBoolean(false);
        doAnswer(inv -> {
            entered.countDown();
            while (!release.get()) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ignored) {
                    // 吞掉中断
                }
            }
            return null;
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        TaskDefinition def = def("gate-task", Duration.ofMillis(150), false);

        // 运行中（占用）→ forgetGate 必须保留条目，否则新触发会新建闸门造成并发叠加
        wrapper.submit(def);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        wrapper.forgetGate(def.taskId());
        assertEquals(1, gateMap().size(), "闸门被占用时不得移除条目");

        release.set(true);
        assertTrue(waitUntil(() -> permits(def.taskId()) == 1, 5000), "业务结束后许可应归还");

        // 空闲 → forgetGate 移除条目（避免 gates 只增不减）
        wrapper.forgetGate(def.taskId());
        assertEquals(0, gateMap().size(), "空闲闸门应被遗忘");
    }

    // ---------- 提交被拒（停机/执行器关闭）：记 FAILED 且不残留占用闸门 ----------

    @Test
    void rejectedSubmissionRecordsFailedWithoutLeakingGate() throws Exception {
        ExecutorService closed = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("reject-vt-", 0).factory());
        closed.shutdownNow();
        TaskExecutorWrapper rejectingWrapper = new TaskExecutorWrapper(closed, invoker, history);
        try {
            doAnswer(inv -> null).when(invoker).invoke(any(TaskDefinition.class), any());

            TaskDefinition def = def("reject-task", Duration.ofSeconds(5), false);
            rejectingWrapper.submit(def); // 执行器已关闭 → 提交被拒，尚未抢闸门

            assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.FAILED), 3000), "被拒提交应记录 FAILED");
            assertEquals(0, recordOf(ExecutionStatus.FAILED).attempts(), "业务未开始，attempts 应为 0");
            Semaphore gate = gateMap(rejectingWrapper).get(def.taskId());
            assertTrue(
                    gate == null || gate.availablePermits() == 1,
                    "被拒提交发生在抢闸门之前，不得残留占用闸门，否则任务会永久 SKIPPED"
            );
        } finally {
            rejectingWrapper.destroy();
            closed.shutdownNow();
        }
    }

    // ---------- 单虚拟线程改造：每次触发只派发一条业务虚拟线程 ----------

    @Test
    void triggerDispatchesSingleVirtualThread() throws Exception {
        CountingExecutorService counting = new CountingExecutorService(
                Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("single-vt-", 0).factory())
        );
        TaskExecutorWrapper singleWrapper = new TaskExecutorWrapper(counting, invoker, history);
        try {
            doAnswer(inv -> null).when(invoker).invoke(any(TaskDefinition.class), any());
            singleWrapper.submit(def("single-vt-task", Duration.ofSeconds(5), false));

            assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.SUCCESS), 3000), "任务应执行成功");
            assertEquals(1, counting.created(), "每次触发只创建一条虚拟线程（旧实现为 2）");
            assertTrue(waitUntil(() -> counting.alive() == 0, 3000), "执行结束后存活数应归零");
        } finally {
            singleWrapper.destroy();
            counting.shutdownNow();
        }
    }

    // ---------- 外部中断（停机 shutdownNow）：记 INTERRUPTED 并归还闸门 ----------

    @Test
    void externalInterruptRecordsInterruptedAndReleasesGate() throws Exception {
        AtomicReference<Thread> worker = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        doAnswer(inv -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            Thread.sleep(10_000);
            return null;
        }).when(invoker).invoke(any(TaskDefinition.class), any());

        TaskDefinition def = def("interrupt-task", Duration.ofSeconds(30), false);
        wrapper.submit(def);
        assertTrue(entered.await(3, TimeUnit.SECONDS), "业务应已开始执行");
        worker.get().interrupt();

        assertTrue(waitUntil(() -> hasStatus(ExecutionStatus.INTERRUPTED), 3000), "外部中断应记录 INTERRUPTED");
        assertEquals(1, recordOf(ExecutionStatus.INTERRUPTED).attempts());
        assertTrue(waitUntil(() -> permits(def.taskId()) == 1, 3000), "外部中断后闸门应归还");
    }

    // ---------- helpers ----------

    private boolean hasStatus(ExecutionStatus status) {
        return records.stream().anyMatch(r -> r.status() == status);
    }

    private ExecutionRecord recordOf(ExecutionStatus status) {
        return records.stream().filter(r -> r.status() == status).findFirst().orElseThrow();
    }

    private static boolean waitUntil(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMillis(timeoutMs).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Semaphore> gateMap() throws Exception {
        return gateMap(wrapper);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Semaphore> gateMap(TaskExecutorWrapper target) throws Exception {
        Field field = TaskExecutorWrapper.class.getDeclaredField("gates");
        field.setAccessible(true);
        return (Map<String, Semaphore>) field.get(target);
    }

    private int permits(String taskId) {
        return permits(wrapper, taskId);
    }

    private static int permits(TaskExecutorWrapper target, String taskId) {
        try {
            Semaphore gate = gateMap(target).get(taskId);
            return gate == null ? -1 : gate.availablePermits();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static TaskDefinition def(String taskId, Duration timeout, boolean allowConcurrent) {
        return new TaskDefinition(
                taskId, "task-" + taskId, true, "cron", "0 0 0 1 1 ?",
                "com.w3.taskscheduler.jobs.handler.TestHandler",
                timeout, 0, null, allowConcurrent, false, null, null, Map.of()
        );
    }

}
