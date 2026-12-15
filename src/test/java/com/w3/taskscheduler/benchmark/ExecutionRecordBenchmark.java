package com.w3.taskscheduler.benchmark;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import com.w3.taskscheduler.core.model.ExecutionRecord;
import com.w3.taskscheduler.core.model.TaskDefinition;

/**
 * {@link ExecutionRecord} 构建基准：度量一次执行记录生成（UUID、时钟读取、params 拷贝）的成本，
 * 作为 P1-5（热路径减分配与去重计算）的对照基线；配合 {@code -prof gc} 观察分配量（B/op）。
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class ExecutionRecordBenchmark {

    private TaskDefinition def;

    @Setup(Level.Trial)
    public void setUp() {
        def = new TaskDefinition(
                "bench-task", "bench-task", true, "cron", "0 0 0 1 1 ?",
                "com.w3.taskscheduler.benchmark.ExecutionRecordBenchmark$NoopHandler",
                Duration.ofSeconds(60), 0, null, false, false, null, null,
                Map.of("source", "api", "batch-size", 100)
        );
    }

    @Benchmark
    public ExecutionRecord startAndSucceed() {
        return ExecutionRecord.start(def).succeed(1);
    }

    @Benchmark
    public ExecutionRecord skipped() {
        return ExecutionRecord.skipped(def, "task is still running");
    }
}
