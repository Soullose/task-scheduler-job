package com.w3.taskscheduler.core.invoke;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.model.TaskDefinition;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

/**
 * {@link TaskInvoker#invoke} 行为与缓存语义测试：接口 Bean（FQCN / beanName / AOP 目标类名）、
 * 反射通道（Spring Bean 复用、非 Bean 每次新建实例）、异常原样上抛、解析失败不缓存。
 */
class TaskInvokerInvokeTests {

    private AnnotationConfigApplicationContext ctx;
    private TaskInvoker invoker;

    @BeforeEach
    void setUp() {
        BeanHandler.calls.set(0);
        LocalHandler.calls.set(0);
        ProxiedHandler.calls.set(0);
        PlainHandler.constructed.set(0);
        PlainHandler.executed.set(0);
        ReflectiveBean.totalCalls.set(0);
        ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean("beanHandler", BeanHandler.class);
        ctx.registerBean("reflectiveBean", ReflectiveBean.class);
        ctx.registerBean("localHandler", LocalHandler.class);
        // 先注册代理单例，保证 TaskInvoker 构造时 getBeansOfType 能发现它
        ProxiedHandler target = new ProxiedHandler();
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.addInterface(ScheduledTaskHandler.class);
        ctx.getBeanFactory().registerSingleton("proxiedBean", proxyFactory.getProxy());
        ctx.register(TaskInvoker.class);
        ctx.refresh();
        invoker = ctx.getBean(TaskInvoker.class);
    }

    @AfterEach
    void tearDown() {
        Thread.interrupted(); // 清理中断用例可能留下的中断标记
        ctx.close();
    }

    // ---------- 通道 1：接口 Bean ----------

    @Test
    void invokesBeanByFqcn() throws Exception {
        TaskDefinition d = def(BeanHandler.class.getName());
        invoker.invoke(d, ctx(d));
        invoker.invoke(d, ctx(d));
        assertEquals(2, BeanHandler.calls.get());
    }

    @Test
    void invokesBeanByBeanName() throws Exception {
        invoker.invoke(def("localHandler"), ctx(def("localHandler")));
        assertEquals(1, LocalHandler.calls.get());
    }

    @Test
    void invokesProxyBeanByTargetClassName() throws Exception {
        TaskDefinition d = def(ProxiedHandler.class.getName());
        invoker.invoke(d, ctx(d));
        assertEquals(1, ProxiedHandler.calls.get());
    }

    @Test
    void invokesProxyBeanByBeanName() throws Exception {
        TaskDefinition d = def("proxiedBean");
        invoker.invoke(d, ctx(d));
        assertEquals(1, ProxiedHandler.calls.get());
    }

    @Test
    void invokesProxyBeanByProxyClassName() throws Exception {
        Object proxy = ctx.getBean("proxiedBean");
        TaskDefinition d = def(proxy.getClass().getName());
        invoker.invoke(d, ctx(d));
        assertEquals(1, ProxiedHandler.calls.get());
    }

    // ---------- 通道 2：反射 ----------

    @Test
    void reflectiveChannelReusesSpringBeanAcrossCalls() throws Exception {
        TaskDefinition d = def(ReflectiveBean.class.getName());
        invoker.invoke(d, ctx(d));
        invoker.invoke(d, ctx(d));
        assertEquals(2, ctx.getBean(ReflectiveBean.class).calls);
        assertEquals(2, ReflectiveBean.totalCalls.get());
    }

    @Test
    void reflectiveChannelCreatesNewInstancePerCallForNonBean() throws Exception {
        TaskDefinition d = def(PlainHandler.class.getName());
        invoker.invoke(d, ctx(d));
        invoker.invoke(d, ctx(d));
        assertEquals(2, PlainHandler.constructed.get(), "非 Bean 保持每次调用新建实例的原语义");
        assertEquals(2, PlainHandler.executed.get());
    }

    @Test
    void reflectiveChannelUnwrapsRuntimeException() {
        TaskDefinition d = def(ThrowingRuntimeHandler.class.getName());
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> invoker.invoke(d, ctx(d)));
        assertEquals("boom", ex.getMessage());
    }

    @Test
    void reflectiveChannelUnwrapsCheckedException() {
        TaskDefinition d = def(ThrowingCheckedHandler.class.getName());
        IOException ex = assertThrows(IOException.class, () -> invoker.invoke(d, ctx(d)));
        assertEquals("io", ex.getMessage());
    }

    @Test
    void reflectiveChannelPreservesInterruptSemantics() {
        TaskDefinition d = def(InterruptingHandler.class.getName());
        assertThrows(InterruptedException.class, () -> invoker.invoke(d, ctx(d)));
        assertTrue(Thread.currentThread().isInterrupted(), "InterruptedException 应被原样抛出并恢复中断标记");
    }

    // ---------- 失败路径 ----------

    @Test
    void blankHandlerFailsFastWithTaskName() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> invoker.invoke(def("   "), ctx(def("   "))));
        assertTrue(ex.getMessage().contains("task handler is blank"));
    }

    @Test
    void missingClassThrowsClassNotFoundEveryCall() {
        TaskDefinition d = def("com.no.such.MissingHandler");
        assertThrows(ClassNotFoundException.class, () -> invoker.invoke(d, ctx(d)));
        assertThrows(ClassNotFoundException.class, () -> invoker.invoke(d, ctx(d)));
    }

    @Test
    void missingExecuteMethodThrowsEveryCallWithoutCachingFailure() {
        TaskDefinition d = def(NoExecuteMethodHandler.class.getName());
        assertThrows(NoSuchMethodException.class, () -> invoker.invoke(d, ctx(d)));
        assertThrows(NoSuchMethodException.class, () -> invoker.invoke(d, ctx(d)));
    }

    @Test
    void canResolveIsIdempotentAcrossCalls() {
        String handler = PlainHandler.class.getName();
        assertTrue(invoker.canResolve(handler));
        assertTrue(invoker.canResolve(handler));
        assertFalse(invoker.canResolve("com.no.such.MissingHandler"));
        assertFalse(invoker.canResolve("com.no.such.MissingHandler"));
        assertSame(invoker, ctx.getBean(TaskInvoker.class));
    }

    // ---------- fixtures ----------

    private static TaskDefinition def(String handler) {
        return new TaskDefinition(
                "task-1", "task-one", true, "cron", "0 0 0 1 1 ?", handler,
                null, 0, null, false, false, null, null, Map.of()
        );
    }

    private static TaskContext ctx(TaskDefinition def) {
        return new TaskContext("exec-1", def, LocalDateTime.now());
    }

    public static class BeanHandler implements ScheduledTaskHandler {
        static final AtomicInteger calls = new AtomicInteger();

        @Override
        public void execute(TaskContext ctx) {
            calls.incrementAndGet();
        }
    }

    public static class LocalHandler implements ScheduledTaskHandler {
        static final AtomicInteger calls = new AtomicInteger();

        @Override
        public void execute(TaskContext ctx) {
            calls.incrementAndGet();
        }
    }

    public static class ProxiedHandler implements ScheduledTaskHandler {
        static final AtomicInteger calls = new AtomicInteger();

        @Override
        public void execute(TaskContext ctx) {
            calls.incrementAndGet();
        }
    }

    public static class ReflectiveBean {
        static final AtomicInteger totalCalls = new AtomicInteger();
        int calls;

        public void execute(TaskContext ctx) {
            calls++;
            ReflectiveBean.totalCalls.incrementAndGet();
        }
    }

    public static class PlainHandler {
        static final AtomicInteger constructed = new AtomicInteger();
        static final AtomicInteger executed = new AtomicInteger();

        public PlainHandler() {
            constructed.incrementAndGet();
        }

        public void execute(TaskContext ctx) {
            executed.incrementAndGet();
        }
    }

    public static class ThrowingRuntimeHandler {
        public void execute(TaskContext ctx) {
            throw new IllegalStateException("boom");
        }
    }

    public static class ThrowingCheckedHandler {
        public void execute(TaskContext ctx) throws IOException {
            throw new IOException("io");
        }
    }

    public static class InterruptingHandler {
        public void execute(TaskContext ctx) throws InterruptedException {
            throw new InterruptedException("stop");
        }
    }

    public static class NoExecuteMethodHandler {
    }
}
