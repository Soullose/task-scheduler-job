package com.w3.taskscheduler.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.w3.taskscheduler.admin.AdminExceptionHandler;
import com.w3.taskscheduler.admin.TaskAdminController;
import com.w3.taskscheduler.admin.TaskAdminService;
import com.w3.taskscheduler.core.config.DatabaseTaskConfigLoader;
import com.w3.taskscheduler.core.persistence.repository.SchedulerJobRepository;
import com.w3.taskscheduler.core.scheduler.SchedulerService;

/**
 * 任务管理端（REST）自动配置。
 *
 * <p>
 * 仅在 Servlet Web 应用且类路径存在 Spring Web 时生效；非 Web 宿主不会被强塞 MVC 组件。
 * 宿主若已有同名路由（{@code /api/tasks} 等），可用 {@code scheduler.admin.enabled=false} 关闭本配置
 * （默认开启，保持原有行为）。
 *
 * <p>
 * {@link AdminExceptionHandler} 的异常处理范围限定在 {@code com.w3.taskscheduler.admin} 包内，
 * 不会改写宿主自己 Controller 抛出的 {@code IllegalArgumentException} / 数据完整性异常。
 */
@AutoConfiguration(after = TaskSchedulerAutoConfiguration.class)
@ConditionalOnClass({RestController.class, RestControllerAdvice.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "scheduler.admin", name = "enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnMissingBean(TaskAdminController.class)
public class TaskSchedulerAdminAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public TaskAdminService taskAdminService(
            SchedulerJobRepository repository, DatabaseTaskConfigLoader loader, SchedulerService schedulerService) {
        return new TaskAdminService(repository, loader, schedulerService);
    }

    @Bean
    @ConditionalOnMissingBean
    public TaskAdminController taskAdminController(TaskAdminService taskAdminService) {
        return new TaskAdminController(taskAdminService);
    }

    @Bean
    @ConditionalOnMissingBean
    public AdminExceptionHandler adminExceptionHandler() {
        return new AdminExceptionHandler();
    }
}
