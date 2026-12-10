package com.w3.taskscheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.jpa.repository.JpaRepository;

import com.w3.taskscheduler.config.SchedulerExecutors;
import com.w3.taskscheduler.core.config.DatabaseTaskConfigLoader;
import com.w3.taskscheduler.core.config.TaskConfigLoader;
import com.w3.taskscheduler.core.config.TaskConfigSource;
import com.w3.taskscheduler.core.exec.TaskExecutorWrapper;
import com.w3.taskscheduler.core.history.ExecutionHistoryStore;
import com.w3.taskscheduler.core.history.ExecutionPersistExecutor;
import com.w3.taskscheduler.core.history.JobExecutionEventWriter;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.persistence.entity.JobExecutionPO;
import com.w3.taskscheduler.core.persistence.entity.SchedulerJobPO;
import com.w3.taskscheduler.core.persistence.repository.ExecutionRecordRepository;
import com.w3.taskscheduler.core.persistence.repository.SchedulerJobRepository;
import com.w3.taskscheduler.core.scheduler.DefaultSchedulerService;
import com.w3.taskscheduler.core.scheduler.SchedulerLifecycle;
import com.w3.taskscheduler.core.scheduler.TaskRegistry;
import com.w3.taskscheduler.jobs.handler.DataSyncHandler;
import com.w3.taskscheduler.jobs.handler.JobExecutionCleanupHandler;
import com.w3.taskscheduler.jobs.handler.TestHandler;
import com.w3.taskscheduler.jobs.task.SampleTask;

import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;

/**
 * 独立应用模式回归：启动类就在 {@code com.w3.taskscheduler} 下，组件扫描已经注册了全部组件，
 * 此时库的自动配置必须<b>整体退让</b>，既不能产生重复 Bean，也不能改动原有的线程池 / 仓库装配。
 */
@SpringBootTest(
        classes = TaskSchedulerJobApplication.class, properties = {
                "spring.datasource.url=jdbc:h2:mem:scheduler-standalone;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "scheduler.timezone=Asia/Shanghai",
                "scheduler.task-config-location=classpath:hostapp/host-tasks.yaml"
        }
)
class StandaloneAutoConfigurationBackoffTests {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Test
    void 组件扫描已注册时自动配置整体退让且无重复Bean() {
        List<Class<?>> libraryBeans = List.of(
                TaskInvoker.class, TaskConfigLoader.class, DatabaseTaskConfigLoader.class, TaskConfigSource.class,
                ExecutionHistoryStore.class, ExecutionPersistExecutor.class, JobExecutionEventWriter.class,
                TaskExecutorWrapper.class, TaskRegistry.class, DefaultSchedulerService.class, SchedulerLifecycle.class,
                DataSyncHandler.class, TestHandler.class, SampleTask.class, JobExecutionCleanupHandler.class,
                SchedulerJobRepository.class, ExecutionRecordRepository.class
        );
        libraryBeans.forEach(this::assertSingleBean);

        assertFalse(
                context.containsBean("schedulerExecutors"),
                "独立应用模式下自动配置应整体退让，不应再注册自持线程基础设施"
        );
        assertTrue(context.containsBean("taskScheduler"), "原有触发线程池 Bean 应保持不变");
        assertTrue(context.containsBean("virtualTaskExecutor"), "原有虚拟线程执行器 Bean 应保持不变");
        assertEquals(0, context.getBeanNamesForType(SchedulerExecutors.class).length);
    }

    @Test
    void 独立应用模式下实体与仓库仍只注册一次() {
        Set<String> entityNames = entityManagerFactory.getMetamodel().getEntities().stream()
                .map(EntityType::getJavaType)
                .map(Class::getName)
                .collect(Collectors.toSet());
        assertTrue(entityNames.contains(SchedulerJobPO.class.getName()));
        assertTrue(entityNames.contains(JobExecutionPO.class.getName()));

        String[] repositories = context.getBeanNamesForType(JpaRepository.class);
        assertEquals(
                2, repositories.length,
                "仓库接口不应因自动配置追加的包被重复扫描，实际: " + Arrays.toString(repositories)
        );
        assertNotNull(context.getBean(SchedulerJobRepository.class));
        assertNotNull(context.getBean(ExecutionRecordRepository.class));
    }

    private void assertSingleBean(Class<?> type) {
        String[] names = context.getBeanNamesForType(type);
        assertEquals(
                1, names.length,
                type.getSimpleName() + " 应恰好注册一次，实际: " + Arrays.toString(names)
        );
    }
}
