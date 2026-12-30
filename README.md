# task-scheduler

基于 Spring 调度与 Java 虚拟线程的轻量级进程内任务调度框架，具备**可嵌入调度库**与**独立调度服务**两种形态：

- 作为 Maven 库（`com.w3:task-scheduler:0.0.2+1-SNAPSHOT`，默认 `lib` profile）被其它 Spring Boot 项目引用，通过 `AutoConfiguration.imports` 零配置自动装配；
- 作为独立 Spring Boot 应用运行（源码运行 `spring-boot:run`，或 `-Papp` 产出可执行包与 `build/scheduler/` 发布目录）。

任务可通过数据库表 `t_scheduler_job` 或 YAML 定义（默认 `scheduler.task-source: auto`：DB 优先，空表或启动读库失败时兜底 YAML）。支持两种调度模式：Spring 六字段秒级 Cron（按墙钟网格触发）与固定间隔 `interval`（`PeriodicTrigger`）。业务逻辑在虚拟线程中执行，并提供并发防重、超时中断、顺序重试、执行历史异步落库、REST 任务管理、Actuator 指标与优雅停机等能力。

> 仓库目录名 / GitHub 仓库名为 `task-scheduler-job`（见 `pom.xml` 的 `<url>` 与 `<scm>`），Maven 构件名（`<artifactId>`）与项目 `<name>` 均为 `task-scheduler`。

## 核心特性

- **独立服务 + 嵌入库双形态**：默认 `lib` profile 产出对宿主安全的库 jar（排除 `application.yaml` / `logback-spring.xml` / `scheduler/tasks.yaml` / 启动类），宿主引入依赖即自动装配，不劫持宿主的线程池、数据源与全局异常处理；`-Papp` 构建独立应用形态；`-Pperf` 运行 JMH 基准。
- **DB 优先 + YAML 兜底的任务源**：`auto` 模式下启动先读 `t_scheduler_job` 并注册 `enable=true` 且 handler 在本应用可解析的任务；表为空或**启动时**读库失败（`DataAccessException`）时整份兜底 `scheduler.task-config-location` 指向的 YAML（库模式未配置该位置时以空任务列表启动并告警）。`scheduler.task-source: yaml` 强制只读 YAML。
- **秒级 Cron 调度**：基于 Spring 六字段 Cron 表达式（秒 分 时 日 月 周），支持配置调度时区 `scheduler.timezone`。
- **固定间隔调度（interval）**：`trigger: interval` + `interval`（如 `200s`、`3m`、`2h`）使用 `PeriodicTrigger` 按固定周期触发——注册后一个 `interval` 才首次触发（**不会注册即执行**）。推进方式可选 `interval-mode: rate`（默认，fixed-rate）或 `delay`（fixed-delay）。支持 Cron 表达不了的任意秒级周期（如每 200 秒）。
- **启动即执行**：`run-on-startup: true` 的任务在调度启动后立即补跑一次（Cron 与 interval 均适用；异步提交到虚拟线程，不阻塞启动，且与 interval 的周期首次触发不重叠）。
- **虚拟线程执行**：业务逻辑运行在独立业务虚拟线程中，触发线程池仅负责触发，适合 IO 密集型任务。
- **并发防重**：`allow-concurrent: false`（默认）时按任务 ID 使用 `Semaphore` 闸门。闸门由执行业务的虚拟线程在**业务实际结束**时释放，而不是在 `timeout` 到点写下 `TIMEOUT` 记录时释放——超时后仍在后台收尾的那次执行会一直占着闸门，后续触发记 `SKIPPED`。
- **超时中断**：单次执行总预算 `timeout`（含重试等待）由独立的单线程守护定时器（`sched-timeout-watchdog`）到点检查并调用业务线程 `Thread.interrupt()`，同时写入 `TIMEOUT` 记录；超时取消采用 CAS 仲裁保证终态只写一次。中断是协作式的：业务不响应中断时仍可能继续跑完，但闸门不会被提前归还。
- **失败重试与真实尝试次数**：按 `max-retries` 顺序重试，两次尝试之间等待 `retry-delay`（未配置、`0` 或负数则立即重试）；中断/超时后放弃剩余重试。终态记录的 `attempts` 统一写入「已开始的尝试次数」（`SUCCESS` / `FAILED` / `TIMEOUT` / `INTERRUPTED` 均为真实轮次；被闸门跳过的 `SKIPPED` 或提交即拒绝的记录为 `0`）。
- **执行记录持久化**：每次触发产出一条终态执行记录（`SUCCESS` / `FAILED` / `TIMEOUT` / `SKIPPED` / `INTERRUPTED`），经事件与异步落库队列（`ExecutionPersistExecutor`）由 JPA 写入 `t_job_execution`（尽力而为，失败计入指标不打回业务线程）。
- **reload 增量生效与失败保护**：写库成功后的增删改/启停自动触发 `reload()`，与当前快照 diff 后增量注册/注销。运行期 reload 遇到 DB 读库层失败（连接/查询异常）会保留当前任务快照，**不会**兜底 YAML 或清空任务。
- **Handler 双通道调用**：优先按 bean 名称 / 目标类名 / 实现类名命中 Spring 容器内 `ScheduledTaskHandler` Bean（预建索引，兼容 AOP 代理）；未匹配时走反射缓存通道（普通类调用 `execute(TaskContext)`，Spring Bean 复用实例、非 Bean 每次新建无参构造实例）。
- **REST 管理接口**：任务查询 / 新增 / 替换 / 删除 / 启停 / 手动触发 / reload，写库成功后自动增量生效（仅写 DB，不改 YAML 文件）。
- **历史记录清理**：内置 `JobExecutionCleanupHandler` 分批物理清理 `t_job_execution` 中 12 小时前的 `SUCCESS` 与 `SKIPPED` 记录（每批 1000 条、`SUCCESS`/`SKIPPED` 双流水线并行度 2、公平信号量、单批独立事务）。清理规则硬编码在 Handler 中；是否调度该 Handler 取决于当前任务源的定义。
- **可观测性**：类路径有 Micrometer 且容器内已有 `MeterRegistry` 时（通常引入 Actuator），注册虚拟线程存活/创建数、任务终态计数、重试计数、耗时 Timer 与异步落库失败数等指标。

## 环境要求

| 依赖        | 版本 / 说明                                                                                                                                       |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------------------------- |
| JDK         | 25（`maven-compiler-plugin` `<release>25</release>`，`java.version=25`）；运行独立服务需 JDK/JRE 25+                                              |
| Spring Boot | 4.1.3（父 POM `spring-boot-starter-parent`，Spring Framework 7.0.x / Hibernate ORM 7.4.x）                                                        |
| Maven       | 3.9+。仓库自带 Maven Wrapper（`mvnw` / `mvnw.cmd`，wrapper 3.3.4，`distributionUrl` 指向 Apache Maven 3.9.16），也可使用系统 `mvn`                |
| Maven 坐标  | `com.w3:task-scheduler:0.0.2+1-SNAPSHOT`                                                                                                          |
| 数据库      | 源码独立运行默认使用 H2 本地文件库（`./db/task-scheduler`），无需外部数据库即可启动；作为库集成时由宿主提供数据源与 JDBC 驱动（见「数据库支持」） |

## 快速开始

以下命令均在**仓库根目录**执行。Windows PowerShell 使用 `.\mvnw.cmd`（在 CMD 中可写作 `mvnw.cmd`），macOS / Linux 使用 `./mvnw`；若已安装系统 Maven，可将 `.\mvnw.cmd` / `./mvnw` 替换为 `mvn`。

> **PowerShell 传参注意**：凡是属性名含点号的 `-D` 参数（如 `-Djmh.args=...`、`-Dspring-boot.run.arguments=...`），必须**用双引号整体包住**，否则 PowerShell 会在点号处拆分参数导致 Maven 报 `Unknown lifecycle phase`。

### 1. 构建并安装库 jar（默认）

```powershell
# Windows（bash 下用 ./mvnw clean install）
.\mvnw.cmd clean install
```

产出普通库 jar `target/task-scheduler-0.0.2+1-SNAPSHOT.jar` 与源码包 `-sources.jar`，并安装到当前 Maven 生效的本地仓库（本地仓库路径由 Maven `settings.xml` 的 `localRepository` 决定，不固定为 `~/.m2`）。实测 136 个单元/集成测试全部通过，**无需外部数据库**。

### 2. 启动独立服务（两种方式任选）

**方式 A：源码方式直接运行（开发调试）**

```powershell
# Windows（建议带 clean，尤其刚切换过 Maven profile 时）
.\mvnw.cmd clean spring-boot:run

# macOS / Linux
./mvnw clean spring-boot:run
```

**方式 B：构建并运行可执行 jar / 发布目录**

```bash
# 1. 打包（产出 -exec.jar 与 build/scheduler/ 发布目录）
./mvnw clean package -Papp        # Windows: .\mvnw.cmd clean package -Papp

# 2. 直接用本机 JDK 25 运行可执行 jar（内嵌任务配置用 jar 内 classpath:scheduler/tasks.yaml）
java -jar target/task-scheduler-0.0.2+1-SNAPSHOT-exec.jar

# 或使用发布目录启动脚本（需先将 JDK/JRE 25 内容放入 build/scheduler/jdk/）
cd build/scheduler
./start.bat        # Windows
./start.sh         # macOS / Linux
```

以上方式均已实测启动成功：

- 默认连接 H2 本地文件库 `jdbc:h2:file:./db/task-scheduler;...`（相对于启动时的当前工作目录；首次自动建库文件并由 JPA `ddl-auto: update` 自动建表）；
- HTTP 端口为 **`18080`**（不是 8080），Actuator 暴露 `/actuator/health`、`/actuator/info`、`/actuator/metrics`；
- 默认 `scheduler.task-source: auto`：空库首次启动时兜底加载 `classpath:scheduler/tasks.yaml`（发布目录启动脚本会用 `file:.../conf/scheduler/tasks.yaml` 覆盖为外部文件），并写入日志 `event=config.load tasks=5`。

> 不建议省略 `clean` 直接在 `lib` / `app` 切换后运行 `spring-boot:run`：实测在 `-Papp package` 后不带 `clean` 执行 `spring-boot:run` 曾因增量编译残留出现类加载异常（`NoClassDefFoundError`），`clean` 全量重编后正常。

### 3. 验证 REST 接口（端口 18080）

独立服务默认开启任务管理接口（无内置鉴权，仅限本地/受信环境调试）：

```bash
# 查询 DB 中全部任务（首次空表兜底 YAML 不会把 YAML 写回 DB，因此列表初始可能为 []）
curl http://127.0.0.1:18080/api/tasks

# 新建任务（写 t_scheduler_job 并自动 reload；当前必须显式传非空 id，enable 省略时默认 true）
curl -X POST http://127.0.0.1:18080/api/tasks -H "Content-Type: application/json" -d '{
  "id":"demo-data-sync-001",
  "name":"data_sync","enable":true,"trigger":"cron","cron":"*/5 * * * * ?",
  "handler":"com.w3.taskscheduler.jobs.handler.DataSyncHandler","time_out":"60s",
  "max_retries":3,"retry_delay":"5s","params":{"source":"api","batch-size":100}}'
```

### 内置 YAML 示例任务说明

当任务表为空（或启动读库失败）且 `task-config-location` 生效时，`src/main/resources/scheduler/tasks.yaml` 预置 5 个任务：

| 任务名                  | 默认 `enabled` | 调度                    | 说明                                                                                                    |
| ----------------------- | -------------- | ----------------------- | ------------------------------------------------------------------------------------------------------- |
| `data_sync`             | `false`        | cron `*/5 * * * * ?`    | 演示秒级 cron，调用 `DataSyncHandler`（模拟 2s 耗时；`max-retries: 3`、`retry-delay: 5s`）              |
| `sample_task`           | `false`        | cron `0/2 * * * * ?`    | 调用普通类 `SampleTask`（反射 `execute(TaskContext)`）                                                  |
| `cache_cleanup`         | `false`        | cron `0/3 * * * * ?`    | 调用 `TestHandler`（含 `run-on-startup: true`）                                                         |
| `job_execution_cleanup` | `true`         | cron `0 0 0 * * ?`      | 每天 00:00 清理 `t_job_execution` 中 12 小时前的 `SUCCESS` / `SKIPPED` 记录（未配 `timeout`，兜底 60s） |
| `heartbeat_interval`    | `true`         | interval `1s`（`rate`） | 演示固定间隔调度；**注意其 `handler` 为 `TestHandler`，源码固定抛出 `Exception("test")`**               |

因此默认配置启动后，`heartbeat_interval` 会每分钟循环触发并按 `retry-delay: 5s` 重试 3 次、最终落库 `FAILED` 记录——这是示例代码刻意演示重试/失败路径的行为，不是环境故障。内置 `tasks.yaml` 个别 `description`/注释文案（如写“每秒”“每 200 秒”）与实际字段值（`*/5` 秒、`1s`）不一致，以字段值为准。

## 构建与运行

`pom.xml` 定义了 3 个 Maven profile：

| Profile | 激活方式                               | 用途                                          |
| ------- | -------------------------------------- | --------------------------------------------- |
| `lib`   | **默认激活**（`activeByDefault=true`） | 产出可被宿主 Spring Boot 项目引用的裁剪库 jar |
| `app`   | `-Papp`                                | 产出独立 Spring Boot 可执行包与发布目录       |
| `perf`  | `-Pperf`                               | 通过 `exec-maven-plugin` 运行 JMH 微基准      |

**Profile 切换务必执行 `clean`**：
Maven 规则下显式激活 `app` 或 `perf` 时，`activeByDefault=true` 的 `lib` 会自动失效（`mvn help:active-profiles` 可验证），但 `target/` 下的旧 class 与普通 jar 不会因此自动按新规则重建。pom 在两个打包 profile 中都设置了 `maven-jar-plugin` 的 `<forceCreation>true</forceCreation>` 强制重打 jar，仍应配合 `clean` 使用，避免复用旧 jar 或增量编译残留。

### 1. `lib`（默认）：产出库 jar

```bash
# 打包（同时运行测试并附带 sources jar）
./mvnw clean package        # Windows: .\mvnw.cmd clean package

# 安装到本地仓库，供宿主项目引用
./mvnw clean install        # Windows: .\mvnw.cmd clean install
```

产物：

- `target/task-scheduler-0.0.2+1-SNAPSHOT.jar`（普通库 jar）
- `target/task-scheduler-0.0.2+1-SNAPSHOT-sources.jar`（`maven-source-plugin` 的 `attach-sources` 在所有 profile 下生效）
- **不**生成 `exec` 包，**不**生成 `build/scheduler/` 发布目录

`maven-jar-plugin` 在 `lib` 下的 `<excludes>` 规则及设计原因（与 `pom.xml` 注释一致）：

| 被排除内容                                               | 排除原因与对宿主的影响                                                                                                     |
| -------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------- |
| `application.yaml`                                       | 避免库内的 `spring.datasource`（H2 URL）、`server.port`、`jpa`、`management` 等配置在类路径根抢占/污染宿主的配置           |
| `logback-spring.xml`                                     | 避免库内日志配置（如 `com.w3.taskscheduler` 强制 `DEBUG`、自定义颜色转换器）抢占宿主的日志配置；宿主完全使用自己的日志配置 |
| `scheduler/tasks.yaml`                                   | 避免库模式读库失败/空表时静默兜底加载内置示例任务（尤其包含物理删除执行记录的 `job_execution_cleanup` 和抛异常的示例任务） |
| `com/w3/taskscheduler/TaskSchedulerJobApplication.class` | 避免宿主若组件扫描 `com.w3.taskscheduler` 包时把独立启动类（`@SpringBootApplication` 也是 `@Configuration`）重复注册进容器 |

裁剪后 jar 内仍保留：

- `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`（4 个自动配置类，宿主装配入口）；
- `META-INF/spring-configuration-metadata.json`（IDE 配置提示）；
- 全部业务/配置/持久化类以及 4 个示例 Handler 类（`DataSyncHandler`、`TestHandler`、`SampleTask`、`JobExecutionCleanupHandler`——它们会在自动配置中注册为 Bean，但库不带示例任务定义，是否触发清理取决于宿主任务源）。

### 2. `app`（`-Papp`）：构建独立可执行应用

```bash
./mvnw clean package -Papp        # Windows: .\mvnw.cmd clean package -Papp
```

根据 `pom.xml` 的插件配置与实测构建日志，生成产物如下：

| 产物路径                                             | 来源插件与规则                                                                                                                                                 |
| ---------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `target/task-scheduler-0.0.2+1-SNAPSHOT.jar`         | `maven-jar-plugin`（`forceCreation=true`）打出的**未裁剪普通 jar**（含 `application.yaml`、`logback-spring.xml`、`tasks.yaml`、启动类）                        |
| `target/task-scheduler-0.0.2+1-SNAPSHOT-exec.jar`    | `spring-boot-maven-plugin` 的 `repackage`（`<classifier>exec</classifier>`，`<includeOptional>true</includeOptional>`，排除 Lombok）生成的 Spring Boot fat jar |
| `target/task-scheduler-0.0.2+1-SNAPSHOT-sources.jar` | `maven-source-plugin` 附加的源码包                                                                                                                             |
| `build/scheduler/`                                   | `maven-assembly-plugin`（`make-dist` 绑定 `package` 阶段）生成的发布目录（`dir` 格式，无额外压缩包）                                                           |

**发布目录位置与结构**：

`pom.xml` 中 assembly 的 `outputDirectory` 为 `${maven.multiModuleProjectDirectory}/build`、`finalName` 为 `scheduler`，assembly 描述符 `assembly/dist.xml` 设置了 `<format>dir</format>` 与 `<includeBaseDirectory>false</includeBaseDirectory>`，因此发布内容实际落在 **`build/scheduler/`**（**不是**仓库根目录的 `scheduler/`，也不是 `build/scheduler/` 下再套一层 `scheduler`）。仓库根目录若看到现成的 `scheduler/` 目录，它是本地历史遗留副本（`.gitignore` 同时忽略了 `/scheduler/` 和 `build/`），不是当前打包命令的输出目录。

实测 `mvnw clean package -Papp` 后 `build/scheduler/` 内容：

```text
build/scheduler/
├── conf/
│   └── scheduler/
│       └── tasks.yaml          # 外部任务配置（复制自 src/main/resources/scheduler/tasks.yaml）
├── jdk/
│   └── README.txt              # 仅运行时放置说明，不包含 JDK/JRE 本体（需手动放入）
├── server/
│   └── task-scheduler.jar      # 即 -exec.jar 重命名复制（assembly 描述符指定）
├── dev.cmd                     # 随 assembly/dist 一并复制的历史开发调试脚本（见下方注意事项）
├── start.bat                   # Windows 启动脚本（来自 assembly/dist/start.bat）
└── start.sh                    # Linux/macOS 启动脚本（来自 assembly/dist/start.sh，fileMode 0755）
```

> **关于 `app` profile 下普通 jar 的提醒**：`lib` 在 `-Papp` 时不再激活，因此 `target/task-scheduler-0.0.2+1-SNAPSHOT.jar` 是**未裁剪**的普通 jar，与 `lib` 的普通 jar 同名同路径。请不要执行 `mvn install -Papp` 把未裁剪普通 jar 安装进供宿主共享的本地仓库（若执行过，请重新 `mvn clean install` 默认 `lib` 覆盖）。

**启动脚本使用方式**：

`start.bat` 与 `start.sh` 均基于**脚本自身所在目录**（`%~dp0` / `dirname "$0"`）定位运行时与 jar，不依赖调用时的当前工作目录：

1. 要求 Java 可执行文件位于 `<脚本目录>/jdk/bin/java.exe`（Windows）或 `<脚本目录>/jdk/bin/java`（Linux/macOS，需有可执行权限），因此需先将 JDK/JRE 25 内容放入 `build/scheduler/jdk/`。
2. 要求应用包位于 `<脚本目录>/server/task-scheduler.jar`。
3. 执行 `java $JAVA_OPTS -jar server/task-scheduler.jar --scheduler.task-config-location=file:<脚本目录>/conf/scheduler/tasks.yaml <额外参数>`（`start.bat` 额外先执行 `chcp 65001` 并设置 `-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8`）。支持通过环境变量 `JAVA_OPTS` 传 JVM 参数、脚本末尾追加 Spring 参数。
4. 也可以不用脚本，直接用系统 Java 运行发布目录中的 jar：`java -jar build/scheduler/server/task-scheduler.jar`（此时不指定外部 YAML，走 jar 内 `classpath:scheduler/tasks.yaml`）。

> **`dev.cmd` 与 `start.bat` 的区别**：两者都会被 `assembly/dist.xml` 复制进 `build/scheduler/`。当前 `dev.cmd` 是 Windows 本地调试脚本：在脚本内用 `set` 固定了 PostgreSQL 的 `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` / `DB_DRIVER`（**会覆盖外部同名环境变量**），切换到脚本目录作为工作目录，并把 `java.io.tmpdir` 指向脚本旁的 `temp/` 子目录（避开系统 Temp 不可写导致的 `AccessDeniedException`）。而 `start.bat` / `start.sh` 不覆盖数据源配置，走 `application.yaml` 默认或外部传入的 `DB_*` 环境变量，更适合按环境部署。两种脚本都要求同级的 `jdk/bin/java`（需手动放入 JDK 25）和 `server/task-scheduler.jar` 已存在，因此要在 `build/scheduler/` 下运行（直接在 `assembly/dist/` 素材目录运行会因找不到二者而报错退出）。

> **为什么 `app` 下 `repackage` 配置了 `<includeOptional>true</includeOptional>`**：
>
> 项目为了库化，把 Web、Actuator、H2/MySQL/PostgreSQL/SQLite 驱动与社区方言包都标了 `<optional>true</optional>`，而 Boot 4.1.3 的 `spring-boot-starter-webmvc` 传递的内嵌 Tomcat（`spring-boot-starter-tomcat`）自身也是 `optional`；`spring-boot-maven-plugin` 的 `includeOptional` 默认是 `false`，若不开启这些可选依赖不会打进 fat jar。当前 `pom.xml` 在 `repackage` 的 `<configuration>` 中显式开启了 `<includeOptional>true</includeOptional>`，因此 `-exec.jar` 是一个**自包含的完整可执行包**。
>
> 实测解包与运行验证：
>
> - fat jar 内包含 `tomcat-embed-core` / `tomcat-embed-websocket`、`h2`、`mysql-connector-j`、`postgresql`、`sqlite-jdbc`、`hibernate-community-dialects` 与 Actuator/Micrometer 相关 jar（Lombok 仍被插件级 `<excludes>` 排除），体积约 74 MB；`build/scheduler/server/task-scheduler.jar` 与之字节大小完全一致。
> - 直接 `java -jar` 可正常启动（内嵌 Tomcat + H2 + Actuator + 调度器均就绪，日志输出 `Started TaskSchedulerJobApplication`）。
> - 因为多种数据库驱动都已打包进 fat jar，切换数据库只需通过环境变量 `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` / `DB_DRIVER` 覆盖连接参数（见「数据库支持」），无需重新打包。此配置只作用于 `app` profile，不影响默认 `lib` 库 jar 的依赖传递边界。

**发布到私有仓库（deploy）**：

`pom.xml` 的 `distributionManagement` 配置了 CNB Maven 仓库：

- 仓库地址：`https://maven.cnb.cool/wangdeful/w3/-/packages/`，repository id：`wangdeful-w3`。
- `settings.xml` 已在 `.gitignore` 中忽略，仓库根目录本地若存在同名文件也不会被提交；在其他机器上需自行在本地创建 `settings.xml`（`<servers>` 中配置 `<id>wangdeful-w3</id>` 与对应的用户名/访问令牌），切勿把真实凭据提交进 Git。
- 部署命令（显式指定 settings 文件）：`./mvnw clean deploy -s settings.xml`（Windows：`.\mvnw.cmd clean deploy -s settings.xml`）。注意同样应在 `lib`（默认）下执行 deploy，避免发布未裁剪普通 jar 作为库主构件。

### 3. `perf`（`-Pperf`）：性能基准构建配置

`perf` profile 只配置 `exec-maven-plugin`（版本 `3.8.0`），不改动打包规则；基准代码与运行命令见下文「测试与性能基准」。

## 作为库集成（宿主 Spring Boot 项目引用）

本仓库基线为 Spring Boot 4.1.3 / JDK 25。宿主需使用 JDK 25+ 与 Spring Boot 4.x（自动配置的 `beforeName`/`afterName` 常量按 Boot 4.x 的包名 `org.springframework.boot.data.jpa.autoconfigure...` / `org.springframework.boot.hibernate.autoconfigure...` 对齐，向 Boot 3 兼容未经验证）。

### 1. 引入依赖（先安装或部署库 jar）

先在本地仓库安装默认 `lib` 产物（`./mvnw clean install`）或从上述私有仓库拉取，然后在宿主 `pom.xml` 中添加：

```xml
<dependency>
    <groupId>com.w3</groupId>
    <artifactId>task-scheduler</artifactId>
    <version>0.0.2+1-SNAPSHOT</version>
</dependency>
```

#### 依赖传递边界（以 `pom.xml` 的 `scope` 和 `<optional>` 为准）

| 分类                                                                                         | 依赖                                                                                                                                                                                                                                                                                           | 对宿主的传递行为                                                                                                                                     |
| -------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------- |
| **硬依赖**（未标 optional、compile）                                                         | `spring-boot-starter-data-jpa`（传递 Hibernate ORM、Spring Data JPA、HikariCP、JDBC 支持）、`spring-boot-starter-validation`（Hibernate Validator）、`jackson-dataformat-yaml`（Jackson 3 `tools.jackson.*`，3.1.8；其内部传递 Jackson 2 `jackson-annotations` 2.21）、`uuid-creator`（6.1.1） | 随库自动传递给宿主                                                                                                                                   |
| **可选依赖**（`optional=true`）                                                              | `spring-boot-starter-webmvc`、`spring-boot-starter-actuator`、`lombok`                                                                                                                                                                                                                         | **不**传递给宿主；宿主需要 Web / 指标时自行声明                                                                                                      |
| **可选运行时驱动/方言**（`runtime` + `optional=true`，方言包为 `compile` + `optional=true`） | `mysql-connector-j`（Boot 托管 26.10.0）、`postgresql`（Boot 托管 42.7.14）、`sqlite-jdbc`（3.55.0.0）、`hibernate-community-dialects`（Boot 托管）                                                                                                                                            | **不**传递给宿主；宿主按自己的数据库选型引入 JDBC 驱动                                                                                               |
| **特殊：H2**（`runtime` + `optional=true`）                                                  | `com.h2database:h2`（Boot 托管）                                                                                                                                                                                                                                                               | **不**传递给宿主。虽然 `pom.xml` 注释写“仅测试用”，但它同时是独立应用 `application.yaml` 默认数据源的驱动，在本仓库源码运行和测试时都在 classpath 上 |
| **仅测试用途**（`test` scope）                                                               | `spring-boot-starter-webmvc-test`、`org.openjdk.jmh:jmh-core` 与 `jmh-generator-annprocess`（1.37）                                                                                                                                                                                            | 不进入库 jar，也不传递                                                                                                                               |

宿主**必须自备**：数据源连接与对应数据库的 JDBC 驱动（本库不传递任何 JDBC 驱动，也不自建 `DataSource`）。宿主若完全没有 Web / Actuator 依赖，调度核心照常工作。

### 2. 自动配置与组件扫描接入方式

宿主启动类位于自己的根包（如 `com.example.host`）即可，**不要**扫描 `com.w3.taskscheduler`，也**不要**添加 `@EntityScan` 或 `@EnableJpaRepositories`（单数据源场景下）：

```java
package com.example.host;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class HostApplication {
    public static void main(String[] args) {
        SpringApplication.run(HostApplication.class, args);
    }
}
```

装配机制（源码已核对）：

- `AutoConfiguration.imports` 登记 4 个自动配置类：
  1. `TaskSchedulerAutoConfiguration`：核心调度 Bean（不用包扫描，逐个 `@Bean` 显式声明，Bean 名与组件扫描一致；注册 4 个示例 Handler Bean）。类级 `@ConditionalOnMissingBean(DefaultSchedulerService.class)` 使其在独立应用组件扫描模式下整体退让，各 `@Bean` 方法另有 `@ConditionalOnMissingBean` 允许宿主覆盖。
  2. `TaskSchedulerJpaAutoConfiguration`：类路径存在 `DataSource` / `EntityManagerFactory` / `JpaRepository` 时生效，`@Import(SchedulerPersistencePackagesRegistrar.class)` 把 `com.w3.taskscheduler.core.persistence` **增量追加**进 `AutoConfigurationPackages`（注册前只读 Bean 定义判重，不提前实例化包列表）。`beforeName` 保证排在 Boot 4 的 `DataJpaRepositoriesAutoConfiguration` 与 `HibernateJpaAutoConfiguration` 之前、`afterName` 排在 `DataSourceAutoConfiguration` 之后。
  3. `TaskSchedulerAdminAutoConfiguration`：管理 REST 装配（条件见下）。
  4. `TaskSchedulerMetricsAutoConfiguration`：指标装配（条件见下）。
- `SchedulerPersistencePackagesRegistrar` 只追加持久化包，宿主自己的实体与仓库包仍在 `AutoConfigurationPackages` 中不受影响。
- `SchedulerProperties`、`SchedulerMonitorProperties`、`SchedulerAlertProperties` 本身带 `@ConfigurationProperties` 且通过核心自动配置的 `@EnableConfigurationProperties` 注册，宿主无需声明 `@ConfigurationPropertiesScan`。

#### 多数据源宿主注意（必须手工接入）

当宿主显式声明了 `@EnableJpaRepositories` / `@EntityScan`（多数据源常见做法）时，Boot 的自动仓库/实体扫描整体退让，`AutoConfigurationPackages` 追加不再生效。此时必须把库的持久化类手工加入**承载调度元数据的数据源**对应的扫描范围，两处缺一不可：

1. **仓库包**：追加 `com.w3.taskscheduler.core.persistence.repository` 到对应 `@EnableJpaRepositories` 的 `basePackages`，并指向该数据源的 `entityManagerFactoryRef` / `transactionManagerRef`（漏加报 `SchedulerJobRepository` / `ExecutionRecordRepository` Bean 缺失）。
2. **实体包**：同一 `EntityManagerFactory` 的 `packagesToScan`（或对应 `@EntityScan`）追加 `com.w3.taskscheduler.core.persistence.entity`（漏加报 `Not a managed type: SchedulerJobPO`）。

调度表（`t_scheduler_job` / `t_job_execution`）随之落在该数据源指向的库。事务方面：仓库自身事务走 `transactionManagerRef`；但 `TaskAdminService` 的方法级 `@Transactional` 未指定 qualifier，按类型解析到宿主 **primary** 事务管理器——多事务管理器宿主请把承载调度元数据的事务管理器标为 `@Primary`，否则调用管理 REST 写接口时无法唯一确定事务管理器。

### 3. 数据库与 JPA 行为

- 库只有一条 JPA 路径：并入宿主的 `EntityManagerFactory` 与事务管理器（默认即宿主 primary），不新建 `DataSource` / `EntityManagerFactory` / `PlatformTransactionManager`，不使用 `@Primary`。
- 两张表 `t_scheduler_job` 与 `t_job_execution` 由 JPA 实体 `SchedulerJobPO`、`JobExecutionPO` 映射。表结构维护取决于宿主的 `spring.jpa.hibernate.ddl-auto`（例如设为 `update` 自动建表）；仓库**未提供 SQL 迁移脚本**（无 `db/migration` 目录），生产环境也可按实体手工建表。
- 宿主未启用 JPA / 没有可用数据源时，`TaskSchedulerJpaAutoConfiguration` 虽按类条件退让，但核心自动配置的 `DatabaseTaskConfigLoader` 等 Bean 依赖仓库接口，宿主缺少数据源/JPA 会导致上下文装配失败——即**引用库时宿主必须提供可用的 JPA 数据源与调度表**。

### 4. Web / Actuator / 日志与线程的实际行为

| 能力                | 实际行为（源码核对）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| ------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **管理 REST**       | 条件：`@ConditionalOnClass({RestController, RestControllerAdvice})` + `@ConditionalOnWebApplication(SERVLET)` + `@ConditionalOnProperty(prefix="scheduler.admin", name="enabled", havingValue="true", matchIfMissing=true)` + `@ConditionalOnMissingBean(TaskAdminController)`。即**仅 Servlet Web 应用且宿主类路径有 Spring MVC 时**默认开启；非 Web 宿主或宿主未引入 `webmvc` 时不装配；设 `scheduler.admin.enabled=false` 可关闭。`AdminExceptionHandler` 限定 `basePackages` 在 `com.w3.taskscheduler.admin`（见其类注解），不接管宿主其它 Controller 的异常。独立应用模式下 Controller 由组件扫描直接注册，`scheduler.admin.enabled=false` **无效**。 |
| **Web 容器**        | 库内 `spring-boot-starter-webmvc` 为 `optional`，不会把内嵌 Tomcat 塞给非 Web 宿主。Web 宿主自行使用其 Spring Boot Web 配置与端口。                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| **Actuator / 指标** | `spring-boot-starter-actuator` 为 `optional`。`TaskSchedulerMetricsAutoConfiguration` 需同时满足类路径有 `MeterRegistry` 且容器中已存在 `MeterRegistry` Bean（通过 `afterName` 排在 Boot 4 各 Micrometer 指标自动配置之后）才注册 `SchedulerMetrics` 与 `ExecutionMetricsListener`。宿主没有 Actuator 时不报错、不注册自定义指标。`/actuator/...` 端点路径与暴露项由宿主自己的 `management.*` 配置决定（库的 `application.yaml` 已被裁剪，不会生效）。                                                                                                                                                                                                     |
| **日志**            | 库 jar 不含 `logback-spring.xml`，完全沿用宿主的 Logback/SLF4J 配置（库代码通过 Lombok `@Slf4j` 打 SLF4J 日志，包名前缀 `com.w3.taskscheduler`）。独立的彩色输出配置只在独立应用源码/`app` 模式下生效。                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| **线程池**          | 库模式下由 `SchedulerExecutors` 自持触发线程池（`ThreadPoolTaskScheduler`）与虚拟线程执行器（`CountingExecutorService`），**不暴露为 `TaskScheduler` / `ExecutorService` 类型的 Spring Bean**，因此不会导致宿主 `TaskSchedulingAutoConfiguration` / `TaskExecutionAutoConfiguration` 退让或影响宿主 `@Scheduled`/`@Async`。独立应用模式下才由 `SchedulingConfig` / `VirtualThreadExecutorConfig` 把它们注册为容器 Bean。                                                                                                                                                                                                                                   |
| **生命周期**        | `SchedulerLifecycle`（`SmartLifecycle`）随容器刷新自动 `start()` 调度器，关闭时按序优雅停机（见配置项 `scheduler.shutdown-timeout`）。宿主也可注入 `SchedulerService` 编程式调用 `start()`/`stop()`/`reload()`/`enableTask()`/`disableTask()`/`triggerTask()`/`unregisterTask()`（除 `reload` 读源外均为内存态操作，不写 DB）。                                                                                                                                                                                                                                                                                                                            |

### 5. 宿主最小配置示例

```yaml
spring:
  datasource:
    url: ${SCHED_DB_URL} # 宿主自己的调度库地址（例如 jdbc:postgresql://host:5432/db）
    username: ${SCHED_DB_USER}
    password: ${SCHED_DB_PASSWORD}
    # driver-class-name 按需指定；宿主同时须自行在 pom.xml 引入对应 JDBC 驱动
  jpa:
    hibernate:
      ddl-auto: update # 或宿主自己的建表/迁移流程

scheduler:
  timezone: Asia/Shanghai
  task-source: auto # 默认 auto：先读 t_scheduler_job，空表/启动读库失败兜底 YAML
  # task-config-location: classpath:scheduler/tasks.yaml  # 可选：宿主自备 YAML 位置（库 jar 不携带）
  admin:
    enabled: true # 默认 true；与宿主路由冲突或不需要 REST 管理时置 false
```

实现 `ScheduledTaskHandler` 并声明为 Bean 供任务 `handler` 字段引用：

```java
package com.example.host;

import org.springframework.stereotype.Service;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

@Service
public class MyTaskHandler implements ScheduledTaskHandler {

    @Override
    public void execute(TaskContext ctx) throws Exception {
        Object batchSize = ctx.params().get("batch-size");
        // 业务逻辑...
    }
}
```

库自带示例 Handler（`DataSyncHandler` / `TestHandler` / `SampleTask` / `JobExecutionCleanupHandler`）也会被注册为 Bean，若宿主不希望它们被任务引用，请不要在任务 `handler` 中填写它们（或自行覆盖对应 Bean）。`docs/scheduler-as-library-change-report.md` 中提到的 `SchedulerDataSourceProvider` / `SchedulerBusinessContextProvider`、`data_source_key` 路由列、`scheduler.jpa.mode` 与 `scheduler.datasource-bean` 均**未在当前代码实现**（见 `config` 包下无此类/字段）。

## 数据库支持

当前代码与配置涉及的数据库依赖如下（版本未显式写 `<version>` 的均由 Spring Boot 4.1.3 BOM 管理）：

| 数据库         | 依赖与 POM 配置                                                                                                                       | 是否传递给宿主 | 当前定位与实际支持程度                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| -------------- | ------------------------------------------------------------------------------------------------------------------------------------- | -------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **H2**         | `com.h2database:h2`（`runtime` + `optional=true`，Boot 托管版本）                                                                     | 否             | **独立应用默认数据库（源码运行与 `-Papp` 包均默认使用）+ 全部集成测试使用的内存库**。`application.yaml` 默认 `url: ${DB_URL:jdbc:h2:file:./db/task-scheduler;MODE=MySQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=TRIGGER,INTERVAL;AUTO_SERVER=TRUE}`、`driver-class-name: ${DB_DRIVER:org.h2.Driver}`、`username: ${DB_USERNAME:sa}`、`password: ${DB_PASSWORD:}`。H2 默认定位是内嵌开发/测试库（MySQL 兼容模式），不建议当作多实例/生产级数据库。`-Papp` 的 fat jar 已开启 `includeOptional=true`，因此 H2 驱动也会被打进 `-exec.jar`，打包后默认配置可直接运行。 |
| **PostgreSQL** | `org.postgresql:postgresql`（`runtime` + `optional=true`）                                                                            | 否             | 支持接入（JPA 实体与 `ExecutionRecordRepository` 的原生批量删除 SQL `DELETE ... WHERE id IN (SELECT ... LIMIT ...)` 最初即按 PG 语义编写）。**当前 `application.yaml` 默认不再是 PostgreSQL**；独立应用切回 PG 需同时设置 `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` / `DB_DRIVER=org.postgresql.Driver`（见下方驱动默认值陷阱），宿主引用库时由宿主自行引入 PG 驱动并配置数据源。仓库测试不连接真实 PG。                                                                                                                                                       |
| **MySQL**      | `com.mysql:mysql-connector-j`（`runtime` + `optional=true`）                                                                          | 否             | 驱动已作为可选运行时依赖声明。`SchedulerJobPO` 将保留字列映射为 ``@Column(name = "`trigger`")`` 与 ``"`interval`"``，Hibernate 会按方言转换为反引号/双引号；单测 `SchedulerJobMysqlDdlTests` 用 Hibernate DDL 生成器验证了 MySQL 建表列名转义（不需要真实 MySQL）。独立应用接入时需同时设置 4 个 `DB_*` 环境变量。注意：清理历史的原生 SQL 与完整运行链路未在真实 MySQL 实例上做集成测试验证。                                                                                                                                                                |
| **SQLite**     | `org.xerial:sqlite-jdbc:3.55.0.0`（`runtime` + `optional=true`）+ `org.hibernate.orm:hibernate-community-dialects`（`optional=true`） | 否             | **仅依赖已声明，非开箱即用**：`application.yaml` 没有 SQLite 默认 URL；源码中也没有自定义的 `SchedulerSQLiteDialect`（已全库搜索确认不存在）。Hibernate 社区版 `SQLiteDialect` 直接配合实体上的 `comment`（可能生成 SQLite 不支持的 `COMMENT ON`）与 JSON 列 DDL 存在已知兼容风险，需宿主自行配置/扩展方言并验证建表。`db/task-scheduler.db` 等文件不能作为当前默认使用 SQLite 的依据（当前默认是 `task-scheduler.mv.db` H2 文件库）。                                                                                                                        |

### 独立应用切换外部数据库的环境变量注意事项

`src/main/resources/application.yaml` 的数据源段为：

```yaml
spring:
  datasource:
    url: ${DB_URL:jdbc:h2:file:./db/task-scheduler;MODE=MySQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=TRIGGER,INTERVAL;AUTO_SERVER=TRUE}
    username: ${DB_USERNAME:sa}
    password: ${DB_PASSWORD:}
    driver-class-name: ${DB_DRIVER:org.h2.Driver}
```

因为 `driver-class-name` 显式写了默认值 `org.h2.Driver`（且配置键是 `DB_DRIVER` 而非 `DB_DIALECT`）：

1. 切换 PostgreSQL/MySQL 时**必须同时设置 `DB_DRIVER`**（如 `org.postgresql.Driver` / `com.mysql.cj.jdbc.Driver`），只改 `DB_URL` 会导致 Hikari 仍尝试加载 `org.h2.Driver` 而失败。
2. `application.yaml` 中**没有** `DB_DIALECT` 环境变量占位符；Hibernate 方言通常根据 JDBC 连接元数据自动识别（H2/PG/MySQL 均如此）。若使用需要显式方言的场景，可自行追加 JVM/命令行参数 `-Dspring.jpa.database-platform=...` 或 `--spring.jpa.database-platform=...`。
3. 注意 `DB_USERNAME` 拼写（必须是 `DB_USERNAME`，`application.yaml` 没有默认值之外的其他用户名变量名）。

## 配置说明

### 独立应用配置（`src/main/resources/application.yaml`）

仅在独立应用形态生效（库 jar 已排除该文件）：

- `spring.application.name: task-scheduler`，`spring.output.ansi.enabled: always`
- `spring.datasource`：HikariCP，`minimum-idle: 5`、`maximum-pool-size: 10`，连接参数见「数据库支持」
- `spring.jpa`：`ddl-auto: update`、`generate-ddl: true`、`open-in-view: true`、`format_sql: true`、`use-sql-comments: true`
- `server.port: 18080`
- `management`：Web 暴露 `health`、`info`、`metrics`，`endpoint.health.show-details: always`
- `logback-spring.xml`：控制台 UTF-8 彩色 Pattern，注册 `TaskSchedulerLogbackColor` 颜色规则，`com.w3.taskscheduler` logger 级别为 `DEBUG`，root 为 `INFO`（文件 appender 与 SQL 日志配置被注释保留）
- `scheduler.*`：时区 `Asia/Shanghai`、`shutdown-timeout: 30s`、`scheduler-pool-size: 4`、`task-config-location: classpath:scheduler/tasks.yaml`、`task-source: auto` 以及 monitor/alert 默认值

### 调度核心配置（`scheduler.*`）

以下默认值来自 `SchedulerProperties`（库模式下宿主未配置时生效）：

| 属性                               | 代码默认值                               | 独立 `application.yaml`          | 说明                                                                                                                              |
| ---------------------------------- | ---------------------------------------- | -------------------------------- | --------------------------------------------------------------------------------------------------------------------------------- |
| `scheduler.timezone`               | 系统默认时区（`ZoneId.systemDefault()`） | `Asia/Shanghai`                  | Cron 计算时区                                                                                                                     |
| `scheduler.shutdown-timeout`       | `30s`                                    | `30s`                            | 优雅停机等待在途虚拟线程结束的最长时间，超时后强制 `shutdownNow()` 并最多再等 5s；`0` 表示不等待立即中断；`null` 或负数回退 `30s` |
| `scheduler.scheduler-pool-size`    | `2`                                      | `4`                              | 触发线程池大小（平台线程，仅负责触发提交，不执行业务）                                                                            |
| `scheduler.allow-concurrent`       | `false`                                  | `false`                          | 全局默认：是否允许同一任务重叠执行（任务级 `allow-concurrent` 可覆盖）                                                            |
| `scheduler.execution-history-size` | `1000`（`@Min(1)`）                      | `1000`                           | **仅绑定属性，当前代码未消费**（执行记录通过事件直接异步落库，无内存环形缓冲）                                                    |
| `scheduler.task-config-location`   | 无（`null`）                             | `classpath:scheduler/tasks.yaml` | YAML 任务文件位置（支持 Spring `ResourceLoader` 前缀，如 `classpath:`、`file:`）                                                  |
| `scheduler.task-source`            | `auto`                                   | `auto`                           | `auto`：DB 优先；`yaml`：强制只读 YAML。其它取值绑定失败。                                                                        |
| `scheduler.admin.enabled`          | `true`（`matchIfMissing=true`）          | 未显式写（默认开启）             | 管理 REST 开关，**仅自动配置路径（库模式）生效**；独立应用由组件扫描注册 Controller，不受此开关控制                               |

> **启动与运行期 reload 的失败策略区别**（`TaskConfigSource` 实测语义）：
>
> - `auto` 启动时：表为空、或抛 `DataAccessException`（连接/查询失败）→ 兜底 YAML。若 `task-config-location` 为空/空白 → 打 warn 并以空任务列表启动；若配置了位置但文件不存在/解析失败 → 抛异常，启动失败。
> - `auto` 运行期 `reload()`：**表为空仍兜底 YAML**（方便清空表后恢复 YAML）；但抛 `DataAccessException` 读库失败 → 抛 `IllegalStateException` 并**保留当前内存任务快照**，绝不兜底 YAML 或清空任务。
> - 读到数据但行数据不合法（`IllegalArgumentException`：坏 cron、trigger 无法推断、时长或 params 非法等）→ 启动和 reload 都快速失败，**不**触发 YAML 兜底；reload 失败时调度保持原状（全量快照 diff 前完成加载与校验）。
> - `task-source: yaml`：强制读 YAML；此时 `task-config-location` 为空或文件不存在会直接报错（不走“空列表继续”的兜底分支）。REST 写 DB 仍成功，但 reload 只读 YAML，DB 变更不生效。

> 早期方案中出现的 `scheduler.enabled`、`scheduler.auto-start`、`scheduler.yaml-fallback-enabled`、`scheduler.db-failure-policy`、`scheduler.history-enabled`、`scheduler.jpa.mode`、`scheduler.datasource-bean`、`scheduler.cleanup.enabled` 等开关在当前代码中**均未实现**，配置无效。

### 监控与告警预留配置（已绑定属性，规则引擎未实现）

`scheduler.monitor.*`（`SchedulerMonitorProperties`）：

| 属性                    | 默认值 | 注释含义                   |
| ----------------------- | ------ | -------------------------- |
| `warn-threshold`        | `800`  | R1：虚拟线程存活数警戒水位 |
| `critical-threshold`    | `1500` | R2：虚拟线程存活数危险水位 |
| `leak-window-minutes`   | `10`   | R3：泄漏检测窗口           |
| `platform-thread-warn`  | `60`   | R6：平台线程警戒           |
| `skip-rate-warn`        | `0.3`  | R4：跳过率警戒             |
| `timeout-rate-warn`     | `0.2`  | R5a：超时率警戒            |
| `timeout-rate-critical` | `0.5`  | R5b：超时率严重            |

`scheduler.alert.*`（`SchedulerAlertProperties`）：

| 属性                | 默认值 | 说明                                 |
| ------------------- | ------ | ------------------------------------ |
| `enabled`           | `true` | 是否启用告警评估（实现落地后才生效） |
| `cooldown`          | `10m`  | 同类告警冷却时间                     |
| `evaluate-interval` | `30s`  | 评估周期                             |
| `webhook.url`       | 空     | 预留 Webhook 地址                    |
| `webhook.secret`    | 空     | 预留 Webhook 密钥                    |
| `webhook.timeout`   | `5s`   | 预留请求超时                         |
| `webhook.retries`   | `2`    | 预留失败重试次数                     |

上述属性均已通过 `@EnableConfigurationProperties` 绑定，但代码中没有对应的规则评估器或 `WebhookNotifier` 类，修改它们目前不会产生任何调度或通知行为。

## 任务源与任务定义

### 数据库任务表 `t_scheduler_job`

`auto` 模式下任务的主来源。任务行可通过 **REST 管理接口**或 SQL 维护；`SchedulerJobPO` 字段（列名）：

`id`（UUIDv7 字符串，主键即调度 `taskId`，长度 50）、`name`、`enable`（默认 `true`）、`` `trigger` ``（`cron`/`interval`，可空自动推断）、`cron`、`` `interval` ``、`interval_mode`（`rate`/`delay`，空按 `rate`）、`run_on_startup`（空=false）、`handler`、`description`（仅展示，调度不消费）、`time_out`、`max_retries`（默认 0）、`retry_delay`、`allow_concurrent`（空=跟随全局）、`params`（JSON 对象文本，如 `{"source":"api"}`）。

- 实体在 `` `trigger` `` 与 `` `interval` `` 上使用反引号转义以避开 MySQL 保留字（Hibernate 按方言处理引号）。
- 时长列支持 ISO-8601（如 `PT1H`）和简单后缀格式（`ns`/`us`/`ms`/`s`/`m`/`h`/`d`，如 `60s`、`200s`、`3m`、`2h`），由 `DatabaseTaskConfigLoader` 解析；YAML 侧由 Spring `Binder` 绑定 `Duration`，同样支持 `60s`/`PT1H` 等写法。
- `time_out` 为空或配置为非正时长时，`TaskExecutorWrapper` 统一回退到 **60s** 默认超时（`DEFAULT_TIMEOUT`；`SchedulerJobPO` 字段注释里“空=不超时”是过时注释，执行代码并非不超时）。
- `retry_delay` 在重试循环 `awaitRetryDelay` 中真实生效（`SchedulerJobPO` 注释中“当前实现未使用该间隔”同样是过时注释）。
- REST 请求/响应中的字段名与列名一致（snake_case），但 REST 的 `params` 是 JSON 对象（`Map<String, Object>`），入库时序列化为 JSON 字符串，读取时再解析返回（原始文本非法 JSON 时按字符串原样返回）。

**多项目共库隔离**：`auto` 模式只注册 handler 在本应用可解析的任务行（`TaskInvoker.canResolve`：能匹配 Spring `ScheduledTaskHandler` Bean 或类可被 `Class.forName` 加载）。其余行跳过并打 `event=db.task.skip` warn 日志：

- 跳过判断发生在“空表”判断之后：**表里有行但全被跳过 ≠ 空表，不触发 YAML 兜底**。
- `task-source: yaml` 不做此过滤。
- REST `GET /api/tasks` 仍展示 DB 全部行；对被跳过任务调用 `POST /api/tasks/{id}/trigger` 返回 404（不在内存快照）；`enable`/`disable` 仍写 DB 并触发 reload（reload 后仍因不可解析而不在本应用注册）。

### YAML 与任务字段说明

任务定义（YAML 列表项与 `TaskDefinition` 对应）字段：

| 字段               | 类型 / 格式                     | 默认值                                    | 说明                                                                                                                                                                                                                                          |
| ------------------ | ------------------------------- | ----------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `name`             | 字符串                          | YAML 未校验非空（DB 列 `nullable=false`） | 任务名称，用于日志与执行记录 `taskName`；建议显式填写                                                                                                                                                                                         |
| `enabled`          | 布尔                            | `false`（YAML 未配时）                    | 是否注册调度；DB 列 `enable` 默认 `true`，REST POST 未传 `enable` 时也按 `true` 处理                                                                                                                                                          |
| `trigger`          | `cron` / `interval`             | YAML 必填；DB 可空推断                    | 调度模式；与相关字段互斥校验                                                                                                                                                                                                                  |
| `cron`             | Spring 六字段秒级 Cron          | —                                         | `trigger: cron` 时必填且合法（`CronExpression.isValidExpression`），且不得配 `interval`/`interval-mode`                                                                                                                                       |
| `interval`         | 正时长（`200s`/`3m`/`PT1H` 等） | —                                         | `trigger: interval` 时必填且为正，且不得配非空 `cron`；注册后一个 `interval` 首次触发                                                                                                                                                         |
| `interval-mode`    | `rate` / `delay`                | `rate`                                    | `interval` 推进模式：`rate`（fixed-rate）或 `delay`（fixed-delay）；`trigger: cron` 时不得配置                                                                                                                                                |
| `handler`          | 非空字符串                      | 必填                                      | `ScheduledTaskHandler` 的 bean 名/目标类名/实现类名，或带 `execute(TaskContext)` 方法的类 FQCN                                                                                                                                                |
| `timeout`          | 时长文本                        | 兜底 `60s`                                | 单次触发总超时预算（含重试等待），未配/`0`/负数按 60s                                                                                                                                                                                         |
| `max-retries`      | 整数                            | `0`                                       | 首次失败后的最大重试次数（总尝试上限为 `maxRetries + 1`）                                                                                                                                                                                     |
| `retry-delay`      | 时长文本                        | 立即重试                                  | 失败后下一次重试前的等待；等待算在 `timeout` 预算内，可被超时/停机中断                                                                                                                                                                        |
| `allow-concurrent` | 布尔（可空）                    | `null`（执行器按非并发处理）              | 任务级并发开关；代码中 `TaskExecutorWrapper` 判断 `Boolean.TRUE.equals(def.allowConcurrent())`，未显式设 `true` 即使用防重闸门（全局 `scheduler.allow-concurrent` 属性当前只作为配置存在，实际闸门逻辑以任务定义上的 `allowConcurrent` 为准） |
| `run-on-startup`   | 布尔                            | `false`                                   | 调度 `start()` 时对 `enabled=true` 的任务额外立即执行一次；仅启动时执行，reload 不补跑                                                                                                                                                        |
| `params`           | Map 键值对                      | 无                                        | 自定义参数，通过 `TaskContext.params()` 获取（注意可能为 `null`，建议判空）                                                                                                                                                                   |

> **关于 `allow-concurrent` 的两点代码事实**：① `TaskDefinition` 的 `allowConcurrent` 是 `Boolean`，YAML/DB 未填时为 `null`，而 `TaskExecutorWrapper` 只在它为 `Boolean.TRUE` 时放行并发，因此默认即为串行防重；② `scheduler.allow-concurrent`（`SchedulerProperties.allowConcurrent`）虽绑定了属性，但 `TaskExecutorWrapper` / `DefaultSchedulerService` 中并未把它回填到任务定义，所以当前生效的是任务自身 `allow-concurrent` 的值（缺省即 `false`）。

> `taskId` 无需在 YAML 中配置：YAML 加载时为每条任务生成时间序 UUID（`UuidCreator.getTimeOrderedEpoch()`，UUIDv7）；DB 任务直接用 `t_scheduler_job.id`。YAML 里的 `description` 不会绑定进 `TaskDefinition`（record 无该字段，Spring Binder 忽略未知字段），`description` 仅 DB/REST 侧维护。

### cron 还是 interval？

- `cron` 描述**墙钟网格上的重复时刻**：如 `0 */3 * * * ?` 只落在每 3 分钟整的 `:00` 秒，与任务注册时刻无关；`run-on-startup` 只是在启动时额外补跑一次，不改变后续 Cron 网格相位。
- `interval` 描述**相对注册时刻的固定周期**：注册后一个 `interval` 首次触发（除非配 `run-on-startup: true`），之后按 `interval-mode` 推进（默认 `rate`：每次 = 上次计划触发时刻 + interval；`delay`：每次 = 上次触发任务完成时刻 + interval）。由于业务在虚拟线程异步执行、触发仅做提交，`delay` 模式的间隔也是按“触发任务”而非业务完成计算，防业务重叠统一由并发闸门保证。Cron 无法表达的任意秒级周期（如 200s）应使用 `interval`。

## 编写任务

支持两种 Handler 写法：

**方式一：实现 `ScheduledTaskHandler` 接口（推荐）**

声明为 Spring Bean（如 `@Service`），可注入依赖与享受 AOP；`TaskInvoker` 在启动时预建「目标类 FQCN / bean 名称 / 实现类名」三个键的索引（索引在 Bean 构造期快照，之后动态注册的 Bean 不在索引内）：

```java
import org.springframework.stereotype.Service;

import com.w3.taskscheduler.core.model.TaskContext;
import com.w3.taskscheduler.core.scheduler.ScheduledTaskHandler;

@Service
public class MyTaskHandler implements ScheduledTaskHandler {

    @Override
    public void execute(TaskContext ctx) throws Exception {
        Object batchSize = ctx.params() != null ? ctx.params().get("batch-size") : null;
        // 业务逻辑...
    }
}
```

**方式二：普通类提供 `public void execute(TaskContext ctx)` 方法**

类名需用 FQCN 配置在 `handler` 中。若该类已注册为 Spring Bean（按类型 `applicationContext.getBean(type)`），复用该 Bean 实例；否则每次调用通过无参构造器新建实例。反射解析结果（Method、构造器、目标 Bean）会缓存，但非 Bean 实例不缓存。

`TaskContext`（record）方法：

| 方法            | 说明                                                                                                                                                                                                                                                                                                                                        |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `executionId()` | 每次 **handler 调用** 新生成的 UUIDv7 字符串。**注意**：重试每一轮都会 new 一个 `TaskContext`，所以同一次触发重试多轮时各轮的 `executionId` 不同，且它与最终落库执行记录 `t_job_execution` 的 `execution_id` 也不是同一个值。不宜直接拿它当“跨重试业务幂等键”（跨重试去重建议用 `ctx.task().taskId()` 配合 `ctx.triggeredAt()` 或业务单号） |
| `task()`        | 当前任务的 `TaskDefinition`（含 `taskId()`、`name()`、`params()`、`maxRetries()` 等）                                                                                                                                                                                                                                                       |
| `triggeredAt()` | 本次触发的计划/提交时间（同一轮触发各次重试共享同一个 `triggeredAt`）                                                                                                                                                                                                                                                                       |
| `params()`      | 直接返回 `task().params()`（可能为 `null`）                                                                                                                                                                                                                                                                                                 |

## REST 管理接口

任务数据管理只写 `t_scheduler_job`（不写 YAML）。增删改与启停写库成功后自动调用 `reload()`；`POST /api/reload` 手动重读源并按快照 diff 增量生效（无变化时无调度变更）。独立应用默认端口为 `18080`。

| 方法   | 路径                      | 响应/行为                                                                                      |
| ------ | ------------------------- | ---------------------------------------------------------------------------------------------- |
| GET    | `/api/tasks`              | 200，DB 全部行（含 `enable=false`），按 `name`/`id` 排序                                       |
| GET    | `/api/tasks/{id}`         | 200 / 404                                                                                      |
| POST   | `/api/tasks`              | 201 新建（**当前须显式传非空 `id`**，原因见下方说明；重复 409；字段校验失败 400）→ 自动 reload |
| PUT    | `/api/tasks/{id}`         | 200 整体替换更新（以路径 id 为准；不存在 404 / 不合法 400）→ 自动 reload                       |
| DELETE | `/api/tasks/{id}`         | 204（不存在 404）→ 自动 reload                                                                 |
| POST   | `/api/tasks/{id}/enable`  | 200，写 DB `enable=true` → 自动 reload                                                         |
| POST   | `/api/tasks/{id}/disable` | 200，写 DB `enable=false` → 自动 reload                                                        |
| POST   | `/api/tasks/{id}/trigger` | 200 手动触发一次（不改 DB、不 reload；不在内存快照中返回 404）                                 |
| POST   | `/api/reload`             | 200 手动 reload（失败返回 500）                                                                |

**请求体示例**（`TaskUpsertRequest`，snake_case）：

```json
{
  "id": "demo-data-sync-001",
  "name": "data_sync",
  "enable": true,
  "trigger": "cron",
  "cron": "*/5 * * * * ?",
  "handler": "com.w3.taskscheduler.jobs.handler.DataSyncHandler",
  "time_out": "60s",
  "max_retries": 3,
  "retry_delay": "5s",
  "run_on_startup": false,
  "params": { "source": "api", "batch-size": 100 }
}
```

**POST `id` 留空的实测代码陷阱**：`TaskAdminService.create` 在保存前先执行 `repository.existsById(id)`（`id` 为空时传入 `null`），而真实 Spring Data JPA 的 `SimpleJpaRepository.existsById` 首行即 `Assert.notNull(id, "The given id must not be null")`（已用 `javap` 核对字节码），抛出的 `IllegalArgumentException` 被 `AdminExceptionHandler` 捕获返回 **400**。单测 `createWithoutIdGeneratesIdSavesAndReloads` 使用 Mockito `when(repository.existsById(anyString()))`（`anyString()` 不匹配 `null`）桩掉了这一步，因此未暴露问题。所以在 `id` 生成逻辑修复前，调用 `POST /api/tasks` **请显式携带非空 `id`**。

**reload 的 diff 细节**：`sameScheduling` 只比较 `trigger` / `cron` / `handler` / `timeout` / `maxRetries` / `retryDelay` / `allowConcurrent` / `interval` / `intervalMode` / `params`；`enabled` 通过注册集差集处理（新增注册、不再 enabled 或消失则注销并遗忘空闲闸门、调度字段变化则注销重注册）。`name` / `run_on_startup` 不参与比较（`description` 不在 `TaskDefinition` 中），reload 不重排且 `run_on_startup` 只在 `start()` 补跑。**注意 YAML 源的 taskId 每次加载都会重新生成 UUIDv7**（`TaskConfigLoader` 每次 `load()` 都重新 `withTaskId`），因此 YAML 路径下的 reload 无法按 taskId 复用旧任务，会把 YAML 任务全部注销并按新 taskId 重注册；DB 源因 `id` 稳定才是真正的无变化 no-op。源数据非法或运行期 DB 读库异常时在 `applySnapshot` 之前失败，**调度保持原状**。REST 写库后触发的 reload 抛异常时返回 **500**：`create`/`update`/`delete`/`setEnabled` 的写库与 `reloadAfterWrite` 处于同一个 `@Transactional` 方法内，抛出的 `ResponseStatusException` 是 `RuntimeException` 且未标 `noRollbackFor`，因此事务默认回滚——`reloadAfterWrite` 错误文案里写的“DB 已更新”与实际事务回滚行为不一致。

> 安全提示：仓库未引入 Spring Security，以上管理接口默认开启且无任何认证/授权保护（库模式 `matchIfMissing=true`）。生产宿主若暴露到网络，请自行通过宿主的 Spring Security 或网关/网络策略保护 `/api/**`，或设置 `scheduler.admin.enabled=false` 关闭库模式管理端点。

## 监控与可观测性

独立应用的 `application.yaml` 默认暴露（宿主模式下由宿主 `management.*` 与是否引入 Actuator 决定）：

| 端点                | 说明                               |
| ------------------- | ---------------------------------- |
| `/actuator/health`  | 健康检查（`show-details: always`） |
| `/actuator/info`    | 应用信息                           |
| `/actuator/metrics` | Micrometer 指标查询                |

自定义指标（`monitor/SchedulerMetrics` + `monitor/ExecutionMetricsListener`）：

| 指标                                       | 类型    | 说明                                                              |
| ------------------------------------------ | ------- | ----------------------------------------------------------------- |
| `scheduler.vt.alive`                       | Gauge   | 当前存活的业务虚拟线程数（来自 `CountingExecutorService` 自计数） |
| `scheduler.vt.created.total`               | Gauge   | 累计创建的业务虚拟线程数                                          |
| `scheduler.task.submitted.total`           | Gauge   | 累计提交触发次数（与 `created.total` 读取同一计数器）             |
| `scheduler.execution.persist.failed.total` | Gauge   | 异步落库失败/丢弃的累计条数                                       |
| `scheduler.task.success.total`             | Counter | 累计 `SUCCESS` 次数                                               |
| `scheduler.task.failed.total`              | Counter | 累计 `FAILED` 次数                                                |
| `scheduler.task.timeout.total`             | Counter | 累计 `TIMEOUT` 次数                                               |
| `scheduler.task.skipped.total`             | Counter | 累计 `SKIPPED` 次数（`INTERRUPTED` 无单独计数器）                 |
| `scheduler.task.retry.total`               | Counter | 累计重试次数（每次记录终态时累加 `max(0, attempts - 1)`）         |
| `scheduler.duration`（tag `status`）       | Timer   | 监听事件记录的非 `SKIPPED` 执行耗时（纳秒转 Duration 记录）       |

> 另外 `SchedulerMetrics.register()` 还预注册了一个名为 `scheduler.task.duration.seconds` 的 Timer，但代码中没有任何地方向它写入（`recordDuration` 写的是 `scheduler.duration`），因此前者恒为 0 计数，属残留注册。`scheduler.monitor.*` / `scheduler.alert.*` 阈值与 Webhook 告警规则尚未实现。

## 目录结构

```text
task-scheduler-job/
├── pom.xml                            # Maven 坐标、依赖与 lib / app / perf 三个 profile
├── mvnw / mvnw.cmd                    # Maven Wrapper（Maven 3.9.16）
├── settings.xml                       # 本地私有仓库凭据配置（.gitignore 忽略，不入库）
├── LICENSE                            # MIT 许可证
├── assembly/                          # 打包素材与 assembly 描述符（注意在根目录 assembly/，不是 src/assembly/）
│   ├── dist.xml                       # Maven Assembly 描述符（-Papp 时生成 build/scheduler/）
│   └── dist/                          # 发布目录素材
│       ├── start.bat                  # Windows 启动脚本
│       ├── start.sh                   # Linux/macOS 启动脚本
│       ├── dev.cmd                    # Windows 本地调试脚本（固定 PG 连接环境变量 + 本地 temp 目录）
│       └── jdk/README.txt             # JDK/JRE 手动放置说明
├── build/                             # -Papp package 实际输出目录（.gitignore 忽略）
│   └── scheduler/                     # 发布目录（conf/、server/、jdk/、start.bat、start.sh、dev.cmd）
├── scheduler/                         # 本地历史遗留的旧发布目录（被 .gitignore 忽略，非当前构建输出路径）
├── db/                                # 本地 H2 默认文件库数据文件（.gitignore 忽略）
├── docs/                              # 设计与变更文档（见「相关文档」）
└── src/
    ├── main/
    │   ├── java/com/w3/taskscheduler/
    │   │   ├── TaskSchedulerJobApplication.java   # 独立应用启动类（@SpringBootApplication，lib jar 排除）
    │   │   ├── admin/                             # REST 管理接口、异常处理、DTO（TaskAdminController / Service）
    │   │   ├── config/                            # scheduler.* 配置属性、SchedulerExecutors、4 个自动配置类与持久化包注册器、独立模式线程池配置
    │   │   ├── core/
    │   │   │   ├── config/                        # 任务配置加载与校验（TaskConfigLoader / DatabaseTaskConfigLoader / TaskConfigSource）
    │   │   │   ├── exec/                          # TaskExecutorWrapper：并发闸门、超时看门狗、重试、终态记录
    │   │   │   ├── history/                       # 执行历史事件、异步落库执行器、JPA 写入器
    │   │   │   ├── invoke/                        # TaskInvoker：接口 Bean 索引通道 + 反射缓存通道
    │   │   │   ├── model/                         # TaskDefinition / TaskContext / ExecutionRecord / Outcome / 枚举
    │   │   │   ├── persistence/                   # JPA 实体（entity）与 Spring Data 仓库（repository）
    │   │   │   └── scheduler/                     # DefaultSchedulerService、TaskRegistry、SchedulerLifecycle、接口
    │   │   ├── jobs/                              # 内置示例 Handler（handler/）与普通类示例（task/SampleTask）
    │   │   ├── monitor/                           # CountingExecutorService、SchedulerMetrics、ExecutionMetricsListener
    │   │   └── logback/                           # 自定义 Logback 颜色转换规则 TaskSchedulerLogbackColor
    │   └── resources/
    │       ├── application.yaml                   # 独立应用配置（lib jar 排除）
    │       ├── logback-spring.xml                  # 独立应用日志配置（lib jar 排除）
    │       ├── scheduler/tasks.yaml                # 内置示例任务 YAML（lib jar 排除）
    │       └── META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
    └── test/
        ├── java/com/example/hostapp/              # 最小宿主模拟工程（HostApplication / HostAutoConfigurationTests 等）
        ├── java/com/w3/taskscheduler/             # 各模块单元与集成测试、benchmark/ 下的 JMH 基准与 JmhRunner
        └── resources/hostapp/host-tasks.yaml      # 宿主模式测试用兜底 YAML（仅 1 条 disabled 任务）
```

## 测试与性能基准

### 单元与集成测试

```bash
# Windows
.\mvnw.cmd clean test

# macOS / Linux
./mvnw clean test
```

当前共 **136 个测试**，实测**无需任何外部数据库或环境变量**即可全部通过：

- `TaskSchedulerJobApplicationTests` 与 `JobExecutionPersistIntegrationTests` 虽是加载 `TaskSchedulerJobApplication` 的 `@SpringBootTest`，但它们都在注解 `properties` 中显式覆盖了 `spring.datasource.url=jdbc:h2:mem:scheduler-host;DB_CLOSE_DELAY=-1`（H2 内存库）和 `scheduler.task-config-location=classpath:hostapp/host-tasks.yaml`，**不需要外部 PostgreSQL**。
- `HostAutoConfigurationTests` 使用 H2 内存库验证库模式零配置装配；`StandaloneAutoConfigurationBackoffTests` 验证独立应用模式下自动配置退让不重复注册 Bean。
- `SchedulerJobMysqlDdlTests` 只调用 Hibernate `SchemaCreatorImpl` 生成并断言 MySQL DDL 文本，不连接真实 MySQL 实例。
- 基准类命名为 `*Benchmark`，位于 `src/test/java/.../benchmark/`，Surefire 默认不会把它们当单元测试执行。

### JMH 性能基准（`perf` profile）

基准覆盖：

- `TaskInvokerBenchmark`：接口 Bean 索引命中、反射通道缓存、`canResolve` 缓存（含 handler 数量参数对比）；
- `ExecutionRecordBenchmark`：执行记录构建/UUID/时钟/params 拷贝成本；
- `TaskExecutorWrapperBenchmark`：同步直通执行器下 `submit` 单次触发的包装层开销与分配量。

`perf` profile 的 `exec-maven-plugin`（3.8.0）实际配置：

- `<executable>java</executable>`、`<classpathScope>test</classpathScope>`（用测试 classpath 运行，能找到 test scope 的 JMH 包）；
- JVM 参数固定 `-Xms1g -Xmx1g`；
- 传入 `-Djmh.args=${jmh.args}`（`jmh.args` 默认值为 `.*`）；
- 主类为 `com.w3.taskscheduler.benchmark.JmhRunner`：它读取系统属性 `jmh.args`，按空白字符 `\s+` 拆分成字符串数组后调用 `org.openjdk.jmh.Main.main(jmhArgs)`（JMH 版本 `1.37`）。

运行命令（**PowerShell 下务必将整个 `"-Djmh.args=..."` 用双引号包住**，因为值含空格且属性名含点号；Linux/macOS 同样建议用引号包住整个参数）：

```bash
# Windows（跑全部基准，默认 jmh.args=.*）
.\mvnw.cmd -Pperf clean test-compile exec:exec

# 只跑指定基准并开启 GC 分配分析（-prof gc 查看 B/op 等）
.\mvnw.cmd -Pperf clean test-compile exec:exec "-Djmh.args=TaskInvokerBenchmark -prof gc"

# 输出 JSON 结果文件用于基线对比（JmhRunner 按空格拆分，支持多个 JMH 参数）
.\mvnw.cmd -Pperf clean test-compile exec:exec "-Djmh.args=.* -rf json -rff target/jmh-result.json"
```

macOS / Linux 将首行替换为 `./mvnw` 即可（例如 `./mvnw -Pperf clean test-compile exec:exec '-Djmh.args=TaskInvokerBenchmark -prof gc'`）。由于 `jmh.args` 是按空白拆分的简单字符串，若某个 JMH 参数值内部本身包含空格，需改用正则或拆短参数避免被拆开。JMH 依赖均为 `test` scope，不会进入库 jar 或 `-exec.jar`。

## 当前状态与路线图

**已实现**

- YAML 与 DB 双任务源加载、校验、`auto` 启动兜底与运行期 reload DB 瞬断快照保护
- Cron（六字段秒级、可配时区）与固定间隔（`PeriodicTrigger` rate/delay）两种调度，及 `run-on-startup`
- 虚拟线程业务执行、按任务 Semaphore 防重（业务真正结束才归还许可，超时卡死时打 `event=task.stuck` 告警）、空闲闸门遗忘（`forgetGate`）、触发线程池与超时定时器的 `removeOnCancelPolicy=true`
- 独立守护定时器到点 `Thread.interrupt()` 超时中断、CAS 终态唯一、顺序重试与 `retry-delay`、全终态真实 `attempts` 计数
- `ScheduledTaskHandler` Spring Bean 索引匹配（兼容 AOP 代理）+ 反射方法/构造缓存兜底
- 执行记录事件发布 + 异步队列 JPA 落库 `t_job_execution`（尽力而为）+ 优雅停机 `persistExecutor.drain(5s)`
- REST 任务增删改/启停/手动触发/reload（写前复用校验规则、写后自动 reload diff）
- Actuator/Micrometer 条件指标装配、历史记录清理 Handler（SUCCESS/SKIPPED 双流水线分批删除）
- 库化零配置装配（`lib`/`app`/`perf` 三 profile、4 个自动配置 + 包注册器 + imports，最小宿主测试覆盖）
- 源码（`spring-boot:run`）与 `-Papp` fat jar / 发布目录均可默认 H2 文件库开箱启动（`repackage` 已开启 `includeOptional=true`，`18080` 端口，136 个测试全部离线通过）

**部分已实现 / 配置预留**

- `scheduler.monitor.*` 与 `scheduler.alert.*`（含 webhook）属性已绑定，规则评估与 WebhookNotifier 尚未实现。
- `scheduler.execution-history-size` 与全局 `scheduler.allow-concurrent` 属性已绑定，但未接入实际执行/调度逻辑。

**规划中（未实现，请勿配置）**

- 执行历史查询 API（目前执行记录只写不查）。
- 基于阈值的虚拟线程 / 跳过率 / 超时率告警评估与 Webhook 通知。
- 数据源路由扩展点（`SchedulerDataSourceProvider` / `SchedulerBusinessContextProvider`）与 `data_source_key` 路由列（见 `docs/scheduler-as-library-change-report.md`，未落地）。
- `scheduler.jpa.mode: dedicated / none` 及 `scheduler.enabled` / `auto-start` / `yaml-fallback-enabled` / `db-failure-policy` / `history-enabled` / `datasource-bean` / `cleanup.enabled` 等开关。
- SQL 迁移脚本目录 `db/migration`（当前表结构靠 JPA `ddl-auto` 或手工 SQL）。

## 已知限制与注意事项

- **`app` fat jar 体积与内置驱动说明**：`-Papp` 开启了 `includeOptional=true`，会把 pom 中所有 optional 依赖（含 H2/MySQL/PostgreSQL/SQLite 四套驱动与社区方言包）打进 `-exec.jar`（约 74 MB）；若后续精简了 pom 的 optional 依赖，fat jar 中对应驱动也会同步减少。
- **`lib` 与 `app` 共用普通 jar 文件名与 GAV**：在 `-Papp` 下普通 jar 不含裁剪规则，若误执行 `install -Papp` 会覆盖本地仓库中的库 jar，需重新执行默认 `lib` 的 `clean install` 恢复。
- **管理 REST 无内置鉴权且默认开启**：库模式 `scheduler.admin.enabled` 默认 `true`，独立应用组件扫描模式不受该开关关闭（关闭需移除扫描或在宿主侧配置安全拦截）。注意公网暴露风险。
- **不支持集群 / 分布式防重**：并发闸门是进程内 `Semaphore`，多实例部署同一任务定义会重复执行；任务表变更只靠本实例 REST 或本实例 reload 感知，多实例之间不会自动同步 reload。
- **多项目共库跳过机制不等于集群支持**：不同应用可共用 `t_scheduler_job` 各跑各认识的 Handler；但若两个应用 classpath 存在同名 Handler 类，两边都会加载执行。
- **超时中断是协作式**：定时器只发 `Thread.interrupt()`；业务若忽略中断（如某些不可中断阻塞 IO），执行仍在后台跑且**并发闸门一直占用**，后续触发全记 `SKIPPED` 并打 `event=task.stuck` 日志，直到该执行自行结束。需要人工停用任务（`POST /api/tasks/{id}/disable`）并重启进程处置。
- **历史清理口径有限**：`JobExecutionCleanupHandler` 只物理删除 12 小时前的 `SUCCESS` 与 `SKIPPED`；`FAILED` / `TIMEOUT` / `INTERRUPTED` 长期保留，需人工清理或扩展 Handler。原生分批删除 SQL 未在真实 MySQL/SQLite 上做集成测试。
- **Cron 格式**：仅支持 Spring 六字段秒级 Cron（秒 分 时 日 月 周），不支持 Quartz 七字段 `L`/`W` 之外额外扩展或 `@every` 写法。
- **`interval` 执行记录的 `cron` 字段为空**：`t_job_execution` 表只有 `cron` 快照列，没有 `interval` 列。
- **异步落库尽力而为**：落库异常只累计到 `scheduler.execution.persist.failed.total` 并打日志，不回打业务线程；停机 drain 最多等待 5s。
- **Handler 索引快照**：接口 Bean 索引在 `TaskInvoker` 构造时构建一次，运行期动态注册的 Spring Bean 不会进入索引（新类仍走反射缓存通道）。
- **数据库 schema 维护**：无 Flyway/Liquibase 迁移脚本，依赖 `spring.jpa.hibernate.ddl-auto` 或手工建表；SQLite 虽有驱动与社区方言依赖但未提供开箱配置。

## 相关文档

`docs/` 目录下的设计/变更文档（**仅作背景参考，若与代码冲突以代码为准**）：

| 文档                                                                                                   | 内容                                                          | 与当前实现的关系                                                                                                                                                              |
| ------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [docs/scheduler-job-db-design.md](docs/scheduler-job-db-design.md)                                     | `t_scheduler_job` 任务表设计                                  | 早期「YAML + DB 合并」方案；实际实现为 DB 优先 + YAML 兜底、启动/reload 失败策略区分、reload diff 增量生效                                                                    |
| [docs/task-trigger-periodic-design.md](docs/task-trigger-periodic-design.md)                           | 周期触发模式设计                                              | 早期 `periodic`/`period`/`initial-delay` 等命名；实际落地为 `trigger: interval` + `interval` + `interval-mode`                                                                |
| [docs/task-executor-timeout-retry.md](docs/task-executor-timeout-retry.md)                             | 超时中断、`attempts` 口径、`retry-delay` 修复方案             | 问题均已修复：`retry-delay` 生效、非 SUCCESS 的 `attempts` 已接入（当前实现进一步演进为守护定时器直接 `interrupt()` + CAS 仲裁，而非文中早期 `FutureTask`/`recordOnce` 草图） |
| [docs/task-invoker-refactor.md](docs/task-invoker-refactor.md)                                         | `TaskInvoker` 双通道重构（接口 Bean 索引优先 + 反射缓存兜底） | 已落地（索引预建、反射句柄缓存与 `canResolve` 缓存均在 `TaskInvoker` 中）                                                                                                     |
| [docs/scheduler-as-library-change-report.md](docs/scheduler-as-library-change-report.md)               | 库化多数据源适配变更报告                                      | 数据源扩展点、`data_source_key`、JPA 模式开关等未落地；其中提到的非 SUCCESS `attempts` 修复已另行落地                                                                         |
| [docs/task-scheduler-library-zero-config-design.md](docs/task-scheduler-library-zero-config-design.md) | 零配置装配设计、验收与差异清单                                | 主体已落地（4 自动配置 + `SchedulerPersistencePackagesRegistrar` + imports）；文档中部分早期属性/设计细节见附录差异说明                                                       |

## 许可证

[MIT License](LICENSE)，与 `pom.xml` 的 `<licenses>` 声明一致。`pom.xml` `<developers>` 声明开发者 `wangsifan`（id `Soullose`）。
