package com.example.hostapp;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

/**
 * 宿主自己的任务处理器：证明宿主包仍由宿主 {@code @SpringBootApplication} 正常扫描，
 * 且调度库能按 handler 解析到宿主 Bean（多项目共库「谁认识这个 Handler 谁执行」的前提）。
 */
@Component
public class HostProbeHandler implements ScheduledTaskHandler {

    private static final AtomicInteger CALLS = new AtomicInteger();

    private static final CopyOnWriteArrayList<TaskContext> CONTEXTS = new CopyOnWriteArrayList<>();

    @Override
    public void execute(TaskContext ctx) {
        CALLS.incrementAndGet();
        CONTEXTS.add(ctx);
    }

    public static int calls() {
        return CALLS.get();
    }

    public static List<TaskContext> contexts() {
        return List.copyOf(CONTEXTS);
    }

    public static void reset() {
        CALLS.set(0);
        CONTEXTS.clear();
    }
}
