package com.w3.taskscheduler.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.github.f4b6a3.uuid.UuidCreator;
import com.w3.taskscheduler.config.SchedulerExecutors;
import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.history.ExecutionPersistExecutor;
import com.w3.taskscheduler.core.history.ExecutionRecordEvent;
import com.w3.taskscheduler.core.history.JobExecutionEventWriter;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.ExecutionRecord;
import com.w3.taskscheduler.core.model.ExecutionStatus;
import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.model.TaskDefinition;
import com.w3.taskscheduler.core.persistence.entity.JobExecutionPO;
import com.w3.taskscheduler.core.persistence.repository.ExecutionRecordRepository;
import com.w3.taskscheduler.monitor.CountingExecutorService;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * P1-1（单虚拟线程 + 独立超时定时器）并发验证：
 * <ul>
 * <li>100 / 500 / 1000 任务同时 submit（快速 handler）：submit→handler 开始延迟 p50/p99、总完成时间、
 * alive 峰值、timeout 队列清空，以及旧双虚拟线程结构对比；</li>
 * <li>100 个 sleep 任务：新实现 alive 峰值 100 vs 旧双跳结构 200，并输出堆占用；</li>
 * <li>100 个 timeout=100ms 且忽略中断的任务：最后一条 TIMEOUT 相对 deadline 尾延迟、定时器线程 CPU、
 * stuck WARN 日志量、终态记录唯一；</li>
 * <li>高频触发（默认 3 tick，full 模式 100 个/秒 × 60 tick）：created 与提交次数 1:1、timeout 队列不堆积；</li>
 * <li>多轮压力：已取消超时任务不滞留队列、堆占用可观察；</li>
 * <li>removeOnCancelPolicy 开关对比：关闭时已取消任务滞留队列，开启时立即移除。</li>
 * </ul>
 *
 * <p>
 * 默认使用短时长跑全部断言；完整长压测（sleep 30s / interval 1s × 60s）通过系统属性或环境变量开启：
 * </p>
 * 
 * <pre>
 * mvnw.cmd test "-Dtest=TaskExecutorWrapperConcurrencyTests" "-Dscheduler.perf.full=true"
 * # 或 SCHEDULER_PERF_FULL=true
 * </pre>
 *
 * <p>
 * 分配量（B/op）用现有 JMH 基准观察：
 * {@code mvnw.cmd -Pperf test-compile exec:exec "-Djmh.args=TaskExecutorWrapperBenchmark -prof gc"}。
 * </p>
 */
class TaskExecutorWrapperConcurrencyTests {

    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(60);

    // ---------- 100 / 500 / 1000 快速 handler：新实现与旧双跳结构对比 ----------

    @Test
    void concurrentFastHandlerLatencyAndLegacyComparison() throws Exception {
        for (int n : new int[] {100, 500, 1000}) {
            ProbeResult newResult = runNewFastBurst(n);
            ProbeResult legacyResult = runLegacyFastBurst(n);

            System.out.printf(
                    "[P1-1][fast][new][n=%d] created=%d p50=%.3fms p99=%.3fms max=%.3fms total=%.3fms "
                            + "alivePeak=%d queueAfter=%d policy=%s%n",
                    n, newResult.created, ms(newResult.p50Nanos), ms(newResult.p99Nanos), ms(newResult.maxNanos),
                    ms(newResult.totalNanos), newResult.alivePeak, newResult.queueAfter, newResult.policy
            );
            System.out.printf(
                    "[P1-1][fast][legacy-double-hop][n=%d] created=%d p50=%.3fms p99=%.3fms max=%.3fms "
                            + "total=%.3fms alivePeak=%d%n",
                    n, legacyResult.created, ms(legacyResult.p50Nanos), ms(legacyResult.p99Nanos),
                    ms(legacyResult.maxNanos), ms(legacyResult.totalNanos), legacyResult.alivePeak
            );

            assertEquals(n, newResult.completed, "新实现所有任务应完成");
            assertEquals(n, newResult.created, "每次触发只创建 1 条虚拟线程");
            assertEquals(0, newResult.queueAfter, "完成后 timeout 队列应清空");
            assertTrue(newResult.policy, "wrapper 超时定时器必须开启 removeOnCancelPolicy");

            assertEquals(n, legacyResult.completed, "旧双跳模拟所有任务应完成");
            assertEquals(2L * n, legacyResult.created, "旧双跳结构每次触发创建 2 条虚拟线程");
        }
    }

    private static ProbeResult runNewFastBurst(int n) throws Exception {
        CountingExecutorService counting = SchedulerExecutors.newVirtualExecutor();
        long[] submitTimes = new long[n];
        AtomicLongArray startTimes = new AtomicLongArray(n);
        CountDownLatch done = new CountDownLatch(n);
        AtomicLong peakAlive = new AtomicLong();
        TaskInvoker invoker = invokerFor(ctx -> {
            int idx = ((Number) ctx.params().get("index")).intValue();
            startTimes.set(idx, System.nanoTime());
            peakAlive.accumulateAndGet(counting.alive(), Math::max);
            done.countDown();
        });
        TaskExecutorWrapper wrapper = new TaskExecutorWrapper(counting, invoker, new ExecutionHistoryStore(event -> {
        }));
        try {
            long totalStart = System.nanoTime();
            for (int i = 0; i < n; i++) {
                submitTimes[i] = System.nanoTime();
                wrapper.submit(def("fast-new-" + i, "fast-new-" + i, LONG_TIMEOUT, 0, Map.of("index", i)));
            }
            assertTrue(done.await(30, TimeUnit.SECONDS), "快速任务应在 30s 内完成 n=" + n);
            long totalEnd = System.nanoTime();
            long[] latencies = latencies(submitTimes, startTimes, n);
            assertTrue(waitUntil(() -> counting.alive() == 0, 5_000), "任务结束后 alive 应归零");
            assertTrue(waitUntil(() -> queueSize(wrapper) == 0, 5_000), "完成后 timeout 队列应清空");
            return new ProbeResult(
                    counting.created(), n,
                    percentile(latencies, 0.50), percentile(latencies, 0.99), maxOf(latencies),
                    totalEnd - totalStart, peakAlive.get(), queueSize(wrapper), removeOnCancelPolicy(wrapper)
            );
        } finally {
            wrapper.destroy();
            counting.shutdownNow();
        }
    }

    /** 旧实现双虚拟线程结构的最小复刻：外层 submit 虚拟线程内再 execute FutureTask 并等待（包含同等的记录/上下文/调用前置开销） */
    private static ProbeResult runLegacyFastBurst(int n) throws Exception {
        CountingExecutorService counting = SchedulerExecutors.newVirtualExecutor();
        long[] submitTimes = new long[n];
        AtomicLongArray startTimes = new AtomicLongArray(n);
        CountDownLatch done = new CountDownLatch(n);
        AtomicLong peakAlive = new AtomicLong();
        TaskInvoker invoker = invokerFor(ctx -> {
            int idx = ((Number) ctx.params().get("index")).intValue();
            startTimes.set(idx, System.nanoTime());
            peakAlive.accumulateAndGet(counting.alive(), Math::max);
            done.countDown();
        });
        try {
            long totalStart = System.nanoTime();
            for (int i = 0; i < n; i++) {
                // int idx = i;
                TaskDefinition def = def("fast-legacy-" + i, "fast-legacy-" + i, LONG_TIMEOUT, 0, Map.of("index", i));
                submitTimes[i] = System.nanoTime();
                counting.submit(() -> {
                    ExecutionRecord.Builder rec = ExecutionRecord.start(def);
                    Callable<Void> body = () -> {
                        invoker.invoke(
                                def,
                                new TaskContext(UuidCreator.getTimeOrderedEpoch().toString(), def, rec.triggeredAt())
                        );
                        return null;
                    };
                    FutureTask<Void> inner = new FutureTask<>(body);
                    try {
                        counting.execute(inner);
                        inner.get(LONG_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
            }
            assertTrue(done.await(30, TimeUnit.SECONDS), "旧双跳模拟任务应完成 n=" + n);
            long totalEnd = System.nanoTime();
            long[] latencies = latencies(submitTimes, startTimes, n);
            assertTrue(waitUntil(() -> counting.alive() == 0, 5_000), "旧双跳模拟结束后 alive 应归零");
            return new ProbeResult(
                    counting.created(), n,
                    percentile(latencies, 0.50), percentile(latencies, 0.99), maxOf(latencies),
                    totalEnd - totalStart, peakAlive.get(), -1, false
            );
        } finally {
            counting.shutdownNow();
        }
    }

    // ---------- 100 个 sleep 任务：alive 峰值 200 → 100，并输出堆占用 ----------

    @Test
    void sleepBurstAlivePeakNewVsLegacyAndHeap() throws Exception {
        int n = 100;
        long sleepMs = configuredSleepMs();
        SleepResult newResult = runNewSleepBurst(n, sleepMs);
        SleepResult legacyResult = runLegacySleepBurst(n, sleepMs);

        System.out.printf(
                "[P1-1][sleep x%d][new] sleepMs=%d alivePeak=%d created=%d heapBefore=%.2fMB "
                        + "heapDuring=%.2fMB heapAfterGC=%.2fMB%n",
                n, sleepMs, newResult.alivePeak, newResult.created, mb(newResult.heapBefore),
                mb(newResult.heapDuring), mb(newResult.heapAfterGc)
        );
        System.out.printf(
                "[P1-1][sleep x%d][legacy-double-hop] sleepMs=%d alivePeak=%d created=%d "
                        + "heapBefore=%.2fMB heapDuring=%.2fMB heapAfterGC=%.2fMB%n",
                n, sleepMs, legacyResult.alivePeak, legacyResult.created, mb(legacyResult.heapBefore),
                mb(legacyResult.heapDuring), mb(legacyResult.heapAfterGc)
        );

        assertEquals(n, newResult.alivePeak, "新实现 100 个 sleep 任务 alive 峰值应为 100");
        assertEquals(n, newResult.created, "新实现每次触发 1 条虚拟线程");
        assertEquals(2 * n, legacyResult.alivePeak, "旧双跳结构 alive 峰值应为 200（等待 + 业务）");
        assertEquals(2L * n, legacyResult.created);
    }

    private static SleepResult runNewSleepBurst(int n, long sleepMs) throws Exception {
        long heapBefore = usedHeapAfterGc();
        CountingExecutorService counting = SchedulerExecutors.newVirtualExecutor();
        CountDownLatch entered = new CountDownLatch(n);
        CountDownLatch finished = new CountDownLatch(n);
        AtomicLong peakAlive = new AtomicLong();
        TaskInvoker invoker = invokerFor(ctx -> {
            peakAlive.accumulateAndGet(counting.alive(), Math::max);
            entered.countDown();
            try {
                Thread.sleep(sleepMs);
            } finally {
                finished.countDown();
            }
        });
        TaskExecutorWrapper wrapper = new TaskExecutorWrapper(counting, invoker, new ExecutionHistoryStore(event -> {
        }));
        try {
            for (int i = 0; i < n; i++) {
                wrapper.submit(def("sleep-new-" + i, "sleep-new-" + i, LONG_TIMEOUT, 0, Map.of()));
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "100 个任务应全部进入 sleep");
            peakAlive.accumulateAndGet(counting.alive(), Math::max);
            long heapDuring = usedHeap();
            assertTrue(finished.await(sleepMs + 10_000, TimeUnit.MILLISECONDS), "sleep 任务应全部完成");
            assertTrue(waitUntil(() -> counting.alive() == 0, 5_000), "sleep 结束后 alive 应归零");
            assertTrue(waitUntil(() -> queueSize(wrapper) == 0, 5_000), "sleep 完成后 timeout 队列应清空");
            long heapAfterGc = usedHeapAfterGc();
            return new SleepResult(counting.created(), peakAlive.get(), heapBefore, heapDuring, heapAfterGc);
        } finally {
            wrapper.destroy();
            counting.shutdownNow();
        }
    }

    private static SleepResult runLegacySleepBurst(int n, long sleepMs) throws Exception {
        long heapBefore = usedHeapAfterGc();
        CountingExecutorService counting = SchedulerExecutors.newVirtualExecutor();
        CountDownLatch entered = new CountDownLatch(n);
        CountDownLatch finished = new CountDownLatch(n);
        AtomicLong peakAlive = new AtomicLong();
        try {
            for (int i = 0; i < n; i++) {
                counting.submit(() -> {
                    FutureTask<Void> inner = new FutureTask<>(() -> {
                        peakAlive.accumulateAndGet(counting.alive(), Math::max);
                        entered.countDown();
                        try {
                            Thread.sleep(sleepMs);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            finished.countDown();
                        }
                    }, null);
                    try {
                        counting.execute(inner);
                        inner.get(sleepMs + 30_000, TimeUnit.MILLISECONDS);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "旧双跳模拟 100 个任务应全部进入 sleep");
            peakAlive.accumulateAndGet(counting.alive(), Math::max);
            long heapDuring = usedHeap();
            assertTrue(finished.await(sleepMs + 10_000, TimeUnit.MILLISECONDS), "旧双跳模拟 sleep 应全部完成");
            assertTrue(waitUntil(() -> counting.alive() == 0, 5_000), "旧双跳模拟结束后 alive 应归零");
            long heapAfterGc = usedHeapAfterGc();
            return new SleepResult(counting.created(), peakAlive.get(), heapBefore, heapDuring, heapAfterGc);
        } finally {
            counting.shutdownNow();
        }
    }

    // ---------- 100 个 timeout=100ms 忽略中断：TIMEOUT 尾延迟 / WARN 量 / 定时器 CPU ----------

    @Test
    void timeoutBurstTailLatencyWarnCountAndTimerCpu() throws Exception {
        int n = 100;
        Duration timeout = Duration.ofMillis(100);
        AtomicBoolean release = new AtomicBoolean(false);
        CapturingHistory history = new CapturingHistory();
        CountingExecutorService counting = SchedulerExecutors.newVirtualExecutor();
        CountDownLatch entered = new CountDownLatch(n);
        TaskInvoker invoker = invokerFor(ctx -> {
            entered.countDown();
            while (!release.get()) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ignored) {
                    // 模拟不响应中断的阻塞业务
                }
            }
        });
        TaskExecutorWrapper wrapper = new TaskExecutorWrapper(counting, invoker, history.store);
        long[] submitTimes = new long[n];
        Logger logger = (Logger) LoggerFactory.getLogger(TaskExecutorWrapper.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        long processCpuBefore = processCpuNanos();
        try {
            // 预热虚拟线程执行器，避免冷启动导致 100ms 超时先于 handler 进入
            counting.submit(() -> {
            }).get(5, TimeUnit.SECONDS);

            for (int i = 0; i < n; i++) {
                submitTimes[i] = System.nanoTime();
                wrapper.submit(def("timeout-" + i, "timeout-" + i, timeout, 0, Map.of("index", i)));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "100 个任务应全部开始执行");
            assertTrue(
                    waitUntil(() -> history.count(ExecutionStatus.TIMEOUT) == n, 10_000),
                    "100 个任务都应写入 TIMEOUT 记录，实际=" + history.count(ExecutionStatus.TIMEOUT)
            );

            long timeoutNanos = timeout.toNanos();
            long[] tails = new long[n];
            int index = 0;
            for (Recorded recorded : history.items) {
                if (recorded.record.status() != ExecutionStatus.TIMEOUT) {
                    continue;
                }
                int taskIndex = ((Number) recorded.record.params().get("index")).intValue();
                tails[index++] = recorded.nanoTime - (submitTimes[taskIndex] + timeoutNanos);
            }
            assertEquals(n, index, "TIMEOUT 记录应恰好 n 条");
            assertEquals(n, history.items.size(), "不应有其他终态记录");

            long p50Tail = percentile(tails, 0.50);
            long p99Tail = percentile(tails, 0.99);
            long maxTail = maxOf(tails);
            long warnCount = appender.list.stream()
                    .filter(
                            e -> e.getLevel() == Level.WARN && e.getMessage() != null
                                    && e.getMessage().contains("event=task.stuck")
                    )
                    .count();
            long startedTimeouts = history.items.stream()
                    .filter(r -> r.record.status() == ExecutionStatus.TIMEOUT && r.record.attempts() > 0)
                    .count();
            assertEquals(startedTimeouts, warnCount, "每个已开始的超时任务应恰好一条 stuck WARN");
            assertTrue(warnCount <= n, "WARN 数不应超过任务数");
            for (Recorded recorded : history.items) {
                assertEquals(ExecutionStatus.TIMEOUT, recorded.record.status());
                assertTrue(recorded.record.errorMessage().startsWith("任务超时："));
            }

            Thread watchdog = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals("sched-timeout-watchdog"))
                    .findFirst()
                    .orElse(null);
            assertNotNull(watchdog, "超时定时器线程应存在");
            long timerCpuNanos = -1;
            ThreadMXBean mx = ManagementFactory.getThreadMXBean();
            if (mx.isThreadCpuTimeSupported() && mx.isThreadCpuTimeEnabled()) {
                timerCpuNanos = mx.getThreadCpuTime(watchdog.threadId());
            }
            long processCpuDelta = processCpuNanos() - processCpuBefore;

            System.out.printf(
                    "[P1-1][timeout x%d] timeoutMs=%d p50Tail=%.2fms p99Tail=%.2fms maxTail=%.2fms "
                            + "warnStuck=%d timerCpu=%s processCpuDelta=%s%n",
                    n, timeout.toMillis(), ms(p50Tail), ms(p99Tail), ms(maxTail), warnCount,
                    timerCpuNanos >= 0 ? String.format("%.2fms", ms(timerCpuNanos)) : "n/a",
                    processCpuDelta >= 0 ? String.format("%.2fms", ms(processCpuDelta)) : "n/a"
            );
            assertTrue(
                    maxTail < TimeUnit.MILLISECONDS.toNanos(1_000),
                    "100 个同 deadline 超时尾延迟应小于 1s，实际 " + ms(maxTail) + "ms"
            );

            // 释放卡死业务：最终返回后不得补写记录
            release.set(true);
            assertTrue(waitUntil(() -> counting.alive() == 0, 10_000), "释放后业务线程应结束");
            assertTrue(waitUntil(() -> queueSize(wrapper) == 0, 5_000), "超时定时器队列应清空");
            Thread.sleep(50);
            assertEquals(n, history.items.size(), "卡死业务最终返回后不得补写或重复记录");
        } finally {
            release.set(true);
            logger.detachAppender(appender);
            wrapper.destroy();
            counting.shutdownNow();
        }
    }

    // ---------- 高频触发：created 与提交次数 1:1、timeout 队列不堆积 ----------

    @Test
    void highFrequencyTriggerKeepsCreatedOneToOneAndTimeoutQueueBounded() throws Exception {
        boolean full = fullPerf();
        int tasksPerTick = 100;
        int ticks = full ? 60 : 3;
        long intervalMs = full ? 1_000L : 50L;

        CountingExecutorService counting = SchedulerExecutors.newVirtualExecutor();
        TaskInvoker invoker = invokerFor(ctx -> {
        });
        TaskExecutorWrapper wrapper = new TaskExecutorWrapper(counting, invoker, new ExecutionHistoryStore(event -> {
        }));
        long cpuBefore = processCpuNanos();
        long start = System.nanoTime();
        try {
            for (int tick = 0; tick < ticks; tick++) {
                long tickStart = System.nanoTime();
                int base = tick * tasksPerTick;
                for (int i = 0; i < tasksPerTick; i++) {
                    int id = base + i;
                    wrapper.submit(def("freq-" + id, "freq-" + id, LONG_TIMEOUT, 0, Map.of()));
                }
                long expected = (long) (tick + 1) * tasksPerTick;
                assertTrue(
                        waitUntil(() -> counting.created() == expected && counting.alive() == 0, 10_000),
                        "tick " + tick + " 未完成, created=" + counting.created() + " expected=" + expected
                );
                assertTrue(waitUntil(() -> queueSize(wrapper) == 0, 5_000), "tick " + tick + " 后 timeout 队列应清空");
                if (tick < ticks - 1) {
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tickStart);
                    long sleepMs = Math.max(0, intervalMs - elapsedMs);
                    if (sleepMs > 0) {
                        Thread.sleep(sleepMs);
                    }
                }
            }
            long totalNanos = System.nanoTime() - start;
            long cpuDelta = processCpuNanos() - cpuBefore;
            long submitted = (long) ticks * tasksPerTick;
            assertEquals(submitted, counting.created(), "created 应与提交次数 1:1（旧实现为 2:1）");
            assertTrue(removeOnCancelPolicy(wrapper), "wrapper 超时定时器必须开启 removeOnCancelPolicy");
            assertEquals(0, queueSize(wrapper), "完成后 timeout 队列应清空");
            System.out.printf(
                    "[P1-1][freq] full=%s ticks=%d tasksPerTick=%d intervalMs=%d submitted=%d created=%d "
                            + "ratio=%.2f total=%.2fs cpu=%s queueAfter=%d%n",
                    full, ticks, tasksPerTick, intervalMs, submitted, counting.created(),
                    (double) counting.created() / submitted, TimeUnit.NANOSECONDS.toMillis(totalNanos) / 1000.0,
                    cpuDelta >= 0 ? String.format("%.2fms", ms(cpuDelta)) : "n/a", queueSize(wrapper)
            );
        } finally {
            wrapper.destroy();
            counting.shutdownNow();
        }
    }

    // ---------- 连续多轮压力：timeout 队列不滞留已取消任务 ----------

    @Test
    void repeatedRoundsDoNotAccumulateCancelledTimeoutTasks() throws Exception {
        int rounds = 5;
        int perRound = 200;
        CountingExecutorService counting = SchedulerExecutors.newVirtualExecutor();
        TaskInvoker invoker = invokerFor(ctx -> {
        });
        TaskExecutorWrapper wrapper = new TaskExecutorWrapper(counting, invoker, new ExecutionHistoryStore(event -> {
        }));
        try {
            long heapBefore = usedHeapAfterGc();
            for (int round = 0; round < rounds; round++) {
                long expected = (long) (round + 1) * perRound;
                for (int i = 0; i < perRound; i++) {
                    int id = round * perRound + i;
                    wrapper.submit(def("round-" + id, "round-" + id, LONG_TIMEOUT, 0, Map.of()));
                }
                final int currentRound = round;
                assertTrue(
                        waitUntil(() -> counting.created() == expected && counting.alive() == 0, 10_000),
                        "round " + currentRound + " 未完成"
                );
                assertTrue(
                        waitUntil(() -> queueSize(wrapper) == 0, 5_000),
                        "round " + currentRound + " timeout 队列应清空，不得滞留已取消任务"
                );
            }
            long heapAfter = usedHeapAfterGc();
            long watchdogThreads = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals("sched-timeout-watchdog"))
                    .count();
            assertEquals((long) rounds * perRound, counting.created());
            assertEquals(0, queueSize(wrapper), "多轮结束后不应有已取消 timeout 任务滞留");
            System.out.printf(
                    "[P1-1][rounds] rounds=%d perRound=%d total=%d created=%d heapBefore=%.2fMB "
                            + "heapAfterGC=%.2fMB queueAfter=%d watchdogThreads=%d%n",
                    rounds, perRound, rounds * perRound, counting.created(), mb(heapBefore), mb(heapAfter),
                    queueSize(wrapper), watchdogThreads
            );
        } finally {
            wrapper.destroy();
            counting.shutdownNow();
        }
    }

    // ---------- removeOnCancelPolicy 开/关对比 ----------

    @Test
    void removeOnCancelPolicyPreventsDelayedQueueAccumulation() {
        int n = 1000;
        ScheduledThreadPoolExecutor withoutPolicy = newPolicyTestScheduler(false);
        ScheduledThreadPoolExecutor withPolicy = newPolicyTestScheduler(true);
        try {
            long delayMs = TimeUnit.SECONDS.toMillis(60);
            for (int i = 0; i < n; i++) {
                ScheduledFuture<?> f1 = withoutPolicy.schedule(() -> {
                }, delayMs, TimeUnit.MILLISECONDS);
                ScheduledFuture<?> f2 = withPolicy.schedule(() -> {
                }, delayMs, TimeUnit.MILLISECONDS);
                f1.cancel(false);
                f2.cancel(false);
            }
            int queueWithout = withoutPolicy.getQueue().size();
            int queueWith = withPolicy.getQueue().size();
            System.out.printf(
                    "[P1-1][removeOnCancelPolicy] scheduledCancelled=%d queueWithoutPolicy=%d queueWithPolicy=%d%n",
                    n, queueWithout, queueWith
            );
            assertEquals(n, queueWithout, "关闭 removeOnCancelPolicy 时已取消任务应滞留队列");
            assertEquals(0, queueWith, "开启 removeOnCancelPolicy 时 cancel 应立即移除队列条目");
        } finally {
            withoutPolicy.shutdownNow();
            withPolicy.shutdownNow();
        }
    }

    // ---------- persist 侧（P0-1）高并发基线：当前仍是每记录一条虚拟线程/一次落库 ----------

    @Test
    void persistSideUnboundedPerRecordConcurrencyBaseline() throws Exception {
        int n = 100;
        ExecutionRecordRepository repository = mock(ExecutionRecordRepository.class);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        CountDownLatch allEntered = new CountDownLatch(n);
        CountDownLatch release = new CountDownLatch(1);
        when(repository.save(any(JobExecutionPO.class))).thenAnswer(invocation -> {
            active.incrementAndGet();
            peak.accumulateAndGet(active.get(), Math::max);
            allEntered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            active.decrementAndGet();
            completed.incrementAndGet();
            return invocation.getArgument(0);
        });
        ExecutionPersistExecutor persist = new ExecutionPersistExecutor();
        JobExecutionEventWriter writer = new JobExecutionEventWriter(repository, persist);
        try {
            long submitStart = System.nanoTime();
            for (int i = 0; i < n; i++) {
                writer.onExecutionRecord(new ExecutionRecordEvent(record("persist-" + i)));
            }
            long submitNanos = System.nanoTime() - submitStart;
            assertTrue(allEntered.await(5, TimeUnit.SECONDS), "每条记录应各自启动落库虚拟线程并进入阻塞 save");
            int peakConcurrent = peak.get();
            release.countDown();
            persist.drain(Duration.ofSeconds(5));
            assertEquals(n, completed.get());
            System.out.printf(
                    "[P0-1][persist][baseline] records=%d submitLoop=%.3fms peakConcurrentSaves=%d "
                            + "(DB 阻塞时每记录各自一条虚拟线程/事务，待 P0-1 有界队列 + 批量写入后应受控)%n",
                    n, ms(submitNanos), peakConcurrent
            );
            assertEquals(n, peakConcurrent, "当前 P0-1 未改造：100 条记录并发落库时占 100 条虚拟线程");
        } finally {
            release.countDown();
            persist.drain(Duration.ofSeconds(1));
        }
    }

    // ---------- helpers ----------

    @FunctionalInterface
    private interface Handler {
        void handle(TaskContext ctx) throws Exception;
    }

    private static TaskInvoker invokerFor(Handler handler) throws Exception {
        TaskInvoker invoker = mock(TaskInvoker.class);
        doAnswer(invocation -> {
            TaskContext ctx = invocation.getArgument(1);
            handler.handle(ctx);
            return null;
        }).when(invoker).invoke(any(TaskDefinition.class), any(TaskContext.class));
        return invoker;
    }

    private static TaskDefinition def(
            String taskId, String name, Duration timeout, int maxRetries, Map<String, Object> params) {
        return new TaskDefinition(
                taskId, name, true, "cron", "0 0 0 1 1 ?",
                "test-handler", timeout, maxRetries, null, false, false, null, null, params
        );
    }

    private static ExecutionRecord record(String executionId) {
        LocalDateTime now = LocalDateTime.now();
        return new ExecutionRecord(
                executionId, "task", "0 0 0 1 1 ?", Map.of(),
                now, now, now, ExecutionStatus.SUCCESS, 1, null, null
        );
    }

    private static ScheduledThreadPoolExecutor newPolicyTestScheduler(boolean removeOnCancelPolicy) {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "policy-test-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(removeOnCancelPolicy);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return scheduler;
    }

    private static ScheduledThreadPoolExecutor timeoutScheduler(TaskExecutorWrapper wrapper) {
        try {
            Field field = TaskExecutorWrapper.class.getDeclaredField("timeoutScheduler");
            field.setAccessible(true);
            return (ScheduledThreadPoolExecutor) field.get(wrapper);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int queueSize(TaskExecutorWrapper wrapper) {
        ScheduledThreadPoolExecutor scheduler = timeoutScheduler(wrapper);
        return scheduler == null ? 0 : scheduler.getQueue().size();
    }

    private static boolean removeOnCancelPolicy(TaskExecutorWrapper wrapper) {
        ScheduledThreadPoolExecutor scheduler = timeoutScheduler(wrapper);
        assertNotNull(scheduler, "触发后应已懒加载超时定时器");
        return scheduler.getRemoveOnCancelPolicy();
    }

    private static long[] latencies(long[] submitTimes, AtomicLongArray startTimes, int n) {
        long[] latencies = new long[n];
        for (int i = 0; i < n; i++) {
            long start = startTimes.get(i);
            latencies[i] = start - submitTimes[i];
        }
        return latencies;
    }

    private static long percentile(long[] values, double percentile) {
        long[] sorted = values.clone();
        Arrays.sort(sorted);
        int index = (int) Math.ceil(percentile * sorted.length) - 1;
        index = Math.max(0, Math.min(sorted.length - 1, index));
        return sorted[index];
    }

    private static long maxOf(long[] values) {
        return Arrays.stream(values).max().orElse(0L);
    }

    private static boolean waitUntil(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static boolean fullPerf() {
        return Boolean.getBoolean("scheduler.perf.full")
                || "true".equalsIgnoreCase(System.getenv("SCHEDULER_PERF_FULL"));
    }

    private static long configuredSleepMs() {
        String configured = System.getProperty("scheduler.perf.sleep.ms");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("SCHEDULER_PERF_SLEEP_MS");
        }
        if (configured != null && !configured.isBlank()) {
            return Long.parseLong(configured.trim());
        }
        return fullPerf() ? 30_000L : 500L;
    }

    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static long usedHeapAfterGc() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(30);
        }
        return usedHeap();
    }

    private static long processCpuNanos() {
        try {
            java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
            if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
                return sun.getProcessCpuTime();
            }
        } catch (Throwable ignored) {
            // 非 HotSpot 或不可用则返回 -1
        }
        return -1L;
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static double mb(long bytes) {
        return bytes / (1024.0 * 1024.0);
    }

    private static final class Recorded {
        final ExecutionRecord record;
        final long nanoTime;

        Recorded(ExecutionRecord record, long nanoTime) {
            this.record = record;
            this.nanoTime = nanoTime;
        }
    }

    private static final class CapturingHistory {
        final List<Recorded> items = new CopyOnWriteArrayList<>();
        final ExecutionHistoryStore store = new ExecutionHistoryStore(event -> {
            if (event instanceof ExecutionRecordEvent recordEvent) {
                items.add(new Recorded(recordEvent.record(), System.nanoTime()));
            }
        });

        long count(ExecutionStatus status) {
            return items.stream().filter(r -> r.record.status() == status).count();
        }
    }

    private static final class ProbeResult {
        final long created;
        final int completed;
        final long p50Nanos;
        final long p99Nanos;
        final long maxNanos;
        final long totalNanos;
        final long alivePeak;
        final int queueAfter;
        final boolean policy;

        ProbeResult(long created, int completed, long p50Nanos, long p99Nanos, long maxNanos,
                long totalNanos, long alivePeak, int queueAfter, boolean policy) {
            this.created = created;
            this.completed = completed;
            this.p50Nanos = p50Nanos;
            this.p99Nanos = p99Nanos;
            this.maxNanos = maxNanos;
            this.totalNanos = totalNanos;
            this.alivePeak = alivePeak;
            this.queueAfter = queueAfter;
            this.policy = policy;
        }
    }

    private static final class SleepResult {
        final long created;
        final long alivePeak;
        final long heapBefore;
        final long heapDuring;
        final long heapAfterGc;

        SleepResult(long created, long alivePeak, long heapBefore, long heapDuring, long heapAfterGc) {
            this.created = created;
            this.alivePeak = alivePeak;
            this.heapBefore = heapBefore;
            this.heapDuring = heapDuring;
            this.heapAfterGc = heapAfterGc;
        }
    }
}
