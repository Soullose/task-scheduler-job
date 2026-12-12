package com.w3.taskscheduler.core.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import com.w3.taskscheduler.config.SchedulerProperties;
import com.w3.taskscheduler.core.invoke.TaskInvoker;
import com.w3.taskscheduler.core.model.TaskDefinition;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 任务源编排：按 {@code scheduler.task-source} 决定从哪里加载任务，并区分启动与运行期 reload 的失败策略。
 * <ul>
 * <li>{@code YAML}：强制只读 YAML（{@code task-config-location}），跳过 DB；</li>
 * <li>{@code AUTO}（默认）：先读 {@code t_scheduler_job}（{@link DatabaseTaskConfigLoader}）——
 * <ul>
 * <li>读库成功且有行 → 以 DB 为准，忽略 YAML；但跳过 handler 在本应用不可解析的行
 * （多项目共库隔离，warn）；有行但全被跳过 ≠ 空表，不兜底 YAML；</li>
 * <li>表为空 → 整份兜底读取 YAML；</li>
 * <li>启动时读库层失败（{@link DataAccessException}，如连接或查询异常）→ 整份兜底读取 YAML；</li>
 * <li>运行期 reload 读库层失败 → 抛异常并保留当前任务快照，禁止兜底 YAML 或清空任务；</li>
 * <li>读到数据但某行不合法（{@link IllegalArgumentException}）→ 快速失败，不兜底、不静默跳过。</li>
 * </ul>
 * </li>
 * </ul>
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class TaskConfigSource {

    private final SchedulerProperties schedulerProperties;
    /** YAML 任务加载器：DB 为空 / 读库失败 / 强制 yaml 时兜底使用 */
    private final TaskConfigLoader yamlLoader;
    /** DB 任务加载器：从 t_scheduler_job 读取（auto 模式主路径） */
    private final DatabaseTaskConfigLoader databaseLoader;
    /** Handler 可解析性检查：多项目共库时只注册本应用认识的 handler（bean 匹配或类可加载） */
    private final TaskInvoker taskInvoker;

    /**
     * 启动时加载任务定义列表（可能为空）。
     *
     * @throws IOException 兜底/强制读取 YAML 时文件缺失或解析失败
     * @throws IllegalArgumentException DB 行数据不合法（快速失败）
     */
    public List<TaskDefinition> loadStartupTasks() throws IOException {
        return loadTasks(true);
    }

    /**
     * 运行期 reload 加载任务定义列表（可能为空）。
     * <p>
     * AUTO 模式下 DB 读库失败时直接抛异常，由调用方保留当前任务快照；绝不兜底 YAML 或返回空列表。
     * 表为空仍按启动策略兜底 YAML，便于任务表被清空后恢复配置文件中的定义。
     * </p>
     *
     * @throws IOException 兜底/强制读取 YAML 时文件缺失或解析失败
     * @throws IllegalArgumentException DB 行数据不合法（快速失败）
     * @throws IllegalStateException AUTO 模式运行期读库失败
     */
    public List<TaskDefinition> loadReloadTasks() throws IOException {
        return loadTasks(false);
    }

    private List<TaskDefinition> loadTasks(boolean startup) throws IOException {
        if (schedulerProperties.getTaskSource() == SchedulerProperties.TaskSource.YAML) {
            log.info("event=task.source source=yaml(forced) location={}", schedulerProperties.getTaskConfigLocation());
            return yamlLoader.load();
        }
        try {
            List<TaskDefinition> dbDefs = databaseLoader.load();
            if (dbDefs.isEmpty()) {
                return fallbackToYaml("db.rows=0（任务表为空）");
            }
            // 共库隔离过滤必须在 isEmpty 兜底判断之后：有行但全被跳过不是空表，不得兜底 YAML
            List<TaskDefinition> usable = new ArrayList<>(dbDefs.size());
            int skipped = 0;
            for (TaskDefinition def : dbDefs) {
                if (taskInvoker.canResolve(def.handler())) {
                    usable.add(def);
                } else {
                    skipped++;
                    log.warn(
                            "event=db.task.skip taskId={} name={} handler={} reason=handler 在本应用不可解析"
                                    + "（无匹配 Spring bean 且类不可加载），跳过注册",
                            def.taskId(), def.name(), def.handler()
                    );
                }
            }
            if (skipped > 0) {
                log.warn(
                        "event=db.task.skip.summary rows={} usable={} skipped={}（多项目共库：仅执行本应用可解析 handler 的任务）",
                        dbDefs.size(), usable.size(), skipped
                );
            }
            log.info("event=task.source source=db tasks={}", usable.size());
            return usable;
        } catch (DataAccessException e) {
            if (!startup) {
                log.error("event=task.source db.read.failed.reload detail=保留当前任务快照，不加载 YAML", e);
                throw new IllegalStateException("任务源读取失败，已保留当前任务快照", e);
            }
            return fallbackToYaml("db.read.failed（读库失败: " + e + "）");
        }
    }

    /**
     * 兜底读取 YAML 任务定义。
     *
     * <p>
     * 作为库被宿主引用时宿主可能完全不配置 {@code scheduler.task-config-location}（只用任务表）；
     * 此时没有可兜底的 YAML，以空任务列表启动并告警，而不是让宿主进程启动失败。
     * 配置了位置时行为不变：读取失败（文件不存在 / 解析错误）仍向上抛 {@link IOException}。
     */
    private List<TaskDefinition> fallbackToYaml(String reason) throws IOException {
        String location = schedulerProperties.getTaskConfigLocation();
        if (location == null || location.isBlank()) {
            log.warn(
                    "event=task.source yaml.fallback.skipped reason={} detail=未配置 scheduler.task-config-location，以空任务列表继续",
                    reason
            );
            return List.of();
        }
        log.warn("event=task.source {} -> 兜底读取 YAML: {}", reason, location);
        return yamlLoader.load();
    }
}
