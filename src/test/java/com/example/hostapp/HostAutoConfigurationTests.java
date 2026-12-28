package com.example.hostapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.jpa.repository.JpaRepository;

import com.w3.taskscheduler.admin.AdminExceptionHandler;
import com.w3.taskscheduler.admin.TaskAdminController;
import com.w3.taskscheduler.admin.TaskAdminService;
import com.w3.taskscheduler.config.SchedulerAlertProperties;
import com.w3.taskscheduler.config.SchedulerExecutors;
import com.w3.taskscheduler.config.SchedulerMonitorProperties;
import com.w3.taskscheduler.config.SchedulerProperties;
import com.w3.taskscheduler.core.config.DatabaseTaskConfigLoader;
import com.w3.taskscheduler.core.config.TaskConfigLoader;
import com.w3.taskscheduler.core.config.TaskConfigSource;
import com.w3.taskscheduler.core.exec.TaskExecutorWrapper;
import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.history.ExecutionPersistExecutor;
import com.w3.taskscheduler.core.history.JobExecutionEventWriter;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.ExecutionStatus;
import com.w3.taskscheduler.core.persistence.entity.JobExecutionPO;
import com.w3.taskscheduler.core.persistence.entity.SchedulerJobPO;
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
import com.w3.taskscheduler.monitor.CountingExecutorService;
import com.w3.taskscheduler.monitor.ExecutionMetricsListener;
import com.w3.taskscheduler.monitor.SchedulerMetrics;

import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;

/**
 * 宿主接入验证：启动类只有 {@code @SpringBootApplication}（见 {@link HostApplication}），
 * 不声明任何扫描范围 / JPA / 配置属性注解，调度库的全部组件、实体、仓库、配置属性都必须自动注册。
 *
 * <p>
 * 数据库用内存 H2（测试专用依赖），不依赖外部 PostgreSQL / MySQL。
 */
@SpringBootTest(
        classes = HostApplication.class, properties = {
                "spring.datasource.url=jdbc:h2:mem:scheduler-host;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "scheduler.timezone=Asia/Shanghai",
                "scheduler.task-config-location=classpath:hostapp/host-tasks.yaml"
        }
)
class HostAutoConfigurationTests {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private SchedulerService schedulerService;

    @Autowired
    private SchedulerJobRepository schedulerJobRepository;

    @Autowired
    private ExecutionRecordRepository executionRecordRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @BeforeEach
    void resetProbe() {
        HostProbeHandler.reset();
    }

    // ---------- 自动注册：组件 / 实体 / 仓库 / 配置属性，且没有重复 Bean ----------

    @Test
    void 宿主无需任何扫描注解即可获得完整调度组件且无重复Bean() {
        List<Class<?>> libraryBeans = List.of(
                SchedulerExecutors.class,
                SchedulerProperties.class, SchedulerMonitorProperties.class, SchedulerAlertProperties.class,
                TaskInvoker.class, TaskConfigLoader.class, DatabaseTaskConfigLoader.class, TaskConfigSource.class,
                ExecutionHistoryStore.class, ExecutionPersistExecutor.class, JobExecutionEventWriter.class,
                TaskExecutorWrapper.class, TaskRegistry.class, DefaultSchedulerService.class, SchedulerLifecycle.class,
                DataSyncHandler.class, TestHandler.class, SampleTask.class, JobExecutionCleanupHandler.class,
                TaskAdminService.class, TaskAdminController.class, AdminExceptionHandler.class,
                SchedulerMetrics.class, ExecutionMetricsListener.class,
                SchedulerJobRepository.class, ExecutionRecordRepository.class
        );
        libraryBeans.forEach(this::assertSingleBean);

        assertEquals(1, context.getBeanNamesForType(SchedulerService.class).length, "调度服务实现应唯一");
        assertNotNull(context.getBean(SchedulerService.class), "宿主应能按接口注入调度服务");
    }

    @Test
    void 调度库的实体与仓库进入宿主JPA() {
        Set<String> entityNames = entityManagerFactory.getMetamodel().getEntities().stream()
                .map(EntityType::getJavaType)
                .map(Class::getName)
                .collect(Collectors.toSet());

        assertTrue(
                entityNames.contains(SchedulerJobPO.class.getName()),
                "宿主 JPA 应扫描到调度库实体 SchedulerJobPO，实际: " + entityNames
        );
        assertTrue(
                entityNames.contains(JobExecutionPO.class.getName()),
                "宿主 JPA 应扫描到调度库实体 JobExecutionPO，实际: " + entityNames
        );

        String[] repositories = context.getBeanNamesForType(JpaRepository.class);
        assertEquals(
                2, repositories.length,
                "本例宿主自身没有仓库，容器里应只有调度库的两个仓库，实际: " + Arrays.toString(repositories)
        );
        assertNotNull(context.getBean(SchedulerJobRepository.class));
        assertNotNull(context.getBean(ExecutionRecordRepository.class));
    }

    @Test
    void 配置属性由库自动注册并完成绑定() {
        SchedulerProperties props = context.getBean(SchedulerProperties.class);
        assertEquals(ZoneId.of("Asia/Shanghai"), props.getTimezone(), "scheduler.timezone 应绑定到宿主配置");
        assertEquals("classpath:hostapp/host-tasks.yaml", props.getTaskConfigLocation());

        assertNotNull(context.getBean(SchedulerMonitorProperties.class));
        assertNotNull(context.getBean(SchedulerAlertProperties.class));
    }

    @Test
    void 宿主自身包仍被正常扫描且调度库不抢占宿主线程基础设施() {
        assertNotNull(context.getBean(HostProbeHandler.class), "宿主自己的 @Component 仍由宿主扫描");

        assertEquals(
                0, context.getBeanNamesForType(CountingExecutorService.class).length,
                "调度库的业务虚拟线程执行器不应作为 Bean 暴露（否则会让宿主异步执行自动配置退让）"
        );
        assertFalse(
                context.containsBean("virtualTaskExecutor"),
                "宿主模式下不应注册 virtualTaskExecutor Bean"
        );
        assertEquals(
                1, context.getBeanNamesForType(SchedulerExecutors.class).length,
                "线程基础设施应由 SchedulerExecutors 自持"
        );
    }

    // ---------- 核心功能：任务表加载 → 手动触发 → 执行记录落库 ----------

    @Test
    void 任务表中的宿主任务可加载_手动触发并落库() throws Exception {
        SchedulerJobPO po = new SchedulerJobPO();
        // po.setId("host-task-1");
        po.setName("host_task");
        po.setEnable(true);
        po.setTrigger("cron");
        po.setCron("0 0 0 1 1 ?"); // 不会在测试期间自然触发
        po.setHandler(HostProbeHandler.class.getName());
        po.setTimeOut("10s");
        po.setParams("{\"source\":\"host\"}");
        SchedulerJobPO save = schedulerJobRepository.save(po);
        ;

        schedulerService.reload(); // 任务表有行 → 以 DB 为准

        schedulerService.triggerTask(save.getId()); // 手动触发一次（不写库）

        JobExecutionPO record = awaitRecord("host_task");
        assertNotNull(record, "手动触发应产生一条落库的执行记录");
        assertEquals(ExecutionStatus.SUCCESS, record.getStatus(), "宿主 handler 正常返回应记 SUCCESS");
        assertEquals(1, HostProbeHandler.calls(), "宿主 handler 应被调用一次");
        assertEquals(
                "host", HostProbeHandler.contexts().get(0).params().get("source"),
                "任务参数应透传给宿主 handler"
        );
    }

    // ---------- helpers ----------

    private void assertSingleBean(Class<?> type) {
        String[] names = context.getBeanNamesForType(type);
        assertEquals(
                1, names.length,
                type.getSimpleName() + " 应恰好注册一次，实际: " + Arrays.toString(names)
        );
    }

    private JobExecutionPO awaitRecord(String taskName) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            JobExecutionPO found = executionRecordRepository.findAll().stream()
                    .filter(r -> taskName.equals(r.getTaskName()))
                    .findFirst()
                    .orElse(null);
            if (found != null) {
                return found;
            }
            Thread.sleep(50);
        }
        return null;
    }
}
