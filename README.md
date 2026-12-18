# task-scheduler

基于 Spring 调度与虚拟线程的轻量级进程内任务调度框架，具备**独立调度服务**与**可嵌入调度库**两种形态：既可作为 Spring Boot 应用独立运行（`app` profile，产出 `scheduler/` 发布目录与启动脚本），也可作为 Maven 依赖（`com.w3:task-scheduler`，默认 `lib` profile）被宿主 Spring Boot 项目引用并零配置自动装配。通过 YAML 或 PostgreSQL `t_scheduler_job` 定义任务，支持两种调度模式：Spring 六字段秒级 Cron（按墙钟网格触发）与固定间隔 `interval`（PeriodicTrigger），在虚拟线程中执行业务逻辑，并提供防重、超时、重试、执行历史落库、REST 任务管理、Actuator 指标与优雅停机等能力。

## 功能特性

- **DB 优先 + YAML 兜底的任务定义**：默认（`scheduler.task-source: auto`）启动时先读 PostgreSQL `t_scheduler_job` 任务表，校验后注册 `enable=true` 的任务；表为空或读库失败时自动整份兜底读取 `scheduler.task-config-location`（属性默认为空，独立应用配置为 `classpath:scheduler/tasks.yaml`）中的任务。可配 `scheduler.task-source: yaml` 强制只读 YAML（跳过 DB）。
- **独立服务 + 嵌入库双形态**：默认 `lib` profile 产出对宿主安全的库 jar（裁剪 `application.yaml` / `logback-spring.xml` / 示例任务与启动类），宿主引入依赖即零配置自动装配（`AutoConfiguration.imports`），不劫持宿主的线程池、数据源与全局异常处理；`-Papp` 产出独立可执行应用与发布目录。
- **秒级 Cron 调度**：基于 Spring 6 六字段 Cron 表达式（秒 分 时 日 月 周），支持配置调度时区。
- **固定间隔调度（interval）**：任务可配置 `trigger: interval` + `interval`（如 `200s`、`3m`、`2h`）改用 PeriodicTrigger 按固定周期触发——注册后一个 `interval` 才首次触发（**不会注册即执行**），之后每 `interval` 执行一次；如需启动立即执行一次可配 `run-on-startup: true`。推进方式可选 `interval-mode: rate`（默认，节奏不漂移）或 `delay`。支持 cron 表达不了的任意秒级周期（如每 200 秒）。
- **启动即执行**：任务可配置 `run-on-startup`，程序启动后立即执行一次（cron 与 interval 任务均适用；interval 任务的周期首次触发在其后一个 interval，二者不重叠）。
- **虚拟线程执行**：任务业务逻辑运行在虚拟线程中，不占用平台触发线程，适合 IO 密集型任务。
- **并发防重**：通过 Semaphore 闸门控制，默认不允许同一任务重叠执行（可按任务或全局覆盖）。闸门由执行业务的虚拟线程在**业务实际结束**时释放，而不是在 `timeout` 到点写 TIMEOUT 记录时释放——超时后仍在后台收尾的那一份执行会一直占着闸门，后续触发记 `SKIPPED`，保证同一任务同时最多只有一份执行在跑。
- **超时中断**：单次执行超过 `timeout` 通过 `FutureTask.cancel(true)` 真正中断业务虚拟线程并记录 `TIMEOUT`（中断是协作式的：业务不响应中断时仍可能继续跑完，但此时闸门不会被提前归还）。
- **失败重试**：按 `max-retries` 顺序重试，两次尝试之间等待 `retry-delay`（未配置、`0` 或负数则立即重试）；任务异常被隔离，不影响调度器与其他任务。
- **执行记录持久化**：每次触发生成一条终态执行记录（SUCCESS / FAILED / TIMEOUT / SKIPPED / INTERRUPTED），经异步落库队列（`ExecutionPersistExecutor`）由 JPA 写入 PostgreSQL `t_job_execution`。
- **终态记录幂等**：同一次触发由 `AtomicBoolean` 保证只落一条终态记录，超时取消与业务线程补跑不会产生重复记录；成功记录写入真实尝试次数。
- **优雅停机**：取消调度 → 等待业务虚拟线程收尾 → flush 异步落库队列（best-effort）。
- **Spring 容器 Handler 优先**：按 bean 名称 / 目标类名 / 实现类名匹配容器内 `ScheduledTaskHandler` Bean（兼容 AOP 代理），未实现接口的普通类走反射兜底。
- **REST 管理接口**：任务增删改查 / 启停 / 手动触发 / reload，写库成功后自动增量生效。
- **历史记录清理**：内置 `JobExecutionCleanupHandler` 分批物理清理 `t_job_execution` 中 12 小时前的 `SUCCESS` 与 `SKIPPED` 记录（每批 1000 条、双流水线并发度 2、单批独立事务）；是否运行取决于任务源中的任务定义（示例 YAML 默认启用）。
- **可观测性**：通过 Actuator / Micrometer 暴露虚拟线程存活数、任务终态计数、耗时与异步落库失败数等指标。

## 环境要求

| 依赖        | 版本 / 说明                                                                                                                                                                                            |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| JDK         | 25（`maven-compiler-plugin` `release=25`）                                                                                                                                                             |
| Spring Boot | 4.1.0（父 POM `spring-boot-starter-parent`）                                                                                                                                                           |
| Maven       | 3.9+（仓库自带 `mvnw` / `mvnw.cmd` 包装器，对应 Apache Maven 3.9.16）                                                                                                                                  |
| Maven 坐标  | `com.w3:task-scheduler:0.0.2+1-SNAPSHOT`                                                                                                                                                               |
| PostgreSQL  | 独立服务运行依赖可达的 PostgreSQL（`spring.datasource.*` 可用 `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` / `DB_DRIVER` 环境变量覆盖；JPA `ddl-auto: update` 自动维护表结构）；单元测试大多使用 H2 内存库 |

## 快速开始

以下命令均在仓库根目录执行；Windows 用 `mvnw.cmd`，macOS / Linux 用 `./mvnw`。

### 构建

```bash
# 库 jar（默认 lib profile）：安装到本地仓库，供宿主项目引用
mvnw.cmd clean install

# 独立可执行应用：产出 target/task-scheduler-0.0.2+1-SNAPSHOT-exec.jar
# 并在项目根目录生成/更新 scheduler/ 发布目录（assembly 描述符 src/assembly/dist.xml）
mvnw.cmd clean package -Papp
```

> `scheduler/jdk/` 不在打包产物内，需手动放入 Java 运行时（JDK 25，放置说明见 `src/main/dist/jdk/README.txt`）。

### 运行单元测试

```bash
mvnw.cmd test
```

大多数测试使用 H2 内存库或 mock，不需要外部数据库；其中 `TaskSchedulerJobApplicationTests` 与 `JobExecutionPersistIntegrationTests` 是加载真实 `application.yaml` 的 `@SpringBootTest`，需要可达的 PostgreSQL（通过 `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` 环境变量提供连接）。无数据库时可排除这两个测试：

```bash
mvnw.cmd test "-Dtest=!TaskSchedulerJobApplicationTests,!JobExecutionPersistIntegrationTests" "-DfailIfNoSpecifiedTests=false"
```

### 运行 JMH 微基准（可选）

基准类位于 `src/test/java/com/w3/taskscheduler/benchmark/`（`*Benchmark` 命名不会被 surefire 当测试执行），通过 `perf` profile 运行：

```bash
# 跑全部基准（默认 jmh.args=.*）
mvnw.cmd -Pperf clean test-compile exec:exec

# 只跑某个基准并开启 GC 分配分析（-prof gc 可查看 B/op 分配量）
mvnw.cmd -Pperf test-compile exec:exec "-Djmh.args=TaskInvokerBenchmark -prof gc"

# 产出 JSON 结果用于基线对比
mvnw.cmd -Pperf test-compile exec:exec "-Djmh.args=.* -rf json -rff target/jmh-result.json"
```

当前骨架覆盖：`TaskInvokerBenchmark`（接口 Bean 索引命中、反射通道缓存、`canResolve` 缓存，含 handler 数量参数对比）、`ExecutionRecordBenchmark`（执行记录构建/UUID/时钟/params 拷贝成本）、`TaskExecutorWrapperBenchmark`（同步直通执行器下 `submit` 单次触发的包装层固定开销与分配量）。

### 启动独立服务

开发模式（需可达的 PostgreSQL，`spring.datasource.*` 支持环境变量覆盖）：

```bash
# Windows
mvnw.cmd spring-boot:run

# macOS / Linux
./mvnw spring-boot:run
```

默认 `scheduler.task-source: auto`：若 `t_scheduler_job` 非空，则以库中 `enable=true` 的行为准；**表为空或读库失败**时才加载 `src/main/resources/scheduler/tasks.yaml`。

当前 YAML 中预置 5 个示例任务，其中默认启用 2 个：

| 任务                    | 默认     | 调度                  | 说明                                                                                                                                      |
| ----------------------- | -------- | --------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| `data_sync`             | 关闭     | cron `*/5 * * * * ?`  | 模拟数据同步（示例）                                                                                                                      |
| `sample_task`           | 关闭     | cron `0/2 * * * * ?`  | 输出 executionId 与参数                                                                                                                   |
| `cache_cleanup`         | 关闭     | cron `0/3 * * * * ?`  | 示例日志任务（含 `run-on-startup: true`）                                                                                                 |
| `job_execution_cleanup` | **启用** | cron `0 0 0 * * ?`    | 每天 00:00 物理清理 `t_job_execution` 中 `SUCCESS` / `SKIPPED` 且 `end_at` 早于「当前时间 - 12 小时」的记录（每批 1000 条，双流水线并行） |
| `heartbeat_interval`    | **启用** | interval `1s`（rate） | 演示固定间隔调度                                                                                                                          |

本地调试高频示例任务时，可将对应任务的 `enabled` 改为 `true`，或通过 REST 写入 `t_scheduler_job` 后 reload。

jar / 发布目录方式（先执行 `mvnw.cmd clean package -Papp`）：

```bash
# 直接用 PATH 中的 JDK 25 运行可执行 jar（任务配置用 jar 内 classpath:scheduler/tasks.yaml）
java -jar scheduler/server/task-scheduler.jar

# 或使用发布目录启动脚本（需先在 scheduler/jdk 放入 JDK 25）
cd scheduler
start.bat        # Windows
./start.sh       # Linux/macOS
```

脚本基于自身所在目录定位 `jdk`、`server` 与 `conf`（不依赖当前工作目录），并通过 `--scheduler.task-config-location=file:<脚本目录>/conf/scheduler/tasks.yaml` 传入外部任务配置（可离线修改）；支持 `JAVA_OPTS` 环境变量与额外启动参数。`start.bat` 还会切换控制台到 UTF-8（`chcp 65001`）并设置 `-Dfile.encoding=UTF-8` 等，避免中文日志乱码。

## 配置说明

调度相关配置集中在 `scheduler` 节点下（独立应用模式在 `src/main/resources/application.yaml`；库模式由宿主在自己的配置文件中维护，未配置时使用下表默认值）。

### 核心配置（`scheduler.*`）

| 属性                               | 默认值                                                | 说明                                                                                                                                    |
| ---------------------------------- | ----------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| `scheduler.timezone`               | 系统默认时区（独立应用示例为 `Asia/Shanghai`）        | Cron 计算的基准时区                                                                                                                     |
| `scheduler.shutdown-timeout`       | `30s`                                                 | 优雅停机时等待在途虚拟线程结束的最长时间；超时后强制中断。`0` 表示不等待。未配置或为负时回退 30s                                        |
| `scheduler.scheduler-pool-size`    | `2`                                                   | 触发线程池大小（平台线程，仅负责触发，不执行业务；独立应用 `application.yaml` 示例配为 `4`）                                            |
| `scheduler.allow-concurrent`       | `false`                                               | 全局默认：是否允许同一任务重叠执行                                                                                                      |
| `scheduler.execution-history-size` | `1000`                                                | 已定义，**当前未接入**（执行记录经事件异步落库，无内存环形缓冲）                                                                        |
| `scheduler.task-config-location`   | 无（独立应用示例为 `classpath:scheduler/tasks.yaml`） | 任务定义 YAML 位置（DB 为空 / 读库失败 / 强制 `yaml` 时使用；未配置且需兜底时以空任务列表启动并告警）                                   |
| `scheduler.task-source`            | `auto`                                                | 启动任务源：`auto`（默认）先读 `t_scheduler_job`，空表/读库失败兜底 YAML；`yaml` 强制只读 YAML（跳过 DB）。仅支持这两个取值             |
| `scheduler.admin.enabled`          | `true`                                                | 任务管理 REST 接口开关，**仅在库模式（自动配置路径）生效**；独立应用模式管理接口由组件扫描注册，此开关不生效。非 Web 宿主不装配管理接口 |

> 早期文档中描述的 `scheduler.enabled`、`scheduler.auto-start`、`scheduler.yaml-fallback-enabled`、`scheduler.db-failure-policy`、`scheduler.history-enabled`、`scheduler.jpa.mode`、`scheduler.datasource-bean`、`scheduler.cleanup.enabled` 等开关**在当前代码中均未实现**，配置无效（见 `docs/task-scheduler-library-zero-config-design.md` 附录 A-2）；相关能力见「当前状态与路线图 → 规划中」。

### 监控阈值（`scheduler.monitor.*`，配置已绑定，规则引擎尚未接入）

| 属性                    | 默认值 | 说明                       |
| ----------------------- | ------ | -------------------------- |
| `warn-threshold`        | `800`  | R1：虚拟线程存活数警戒水位 |
| `critical-threshold`    | `1500` | R2：虚拟线程存活数危险水位 |
| `leak-window-minutes`   | `10`   | R3：泄漏检测窗口           |
| `platform-thread-warn`  | `60`   | R6：平台线程警戒           |
| `skip-rate-warn`        | `0.3`  | R4：跳过率警戒             |
| `timeout-rate-warn`     | `0.2`  | R5a：超时率警戒            |
| `timeout-rate-critical` | `0.5`  | R5b：超时率严重            |

### 告警配置（`scheduler.alert.*`，配置已绑定，WebhookNotifier 尚未实现）

| 属性                | 默认值 | 说明                               |
| ------------------- | ------ | ---------------------------------- |
| `enabled`           | `true` | 是否启用告警评估（实现落地后生效） |
| `cooldown`          | `10m`  | 同类告警冷却时间                   |
| `evaluate-interval` | `30s`  | 评估周期                           |
| `webhook.url`       | 空     | 填写后计划启用 Webhook 通知        |
| `webhook.secret`    | 空     | Webhook 签名密钥（预留）           |
| `webhook.timeout`   | `5s`   | Webhook 请求超时                   |
| `webhook.retries`   | `2`    | Webhook 失败重试次数               |

### 任务来源：`t_scheduler_job`（DB 优先）

`auto` 模式下调度进程启动时从 `t_scheduler_job` 加载任务；任务行可由 **REST 管理接口**（推荐）或手工 SQL 维护。写库成功后的增删改 / 启停会自动 `reload()` 增量生效；进程启动时再读库。

表结构由 JPA 实体 `SchedulerJobPO` / `JobExecutionPO` 维护：独立应用通过 `spring.jpa.hibernate.ddl-auto: update` 自动建表/更新；作为库被引用时跟随宿主 JPA 配置（宿主可开启 `ddl-auto` 或按实体手工建表，仓库**未附带 SQL 迁移脚本**），设计背景见 `docs/scheduler-job-db-design.md`。库行与 YAML 任务字段等价（能力不减），列包括：
`id`（即调度 taskId，必填）、`name`、`enable`、`trigger`(`cron`/`interval`，可空自动推断)、`cron`、`interval`、
`interval_mode`(`rate`/`delay`，缺省 `rate`)、`run_on_startup`(缺省 `false`)、`handler`、`description`(仅展示，调度不消费)、
`time_out`、`max_retries`、`retry_delay`、`allow_concurrent`(空=跟随全局默认)、`params`(JSON 对象文本)。
时延列与 YAML 同写法（`60s`/`200s`/`2h`/`PT1H`）。行数据不合法（坏 cron、无法推断 trigger、params 非 JSON 等）
会在启动 / reload 时快速失败报错，**不**触发 YAML 兜底（兜底仅针对表为空 / 读库层失败）。

**多项目共库**：多个应用可共用同一张 `t_scheduler_job`。各应用启动 / reload 时**只注册 handler 在本应用可解析的任务**
（Spring bean 按 FQCN / beanName 匹配，或类路径可加载），其余行跳过并打 `event=db.task.skip` warn 日志——
即“谁认识这个 Handler 谁执行”，避免捞到别家项目的任务后反复 `ClassNotFoundException`。
注意：表有行但全被跳过 ≠ 空表，**不**触发 YAML 兜底；`task-source: yaml` 路径不做此过滤；
REST list 仍展示全部行；对被跳过任务 `trigger` 返回 404（不在本应用内存快照），`enable` / `disable` 仍正常写库返回，但任务不会在本应用注册。

> `task-source: yaml` 时，REST 仍可写 DB，但 reload 只读 YAML，运行态不会吃到库变更；切回 `auto` 后再生效。

## 任务定义

任务在 `tasks.yaml` 中声明，字段说明如下：

| 字段               | 类型 / 格式                                 | 默认值                    | 说明                                                                                                                                                                                          |
| ------------------ | ------------------------------------------- | ------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `name`             | 字符串                                      | 必填                      | 任务名称，用于日志与执行记录                                                                                                                                                                  |
| `enabled`          | 布尔                                        | `false`（未配置时）       | 是否启用；启动时只注册 `enabled: true` 的任务                                                                                                                                                 |
| `trigger`          | `cron` / `interval`                         | 必填（YAML）              | 调度模式选择；DB 行可空，按 `cron`/`interval` 是否恰好一个有值自动推断                                                                                                                        |
| `cron`             | Spring 六字段秒级 Cron（秒 分 时 日 月 周） | —                         | 按墙钟网格触发；仅 `trigger: cron` 时配置，须为合法表达式                                                                                                                                     |
| `interval`         | 时长文本（`200s`/`3m`/`2h`/`PT1H`）         | —                         | 固定间隔调度（PeriodicTrigger）：注册后一个 `interval` 才首次触发（不会立即执行），之后每 `interval` 一次；仅 `trigger: interval` 时配置，须为正时长；如需启动即执行配 `run-on-startup: true` |
| `interval-mode`    | `rate` / `delay`                            | `rate`                    | interval 的推进模式：`rate` = fixed-rate（每次 = 上次计划触发时刻 + interval，节奏不漂移）；`delay` = fixed-delay（每次 = 上次完成时刻 + interval）                                           |
| `handler`          | 字符串                                      | 必填非空                  | 处理器类全限定名；对 `ScheduledTaskHandler` 实现也支持 Spring bean 名称 / 目标类名匹配                                                                                                        |
| `timeout`          | 时长文本（如 `60s`）                        | 未配置/`0`/负时兜底 `60s` | 单次执行超时（整次触发的总预算，含重试等待），超时中断并记录 `TIMEOUT`                                                                                                                        |
| `max-retries`      | 整数                                        | `0`（不重试）             | 失败后的最大重试次数                                                                                                                                                                          |
| `retry-delay`      | 时长文本（如 `5s`）                         | 未配置/`0`/负则立即重试   | 失败后、下一次重试前的等待。等待算在同一次触发的 `timeout` 内，超时会打断等待并记 `TIMEOUT`                                                                                                   |
| `allow-concurrent` | 布尔（可空）                                | 空 = 跟随全局（`false`）  | 任务级覆盖全局并发设置 `scheduler.allow-concurrent`                                                                                                                                           |
| `run-on-startup`   | 布尔                                        | `false`                   | 程序启动后是否立即执行一次（`enabled: true` 时生效；cron 与 interval 均适用——interval 任务的周期首次触发在其后一个 interval，与本次即时执行不重叠）                                           |
| `params`           | 键值对（Map）                               | 无                        | 自定义参数，通过 `TaskContext.params()` 获取                                                                                                                                                  |

> `taskId` 无需在 YAML 中配置：YAML 加载时为每条任务生成时间序 UUID（UUIDv7，`UuidCreator.getTimeOrderedEpoch()`）；DB 优先时直接以 `t_scheduler_job.id` 作为 taskId。
>
> YAML 里的 `description` 字段不会进入 `TaskDefinition`（绑定时忽略）；`description` 仅 DB / REST 侧维护，供管理展示。

示例（与内置 `src/main/resources/scheduler/tasks.yaml` 一致，发布目录 `scheduler/conf/scheduler/tasks.yaml` 与之相同；`description` 文案按实际调度周期整理）：

```yaml
tasks:
  - name: "data_sync"
    enabled: false
    trigger: cron
    cron: "*/5 * * * * ?" # 每 5 秒触发
    handler: "com.w3.taskscheduler.jobs.handler.DataSyncHandler" # 全限定类名
    description: "数据同步（示例，演示秒级 cron）"
    timeout: 60s
    max-retries: 3
    retry-delay: 5s
    allow-concurrent: false
    params:
      source: "api"
      batch-size: 100

  - name: "sample_task"
    enabled: false
    trigger: cron
    cron: "0/2 * * * * ?" # 每 2 秒触发
    handler: "com.w3.taskscheduler.jobs.task.SampleTask"
    params:
      format: "pdf"

  - name: "cache_cleanup"
    enabled: false
    trigger: cron
    cron: "0/3 * * * * ?" # 每 3 秒触发
    handler: "com.w3.taskscheduler.jobs.handler.TestHandler"
    run-on-startup: true # 程序启动后立即执行一次（不依赖 cron）

  # 历史执行记录清理：每天 00:00 物理删除 t_job_execution 中 12 小时前的 SUCCESS / SKIPPED 记录
  # 保留期与批大小硬编码在 JobExecutionCleanupHandler；未配 timeout（执行时兜底 60s）
  - name: "job_execution_cleanup"
    enabled: true
    trigger: cron
    cron: "0 0 0 * * ?" # 每天 00:00:00
    handler: "com.w3.taskscheduler.jobs.handler.JobExecutionCleanupHandler"
    description: "每天 00:00 清理 t_job_execution 中 12 小时前的 SUCCESS / SKIPPED 执行记录"
    allow-concurrent: false # 清理任务不允许重叠执行

  # interval 模式示例：注册后一个 interval 才首次触发（不会注册即执行）
  # interval 与 cron 互斥，同一任务只能配置一个（由 trigger 决定）
  - name: "heartbeat_interval"
    enabled: true
    trigger: interval
    interval: 1s
    interval-mode: rate # 可选：rate（默认）/ delay
    handler: "com.w3.taskscheduler.jobs.handler.TestHandler"
    description: "演示 interval 固定间隔调度（rate 模式）"
    max-retries: 3
    retry-delay: 5s
    run-on-startup: false
```

### cron 还是 interval？

- `cron` 描述的是**墙钟网格上重复的时刻**：`0 */3 * * * ?` 表示“第 0 秒、分钟为 3 的整数倍”，所以只会落在 `20:33:00`、`20:36:00` …，与任务何时注册无关；`run-on-startup` 只是额外在启动时补跑一次，不会改变后续触发的网格相位。
- `interval` 描述的是**相对注册时刻的固定周期**：注册后一个 interval 才首次触发（默认不立即执行，需要启动即执行配 `run-on-startup`），之后按 `interval-mode` 推进（默认 `rate`：每次 = 上次计划触发时刻 + interval）。程序 `20:30:30` 启动并配置 `interval: 3m`（`run-on-startup: true` 时先在启动时补一次），周期触发即为 `20:33:30`、`20:36:30` …（秒级相位保留，不会回到整秒）；配置 `interval: 200s` 即可得到 cron 无法表达的每 200 秒周期。
- `interval-mode: delay` 时每次 = 上次**完成**时刻 + interval（节奏会被执行耗时推动）；本框架中业务在虚拟线程异步执行、触发只负责提交（微秒级），因此防重叠仍由 `allow-concurrent: false` 闸门负责，两种 mode 都不会因业务耗时重叠执行。

> 需要“从整点对齐的墙钟网格”用 `trigger: cron`；需要“从启动/注册时刻起每 N 秒/分/小时”用 `trigger: interval`。同一任务只能选一种 trigger，相关字段（cron / interval、interval-mode）必须与 trigger 一致，否则启动校验报错。

## 编写任务

每个任务对应一个处理器，支持两种写法：

**方式一：实现 `ScheduledTaskHandler` 接口（推荐）**

将处理器声明为 Spring Bean，可正常注入依赖；`handler` 配置支持 bean 名称、目标类名或实现类名三种匹配方式：

```java
@Service
public class MyTaskHandler implements ScheduledTaskHandler {

    @Override
    public void execute(TaskContext ctx) throws Exception {
        String executionId = ctx.executionId();
        Object batchSize = ctx.params().get("batch-size");
        // 业务逻辑...
    }
}
```

**方式二：普通类提供 `execute(TaskContext)` 方法**

通过反射调用；若类已注册为 Spring Bean 则优先使用 Bean，否则走无参构造实例化：

```java
public class MyTask {

    public void execute(TaskContext ctx) throws Exception {
        // 方法签名必须为 execute(TaskContext)
    }
}
```

`TaskContext` 提供了以下信息：

| 方法            | 说明                           |
| --------------- | ------------------------------ |
| `executionId()` | 每次触发唯一，可用于幂等键     |
| `task()`        | 当前任务的 `TaskDefinition`    |
| `triggeredAt()` | 计划触发时刻                   |
| `params()`      | 任务定义的 `params` 自定义参数 |

## 项目结构

```text
src/main/java/com/w3/taskscheduler
├── TaskSchedulerJobApplication.java   # Spring Boot 启动类
├── admin/                             # REST 管理接口：任务增删改查/启停/触发/reload（dto/、异常处理）
├── config/                            # 配置属性（scheduler.* / monitor / alert）、线程基础设施（SchedulerExecutors 等）、
│                                      # 4 个自动配置类与持久化包注册器（库模式零配置装配）
├── core/
│   ├── config/                        # 任务配置加载与校验（DB t_scheduler_job / YAML 兜底 / 任务源编排）
│   ├── exec/                          # 任务执行封装：并发闸门、超时中断、重试、终态记录幂等（recordOnce）
│   ├── history/                       # 执行记录事件发布、异步落库（ExecutionPersistExecutor）、JPA 写入 t_job_execution
│   ├── invoke/                        # 处理器调用（Spring 容器 Bean 优先，兼容 AOP 代理；普通类反射兜底）
│   ├── model/                         # 任务定义、上下文、执行结果（Outcome）、执行记录、状态枚举
│   ├── persistence/
│   │   ├── entity/                    # JPA 实体（SchedulerJobPO、JobExecutionPO）
│   │   └── repository/                # Spring Data JPA 仓库
│   └── scheduler/                     # 调度服务、任务注册中心、生命周期、处理器接口
├── jobs/
│   ├── handler/                       # 示例处理器（实现 ScheduledTaskHandler）
│   └── task/                          # 示例任务（普通类 + execute 方法）
├── monitor/                           # Micrometer 指标注册与执行事件监听
└── logback/                           # 自定义 Logback 颜色转换规则

src/main/resources
├── application.yaml                   # 独立应用运行配置（含 datasource、actuator、monitor、alert；lib jar 裁剪）
├── logback-spring.xml                 # 日志配置（控制台 UTF-8 输出、ANSI 颜色；lib jar 裁剪）
├── META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports  # 自动配置清单（库模式装配入口）
└── scheduler/tasks.yaml               # 任务定义（DB 为空 / 读库失败 / task-source=yaml 时使用；lib jar 裁剪）

src/test
├── java/com/example/hostapp/          # 最小宿主模拟工程（零配置装配验收：HostApplication / HostAutoConfigurationTests 等）
├── java/com/w3/taskscheduler/         # 各模块单元/集成测试（admin、配置加载、闸门/重试、落库、调度、清理等）
└── resources/hostapp/host-tasks.yaml  # 宿主模式兜底 YAML 示例

src/main/dist                          # 发布目录素材（启动脚本与 jdk 说明）
├── start.bat                          # Windows 启动脚本
├── start.sh                           # Linux/macOS 启动脚本
└── jdk/README.txt                     # Java 运行时放置说明

src/assembly/dist.xml                  # Maven Assembly 描述符：-Papp package 生成 scheduler/ 发布目录
docs/                                  # 设计与变更文档（见「相关文档索引」）
scheduler/                             # -Papp 打包产出的发布目录（启动脚本、外部配置、可执行 jar；jdk 手动放置）
```

执行 `mvnw.cmd clean package -Papp` 后，项目根目录会生成/更新可分发目录（`jdk/` 需手动放入 Java 运行时，不随打包产出）：

```text
scheduler/
├── conf/scheduler/tasks.yaml   # 外部任务配置（启动时读取，可离线修改）
├── jdk/                        # 手动放入 Java 运行时（JDK/JRE 25）
├── server/task-scheduler.jar   # Spring Boot 可执行包
├── start.bat                   # Windows 启动脚本（自动切换 UTF-8 控制台）
└── start.sh                    # Linux/macOS 启动脚本
```

进入 `scheduler/` 目录直接运行 `start.bat` / `start.sh` 即可启动服务；脚本基于自身所在目录定位 `jdk`、`server` 与 `conf`，不依赖当前工作目录。

## 作为 Maven 依赖被宿主项目引用

调度库可以被打成**对宿主安全的库 jar**（默认 `lib` profile），由其它 Spring Boot 项目引用并**零配置自动装配**。本仓库基线为 Spring Boot 4.1.0 / JDK 25，宿主需使用 Spring Boot 4.x（自动配置顺序常量按 Boot 4.x 包名对齐）与 JDK 25+。

### 构建方式

| 目标               | 命令                           | 产物                                                                                                                                                                                              |
| ------------------ | ------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **库 jar（默认）** | `mvnw.cmd clean install`       | `task-scheduler-0.0.2+1-SNAPSHOT.jar`：不含 `application.yaml` / `logback-spring.xml` / `scheduler/tasks.yaml` / `TaskSchedulerJobApplication`，带 `META-INF/spring/...AutoConfiguration.imports` |
| 独立可执行应用     | `mvnw.cmd clean package -Papp` | 可执行包 `task-scheduler-0.0.2+1-SNAPSHOT-exec.jar` + `scheduler/` 发布目录                                                                                                                       |

> 库 jar 刻意**不携带**类路径根的 `application.yaml` 与 `logback-spring.xml`（否则会与宿主的 `application.yml`/`logback-spring.xml` 抢占配置与日志），也不携带示例任务（否则读库失败时会被静默兜底加载）与独立应用启动类（避免宿主扫描本包时重复触发自动配置）。
>
> 发布到私有仓库：`pom.xml` 的 `distributionManagement` 指向 `https://maven.cnb.cool/wangdeful/w3/-/packages/`（server id `wangdeful-w3`），项目根 `settings.xml` 提供对应凭据，deploy 需显式指定：`mvnw.cmd clean deploy -s settings.xml`。

### 依赖坐标

```xml
<dependency>
    <groupId>com.w3</groupId>
    <artifactId>task-scheduler</artifactId>
    <version>0.0.2+1-SNAPSHOT</version>
</dependency>
```

`spring-boot-starter-data-jpa` 为库的硬依赖（随库传递）；`webmvc` / `actuator` / MySQL / PostgreSQL 驱动已标 `optional`，宿主按需引入。

### 零配置启用（最小示例）

宿主启动类只需 `@SpringBootApplication`（位于宿主自己的根包），**无需为本库声明任何扫描 / JPA / 配置属性注解，也不要组件扫描 `com.w3.taskscheduler`**：

```java
@SpringBootApplication
public class HostApplication {
    public static void main(String[] args) {
        SpringApplication.run(HostApplication.class, args);
    }
}
```

实现 `ScheduledTaskHandler` 并注册为 Bean（可正常注入宿主依赖）：

```java
import org.springframework.stereotype.Service;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

@Service
public class MyTaskHandler implements ScheduledTaskHandler {

    @Override
    public void execute(TaskContext ctx) throws Exception {
        String executionId = ctx.executionId();
        Object batchSize = ctx.params().get("batch-size");
        // 业务逻辑...
    }
}
```

任务注册与独立服务完全一致：通过 REST 管理接口写 `t_scheduler_job`（推荐，写后自动 reload），或自备 YAML 并配 `scheduler.task-source: yaml` + `scheduler.task-config-location`。`handler` 填上述类的全限定名（如 `com.example.host.MyTaskHandler`）或 bean 名称。

装配机制（详见 `docs/task-scheduler-library-zero-config-design.md`）：

- `AutoConfiguration.imports` 登记 4 个自动配置类：`TaskSchedulerAutoConfiguration`（调度内核，逐个 `@Bean` 显式注册，Bean 名与组件扫描一致）、`TaskSchedulerJpaAutoConfiguration`（持久化装配）、`TaskSchedulerAdminAutoConfiguration`（管理 REST）、`TaskSchedulerMetricsAutoConfiguration`（指标）；
- 实体/仓库经 `SchedulerPersistencePackagesRegistrar` 把 `com.w3.taskscheduler.core.persistence` **增量追加**进 `AutoConfigurationPackages`，并入宿主 JPA 扫描，宿主自己的实体/仓库不受影响；该自动配置通过 `beforeName` 保证排在 Spring Data 仓库自动配置之前（否则库仓库扫不到）；
- 独立应用模式（启动类扫描本库根包）下，核心自动配置按类级 `@ConditionalOnMissingBean(DefaultSchedulerService.class)` **整体退让**，包注册器在持久化包已被覆盖时跳过追加，两种模式均不会重复注册 Bean。

### 零配置默认行为

- `scheduler.task-source` 默认 `auto`：先读 `t_scheduler_job`；**表为空或读库失败**时兜底 YAML；宿主未配 `scheduler.task-config-location` 时以**空任务列表**启动并告警，不会让宿主启动失败；
- `SchedulerLifecycle`（`SmartLifecycle`）随容器刷新自动启动调度；宿主可注入 `SchedulerService` 调用 `start()` / `stop()` / `reload()` / `enableTask()` / `disableTask()` / `triggerTask()` / `unregisterTask()`（服务层启停/触发为内存态操作不写库，持久化增删改/启停走 REST）；
- 管理 REST **默认开启**（Servlet Web 应用且类路径有 Spring Web 时），可设 `scheduler.admin.enabled=false` 关闭；非 Web 宿主不装配；
- 指标仅在类路径有 Micrometer 且容器内已有 `MeterRegistry` 时注册，宿主无 Actuator 时照常工作；
- 示例处理器（`DataSyncHandler` / `TestHandler` / `SampleTask` / `JobExecutionCleanupHandler`）随自动配置注册为 Bean，但库 jar 不带示例 tasks.yaml，**清理任务是否运行取决于宿主任务源中的定义**。

### 宿主需要提供什么

| 宿主提供             | 说明                                                                                                                                                                                                                                                                                                                                                           |
| -------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 数据源与 JPA         | 调度元数据（`t_scheduler_job` / `t_job_execution`）并入宿主 JPA（宿主默认的 `EntityManagerFactory` / 事务管理器），宿主需保证数据源可达并在该库中建好调度表。**仓库未附带 SQL 迁移脚本**：可开启 `spring.jpa.hibernate.ddl-auto`（如 `update`）自动建表，或按 `SchedulerJobPO` / `JobExecutionPO` 实体手工建表（设计背景见 `docs/scheduler-job-db-design.md`） |
| 业务数据源与业务路由 | **调度库不感知、不代理、不覆盖**；任务执行时访问哪个业务库由宿主业务代码决定                                                                                                                                                                                                                                                                                   |
| handler Bean         | 实现 `ScheduledTaskHandler` 并注册为 Bean（或提供 `execute(TaskContext)` 的普通类）                                                                                                                                                                                                                                                                            |
| 可选依赖             | `spring-boot-starter-data-jpa` 为硬依赖；`webmvc` / `actuator` / JDBC 驱动已标 `optional`，宿主按需引入                                                                                                                                                                                                                                                        |

**多数据源宿主注意**：库的仓库默认跟随 Boot 自动 JPA 装配（宿主 primary `EntityManagerFactory`）。多数据源宿主通常显式声明 `@EnableJpaRepositories` / `@EntityScan`，此时 Boot 的自动扫描整体退让、包追加不再生效——需宿主手动把库的持久化包加入**承载调度元数据的那个数据源**的扫描范围，共两处（缺一启动即失败）：

1. **仓库包**：该数据源对应的 `@EnableJpaRepositories` 的 `basePackages` 追加 `com.w3.taskscheduler.core.persistence.repository`（漏加报 `SchedulerJobRepository` / `ExecutionRecordRepository` Bean 缺失）：

   ```java
   @EnableJpaRepositories(
           basePackages = { "com.example.host.repository",
                   "com.w3.taskscheduler.core.persistence.repository" },
           // 宿主原有的 excludeFilters 等属性照常保留
           entityManagerFactoryRef = "njEntityManagerFactory",
           transactionManagerRef = "njTransactionManager")
   ```

2. **实体包**：同一 `EntityManagerFactory` 的 `packagesToScan`（或 `@EntityScan`）追加 `com.w3.taskscheduler.core.persistence.entity`（漏加报 `Not a managed type`）：

   ```java
   emf.setPackagesToScan("com.example.host.entity",
           "com.w3.taskscheduler.core.persistence.entity");
   ```

调度表（`t_scheduler_job` / `t_job_execution`）随之落在该数据源指向的库。事务方面：仓库自身事务走 `transactionManagerRef` 指定的事务管理器；但管理 REST（`TaskAdminService`）的 `@Transactional` 未指定 qualifier，按类型解析到宿主 **primary** 事务管理器——多事务管理器宿主请把承载调度元数据的那个标为 `@Primary`，否则管理接口运行期无法确定事务管理器。

### 配置示例（仅列当前已实现的配置键，值由宿主维护）

```yaml
spring:
  datasource:
    url: ${SCHED_DB_URL}
    username: ${SCHED_DB_USER}
    password: ${SCHED_DB_PASSWORD}
  jpa:
    hibernate:
      ddl-auto: update # 或宿主自己的建表/迁移方式

scheduler:
  timezone: Asia/Shanghai
  task-source: auto # 默认：DB 优先，空表/读库失败兜底 YAML
  # task-config-location: classpath:scheduler/tasks.yaml # 可选：兜底/强制 YAML 任务源（宿主自备）
  admin:
    enabled: true # 默认 true；与宿主路径冲突时置 false
```

### JPA 装配（当前实现）

库只有一条持久化装配路径：`TaskSchedulerJpaAutoConfiguration` + `SchedulerPersistencePackagesRegistrar` 把持久化包增量追加进宿主 `AutoConfigurationPackages`，实体/仓库并入宿主默认 JPA（shared 语义），事务沿用宿主 primary 事务管理器；库不自建 `EntityManagerFactory` / 事务管理器。

> **规划中（未实现）**：`docs/scheduler-as-library-change-report.md` 描述的 `SchedulerDataSourceProvider` / `SchedulerBusinessContextProvider` 数据源路由扩展点、任务级 `data_source_key` 路由列、`scheduler.jpa.mode: dedicated / none` 独立持久化装配与 `scheduler.datasource-bean` 等**均未在当前代码落地**，请勿按该报告配置。

### 库对宿主的零侵入承诺

- **不创建、不覆盖**宿主的 `DataSource` / `EntityManagerFactory` / `PlatformTransactionManager`，**不使用 `@Primary`**；
- 线程基础设施（业务虚拟线程执行器、触发线程池）由 `SchedulerExecutors` **自持，不注册为 `ExecutorService` / `TaskScheduler` 类型的 Bean**——因此不会让宿主的 `TaskSchedulingAutoConfiguration` 退让，也不会给宿主按类型注入带来歧义；
- 管理 REST 接口在库模式**默认开启**（可设 `scheduler.admin.enabled=false` 关闭，仅自动配置路径生效）；`AdminExceptionHandler` 限定 `basePackages="com.w3.taskscheduler.admin"`，**不会**劫持宿主全局异常处理；
- 指标装配按 `@ConditionalOnClass(MeterRegistry.class)` + `@ConditionalOnBean(MeterRegistry.class)` 判定，宿主没有 Actuator 时照常工作。

## REST 管理接口

任务数据管理走 HTTP（**只写 `t_scheduler_job`，不写 tasks.yaml**）。增删改与启停写库成功后自动调用 `reload()` 增量生效；`/api/reload` 手动刷新（DB 无变化时 no-op）。请求/响应字段与表列一致（snake_case），`params` 为 JSON 对象。

| 方法   | 路径                      | 说明                                                                   |
| ------ | ------------------------- | ---------------------------------------------------------------------- |
| GET    | `/api/tasks`              | 任务列表（读 DB 全部行，含 `enable=false`）                            |
| GET    | `/api/tasks/{id}`         | 任务详情                                                               |
| POST   | `/api/tasks`              | 新建任务（`id` 可不传，服务端生成；重复 409；不合法 400）→ 自动 reload |
| PUT    | `/api/tasks/{id}`         | 整体替换更新（404 / 400）→ 自动 reload                                 |
| DELETE | `/api/tasks/{id}`         | 删除任务（404）→ 自动 reload                                           |
| POST   | `/api/tasks/{id}/enable`  | 启用：写 DB `enable=true` → 自动 reload                                |
| POST   | `/api/tasks/{id}/disable` | 停用：写 DB `enable=false` → 自动 reload                               |
| POST   | `/api/tasks/{id}/trigger` | 手动触发一次（不改 DB）                                                |
| POST   | `/api/reload`             | 手动 reload                                                            |

**reload 语义**：按 `scheduler.task-source` 重读任务源（auto：DB 优先，空表/读库失败兜底 YAML；yaml：强制 YAML），与当前调度做**全量快照 diff**——新增注册、消失注销、调度相关字段（trigger/cron/interval/interval-mode/handler/超时/重试/并发/params）变化则注销重注册；仅 `name`/`run_on_startup` 变化不重排；`run_on_startup` 只在进程启动时补跑，reload 不补跑；源数据不合法或读源失败（非兜底场景）快速失败，**调度保持原状**不部分生效。REST 写库成功但 reload 失败时返回 500（DB 已更新，响应中携带任务 id）。

> 示例：
>
> ```bash
> # 新建任务（写 DB 并立即生效）
> curl -X POST http://127.0.0.1:8080/api/tasks -H 'Content-Type: application/json' -d '{
>   "name":"data_sync","enable":true,"trigger":"cron","cron":"*/5 * * * * ?",
>   "handler":"com.w3.taskscheduler.jobs.handler.DataSyncHandler","time_out":"60s",
>   "max_retries":3,"params":{"source":"api"}}'
> curl -X POST http://127.0.0.1:8080/api/tasks/{id}/disable   # 停用（持久化）
> curl -X POST http://127.0.0.1:8080/api/tasks/{id}/trigger   # 手动触发一次
> curl -X POST http://127.0.0.1:8080/api/reload               # 手动 reload
> ```

## 监控与可观测性

依赖 `spring-boot-starter-actuator`，默认暴露：

| 端点                | 说明                                |
| ------------------- | ----------------------------------- |
| `/actuator/health`  | 健康检查（`show-details: always`）  |
| `/actuator/info`    | 应用信息                            |
| `/actuator/metrics` | Micrometer 指标（含下方自定义指标） |

自定义指标（`monitor/SchedulerMetrics`）：

| 指标                                       | 类型    | 说明                                |
| ------------------------------------------ | ------- | ----------------------------------- |
| `scheduler.vt.alive`                       | Gauge   | 当前存活的业务虚拟线程数            |
| `scheduler.vt.created.total`               | Gauge   | 累计创建的虚拟线程数                |
| `scheduler.task.submitted.total`           | Gauge   | 累计提交触发次数（与 created 同源） |
| `scheduler.execution.persist.failed.total` | Gauge   | 执行记录异步落库失败/丢弃累计条数   |
| `scheduler.task.success.total`             | Counter | 累计成功                            |
| `scheduler.task.failed.total`              | Counter | 累计失败                            |
| `scheduler.task.timeout.total`             | Counter | 累计超时                            |
| `scheduler.task.skipped.total`             | Counter | 累计跳过                            |
| `scheduler.task.retry.total`               | Counter | 累计重试                            |
| `scheduler.duration`                       | Timer   | 单次执行耗时（`status` tag）        |

`scheduler.monitor.*` / `scheduler.alert.*` 阈值与 Webhook 配置已预留，规则评估与通知实现仍在规划中。

## 当前状态与路线图

**已实现**

- YAML 任务加载与校验（`trigger: cron|interval` 必填、字段与模式互斥/合法性、handler 非空）
- 任务注册与取消：cron（CronTrigger，可配时区）与固定间隔（interval / PeriodicTrigger）两种调度模式
- 固定间隔调度：`interval` 任务注册后一个 interval 才首次触发（不立即执行，可配 `run-on-startup: true` 在启动时补一次即时执行），推进方式可选 `interval-mode: rate` / `delay`
- 启动即执行：`run-on-startup: true` 的任务在程序启动后立即执行一次
- 虚拟线程执行、防重闸门、超时真正中断（FutureTask）、失败重试、异常隔离
- 并发闸门生命周期：许可在**业务实际结束**时归还（超时提前返回不归还）；卡死时打 `event=task.stuck` 告警
- 闸门条目治理：任务注销/停用/reload 移除时遗忘其闸门条目（占用中则保留）
- 触发队列治理：`removeOnCancelPolicy=true`，取消注册即从 `DelayedWorkQueue` 摘除已取消条目
- 执行记录生成，经异步队列 JPA 持久化到 `t_job_execution`
- 终态记录幂等：一次触发只落一条终态记录；成功记录写入真实尝试次数
- Spring 容器 Handler 调用：按 bean 名称 / 目标类名 / 实现类名匹配，兼容 AOP 代理
- 优雅停机：取消调度 → 等待虚拟线程收尾（`scheduler.shutdown-timeout`）→ `persistExecutor.drain(5s)`
- 运行时任务控制与 REST 管理接口：增删改 / 启停 / 手动触发 / reload（只写 DB，写后自动 reload）
- Actuator 自定义指标：虚拟线程存活/创建、任务终态计数、耗时、异步落库失败数
- 历史记录清理：`JobExecutionCleanupHandler` 双流水线（SUCCESS / SKIPPED）分批物理删除，保留 12 小时、每批 1000 条、公平信号量并发度 2、单批独立事务
- 库化零配置装配：`lib` / `app` 双 profile，4 个自动配置类 + 持久化包注册器 + `AutoConfiguration.imports`；宿主引入依赖即接入（最小宿主模拟工程与独立应用退让测试覆盖）
- 发布目录：`mvnw package -Papp` 生成 `scheduler/`，含启动脚本、外部任务配置与可执行 jar（`jdk/` 手动放置）

**部分已实现 / 配置预留**

- `scheduler.monitor.*`、`scheduler.alert.*`（含 webhook）属性已绑定，规则评估与 WebhookNotifier 尚未落地

**规划中**

- 执行历史查询 API（目前执行记录只写不查）
- `execution-history-size` 属性接入（当前执行记录直接异步落库，该属性未使用）
- 基于阈值的虚拟线程 / 跳过率 / 超时率告警与 Webhook 通知
- 数据源路由扩展点（`SchedulerDataSourceProvider` / `SchedulerBusinessContextProvider`）与 `data_source_key` 路由列（见 `docs/scheduler-as-library-change-report.md`，未落地）
- `scheduler.jpa.mode: dedicated / none` 及 `scheduler.enabled` / `auto-start` / `yaml-fallback-enabled` / `db-failure-policy` / `history-enabled` / `datasource-bean` / `cleanup.enabled` 等开关（未实现，配置无效）
- 非 SUCCESS 终态的 `attempts` 计数接入（`attemptCounter` 尚未逐轮自增，见 `docs/task-executor-timeout-retry.md` 改动 B）
- SQL 迁移脚本（`db/migration`，当前表结构由 JPA `ddl-auto` 维护）

## 已知限制

- 任务运行时状态不持久化：执行记录已通过 JPA 落库（`t_job_execution`），任务定义以 `t_scheduler_job`（或 YAML 兜底）为准；重启后按 `scheduler.task-source` 重新加载。执行历史目前只写不查，查询 API 尚未实现。
- 不支持集群/分布式：并发闸门基于进程内 Semaphore，多实例部署会重复执行任务。
- 多项目共库的跳过机制不等于集群支持：同一应用多实例仍会重复执行（见上条）；若两个项目 classpath 存在同名 Handler 类，双方都会加载并执行该任务。共库语义仅适用于“不同应用各跑各的 handler”。
- 独立服务运行依赖可达的 PostgreSQL（`application.yaml` 的 `spring.datasource.*`，可用 `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` / `DB_DRIVER` 环境变量覆盖）；作为库被引用时宿主必须提供数据源，启动时读库失败按 `task-source` 规则兜底（未配 YAML 位置时以空任务列表启动）。
- 超时中断为协作式：`FutureTask.cancel(true)` 会真正中断业务线程，但业务代码若不响应中断（忽略 `InterruptedException` 或阻塞调用不抛异常），任务仍可能继续执行；终态幂等保证此时也不会重复落记录。
  **此时该任务的并发闸门会一直被这份执行占用**：后续触发全部记 `SKIPPED`（`scheduler.task.skipped.total` 持续增长），日志出现 `event=task.stuck` 告警，直到这份执行自己结束。这是刻意的取舍——提前归还闸门会让慢任务被反复触发，每份都占着一份完整对象图，最终吃光堆；代价是卡死任务需要人工处置：停用该任务（`POST /api/tasks/{id}/disable`）并重启进程。
- 执行记录表 `t_job_execution` 的清理仅覆盖 `SUCCESS` 与 `SKIPPED`（保留 12 小时）：`FAILED` / `TIMEOUT` / `INTERRUPTED` 记录会长期保留用于排查，需按需人工清理或扩展 `JobExecutionCleanupHandler` 的清理口径。
- cron 仅支持 Spring 六字段秒级格式（秒 分 时 日 月 周）；需要任意秒级周期或“从注册时刻起按相位锚定”的调度请改用 `interval` 模式。
- `interval` 任务的执行记录中 `cron` 快照为空（执行记录目前只保存 cron 字段，未落库 interval 调度信息）。
- 非 SUCCESS 终态的 `attempts` 多为 0：重试循环尚未把尝试计数接到失败/超时路径，目前仅成功记录能写入真实尝试次数。
- 异步落库为尽力而为：落库失败只计入 `scheduler.execution.persist.failed.total`，不回打业务线程。

## 相关文档索引

`docs/` 下的设计与变更文档（**仅作背景参考，以实际实现为准**；部分早期方案在实现中已演进）：

| 文档                                                                                                   | 内容                                                  | 与当前实现的关系                                                                                                                                        |
| ------------------------------------------------------------------------------------------------------ | ----------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [docs/scheduler-job-db-design.md](docs/scheduler-job-db-design.md)                                     | `t_scheduler_job` 任务表设计                          | 早期「YAML + DB 合并」方案；实际实现为 DB 优先 + YAML 兜底、reload diff 增量生效                                                                        |
| [docs/task-trigger-periodic-design.md](docs/task-trigger-periodic-design.md)                           | 周期触发模式设计                                      | 早期 `periodic`/`period`/`initial-delay`/`fixed-rate` 命名；实际实现为 `trigger: interval` + `interval`/`interval-mode`，注册后一个 interval 才首次触发 |
| [docs/task-executor-timeout-retry.md](docs/task-executor-timeout-retry.md)                             | 超时中断、attempts 口径、retry-delay 修复方案         | 超时真正中断、终态幂等、retry-delay 已落地；非 SUCCESS 的 attempts 计数未落地                                                                           |
| [docs/task-invoker-refactor.md](docs/task-invoker-refactor.md)                                         | `TaskInvoker` 双通道重构（接口 Bean 优先 + 反射兜底） | 已落地                                                                                                                                                  |
| [docs/scheduler-as-library-change-report.md](docs/scheduler-as-library-change-report.md)               | 库化多数据源适配变更报告                              | 数据源扩展点、`data_source_key`、JPA 模式开关等**未在当前代码落地**                                                                                     |
| [docs/task-scheduler-library-zero-config-design.md](docs/task-scheduler-library-zero-config-design.md) | 零配置装配设计、验收与缺口清单                        | 主体已落地（4 自动配置 + 包注册器 + imports）；附录 A 列出文档与实现的差异                                                                              |

## 许可证

[MIT License](LICENSE)，与 `pom.xml` 的 `<licenses>` 声明一致。Copyright (c) 2026 wangsifan。
