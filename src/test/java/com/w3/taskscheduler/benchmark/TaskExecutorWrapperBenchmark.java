package com.w3.taskscheduler.benchmark;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.w3.taskscheduler.core.exec.TaskExecutorWrapper;
import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.model.TaskDefinition;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

/**
 * {@link TaskExecutorWrapper#submit(TaskDefinition)} 单次触发同步路径基准。
 *
 * <p>注入同步直通执行器（{@link DirectExecutorService}）在当前线程内联执行，剔除虚拟线程调度抖动，
 * 只度量包装层自身固定开销：并发闸门、FutureTask/超时/重试骨架、执行记录构建、事件发布与
 * {@link TaskInvoker} 调用。用于对比 P0-1（单虚拟线程改造）与 P1-5（热路径减分配）改动前后的差异；
 * 配合 {@code -prof gc} 可观察每次触发的分配量。</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class TaskExecutorWrapperBenchmark {

    private AnnotationConfigApplicationContext context;
    private TaskExecutorWrapper wrapper;
    private TaskDefinition def;

    @Setup(Level.Trial)
    public void setUp() {
        context = new AnnotationConfigApplicationContext();
        context.registerBean("noopHandler", NoopHandler.class);
        context.register(TaskInvoker.class);
        context.refresh();
        TaskInvoker invoker = context.getBean(TaskInvoker.class);
        // 事件发布器空实现：隔离 Spring 事件总线开销，仅保留封装层与记录构建成本
        ApplicationEventPublisher noopPublisher = event -> {};
        ExecutionHistoryStore history = new ExecutionHistoryStore(noopPublisher);
        wrapper = new TaskExecutorWrapper(new DirectExecutorService(), invoker, history);
        def = new TaskDefinition(
                "bench-task", "bench-task", true, "cron", "0 0 0 1 1 ?",
                NoopHandler.class.getName(), Duration.ofSeconds(60), 0, null, false, false, null, null, Map.of()
        );
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (wrapper != null) {
            wrapper.destroy();
        }
        context.close();
    }

    @Benchmark
    public void submitAndRunInline() {
        wrapper.submit(def);
    }

    public static class NoopHandler implements ScheduledTaskHandler {
        static long calls;

        @Override
        public void execute(TaskContext ctx) {
            calls++;
        }
    }

    /** 同步直通执行器：execute 在当前线程直接执行，避免虚拟线程调度噪声 */
    private static final class DirectExecutorService extends AbstractExecutorService {
        private volatile boolean shutdown;

        @Override
        public void execute(Runnable command) {
            if (shutdown) {
                throw new RejectedExecutionException("direct executor is shut down");
            }
            command.run();
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }
    }
}
