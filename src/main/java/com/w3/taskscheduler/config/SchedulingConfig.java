package com.w3.taskscheduler.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 独立应用模式下的触发线程池 Bean。
 *
 * <p>
 * 作为库被宿主引用时本类<b>不参与装配</b>（宿主不扫描本包，自动配置也不导入它）：
 * 宿主模式下线程池由 {@link SchedulerExecutors} 自持，避免 {@code TaskScheduler} 类型的 Bean
 * 让宿主的调度自动配置退让 / 与宿主同名 Bean 冲突。两条路径共用
 * {@link SchedulerExecutors#newTaskScheduler(SchedulerProperties)}，线程池参数只有一份定义。
 */
@Configuration
public class SchedulingConfig {

    @Bean
    public ThreadPoolTaskScheduler taskScheduler(SchedulerProperties props) {
        return SchedulerExecutors.newTaskScheduler(props);
    }
}
