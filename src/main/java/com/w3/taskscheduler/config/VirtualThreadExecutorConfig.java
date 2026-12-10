package com.w3.taskscheduler.config;

import java.util.concurrent.ExecutorService;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 独立应用模式下的业务虚拟线程执行器 Bean。
 *
 * <p>
 * 作为库被宿主引用时本类<b>不参与装配</b>（宿主不扫描本包，自动配置也不导入它）：
 * 宿主模式下执行器由 {@link SchedulerExecutors} 自持，避免 {@code ExecutorService} 类型的 Bean
 * 让宿主的异步执行自动配置退让 / 与宿主同名 Bean 冲突。两条路径共用
 * {@link SchedulerExecutors#newVirtualExecutor()}。
 */
@Configuration
public class VirtualThreadExecutorConfig {
    @Bean(destroyMethod = "shutdown")
    public ExecutorService virtualTaskExecutor() {
        return SchedulerExecutors.newVirtualExecutor();
    }
}
