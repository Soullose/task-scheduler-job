package com.w3.taskscheduler.benchmark;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.model.TaskDefinition;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

/**
 * {@link TaskInvoker} 调用热路径基准：
 * <ul>
 * <li>接口 Bean 通道：按 FQCN 命中预构建索引，{@code handlerCount} 参数观察耗时是否与 handler 数量无关；</li>
 * <li>反射通道：Spring Bean（复用同一 Bean 实例）与普通类（每次调用新建实例）；</li>
 * <li>{@link TaskInvoker#canResolve(String)}：类可加载性缓存命中路径。</li>
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class TaskInvokerBenchmark {

    private static final LocalDateTime TRIGGERED_AT = LocalDateTime.of(2026, 1, 1, 0, 0);

    /** 容器内注册的 handler 总数（含主 handler）；用于对比缓存前后是否随 handler 数量线性增长 */
    @Param({"1", "16"})
    public int handlerCount;

    private AnnotationConfigApplicationContext context;
    private TaskInvoker invoker;
    private TaskDefinition beanDef;
    private TaskContext beanCtx;
    private TaskDefinition reflectiveBeanDef;
    private TaskContext reflectiveBeanCtx;
    private TaskDefinition reflectionDef;
    private TaskContext reflectionCtx;

    @Setup(Level.Trial)
    public void setUp() {
        context = new AnnotationConfigApplicationContext();
        // 额外 handler 先注册：原线性扫描实现需要遍历它们才能命中主 handler，缓存索引后不再受影响
        for (int i = 1; i < handlerCount; i++) {
            context.registerBean("extraHandler" + i, ScheduledTaskHandler.class, () -> ctx -> {});
        }
        context.registerBean("noopBeanHandler", NoopBeanHandler.class);
        context.registerBean("reflectiveBeanHandler", ReflectiveBeanHandler.class);
        context.register(TaskInvoker.class);
        context.refresh();
        invoker = context.getBean(TaskInvoker.class);

        beanDef = def(NoopBeanHandler.class.getName());
        beanCtx = new TaskContext("exec-bean", beanDef, TRIGGERED_AT);
        reflectiveBeanDef = def(ReflectiveBeanHandler.class.getName());
        reflectiveBeanCtx = new TaskContext("exec-reflective-bean", reflectiveBeanDef, TRIGGERED_AT);
        reflectionDef = def(PlainReflectionHandler.class.getName());
        reflectionCtx = new TaskContext("exec-reflection", reflectionDef, TRIGGERED_AT);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        context.close();
    }

    @Benchmark
    public void invokeInterfaceBeanByFqcn() throws Exception {
        invoker.invoke(beanDef, beanCtx);
    }

    @Benchmark
    public void invokeReflectiveBean() throws Exception {
        invoker.invoke(reflectiveBeanDef, reflectiveBeanCtx);
    }

    @Benchmark
    public void invokeReflectionNewInstance() throws Exception {
        invoker.invoke(reflectionDef, reflectionCtx);
    }

    @Benchmark
    public boolean canResolveCachedHandler() {
        return invoker.canResolve(PlainReflectionHandler.class.getName());
    }

    private static TaskDefinition def(String handler) {
        return new TaskDefinition(
                "bench-task", "bench-task", true, "cron", "0 0 0 1 1 ?", handler,
                Duration.ofSeconds(60), 0, null, false, false, null, null, Map.of()
        );
    }

    public static class NoopBeanHandler implements ScheduledTaskHandler {
        static long calls;

        @Override
        public void execute(TaskContext ctx) {
            calls++;
        }
    }

    public static class ReflectiveBeanHandler {
        static long calls;

        public void execute(TaskContext ctx) {
            calls++;
        }
    }

    public static class PlainReflectionHandler {
        static long calls;

        public PlainReflectionHandler() {
        }

        public void execute(TaskContext ctx) {
            calls++;
        }
    }
}
