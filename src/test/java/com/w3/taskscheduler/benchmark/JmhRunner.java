package com.w3.taskscheduler.benchmark;

import java.util.Arrays;

/**
 * JMH 启动入口：把 Maven 属性 {@code jmh.args}（单个字符串）按空白拆分为 JMH 命令行参数，
 * 再委托给 {@link org.openjdk.jmh.Main#main(String[])}。
 *
 * <p>便于通过 {@code -Djmh.args="TaskInvokerBenchmark -prof gc"} 透传任意 JMH 选项，
 * 无需在 POM 中为每个选项组合单独配置。</p>
 */
public final class JmhRunner {

    private JmhRunner() {
    }

    public static void main(String[] args) throws Exception {
        String raw = System.getProperty("jmh.args", "").trim();
        String[] jmhArgs = raw.isEmpty() ? new String[] {".*"} : Arrays.stream(raw.split("\\s+"))
                .filter(token -> !token.isEmpty())
                .toArray(String[]::new);
        org.openjdk.jmh.Main.main(jmhArgs);
    }
}
