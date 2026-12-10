package com.w3.taskscheduler.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import com.w3.taskscheduler.core.history.ExecutionPersistExecutor;
import com.w3.taskscheduler.monitor.ExecutionMetricsListener;
import com.w3.taskscheduler.monitor.SchedulerMetrics;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * 调度指标自动配置：仅在类路径有 Micrometer 且容器里已有 {@link MeterRegistry} 时注册
 * {@code scheduler.*} 自定义指标，宿主没有引入 Actuator / Micrometer 时调度库照常工作。
 *
 * <p>
 * <b>顺序</b>：类级 {@code @ConditionalOnBean(MeterRegistry.class)} 在自动配置类的处理顺序中求值，
 * 因此本类必须排在注册 {@code MeterRegistry} 的那些自动配置之后，否则会误判为「没有 registry」而静默不注册指标。
 * 这里用类名（{@code afterName}）声明顺序：类路径上不存在的名字会被 Boot 的排序器忽略，
 * 不会因为宿主没引某个 exporter 而出错。
 */
@AutoConfiguration(
        after = TaskSchedulerAutoConfiguration.class, afterName = {
                "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.otlp.OtlpMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.jmx.JmxMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.datadog.DatadogMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.influx.InfluxMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.graphite.GraphiteMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.statsd.StatsdMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.newrelic.NewRelicMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.atlas.AtlasMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.ganglia.GangliaMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.humio.HumioMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.kairos.KairosMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.appoptics.AppOpticsMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.dynatrace.DynatraceMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.elastic.ElasticMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.stackdriver.StackdriverMetricsExportAutoConfiguration"
        }
)
@ConditionalOnClass(MeterRegistry.class)
@ConditionalOnBean(MeterRegistry.class)
@ConditionalOnMissingBean(SchedulerMetrics.class)
public class TaskSchedulerMetricsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public SchedulerMetrics schedulerMetrics(
            SchedulerExecutors executors, ExecutionPersistExecutor persistExecutor, MeterRegistry meterRegistry) {
        return new SchedulerMetrics(executors.countingExecutor(), persistExecutor, meterRegistry);
    }

    @Bean
    @ConditionalOnMissingBean
    public ExecutionMetricsListener executionMetricsListener(SchedulerMetrics schedulerMetrics) {
        return new ExecutionMetricsListener(schedulerMetrics);
    }
}
