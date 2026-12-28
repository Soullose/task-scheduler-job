package com.w3.taskscheduler;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 独立应用上下文加载（需要真实数据库）。
 *
 * <p>
 * 显式指定启动类：测试类路径上还有 {@code com.example.hostapp.HostApplication}（自动配置验证用的最小宿主），
 * 不指定时 {@code @SpringBootTest} 会因找到多个 {@code @SpringBootConfiguration} 而失败。
 */
@SpringBootTest(
        classes = TaskSchedulerJobApplication.class, properties = {
                "spring.datasource.url=jdbc:h2:mem:scheduler-host;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "scheduler.timezone=Asia/Shanghai",
                "scheduler.task-config-location=classpath:hostapp/host-tasks.yaml"
        }
)
class TaskSchedulerJobApplicationTests {

    @Test
    void contextLoads() {
    }

}
