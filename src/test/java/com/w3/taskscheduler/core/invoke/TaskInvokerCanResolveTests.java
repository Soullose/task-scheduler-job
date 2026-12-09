package com.w3.taskscheduler.core.invoke;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

/**
 * {@link TaskInvoker#canResolve(String)} 测试：bean FQCN/beanName 通道、反射类可加载通道、
 * 未知类与空白 handler、initialize=false 无静态初始化副作用（多项目共库跳过判定的依据）。
 */
class TaskInvokerCanResolveTests {

    private AnnotationConfigApplicationContext ctx;
    private TaskInvoker invoker;

    @BeforeEach
    void setUp() {
        ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean("localHandler", LocalHandler.class);
        ctx.register(TaskInvoker.class);
        ctx.refresh();
        invoker = ctx.getBean(TaskInvoker.class);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    @Test
    void resolvesRegisteredBeanByFqcn() {
        assertTrue(invoker.canResolve(LocalHandler.class.getName()));
    }

    @Test
    void resolvesRegisteredBeanByBeanName() {
        assertTrue(invoker.canResolve("localHandler"));
    }

    @Test
    void resolvesClassOnClasspathWithoutBean() {
        assertTrue(invoker.canResolve(PlainClass.class.getName()));
    }

    @Test
    void unknownClassNotResolvable() {
        assertFalse(invoker.canResolve("com.no.such.MissingHandler"));
    }

    @Test
    void nullOrBlankNotResolvable() {
        assertFalse(invoker.canResolve(null));
        assertFalse(invoker.canResolve(""));
        assertFalse(invoker.canResolve("   "));
    }

    @Test
    void classWithoutExecuteMethodStillResolvable() {
        assertTrue(invoker.canResolve(NoExecuteMethodClass.class.getName()),
                "canResolve 只判可解析性，execute 方法存在性维持执行期报错");
    }

    @Test
    void doesNotTriggerStaticInitialization() {
        assertTrue(invoker.canResolve(StaticInitClass.class.getName()));
        assertFalse(InitFlag.touched, "initialize=false 不应触发业务类静态初始化");
    }

    // ---------- fixtures ----------

    static class LocalHandler implements ScheduledTaskHandler {
        @Override
        public void execute(TaskContext ctx) {
        }
    }

    static class PlainClass {
        public void execute(TaskContext ctx) {
        }
    }

    static class NoExecuteMethodClass {
    }

    static class InitFlag {
        static boolean touched = false;
    }

    static class StaticInitClass {
        static {
            InitFlag.touched = true;
        }
    }
}