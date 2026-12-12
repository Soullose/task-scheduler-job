package com.w3.taskscheduler.core.model;

public record Outcome(
        ExecutionStatus status, // SUCCESS / FAILED / INTERRUPTED
        int attempts, // 本次触发已发生的尝试次数（含正在执行的那一次）
        String message // 失败原因
) {
    public static Outcome success(int attempts) {
        return new Outcome(ExecutionStatus.SUCCESS, attempts, null);
    }

    public static Outcome interrupted(int attempts) {
        return new Outcome(ExecutionStatus.INTERRUPTED, attempts, "任务被中断");
    }

    public static Outcome failed(int attempts, String message) {
        return new Outcome(ExecutionStatus.FAILED, attempts, message);
    }
}
