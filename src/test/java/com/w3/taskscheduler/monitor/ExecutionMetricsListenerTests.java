package com.w3.taskscheduler.monitor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.LocalDateTime;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.w3.taskscheduler.core.history.ExecutionRecordEvent;
import com.w3.taskscheduler.core.model.ExecutionRecord;
import com.w3.taskscheduler.core.model.ExecutionStatus;

/**
 * {@link ExecutionMetricsListener} 指标口径测试：
 * 失败/超时记录中的真实尝试次数应被计入重试指标；SKIPPED 不计重试与耗时。
 */
class ExecutionMetricsListenerTests {

    private SchedulerMetrics metrics;
    private ExecutionMetricsListener listener;

    @BeforeEach
    void setUp() {
        metrics = mock(SchedulerMetrics.class);
        listener = new ExecutionMetricsListener(metrics);
    }

    @Test
    void failedWithRetriesCountsRetries() {
        listener.onExecutionRecord(new ExecutionRecordEvent(record(ExecutionStatus.FAILED, 3)));

        verify(metrics).markFailed();
        verify(metrics).markRetries(2);
        verify(metrics).recordDuration(eq(ExecutionStatus.FAILED), anyLong());
    }

    @Test
    void timeoutWithRetriesCountsRetries() {
        listener.onExecutionRecord(new ExecutionRecordEvent(record(ExecutionStatus.TIMEOUT, 2)));

        verify(metrics).markTimeout();
        verify(metrics).markRetries(1);
        verify(metrics).recordDuration(eq(ExecutionStatus.TIMEOUT), anyLong());
    }

    @Test
    void successWithoutRetryDoesNotCountRetries() {
        listener.onExecutionRecord(new ExecutionRecordEvent(record(ExecutionStatus.SUCCESS, 1)));

        verify(metrics).markSuccess();
        verify(metrics, never()).markRetries(anyInt());
    }

    @Test
    void skippedDoesNotCountRetriesOrDuration() {
        listener.onExecutionRecord(new ExecutionRecordEvent(record(ExecutionStatus.SKIPPED, 0)));

        verify(metrics).markSkipped();
        verify(metrics, never()).markRetries(anyInt());
        verify(metrics, never()).recordDuration(any(), anyLong());
    }

    private static ExecutionRecord record(ExecutionStatus status, int attempts) {
        LocalDateTime now = LocalDateTime.now();
        return new ExecutionRecord("exec-id", "task", null, Map.of(), now, now, now, status, attempts, null, null);
    }
}
