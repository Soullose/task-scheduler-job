package com.w3.taskscheduler.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ResourceLoader;

import com.w3.taskscheduler.core.config.DatabaseTaskConfigLoader;
import com.w3.taskscheduler.core.config.TaskConfigLoader;
import com.w3.taskscheduler.core.config.TaskConfigSource;
import com.w3.taskscheduler.core.exec.TaskExecutorWrapper;
import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.history.ExecutionPersistExecutor;
import com.w3.taskscheduler.core.history.JobExecutionEventWriter;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.persistence.repository.ExecutionRecordRepository;
import com.w3.taskscheduler.core.persistence.repository.SchedulerJobRepository;
import com.w3.taskscheduler.core.scheduler.DefaultSchedulerService;
import com.w3.taskscheduler.core.scheduler.SchedulerLifecycle;
import com.w3.taskscheduler.core.scheduler.SchedulerService;
import com.w3.taskscheduler.core.scheduler.TaskRegistry;
import com.w3.taskscheduler.jobs.handler.DataSyncHandler;
import com.w3.taskscheduler.jobs.handler.JobExecutionCleanupHandler;
import com.w3.taskscheduler.jobs.handler.TestHandler;
import com.w3.taskscheduler.jobs.task.SampleTask;

/**
 * 调度库核心自动配置：把调度链路上的组件注册进宿主容器。
 *
 * <p>
 * <b>边界</b>：不做包扫描，逐个显式注册本库需要对外生效的组件（Bean 名与组件扫描一致，
 * 保证 {@code handler} 按 bean 名称匹配的行为不变）；宿主自己的包仍由宿主的
 * {@code @SpringBootApplication} 正常扫描，本类不感知、也不硬编码宿主包名。
 *
 * <p>
 * <b>整体退让</b>：类级 {@link ConditionalOnMissingBean} 判定「本库组件是否已被组件扫描注册」
 * （独立应用模式下启动类就在 {@code com.w3.taskscheduler} 下）。已扫描时本自动配置整体不生效，
 * 宿主模式下才由这里注册，因此任何模式下都不会出现重复 Bean；单个 Bean 另有
 * {@link ConditionalOnMissingBean} 兜底，允许宿主用自己的实现覆盖。
 *
 * <p>
 * JPA 实体与仓库的注册见 {@link TaskSchedulerJpaAutoConfiguration}，
 * 管理端 REST 见 {@link TaskSchedulerAdminAutoConfiguration}，指标见
 * {@link TaskSchedulerMetricsAutoConfiguration}。
 */
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
@ConditionalOnMissingBean(DefaultSchedulerService.class)
@EnableConfigurationProperties(
    {SchedulerProperties.class, SchedulerMonitorProperties.class, SchedulerAlertProperties.class}
)
public class TaskSchedulerAutoConfiguration {

    /**
     * 调度库自持线程基础设施（触发线程池 + 业务虚拟线程执行器）。
     * 刻意<b>不</b>以 {@code TaskScheduler} / {@code ExecutorService} 类型暴露，避免让宿主的
     * 调度 / 异步执行自动配置退让，也避免与宿主同名 Bean 冲突。
     */
    @Bean
    @ConditionalOnMissingBean
    public SchedulerExecutors schedulerExecutors(SchedulerProperties props) {
        return new SchedulerExecutors(props);
    }

    @Bean
    @ConditionalOnMissingBean
    public TaskInvoker taskInvoker(ApplicationContext applicationContext) {
        return new TaskInvoker(applicationContext);
    }

    @Bean
    @ConditionalOnMissingBean
    public TaskConfigLoader taskConfigLoader(ResourceLoader resourceLoader, SchedulerProperties props) {
        return new TaskConfigLoader(resourceLoader, props);
    }

    @Bean
    @ConditionalOnMissingBean
    public DatabaseTaskConfigLoader databaseTaskConfigLoader(
            SchedulerJobRepository schedulerJobRepository, TaskConfigLoader taskConfigLoader) {
        return new DatabaseTaskConfigLoader(schedulerJobRepository, taskConfigLoader);
    }

    @Bean
    @ConditionalOnMissingBean
    public TaskConfigSource taskConfigSource(
            SchedulerProperties props,
            TaskConfigLoader yamlLoader,
            DatabaseTaskConfigLoader databaseLoader,
            TaskInvoker taskInvoker) {
        return new TaskConfigSource(props, yamlLoader, databaseLoader, taskInvoker);
    }

    @Bean
    @ConditionalOnMissingBean
    public ExecutionHistoryStore executionHistoryStore(ApplicationEventPublisher publisher) {
        return new ExecutionHistoryStore(publisher);
    }

    @Bean
    @ConditionalOnMissingBean
    public ExecutionPersistExecutor executionPersistExecutor() {
        return new ExecutionPersistExecutor();
    }

    @Bean
    @ConditionalOnMissingBean
    public JobExecutionEventWriter jobExecutionEventWriter(
            ExecutionRecordRepository repository, ExecutionPersistExecutor persistExecutor) {
        return new JobExecutionEventWriter(repository, persistExecutor);
    }

    @Bean
    @ConditionalOnMissingBean
    public TaskExecutorWrapper taskExecutorWrapper(
            SchedulerExecutors executors, TaskInvoker taskInvoker, ExecutionHistoryStore historyStore) {
        return new TaskExecutorWrapper(executors.virtualExecutor(), taskInvoker, historyStore);
    }

    @Bean
    @ConditionalOnMissingBean
    public TaskRegistry taskRegistry(SchedulerExecutors executors, TaskExecutorWrapper taskExecutorWrapper) {
        return new TaskRegistry(executors.taskScheduler(), taskExecutorWrapper);
    }

    @Bean
    @ConditionalOnMissingBean(SchedulerService.class)
    public DefaultSchedulerService defaultSchedulerService(
            TaskConfigSource taskSource,
            TaskRegistry registry,
            TaskExecutorWrapper executorWrapper,
            SchedulerProperties props) {
        return new DefaultSchedulerService(taskSource, registry, executorWrapper, props);
    }

    @Bean
    @ConditionalOnMissingBean
    public SchedulerLifecycle schedulerLifecycle(
            SchedulerService schedulerService,
            SchedulerExecutors executors,
            ExecutionPersistExecutor persistExecutor,
            SchedulerProperties props) {
        return new SchedulerLifecycle(schedulerService, executors.virtualExecutor(), persistExecutor, props);
    }

    // ---------- 库自带的任务处理器（任务表 / YAML 里的 handler 指向它们） ----------

    @Bean
    @ConditionalOnMissingBean
    public DataSyncHandler dataSyncHandler() {
        return new DataSyncHandler();
    }

    @Bean
    @ConditionalOnMissingBean
    public TestHandler testHandler() {
        return new TestHandler();
    }

    @Bean
    @ConditionalOnMissingBean
    public SampleTask sampleTask() {
        return new SampleTask();
    }

    @Bean
    @ConditionalOnMissingBean
    public JobExecutionCleanupHandler jobExecutionCleanupHandler(ExecutionRecordRepository repository) {
        return new JobExecutionCleanupHandler(repository);
    }
}
