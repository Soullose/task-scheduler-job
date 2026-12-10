package com.w3.taskscheduler.config;

import java.util.List;

import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConstructorArgumentValues;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar;
import org.springframework.core.type.AnnotationMetadata;

import lombok.extern.slf4j.Slf4j;

/**
 * 把调度库持久化包（实体 + Spring Data 仓库）追加进 {@link AutoConfigurationPackages}。
 *
 * <p>
 * 追加是<b>增量</b>的：宿主自己的包保持不动，Spring Boot 的 JPA 自动配置会同时扫描宿主包与本包；
 * 因此宿主不需要（也不应该）为了引入本库而声明 {@code @EntityScan} / {@code @EnableJpaRepositories}。
 *
 * <p>
 * <b>必须在 Spring Data 的仓库 registrar 之前执行</b>（仓库 registrar 在配置类解析阶段读取
 * {@code AutoConfigurationPackages}），由 {@link TaskSchedulerJpaAutoConfiguration} 的 {@code before}
 * 顺序保证。
 *
 * <p>
 * <b>已在覆盖范围内时不再追加</b>：宿主（或独立应用）自己的自动配置包已经包含
 * {@code com.w3.taskscheduler.core.persistence} 时，重复追加会让同一批仓库接口被扫描两次，
 * 进而在不允许覆盖 Bean 定义时启动失败。
 *
 * <p>
 * <b>注意</b>：判断覆盖范围时只读 Bean 定义，<b>不能</b>调用
 * {@code AutoConfigurationPackages.has()/get()}——它们会提前把包列表 Bean 实例化，
 * 之后追加的包路径就写不进已创建的实例里了。
 */
@Slf4j
public class SchedulerPersistencePackagesRegistrar implements ImportBeanDefinitionRegistrar {

    /** 实体（{@code ...persistence.entity}）与仓库（{@code ...persistence.repository}）的公共父包 */
    public static final String PERSISTENCE_PACKAGE = "com.w3.taskscheduler.core.persistence";

    @Override
    public void registerBeanDefinitions(AnnotationMetadata metadata, BeanDefinitionRegistry registry) {
        List<String> existing = existingPackages(registry);
        if (isCovered(existing)) {
            log.debug(
                    "event=scheduler.jpa.packages.skip package={} reason=已被现有自动配置包覆盖 existing={}",
                    PERSISTENCE_PACKAGE, existing
            );
            return;
        }
        AutoConfigurationPackages.register(registry, PERSISTENCE_PACKAGE);
        log.info("event=scheduler.jpa.packages package={} existing={}", PERSISTENCE_PACKAGE, existing);
    }

    /** 读取已注册的自动配置包（只读 Bean 定义，不触发 Bean 实例化）。 */
    private static List<String> existingPackages(BeanDefinitionRegistry registry) {
        BeanDefinition definition = findPackagesBeanDefinition(registry);
        if (definition == null) {
            return List.of();
        }
        ConstructorArgumentValues.ValueHolder holder = definition.getConstructorArgumentValues()
                .getIndexedArgumentValue(0, String[].class);
        if (holder == null || !(holder.getValue() instanceof String[] names)) {
            return List.of();
        }
        return List.of(names);
    }

    private static BeanDefinition findPackagesBeanDefinition(BeanDefinitionRegistry registry) {
        // Boot 用 AutoConfigurationPackages 的全限定类名作为该基础设施 Bean 的名字
        String beanName = AutoConfigurationPackages.class.getName();
        if (registry.containsBeanDefinition(beanName)) {
            return registry.getBeanDefinition(beanName);
        }
        String beanClassName = AutoConfigurationPackages.class.getName() + "$BasePackages";
        for (String name : registry.getBeanDefinitionNames()) {
            BeanDefinition candidate = registry.getBeanDefinition(name);
            if (beanClassName.equals(candidate.getBeanClassName())) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isCovered(List<String> packages) {
        return packages.stream()
                .anyMatch(p -> PERSISTENCE_PACKAGE.equals(p) || PERSISTENCE_PACKAGE.startsWith(p + "."));
    }
}
