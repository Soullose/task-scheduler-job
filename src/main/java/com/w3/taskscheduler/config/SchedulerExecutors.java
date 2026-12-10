package com.w3.taskscheduler.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.w3.taskscheduler.monitor.CountingExecutorService;

/**
 * 调度库自持的线程基础设施：触发线程池（平台线程，只负责触发）+ 业务虚拟线程执行器。
 *
 * <p>
 * <b>为什么由本类自持、而不注册成 {@code TaskScheduler} / {@code ExecutorService} 类型的 Bean</b>：
 * 作为库被宿主引用时，一旦容器里出现这两类 Bean，Spring Boot 的
 * {@code TaskSchedulingAutoConfiguration} / {@code TaskExecutionAutoConfiguration} 会整体退让，
 * 宿主自己的 {@code @Scheduled} / {@code @Async} 会改用调度库的线程池（触发池默认只有 2 个平台线程），
 * 宿主自己再声明同名 Bean 时还会直接触发 Bean 定义覆盖冲突。因此宿主模式下这两个执行器只由本类持有，
 * 通过 {@link #taskScheduler()} / {@link #virtualExecutor()} 显式注入到调度库组件，不进入宿主容器。
 *
 * <p>
 * 独立应用模式（{@code com.w3.taskscheduler} 被自身启动类扫描）仍沿用
 * {@link SchedulingConfig} / {@link VirtualThreadExecutorConfig} 注册的同名 Bean，行为不变；
 * 两条路径共用本类的工厂方法，保证线程池参数只有一份定义。
 */
public class SchedulerExecutors implements DisposableBean {

    private final ThreadPoolTaskScheduler taskScheduler;

    private final CountingExecutorService virtualExecutor;

    public SchedulerExecutors(SchedulerProperties props) {
        this.taskScheduler = newTaskScheduler(props);
        // 自持实例不归 Spring 生命周期管理，需要自行初始化（Bean 方式下由容器调用 afterPropertiesSet）
        this.taskScheduler.afterPropertiesSet();
        this.virtualExecutor = newVirtualExecutor();
    }

    /**
     * 创建触发线程池（<b>不</b>调用 {@code afterPropertiesSet}，交由调用方初始化：
     * Bean 方式下由容器完成，自持方式下由 {@link #SchedulerExecutors} 完成）。
     */
    public static ThreadPoolTaskScheduler newTaskScheduler(SchedulerProperties props) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(props.getSchedulerPoolSize()); // 默认 2
        scheduler.setThreadNamePrefix("sched-trigger-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false); // 触发任务微秒级，不等
        scheduler.setAwaitTerminationSeconds(0);
        // 取消注册（reload/停用/删除任务）时立即从 DelayedWorkQueue 摘掉已取消的条目。
        // 默认 false 时被取消的周期任务会一直留在队列里直到它「下次到期」，长周期任务（如每天 00:00 的
        // 清理任务）在反复 reload 下会累积大量已取消条目，属于隐性的堆增长。
        scheduler.setRemoveOnCancelPolicy(true);
        // scheduler.setClock(Clock.system(props.getTimezone()));
        return scheduler;
    }

    /** 创建业务虚拟线程执行器（自计数包装，供监控指标读取存活数/创建数）。 */
    public static CountingExecutorService newVirtualExecutor() {
        ExecutorService delegate = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("vt-scheduler-vt-", 0).factory()
        );
        return new CountingExecutorService(delegate);
    }

    /** 触发线程池：cron / interval 的触发由它调度（只做提交，不执行业务）。 */
    public ThreadPoolTaskScheduler taskScheduler() {
        return taskScheduler;
    }

    /** 业务虚拟线程执行器：任务业务逻辑运行在它上面。 */
    public ExecutorService virtualExecutor() {
        return virtualExecutor;
    }

    /** 自计数执行器本体：{@code scheduler.vt.*} 指标读取其计数。 */
    public CountingExecutorService countingExecutor() {
        return virtualExecutor;
    }

    /**
     * 容器销毁兜底：正常停机由 {@link com.w3.taskscheduler.core.scheduler.SchedulerLifecycle} 先收尾，
     * 这里只负责不留下未关闭的线程池（启动失败 / 测试上下文等未走到停机流程的场景）。
     */
    @Override
    public void destroy() {
        taskScheduler.destroy();
        if (!virtualExecutor.isShutdown()) {
            virtualExecutor.shutdownNow();
        }
    }
}
