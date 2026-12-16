package com.w3.taskscheduler.core.persistence.entity;

import java.time.LocalDateTime;
import java.util.Map;

import org.hibernate.Length;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.github.f4b6a3.uuid.UuidCreator;
import com.w3.taskscheduler.core.model.ExecutionRecord;
import com.w3.taskscheduler.core.model.ExecutionStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Data;

@Data
@Entity
@Table(name = "t_job_execution", indexes = {
        @Index(name = "idx_execution_status", columnList = "execution_status"),
        @Index(name = "idx_end_at", columnList = "end_at")
}, comment = "任务执行纪录表")
public class JobExecutionPO {

    @Id
    @Column(name = "id", comment = "主键id")
    private String id;

    @Column(name = "execution_id", comment = "本次执行唯一ID")
    private String executionId;

    @Column(name = "task_name", comment = "任务名称")
    private String taskName;

    @Column(name = "cron", comment = "cron表达式")
    private String cron;

    @Column(name = "params", comment = "参数")
    @JdbcTypeCode(SqlTypes.JSON) // params 用 Postgres jsonb 存
    private Map<String, Object> params;

    @Column(name = "triggered_at", comment = "计划触发时刻")
    private LocalDateTime triggeredAt;

    @Column(name = "start_at", comment = "开始时间")
    private LocalDateTime startAt;

    @Column(name = "end_at", comment = "结束时间")
    private LocalDateTime endAt;

    @Column(name = "execution_status", comment = "执行状态")
    @Enumerated(EnumType.STRING)
    private ExecutionStatus status;

    @Column(name = "attempts", comment = "尝试次数")
    private int attempts;

    // 使用 Long32 类型，因为 在PostgreSQL 为 TEXT 在MySQL 为 LONGTEXT
    @Column(name = "error_msg", length = Length.LONG32, comment = "异常消息")
    private String errorMessage;

    // @Column(name = "exit_code")
    private Integer exitCode;

    @PrePersist
    public void assignId() {
        if (id == null || id.isBlank()) {
            id = UuidCreator.getTimeOrderedEpoch().toString();
        }
    }

    public static JobExecutionPO from(ExecutionRecord r) {
        JobExecutionPO jobExecutionPO = new JobExecutionPO();
        // jobExecutionPO.setId(UuidCreator.getTimeOrderedEpoch().toString());
        jobExecutionPO.setExecutionId(r.executionId());
        jobExecutionPO.setTaskName(r.taskName());
        jobExecutionPO.setCron(r.cron());
        jobExecutionPO.setParams(r.params());
        jobExecutionPO.setTriggeredAt(r.triggeredAt());
        jobExecutionPO.setStartAt(r.startAt());
        jobExecutionPO.setEndAt(r.endAt());
        jobExecutionPO.setStatus(r.status());
        jobExecutionPO.setAttempts(r.attempts());
        jobExecutionPO.setErrorMessage(r.errorMessage());
        jobExecutionPO.setExitCode(r.exitCode());
        return jobExecutionPO;
    }
}
