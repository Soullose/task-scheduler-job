package com.w3.taskscheduler.config;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.JpaRepository;

import jakarta.persistence.EntityManagerFactory;

/**
 * 调度库持久化自动配置：让宿主 JPA 同时扫描本库的实体与 Spring Data 仓库。
 *
 * <p>
 * 通过 {@link SchedulerPersistencePackagesRegistrar} 把
 * {@code com.w3.taskscheduler.core.persistence} <b>追加</b>进 {@code AutoConfigurationPackages}，
 * 而不是声明 {@code @EntityScan} / {@code @EnableJpaRepositories}：
 * 后两者会让宿主自己的实体 / 仓库扫描范围被本库覆盖（宿主实体丢失、仓库自动配置整体退让），
 * 追加则与宿主扫描范围共存。
 *
 * <p>
 * <b>顺序</b>：必须排在 Spring Data 仓库自动配置之前——仓库 registrar 在配置类解析阶段就读取
 * {@code AutoConfigurationPackages}，晚于它注册包路径会让本库仓库接口扫不到（启动时报仓库 Bean 缺失）。
 *
 * <p>
 * <b>是否需要追加由 registrar 判断</b>：本类<b>不</b>用 {@code @ConditionalOnMissingBean} 之类的条件做整体开关
 * （自动配置之间的处理顺序会让它误判为本库组件已被注册），而是交给
 * {@link SchedulerPersistencePackagesRegistrar} 按「现有自动配置包是否已覆盖本包」决定。
 *
 * <p>
 * <b>宿主若显式声明了</b> {@code @EntityScan} / {@code @EnableJpaRepositories}：
 * Boot 的自动扫描会整体退让，本自动配置追加的包不再生效，需要宿主把
 * {@code com.w3.taskscheduler.core.persistence.entity} / {@code ...persistence.repository}
 * 自行加入扫描范围（接入文档已说明，推荐做法是不要声明这两个注解）。
 */
@AutoConfiguration(
        beforeName = {
                "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration",
                "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration"
        }, afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
)
@ConditionalOnClass({DataSource.class, EntityManagerFactory.class, JpaRepository.class})
@Import(SchedulerPersistencePackagesRegistrar.class)
public class TaskSchedulerJpaAutoConfiguration {

}
