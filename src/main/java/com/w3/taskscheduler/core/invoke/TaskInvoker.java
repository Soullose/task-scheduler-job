package com.w3.taskscheduler.core.invoke;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.aop.support.AopUtils;
import org.springframework.beans.BeansException;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.model.TaskDefinition;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

/**
 * FQCN 类+方法反射执行。
 *
 * <p>
 * 热路径（每次任务触发都会调用 {@link #invoke}）全部走预解析缓存，避免逐次线性扫描与反射查找：
 * <ul>
 * <li><b>接口 Bean 通道</b>：构造期一次性遍历容器内 {@link ScheduledTaskHandler}，按「目标类名 / beanName /
 * 实现类名」三个键建立不可变索引，调用时 O(1) 命中（与原逐 Bean 线性扫描的匹配优先级等价）；</li>
 * <li><b>反射通道</b>：首次调用解析 Class、{@code execute(TaskContext)} 方法、目标 Bean 或无参构造器并缓存，
 * 后续调用只做一次 {@code Method.invoke}（非 Bean 仍保持「每次调用新建实例」的原语义）；
 * 解析失败不写缓存，保持每次调用都抛原始异常；</li>
 * <li><b>可解析性判定</b>：{@link #canResolve} 的类可加载性结果按 handler 缓存，避免 reload 时逐行
 * {@code Class.forName}。</li>
 * </ul>
 */
@Component
public class TaskInvoker {
    private final ApplicationContext applicationContext;

    /** handler 标识 → Spring 托管的 {@link ScheduledTaskHandler} 实例（含代理），构造期预构建的不可变索引 */
    private final Map<String, ScheduledTaskHandler> handlerBeans;

    /** 反射通道解析结果缓存：handler FQCN → 已解析的 Method + 目标 Bean/构造器（仅成功解析后写入） */
    private final ConcurrentHashMap<String, ReflectiveHandler> reflectiveHandlers = new ConcurrentHashMap<>();

    /** {@link #canResolve} 的类可加载性缓存：handler FQCN → 是否可在本应用类加载器下加载 */
    private final ConcurrentHashMap<String, Boolean> loadableClasses = new ConcurrentHashMap<>();

    /** 公开构造器：独立应用由组件扫描实例化，作为库被宿主引用时由自动配置的 @Bean 方法显式创建 */
    public TaskInvoker(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
        this.handlerBeans = buildBeanIndex(applicationContext.getBeansOfType(ScheduledTaskHandler.class));
    }

    /**
     * 预构建 handler 索引：每个 Bean 注册「目标类名、beanName、实现类名」三个键。
     * 按容器返回的 Bean 顺序写入 putIfAbsent，与原逐 Bean 线性扫描「命中第一个匹配 Bean」的语义等价。
     */
    private static Map<String, ScheduledTaskHandler> buildBeanIndex(Map<String, ScheduledTaskHandler> beans) {
        Map<String, ScheduledTaskHandler> index = new HashMap<>(beans.size() * 4);
        for (Map.Entry<String, ScheduledTaskHandler> entry : beans.entrySet()) {
            ScheduledTaskHandler bean = entry.getValue();
            index.putIfAbsent(AopUtils.getTargetClass(bean).getName(), bean);
            index.putIfAbsent(entry.getKey(), bean);
            index.putIfAbsent(bean.getClass().getName(), bean);
        }
        return Map.copyOf(index);
    }

    public void invoke(TaskDefinition def, TaskContext ctx) throws Exception, InterruptedException {
        String handler = def.handler();
        if (handler == null || handler.isBlank()) {
            throw new IllegalArgumentException("task handler is blank: " + def.name());
        }
        ScheduledTaskHandler matched = handlerBeans.get(handler);
        if (matched != null) {
            matched.execute(ctx); // 通道 1：Spring 托管的接口 Bean
            return;
        }
        invokeByReflection(handler, ctx); // 通道 2：未实现接口的类，反射执行
    }

    /** 本应用能否解析该 handler：接口 Bean 匹配（同 invoke）或类可加载（不触发静态初始化） */
    public boolean canResolve(String handler) {
        if (handler == null || handler.isBlank()) {
            return false;
        }
        if (handlerBeans.containsKey(handler)) {
            return true;
        }
        return loadableClasses.computeIfAbsent(handler, TaskInvoker::isClassLoadable);
    }

    private static boolean isClassLoadable(String className) {
        try {
            Class.forName(className, false, TaskInvoker.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /**
     * 反射通道：解析结果按 handler 缓存，后续调用直接复用 Method / 目标 Bean / 构造器。
     * 解析失败（类不存在、无 execute 方法等）时抛出原始异常且不写缓存。
     */
    private void invokeByReflection(String handler, TaskContext ctx) throws Exception {
        ReflectiveHandler resolved = reflectiveHandlers.get(handler);
        if (resolved == null) {
            resolved = resolveReflectiveHandler(handler);
            reflectiveHandlers.putIfAbsent(handler, resolved);
        }
        resolved.invoke(ctx);
    }

    private ReflectiveHandler resolveReflectiveHandler(String handler) throws Exception {
        Class<?> type = Class.forName(handler); // FQCN 加载类
        Object bean = resolveBean(type); // 优先 Spring Bean；非 Bean 返回 null
        Method method = type.getDeclaredMethod("execute", TaskContext.class);
        method.setAccessible(true);
        if (bean != null) {
            return new ReflectiveHandler(method, null, bean);
        }
        Constructor<?> ctor = type.getDeclaredConstructor(); // 兜底：无参构造 POJO
        ctor.setAccessible(true);
        return new ReflectiveHandler(method, ctor, null);
    }

    private Object resolveBean(Class<?> type) {
        try {
            return applicationContext.getBean(type); // 优先 Spring Bean（可注入依赖/AOP）
        } catch (BeansException e) {
            return null; // 非 Bean：回退无参构造
        }
    }

    /** 已解析的反射调用句柄：Spring Bean 复用同一实例；非 Bean 保留「每次调用新建实例」的原语义 */
    private static final class ReflectiveHandler {
        private final Method method;
        private final Constructor<?> constructor;
        private final Object bean;

        ReflectiveHandler(Method method, Constructor<?> constructor, Object bean) {
            this.method = method;
            this.constructor = constructor;
            this.bean = bean;
        }

        void invoke(TaskContext ctx) throws Exception {
            Object target = bean != null ? bean : constructor.newInstance();
            try {
                method.invoke(target, ctx);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof InterruptedException ie) { // 保持中断语义
                    Thread.currentThread().interrupt();
                    throw ie;
                }
                if (cause instanceof Error error) {
                    throw error; // Error 不包装直接上抛
                }
                if (cause instanceof Exception ex) {
                    throw ex; // 关键修复：业务异常原样上抛
                }
                throw new RuntimeException(cause); // 理论上不可达的兜底
            }
        }
    }
}
