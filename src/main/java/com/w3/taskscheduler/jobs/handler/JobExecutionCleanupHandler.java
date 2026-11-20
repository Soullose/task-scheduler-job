package com.w3.taskscheduler.jobs.handler;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.stereotype.Service;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.persistence.repository.ExecutionRecordRepository;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 历史执行记录清理任务：清理
 * {@code t_job_execution}（{@link com.w3.taskscheduler.core.persistence.entity.JobExecutionPO}）。
 *
 * <p>
 * <b>清理规则</b>（与调度定义解耦，规则本身硬编码在本类中）：
 * <ul>
 * <li>只清理 {@code execution_status = 'SUCCESS'} 和 {@code 'SKIPPED'} 的记录——
 * RUNNING/FAILED/TIMEOUT/INTERRUPTED 一律不动，失败记录需要保留用于排查；</li>
 * <li>保留最近 {@value #RETENTION_HOURS} 小时：删除 {@code end_at < 当前时间 - 12h} 的记录，
 * 时间基准取 {@code end_at}；</li>
 * <li>物理删除（DELETE），不做逻辑删除/归档。</li>
 * </ul>
 *
 * <p>
 * <b>分批 + 并发 + 虚拟线程策略</b>：SUCCESS 与 SKIPPED 两条清理流水线各跑在一个
 * <b>虚拟线程</b>上（{@link Executors#newVirtualThreadPerTaskExecutor()}），
 * 并发度由<b>公平模式</b>的 {@link Semaphore} 控制（FIFO 排队，不会饥饿）；
 * 虚拟线程在 {@code acquire()} / JDBC 阻塞上 park 时自动卸载载体线程，不占用平台线程。
 * 每条流水线内每批最多 {@value #BATCH_SIZE} 条、循环删到某批不足一批为止，
 * 单批一个独立事务（见 {@link ExecutionRecordRepository#deleteSuccessBatchBefore} /
 * {@link ExecutionRecordRepository#deleteSkipBatchBefore}），不会产生超长事务或长时间锁表。
 * 主线程通过 {@link Future#get()} 等待全部流水线结束，并把子线程异常解包后原样抛出。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobExecutionCleanupHandler implements ScheduledTaskHandler {

    /** 保留期：只删除 end_at 早于「当前时间 - 12 小时」的记录 */
    private static final int RETENTION_HOURS = 12;

    /** 单批删除条数：分批循环删除，控制单事务大小与锁表时长 */
    private static final int BATCH_SIZE = 1000;

    /**
     * 并发清理的最大并行度（同时持有许可的流水线数）。
     * 该值限制的是对 DB 的并发 DELETE 数，与载体线程数无关；
     * 公平模式保证等待方按请求顺序获得许可，新增清理维度时也不会饥饿。
     */
    private static final int MAX_CONCURRENCY = 2;

    private final ExecutionRecordRepository repository;

    @Override
    public void execute(TaskContext ctx) throws Exception {
        Instant cutoff = Instant.now().minus(RETENTION_HOURS, ChronoUnit.HOURS);

        // 公平模式：true 表示按请求许可的先后顺序（FIFO）分配，避免线程饥饿
        Semaphore semaphore = new Semaphore(MAX_CONCURRENCY, true);
        AtomicLong successTotal = new AtomicLong();
        AtomicLong skippedTotal = new AtomicLong();

        // 每条清理流水线一个虚拟线程；close() 会等待全部虚拟线程结束后才返回
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> successFuture = executor.submit(() -> {
                cleanup(
                        ctx, "SUCCESS", cutoff, semaphore,
                        repository::deleteSuccessBatchBefore, successTotal
                );
                return null;
            });
            Future<?> skippedFuture = executor.submit(() -> {
                cleanup(
                        ctx, "SKIPPED", cutoff, semaphore,
                        repository::deleteSkipBatchBefore, skippedTotal
                );
                return null;
            });

            // 等待两条流水线结束；即使前者先失败，try-with-resources 的 close()
            // 也会等后者完成后才退出，保证不会有半途而废的虚拟线程
            await(successFuture);
            await(skippedFuture);
        }

        log.info(
                "[{}] 清理完成：删除 end_at < {} 的执行记录共 {} 条"
                        + "（SUCCESS={}、SKIPPED={}，保留最近 {} 小时）",
                ctx.task().name(), cutoff,
                successTotal.get() + skippedTotal.get(),
                successTotal.get(), skippedTotal.get(), RETENTION_HOURS
        );
    }

    /**
     * 单条清理流水线：公平获取许可 → 分批循环删除 → 释放许可。
     *
     * <p>
     * 运行在虚拟线程上：{@code semaphore.acquire()} 是 AQS 的 park，虚拟线程会正确
     * 卸载载体线程，不会 pin；JDBC 阻塞同理。许可的释放放在 finally，保证不泄漏。
     */
    private void cleanup(TaskContext ctx,
            String label,
            Instant cutoff,
            Semaphore semaphore,
            BatchDeleter deleter,
            AtomicLong totalCounter) throws Exception {
        boolean permitAcquired = false;
        try {
            semaphore.acquire(); // 公平模式：按 FIFO 顺序排队；虚拟线程 park 不占载体
            permitAcquired = true;

            long total = 0;
            int batch;
            do {
                batch = deleter.deleteBatch(cutoff, BATCH_SIZE);
                total += batch;
                log.debug(
                        "[{}] {} 分批清理中：本批删除 {} 条，累计 {} 条（cutoff={}）",
                        ctx.task().name(), label, batch, total, cutoff
                );
            } while (batch == BATCH_SIZE);

            totalCounter.set(total);
            log.info(
                    "[{}] {} 清理完成：删除 end_at < {} 的记录共 {} 条（保留最近 {} 小时）",
                    ctx.task().name(), label, cutoff, total, RETENTION_HOURS
            );
        } finally {
            if (permitAcquired) {
                semaphore.release();
            }
        }
    }

    /** 等待单个虚拟线程任务结束，并把 ExecutionException 解包为原始异常抛出 */
    private static void await(Future<?> future) throws Exception {
        try {
            future.get();
        } catch (InterruptedException e) {
            // 恢复中断标记，交由调度框架决定是否终止
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }

    /** 单批删除函数式接口，便于把 SUCCESS / SKIPPED 两条流水线复用同一套并发骨架 */
    @FunctionalInterface
    private interface BatchDeleter {
        int deleteBatch(Instant cutoff, int batchSize);
    }
}