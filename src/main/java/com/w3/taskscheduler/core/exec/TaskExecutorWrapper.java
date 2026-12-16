package com.w3.taskscheduler.core.exec;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import com.github.f4b6a3.uuid.UuidCreator;
import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.ExecutionRecord;
import com.w3.taskscheduler.core.model.ExecutionStatus;
import com.w3.taskscheduler.core.model.Outcome;
import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.model.TaskDefinition;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 任务执行包装器：负责一次任务触发的完整生命周期。
 * <ul>
 * <li>按 {@code allowConcurrent} 决定是否使用 Semaphore 做任务级并发闸门，默认串行，避免同一任务重叠执行；</li>
 * <li>将实际执行提交到虚拟线程，调度线程不被业务阻塞；</li>
 * <li>每次触发只创建一条业务虚拟线程：超时由独立单线程定时器到点后中断业务线程并记录 TIMEOUT，
 * 不再额外创建一条阻塞等待 {@code future.get} 的虚拟线程；</li>
 * <li>业务失败时按 {@code maxRetries} 顺序重试，两次尝试之间等待 {@code retryDelay}（未配置、0
 * 或负数则立即重试）；每次触发最终都会生成一条执行记录；</li>
 * <li>catch(Throwable) 隔离单个任务的异常，不影响调度器与其他任务。</li>
 * </ul>
 *
 * <p>
 * <b>并发闸门的生命周期（防内存堆积的关键）</b>：闸门由真正执行业务的虚拟线程在
 * <b>业务实际结束</b>时释放，而不是在 {@code timeout} 到点、写下 TIMEOUT 记录时释放。
 * 原因是超时中断是<b>协作式</b>的：定时器 {@code Thread.interrupt()} 只保证发出中断信号，
 * 业务若不响应中断（不可中断的 IO/锁等待/忽略 InterruptedException）会继续在后台运行，
 * 其整个对象图（大报文、附件字节、查询结果集……）仍被强引用。若此时就归还闸门，
 * 下一次触发会立刻启动同一任务的又一份执行，超时越久堆积越多（每份都占着堆），
 * 最终把堆吃光——这正是"进程跑不长"的根因之一。
 * 因此超时后闸门<b>保持占用</b>，后续触发一律记 SKIPPED 并直接返回，
 * 直到那份执行真正结束为止（单任务同时最多只有一份在跑）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskExecutorWrapper implements DisposableBean {
    private final ExecutorService virtualThreadExecutor; // 虚拟线程执行器
    private final TaskInvoker taskInvoker; // 反射调用任务 handler（FQCN + execute(TaskContext)）
    private final ExecutionHistoryStore history; // 执行记录出口：发布事件供持久化/查询
    private final Map<String, Semaphore> gates = new ConcurrentHashMap<>(); // 按 taskId 隔离的并发闸门（仅 allowConcurrent=false
                                                                            // 时使用）

    /** 任务未显式配置 timeout 时的兜底超时，避免 timeout 为 null 直接 NPE */
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

    /** 独立超时定时器（懒加载）：单线程只负责到点中断业务线程并写 TIMEOUT，避免每条触发多出等待虚拟线程 */
    private volatile ScheduledThreadPoolExecutor timeoutScheduler;

    /** 容器销毁后拒绝再创建/调度超时任务 */
    private volatile boolean destroyed;

    /**
     * 提交一次任务触发：
     * <ol>
     * <li>非并发任务先抢闸门，抢不到说明上一轮还在执行（含超时后仍在后台收尾的那一轮），
     * 直接生成 SKIPPED 记录并返回，不排队、不派生新执行；</li>
     * <li>抢到闸门后把实际执行放入虚拟线程，闸门由业务线程在真正结束时释放。</li>
     * </ol>
     *
     * @param def 本次触发的任务定义
     */
    public void submit(TaskDefinition def) {
        try {
            // 每次触发只派发一条虚拟线程（业务线程自身同步执行重试，超时由独立定时器中断）
            virtualThreadExecutor.execute(() -> executeWithGate(def));
        } catch (RejectedExecutionException e) {
            // 执行器已关闭/拒绝：尚未抢闸门，无需归还许可；业务未开始，attempts 为 0
            history.add(ExecutionRecord.start(def).fail(ExecutionStatus.FAILED, "任务提交被拒绝：" + e.getMessage()));
        }
    }

    /**
     * 遗忘指定任务的并发闸门（任务被注销/停用后调用），避免 {@code gates} 条目只增不减。
     * <p>
     * 仅当闸门当前空闲（仍有 1 个许可）时才移除：先用 {@code tryAcquire} 占住再移除，
     * 保证不会把「正在被某次执行持有」的闸门从映射里摘掉——否则下一次提交会新建一个闸门，
     * 同一任务又可能出现两份并发执行。闸门仍在占用时保留条目，是刻意为之的安全取舍。
     *
     * @param taskId 任务 ID
     */
    public void forgetGate(String taskId) {
        Semaphore gate = gates.get(taskId);
        if (gate == null) {
            return;
        }
        if (!gate.tryAcquire()) {
            log.debug("event=gate.forget.skip taskId={} 闸门仍被占用（执行收尾中），保留条目", taskId);
            return;
        }
        try {
            gates.remove(taskId, gate);
        } finally {
            gate.release();
        }
    }

    private void executeWithGate(TaskDefinition def) {
        // allowConcurrent=true 时不用闸门，允许同一任务并发执行；否则每个 taskId 一个 Semaphore(1)
        boolean concurrent = Boolean.TRUE.equals(def.allowConcurrent());
        Semaphore gate = concurrent ? null
                : gates.computeIfAbsent(def.taskId(), k -> new Semaphore(1));
        // 闸门被占用 → 上一轮尚未真正结束（可能是超时后仍在后台运行的那一轮），跳过本次触发（不排队）
        if (gate != null && !gate.tryAcquire()) {
            history.add(ExecutionRecord.skipped(def, "任务还在执行中....."));
            return;
        }
        runSingleTrigger(def, gate);
    }

    /**
     * 单虚拟线程执行一次触发：超时控制交给独立定时器，本线程同步执行业务与重试，并在业务真正结束时释放闸门。
     * <ul>
     * <li>终态唯一性由 {@link TriggerState#finished} 的 CAS 仲裁：业务线程完成与超时定时器谁先抢到谁写记录，
     * 另一方静默退出；</li>
     * <li>定时器到点只会中断业务线程并写入 TIMEOUT 记录，<b>不会</b>释放闸门——业务不响应中断仍在后台运行时
     * 闸门保持占用，后续触发记 SKIPPED，保证单任务同时最多一份执行；</li>
     * <li>闸门只由本方法在 finally 中释放一次（提交被拒发生在抢闸门之前，无需释放）。</li>
     * </ul>
     *
     * @param def 任务定义
     * @param gate 任务级并发闸门（{@code allowConcurrent=true} 时为 {@code null}）
     */
    private void runSingleTrigger(TaskDefinition def, Semaphore gate) {
        ExecutionRecord.Builder rec = null;
        TriggerState state = null;
        ScheduledFuture<?> timer = null;
        ExecutionStatus status = null;
        String message = null;
        int attempts = 0;
        try {
            rec = ExecutionRecord.start(def);
            state = new TriggerState(rec, Thread.currentThread());
            timer = scheduleTimeout(state, def, resolveTimeout(def));
            Outcome outcome = runWithRetry(def, rec, state);
            status = outcome.status();
            message = outcome.message();
            attempts = outcome.attempts();
        } catch (RuntimeException e) {
            if (state == null) {
                throw e;
            }
            // 任何未预期异常统一记为 FAILED
            status = ExecutionStatus.FAILED;
            message = "任务异常：" + e.getMessage();
            attempts = state.attempts;
        } finally {
            boolean claimed = status != null && state != null && state.finished.compareAndSet(false, true);
            if (timer != null) {
                timer.cancel(false);
            }
            // 关键：业务真正结束（或异常退出）才归还闸门；且保持旧实现顺序——先释放闸门再发布终态记录，
            // 避免慢事件监听延长闸门占用导致后续触发被误判 SKIPPED
            if (gate != null) {
                gate.release();
            }
            if (claimed) {
                publishTerminal(state, status, message, attempts);
            }
        }
    }

    /**
     * 带顺序重试的实际业务执行（运行在唯一业务虚拟线程中）：
     * <ol>
     * <li>每轮循环 attempt 自增并同步到 {@link TriggerState#attempts}，调用 {@link TaskInvoker#invoke} 执行 handler；</li>
     * <li>成功 → 返回 SUCCESS（写入真实尝试次数）；</li>
     * <li>被中断 → 返回 INTERRUPTED 并结束；</li>
     * <li>其他 Throwable → 未超过 maxRetries 则按 {@code retryDelay} 等待后继续下一轮，超过则返回 FAILED 放弃。</li>
     * </ol>
     * 重试等待算在同一次触发的 {@code timeout} 里：超时定时器中断或停机会打断 {@code Thread.sleep}，
     * 此时放弃剩余重试。所有终态的 attempts 均为「已开始的尝试次数（含正在执行的那一次）」；
     * 业务未开始就被超时/拒绝时为 0。
     *
     * @param def 任务定义
     * @param rec 当前触发对应的执行记录构建器
     * @param state 本次触发的跨线程协调状态（attempts/timedOut/finished）
     */
    private Outcome runWithRetry(TaskDefinition def, ExecutionRecord.Builder rec, TriggerState state) {
        int attempt = 0;
        while (true) {
            if (state.timedOut || Thread.currentThread().isInterrupted()) {
                return Outcome.interrupted(attempt);
            }
            attempt++;
            state.attempts = attempt;

            try {
                taskInvoker.invoke(
                        def, new TaskContext(UuidCreator.getTimeOrderedEpoch().toString(), def, rec.triggeredAt())
                );
                if (state.timedOut || Thread.currentThread().isInterrupted()) {
                    return Outcome.interrupted(attempt);
                }
                return Outcome.success(attempt);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return Outcome.interrupted(attempt); // 放弃剩余重试（终态记录统一由外层按仲裁结果写入）
            } catch (Throwable t) {
                // 已被取消（超时定时器 interrupt / 停机 shutdownNow）→ 中断状态下的重试没有意义：
                // 虚拟线程被中断后 socket 已被 JDK 关闭，后续请求只会继续抛 "Closed by interrupt"，
                // 既浪费重试次数，也会把「取消」误记成业务失败。
                if (state.timedOut || Thread.currentThread().isInterrupted()) {
                    log.warn("任务[{}] 执行线程已被中断（任务超时或停机），放弃剩余重试", def.name());
                    return Outcome.interrupted(attempt);
                }
                if (attempt > def.maxRetries()) {
                    log.error(
                            "任务[{}] 重试 {} 次后仍失败，放弃（不影响调度器与其他任务）",
                            def.name(), attempt, t
                    );
                    return Outcome.failed(attempt, t.getMessage());
                }
                try {
                    awaitRetryDelay(def, attempt, t);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.warn("任务[{}] 重试等待被中断，放弃剩余重试", def.name());
                    return Outcome.interrupted(attempt);
                }
            }
        }
    }

    /**
     * 失败且仍有剩余重试时，等待 {@code retryDelay} 再进入下一轮。
     * 未配置、0 或负数表示立即重试。等待可被中断（超时取消 / 停机）。
     */
    private static void awaitRetryDelay(TaskDefinition def, int attempt, Throwable cause) throws InterruptedException {
        Duration delay = def.retryDelay();
        if (delay == null || delay.isZero() || delay.isNegative()) {
            return;
        }
        log.warn("任务[{}] 第 {} 次执行失败，{} 后重试：{}", def.name(), attempt, delay, cause.toString());
        Thread.sleep(delay);
    }

    /** 任务未显式配置 timeout（或配置为非正数）时的兜底超时，避免 schedule 0/负数或 NPE */
    private static Duration resolveTimeout(TaskDefinition def) {
        Duration timeout = def.timeout();
        if (timeout == null) {
            log.warn("任务 [{}] 未配置 timeout，使用默认值 {}", def.name(), DEFAULT_TIMEOUT);
            return DEFAULT_TIMEOUT;
        }
        if (timeout.isZero() || timeout.isNegative()) {
            return DEFAULT_TIMEOUT;
        }
        return timeout;
    }

    /** 发布本线程（CAS 胜出）持有的终态执行记录 */
    private void publishTerminal(TriggerState state, ExecutionStatus status, String message, int attempt) {
        state.rec.noteAttempt(attempt);
        if (status == ExecutionStatus.SUCCESS) {
            history.add(state.rec.succeed(attempt));
        } else {
            history.add(state.rec.fail(status, message));
        }
    }

    /** 为本次触发调度超时中断任务；定时器已销毁/停止时返回 null（不再施加超时控制） */
    private ScheduledFuture<?> scheduleTimeout(TriggerState state, TaskDefinition def, Duration timeout) {
        ScheduledThreadPoolExecutor scheduler = timeoutScheduler();
        if (scheduler == null) {
            return null;
        }
        try {
            return scheduler.schedule(
                    () -> onTimeout(state, def, timeout), timeout.toMillis(), TimeUnit.MILLISECONDS
            );
        } catch (RejectedExecutionException e) {
            log.debug("超时定时器已停止，本次触发不再调度超时任务 taskId={}", def.taskId());
            return null;
        }
    }

    /** 超时定时器到点回调：仲裁成功才写 TIMEOUT 并中断业务线程，绝不释放闸门 */
    private void onTimeout(TriggerState state, TaskDefinition def, Duration timeout) {
        if (!state.finished.compareAndSet(false, true)) {
            return; // 业务已先完成，超时任务让位
        }
        state.timedOut = true;
        int attempts = state.attempts;
        state.worker.interrupt();
        try {
            state.rec.noteAttempt(attempts);
            history.add(state.rec.fail(ExecutionStatus.TIMEOUT, "任务超时：" + timeout));
            if (attempts > 0) {
                log.warn(
                        "event=task.stuck taskId={} name={} 已超时但执行尚未结束：并发闸门保持占用，"
                                + "后续触发将记为 SKIPPED，直至该次执行真正结束（必要时请停用该任务并重启进程）",
                        def.taskId(), def.name()
                );
            }
        } catch (Throwable t) {
            // 定时器线程必须隔离异常，避免影响其他任务的超时调度
            log.warn("任务超时记录写入失败 taskId={} name={}", def.taskId(), def.name(), t);
        }
    }

    /**
     * 超时定时器：单线程 daemon，只负责到点中断并写 TIMEOUT；懒加载，避免仅构造包装器的测试/桩对象也启动线程。
     */
    private ScheduledThreadPoolExecutor timeoutScheduler() {
        ScheduledThreadPoolExecutor scheduler = timeoutScheduler;
        if (scheduler != null) {
            return scheduler;
        }
        if (destroyed) {
            return null;
        }
        synchronized (this) {
            if (timeoutScheduler == null && !destroyed) {
                ScheduledThreadPoolExecutor created = new ScheduledThreadPoolExecutor(1, r -> {
                    Thread thread = new Thread(r, "sched-timeout-watchdog");
                    thread.setDaemon(true);
                    return thread;
                });
                // 正常完成会 cancel 尚未到点的超时任务；必须开启才能在 cancel 时立即从 DelayedWorkQueue 移除，
                // 否则默认 60s 的已取消条目会在队列里滞留到 deadline，高频触发下形成堆积
                created.setRemoveOnCancelPolicy(true);
                created.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                timeoutScheduler = created;
            }
            return timeoutScheduler;
        }
    }

    /** 容器销毁兜底：停止超时定时器（正常停机时按 Spring 生命周期晚于 SchedulerLifecycle.stop 执行业务收尾） */
    @Override
    public void destroy() {
        destroyed = true;
        ScheduledThreadPoolExecutor scheduler = timeoutScheduler;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 单次触发的跨线程协调状态：业务虚拟线程与超时定时器共享 */
    private static final class TriggerState {
        final ExecutionRecord.Builder rec;
        final Thread worker;
        /** 终态唯一仲裁：业务完成 or 超时，谁 CAS 成功谁写记录 */
        final AtomicBoolean finished = new AtomicBoolean(false);
        /** 已开始尝试次数（volatile 供超时定时器读取） */
        volatile int attempts;
        /** 是否已被超时定时器判定超时（业务线程用于放弃重试/避免重复记录） */
        volatile boolean timedOut;

        TriggerState(ExecutionRecord.Builder rec, Thread worker) {
            this.rec = rec;
            this.worker = worker;
        }
    }
}
