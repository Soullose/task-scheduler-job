package com.example.hostapp;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 最小宿主应用：启动类<b>只有</b> {@code @SpringBootApplication}，
 * 不声明 {@code scanBasePackages} / {@code @EnableJpaRepositories} / {@code @EntityScan} /
 * {@code @ConfigurationPropertiesScan}，也不扫描 {@code com.w3.taskscheduler}。
 *
 * <p>
 * 它与调度库没有任何包名关系：调度库的组件、实体、仓库、配置属性必须全部由库自身的自动配置注册。
 */
@SpringBootApplication
public class HostApplication {

}
