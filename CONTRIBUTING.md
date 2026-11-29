# Contributing Guide

本文档面向所有参与本项目的开发者，说明系统如何运作、代码如何组织、如何本地运行、如何测试，以及如何安全地部署到 GKE。开始修改前请先通读一遍。

相关文档：

- [README.md](README.md)：功能、配置、API 速查
- [docs/secret-manager-and-helm-guide.md](docs/secret-manager-and-helm-guide.md)：Secret Manager 与 Helm 的逐行讲解

---

## 1. 这个服务做什么

这是一个 ClickHouse 集群可观测性服务：

- 周期性采集节点指标（QPS、延迟、连接、内存、磁盘、活跃查询）
- 在内存中保留最近 30 分钟趋势
- 按 database 聚合 5 类异常（慢 SQL、错误 SQL、Mutation、非复制表、FINAL）
- 按 user / database 提供工作负载与低效查询分析
- 内置 Dashboard 与 API Explorer，全部通过 REST API 暴露

技术栈：

| 组件 | 选择 |
| --- | --- |
| 语言 | Java 25（使用 record、虚拟线程、text block） |
| 框架 | Spring Boot 4.2 |
| 构建 | Maven 3.9+ |
| 序列化 | Jackson 3（`tools.jackson.*`） |
| 数据库访问 | ClickHouse HTTP 接口 + TabSeparated |
| 前端 | 原生 HTML / CSS / JavaScript，无构建步骤 |
| 部署 | Docker + Helm 4，目标平台 GKE |
| 凭据 | Google Secret Manager + External Secrets Operator（ESO） |

---

## 2. 仓库结构

```
src/main/java/dev/clickhouse/metrics/
  ClickHouseMetricsApplication.java   启动类，开启配置属性与定时任务
  api/                                REST Controller
    dto/                              请求/响应 record
  service/                            业务逻辑
    MetricsService.java               门面：调度采样、快照、健康检查
    metrics/
      NodeProbe.java                  单节点探测与速率计算
      HistoryStore.java               内存历史与降采样
      TableService.java               最大表（15s 缓存）
      SnapshotAssembler.java          NodeSample → DTO / 集群汇总
      MetricsSql.java                 指标 SQL
    AnomalyService.java               门面：汇总、明细、时间序列编排
    anomaly/
      AnomalyRule.java                规则接口
      HistoryAnomalyRule.java         query_log 规则接口（含时间序列）
      SlowSqlRule / ErrorSqlRule / MutationRule / FinalSqlRule / NonReplicatedTableRule / LargeJoinRule
      AnomalyRuleRegistry.java        规则注册与 UNION 拼接
    workload/
      UserWorkloadService.java        按用户
      UserDrilldownService.java       单用户下钻（按库 / 最慢查询）
      DatabaseWorkloadService.java    按数据库
      LowPerformanceService.java      低效查询
      WorkloadSql.java                工作负载 SQL
    metadata/
      MetadataService.java            对象清单、命名/注释告警、按用户对象统计
      NamingRules.java                分层前缀 + 类型后缀 + 列命名规则
      MetadataSql.java                元数据 SQL
  clickhouse/
    QueryGateway.java                 单节点查询端口
    ClickHouseClient.java             HTTP 实现
    TabSeparatedParser.java           TabSeparated 解析
    ClusterQueryExecutor.java         多节点并行执行端口
    ParallelClusterQueryExecutor.java 虚拟线程实现
    NodeResult.java                   节点级成功/失败
    ClickHouseCredentials.java        凭据文件热加载
  util/
    TtlCache.java                     泛型 TTL 缓存
    Rows.java                         行/数字/错误信息工具
  config/
    ClickHouseProperties.java         节点、超时、采样、凭据文件
    AnomalyProperties.java            异常阈值与窗口
    WorkloadProperties.java           工作负载阈值与缓存
    MetadataProperties.java           分层前缀/类型后缀、列命名规范、对象上限与缓存
src/main/resources/
  application.yml                     默认配置
  static/
    index.html                        Dashboard
    app.js                            Dashboard 逻辑与图表
    styles.css                        主题与布局
    api-explorer.html                 API 列表 + 在线调试
src/test/java/dev/clickhouse/metrics/
  clickhouse/                         UT：解析、凭据热加载
  service/                            UT：指标与异常门面
  service/workload/                   UT：用户/数据库/低效查询
  service/metadata/                   UT：对象清单、命名/描述告警、按库筛选与按用户统计
  support/FakeClickHouseServer.java   测试用 ClickHouse HTTP 假服务
  acceptance/                         AT：正常与 query_log 缺失两套
helm/clickhouse-metrics/              Helm Chart
docs/                                 深度文档
Dockerfile
```

---

## 3. 系统架构

```mermaid
flowchart LR
    Browser["Browser<br/>Dashboard / API Explorer"] -->|"HTTP JSON"| Controllers["Spring MVC<br/>Controllers"]
    Controllers --> Metrics["MetricsService<br/>采样 / 快照 / 历史"]
    Controllers --> Anomaly["AnomalyService<br/>规则编排 / 时间序列"]
    Controllers --> Workload["User / Database / LowPerformance<br/>工作负载服务"]
    Controllers --> Metadata["MetadataService<br/>对象清单 / 规范告警"]

    Metrics --> Client["QueryGateway<br/>ClickHouseClient"]
    Anomaly --> Client
    Workload --> Client
    Metadata --> Client
    Client -->|"HTTP 8123"| CH1[("ClickHouse 节点 1")]
    Client -->|"HTTP 8123"| CH2[("ClickHouse 节点 2")]

    Credentials["ClickHouseCredentials<br/>TTL 热加载"] --> Client
    File["挂载的 credentials.json"] --> Credentials
```

关键设计：

- **无数据库依赖**：服务自身不持久化，历史只存在内存中，重启后重新采样。
- **节点级故障隔离**：单个节点不可达只影响该节点的数据，API 仍返回其他节点。
- **query_log 可选**：4 条 SQL 类规则依赖 `system.query_log`；缺失时返回 `error` 字段而不是让整个接口失败。
- **凭据按请求解析**：`ClickHouseClient` 每次请求都向 `ClickHouseCredentials` 取当前凭据；文件更新后，TTL 到期后的下一次查询即使用新密码。

---

## 4. 运行时数据流

### 4.1 指标采样

```mermaid
sequenceDiagram
    participant S as Scheduler
    participant M as MetricsService
    participant C as ClickHouseClient
    participant N as ClickHouse 节点

    S->>M: collect()（默认每 3 秒）
    par 每个节点并行
        M->>C: probe(node)
        C->>N: system.metrics / events / disks / processes
        N-->>C: TabSeparated
        C-->>M: List<List<String>>
    end
    M->>M: 计算 rates、聚合 totals、写入 snapshot
    M->>M: 追加到内存历史（保留 30 分钟）
```

- `scheduledCollect()` 由 `@Scheduled` 驱动，间隔见 `clickhouse.sample-interval-ms`。
- 启动时 `primeHistory()` 会连续采样两次（间隔 500ms），让 QPS/延迟曲线一打开就有数据。
- 每个节点执行 4 条查询：版本、指标/事件、磁盘、活跃查询。
- QPS 等速率来自相邻两次采样的差值，并扣除监控自身产生的查询数。
- 表大小查询有 15 秒缓存，避免高频轮询 `system.parts`。

### 4.2 异常规则

`AnomalyService` 在每次请求时（汇总有 30 秒缓存）执行两条聚合 SQL：

| 规则 | 数据源 | 默认判定 |
| --- | --- | --- |
| `slow_sql` | `system.query_log` | `query_duration_ms >= 60000`，count > 0 |
| `error_sql` | `system.query_log` | `type IN ('ExceptionWhileProcessing','ExceptionBeforeStart')`，count > 0 |
| `mutation` | `system.query_log` | `query_kind = 'Mutation'`，24h count > 50 |
| `final_sql` | `system.query_log` | `Settings['final'] = '1'`，24h count > 50 |
| `large_join` | `system.query_log` | `length(tables) >= 2` 且 `read_rows >= 1000000`，24h count > 50；fact × fact 关联额外标记 |
| `non_replicated_table` | `system.tables` | 非 `Replicated*MergeTree` 且非临时表，count > 0 |

- 汇总：每个节点返回 `(rule, database, count)`，服务端按 rule/database 合并。
- 明细：先取精确总数，再按规则执行明细 SQL，合并多节点后排序截断。
- 时间序列：按 epoch 对齐分桶，避免时区偏移：

```sql
intDiv(toUnixTimestamp(event_time), bucketSeconds) * bucketSeconds AS bucket
```

- 所有 SQL 类规则共享同一个 `error` 语义：查询失败时 `count=0`、`historyAvailable=false`、`error` 为错误信息。

### 4.3 工作负载

| 指标 | 来源 |
| --- | --- |
| 活跃查询 / 连接 | `system.processes`，按 user 聚合，`uniqExact(address)` 作为连接数 |
| 按用户查询量 | `system.query_log` 按 user 聚合 |
| 按库存储 | `system.parts` 汇总 bytes/rows/parts |
| 按库查询量 | `system.query_log` 按 database 聚合 |
| 低效 SQL | 扫描 ≥ 100 万行且返回 ≤ 1% 的查询 |

- 用户/数据库报告缓存 30 秒（`workload.cache-ttl`）。
- 低效查询不缓存，前端额外限制为最多 5 分钟一次。
- 数据库名在拼入 SQL 前会转义 `\` 与 `'`。

### 4.4 元数据治理

| 指标 | 来源 |
| --- | --- |
| 对象清单 | `system.tables`（类型、引擎、行数、大小、注释、DDL） |
| 列清单 | `system.columns`（类型、默认值、注释、主键/排序键） |
| 按用户对象数 | `system.query_log` 的 `tables` 数组，`uniqExact(arrayJoin(tables))` |
| 命名告警 | 对象名缺少分层前缀（`stg_/dwd_/dws_/ads_/dim_`）或类型后缀（`_v`/`_mv`/`_rmt`）；列名不匹配 `metadata.naming-pattern` |
| 注释告警 | `comment` 为空（表/视图级与列级分别统计） |

- ClickHouse 不记录对象 owner；“每用户对象数”表示窗口内该用户访问过的去重对象数。
- `query_log` 不可用时，对象清单仍然返回，`usageAvailable=false` 且 `usageError` 说明原因。
- 对象清单与汇总缓存 60 秒（`metadata.cache-ttl`）。

### 4.5 凭据热加载

```mermaid
sequenceDiagram
    participant O as 运维
    participant SM as Secret Manager
    participant E as ESO
    participant K as K8s Secret
    participant A as 应用
    participant CH as ClickHouse

    O->>SM: 新增 secret version
    E->>SM: 按 refreshInterval 拉取 latest
    E->>K: 更新 Secret
    K-->>A: 投影卷中的文件被替换
    A->>A: 超过 TTL(15s) 后重读、解析、替换缓存
    A->>CH: 下一次查询使用新密码
```

实现位于 `ClickHouseCredentials`：

1. 首次 `resolve()` 时加载文件。
2. 之后每次调用检查 `now - loadedAt > refresh`。
3. 使用双检锁，避免并发重复解析。
4. 内容未变化时不替换缓存。
5. 解析失败保留上一次成功结果；文件消失则回退到内联凭据。

---

## 5. 部署架构（GKE）

```mermaid
flowchart TB
    User["用户浏览器"] --> Ingress["Ingress<br/>TLS / 认证（建议）"]
    Ingress --> Service["Service :80"]
    Service --> Pod["Deployment Pod<br/>Java 25 + 静态页面"]

    subgraph GKE["GKE 集群"]
        Pod
        KSA["Kubernetes ServiceAccount"]
        ESO["External Secrets Operator"]
        Store["SecretStore<br/>Workload Identity"]
    end

    Pod --> KSA
    KSA -->|"Workload Identity"| GSA["Google Service Account"]
    GSA -->|"secretmanager.secretAccessor"| SM["Secret Manager"]
    Store --> GSA
    ESO --> Store
    ESO -->|"创建/更新"| Secret["K8s Secret"]
    Secret -->|"挂载目录"| Pod
```

部署要点：

- 应用 Pod 通过 Workload Identity 使用 GSA 读取 Secret Manager。
- `ExternalSecret` 使用 `version: latest`，密码轮换后自动同步。
- Secret 以**目录**方式挂载（不要用 `subPath`），kubelet 才能更新文件。
- 应用每 15 秒重读文件，无需重启 Pod。
- 健康检查：`/api/health`，节点在线即 `UP`。
- 静态资源返回 `Cache-Control: no-store`，避免升级后浏览器继续使用旧 JS/CSS。

完整命令与逐文件解析见 [docs/secret-manager-and-helm-guide.md](docs/secret-manager-and-helm-guide.md)。

---

## 6. API 定义

所有接口均为 `GET`，返回 `application/json`。服务本身不做认证，生产环境建议在 Ingress / API Gateway 层加认证与限流。

### 6.1 纯指标接口（无 database 参数）

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/health` | 无 | `{status, nodesOnline, nodesTotal}` |
| GET | `/api/snapshot` | 无 | 最新快照：节点指标、集群 totals、活跃查询 |
| GET | `/api/history` | `minutes`(15)、`maxPoints`(180) | 降采样后的趋势序列 |
| GET | `/api/tables` | `limit`(10) | 按磁盘大小排序的表 |

### 6.2 异常接口

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/anomalies` | 无 | 6 条规则 + `byDatabase`，30s 缓存 |
| GET | `/api/anomalies/timeseries` | `database`(可选)、`hours`(24)、`bucketMinutes`(60) | 每条规则的桶计数 |
| GET | `/api/anomalies/{rule}` | `database`(可选)、`hours`(24)、`limit`(200) | 精确总数 + 明细行 |

规则 key：`slow_sql`、`error_sql`、`mutation`、`non_replicated_table`、`final_sql`、`large_join`。

### 6.3 工作负载接口

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/workload/users` | 无 | 按用户：活跃、查询量、失败、耗时、读写行、峰值内存 |
| GET | `/api/workload/users/{user}` | `hours`、`limit` | 单用户下钻：活跃计数、按数据库拆分、最慢查询 |
| GET | `/api/workload/databases` | 无 | 按库：表数、part、存储、查询量、耗时、用户数 |
| GET | `/api/workload/low-performance` | `database`(可选)、`hours`(24)、`limit`(50) | 扫描多、返回少的 SQL |

### 6.4 元数据治理接口

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/metadata/overview` | `hours`(24) | 对象/列/存储汇总、命名与注释告警、按库汇总、按用户对象数 |
| GET | `/api/metadata/objects` | `database`(可选)、`type`(all)、`search`、`limit`(100) | 对象清单与告警摘要 |
| GET | `/api/metadata/objects/{database}/{table}` | 无 | DDL、列定义与告警明细；不存在返回 404 |
| GET | `/api/metadata/alerts` | `database`(可选)、`type`(all)、`limit`(200) | 命名与描述告警列表，可按库/类型过滤 |

### 6.5 约定

- 数值参数超界会被**收敛**到允许范围，而不是返回 400。
- 未知 rule 返回 `404`。
- `query_log` 不可用时，依赖它的部分返回 `error` 字符串，HTTP 状态仍为 `200`。
- 时间序列桶按 epoch 秒对齐，`buckets` 长度为 `hours * 60 / bucketMinutes + 1`。
- 交互式调试入口：`/api-explorer.html`（首页右上角 `{ }` 图标）。

示例：

```bash
curl -s "http://localhost:8080/api/anomalies/slow_sql?database=playground&hours=24&limit=50"
curl -s "http://localhost:8080/api/anomalies/timeseries?database=playground&hours=24&bucketMinutes=60"
curl -s "http://localhost:8080/api/workload/low-performance?hours=24&limit=20"
```

异常汇总响应（节选）：

```json
{
  "timestamp": 1795863407000,
  "windowHours": 24,
  "rules": [
    {
      "key": "slow_sql",
      "title": "Slow SQL",
      "threshold": 0,
      "count": 2,
      "breached": true,
      "historyAvailable": true,
      "byDatabase": [{"database": "analytics", "count": 2}],
      "error": null
    }
  ]
}
```

---

## 7. 前端

| 文件 | 职责 |
| --- | --- |
| `index.html` | Dashboard 结构、主题初始化、弹窗/抽屉容器 |
| `app.js` | 拉取数据、图表渲染、异常卡片、工作负载表、主题切换 |
| `styles.css` | CSS 变量主题（深/浅）、卡片、表格、抽屉、响应式 |
| `api-explorer.html` | 端点清单、参数表单、发送请求、复制 cURL |

约定：

- 自动刷新只有 1 / 5 / 10 分钟三档，默认 1 分钟。
- 低效查询额外节流为 5 分钟一次（手动刷新可绕过）。
- 主题保存在 `localStorage.ch.theme`；存储被禁时仍可切换当前页面。
- 图表统一走 `renderChart()`，颜色来自主题色板。
- 静态资源使用版本查询串，且服务端 `no-store`。

---

## 8. 配置参考

`src/main/resources/application.yml`，可用环境变量覆盖（如 `CLICKHOUSE_TIMEOUT=6s`）。

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `server.port` | `8080` | HTTP 端口 |
| `clickhouse.nodes[].name` | - | 节点名，凭据文件按此 key 索引 |
| `clickhouse.nodes[].url` | - | HTTP 地址 |
| `clickhouse.nodes[].user/password` | 空 | 内联凭据，生产请用 Secret Manager |
| `clickhouse.timeout` | `4s` | 单次查询超时 |
| `clickhouse.sample-interval-ms` | `3000` | 采样间隔 |
| `clickhouse.retention-minutes` | `30` | 内存历史保留 |
| `clickhouse.credentials-file` | 空 | 凭据 JSON 路径 |
| `clickhouse.credentials-refresh` | `15s` | 凭据重读间隔，最小 1s |
| `anomaly.window-hours` | `24` | 异常窗口，最大 168 |
| `anomaly.slow-sql-ms` | `60000` | 慢 SQL 阈值 |
| `anomaly.*-threshold` | 见上文 | 各规则日计数告警阈值 |
| `anomaly.cache-ttl` | `30s` | 汇总缓存 |
| `workload.window-hours` | `24` | 工作负载窗口 |
| `workload.low-perf-min-read-rows` | `1000000` | 低效 SQL 最小扫描行数 |
| `workload.low-perf-max-result-ratio` | `0.01` | 低效 SQL 最大返回比例 |
| `workload.cache-ttl` | `30s` | 工作负载缓存 |

Helm values 与上述字段一一对应，见 `helm/clickhouse-metrics/values.yaml`。

---

## 9. 本地开发

前置要求：

- JDK 25
- Maven 3.9+
- 可访问的 ClickHouse HTTP 接口（默认 `localhost:8123` / `8124`）
- 可选：Docker（构建镜像）

```bash
# 编译并运行
mvn -DskipTests package
java -jar target/clickhouse-metrics-dashboard-1.0.0.jar

# 打开
# http://localhost:8080          Dashboard
# http://localhost:8080/api-explorer.html
```

本地没有密码时，`clickhouse.nodes[].user/password` 留空即可。若 ClickHouse 未启用 `system.query_log`，4 条 SQL 类异常规则会显示 N/A，这是预期行为；非复制表规则不受影响。

本地调试建议：

- 日志级别在 `application.yml` 的 `logging.level.dev.clickhouse.metrics` 调整。
- 修改前端后无需重启，但 jar 运行时静态资源打包在 jar 内，需要重新 `package`；开发时也可用 `mvn spring-boot:run`。
- 不确定某个 API 返回什么时，直接用 `/api-explorer.html` 发请求。

---

## 10. 测试

### 10.1 运行

```bash
mvn test
```

当前共 **47** 个测试，全部使用 JUnit 5 + AssertJ + Mockito，不依赖外部 ClickHouse。

只跑某一类：

```bash
mvn -Dtest=TabSeparatedParserTest test
mvn -Dtest=AnomalyServiceTest test
mvn -Dtest=UserWorkloadServiceTest test
mvn -Dtest=ApiAcceptanceTest test
mvn -Dtest=DegradedApiAcceptanceTest test
```

### 10.2 单元测试（UT）

| 测试类 | 覆盖内容 |
| --- | --- |
| `TabSeparatedParserTest` | TabSeparated 行/空字段/转义/未知转义解析 |
| `ClickHouseCredentialsTest` | 内联回退、文件优先、空 user 回退、TTL 刷新、非法 JSON 保留旧值、文件删除回退 |
| `MetricsServiceTest` | 快照聚合、totals、活跃查询、历史、表缓存、节点离线降级 |
| `AnomalyServiceTest` | 阈值与 breach、按库聚合、query_log 缺失降级、404、参数收敛、时间序列补桶、汇总缓存 |
| `UserWorkloadServiceTest` | 活跃与历史用户合并、query_log 缺失时保留活跃 |
| `UserDrilldownServiceTest` | 单用户按库拆分、最慢查询排序、query_log 缺失降级 |
| `DatabaseWorkloadServiceTest` | 存储、活跃与历史数据库合并 |
| `LowPerformanceServiceTest` | 低效查询排序与比例、数据库转义、query_log 缺失 |
| `MetadataServiceTest` | 对象/列/告警汇总、分层前缀与类型后缀规则、按库/类型/搜索过滤、告警列表按库筛选、详情 DDL、未知对象、query_log 缺失降级 |

UT 原则：

- 只 mock `QueryGateway`（查询端口），并发通过真实的 `ParallelClusterQueryExecutor`，不启动 Spring。
- 用 SQL 片段匹配不同查询，返回对应形状的 TabSeparated 行。
- 每个测试使用新的 service 实例，避免缓存串扰。

### 10.3 验收测试（AT）

| 测试类 | 场景 |
| --- | --- |
| `ApiAcceptanceTest` | 完整 Spring Boot + 假 ClickHouse：静态页、health/snapshot、history/tables、异常汇总/明细/时间序列（含 large_join）、工作负载、元数据概览/对象/详情 |
| `DegradedApiAcceptanceTest` | `system.query_log` 返回 500：异常规则保留非复制表、工作负载保留活跃与存储、元数据清单保留且 usageAvailable=false、health 仍 UP |

实现方式：

- `FakeClickHouseServer` 是 JDK 内置 `HttpServer`，按 SQL 片段返回 TabSeparated。
- 测试通过嵌套 `@TestConfiguration` 提供 `@Primary` 的 `ClickHouseProperties` / `AnomalyProperties` / `WorkloadProperties`，指向随机端口的假服务。
- 使用 JDK `HttpClient` 发真实 HTTP 请求，不依赖 `TestRestTemplate`。
- `awaitSnapshot()` / `awaitHealth()` 轮询，等待启动采样完成。

### 10.4 新增测试的建议

- 新 SQL：先在 UT 中 mock 返回行，验证解析与合并；再在 AT 的 `FakeClickHouseServer` 加分支。
- 新规则：至少覆盖“有数据”“query_log 缺失”“参数收敛/过滤”三种情况。
- 新前端逻辑：优先保证手动验证路径，并在 AT 中断言静态页面包含关键元素。

---

## 11. 扩展指南

### 11.1 新增一个指标（快照类）

1. 在 `MetricsSql` 对应 SQL 中增加字段。
2. 更新 `NodeMetrics` / `ClusterTotals` record。
3. 更新 `NodeProbe` 解析与 `SnapshotAssembler` 的 `toNodeMetrics` / `totals`。
4. 前端 `index.html` 增加卡片，`app.js` 渲染。
5. 更新 `MetricsServiceTest` 的假数据与断言。
6. 更新 README 的指标说明。

### 11.2 新增一条异常规则

1. `AnomalyProperties` 增加阈值（如需要）。
2. 新建一个实现 `AnomalyRule`（query_log 规则则实现 `HistoryAnomalyRule`）的类，提供 key/title/description/unit/threshold、聚合/明细/时间序列 SQL 和行解析。
3. 在 `AnomalyRuleRegistry` 的构造列表中加入该规则（顺序即 API 返回顺序）。
4. 前端 `app.js` 增加标题/单位映射；卡片会自动出现。
5. Helm `values.yaml` 与 `configmap.yaml` 增加阈值。
6. 补 UT/AT，并更新 README 规则表。

### 11.3 新增一个 API

1. 在对应 Controller 增加 `@GetMapping`。
2. 参数在 Controller 设默认值，业务层做收敛与转义。
3. 返回 DTO record，避免直接暴露 Map。
4. 在 `api-explorer.html` 的 `ENDPOINTS` 增加条目。
5. 在 `ApiAcceptanceTest` 增加端到端断言。

---

## 12. 代码规范

- Java 使用 4 空格缩进，record 优先，避免 Lombok。
- 注释与日志用英文；面向用户的文档用中文。
- SQL 使用 text block，动态值必须转义（参考 `escape()`）。
- 不吞异常：节点级失败要记录并反映到 `error` 字段。
- 新增缓存必须可配置 TTL，并考虑多节点合并。
- 前端不引入构建工具；保持零依赖、可直接由 Spring 提供。
- 静态资源变更时同步更新 `?v=` 版本号。

---

## 13. 提交前检查清单

- [ ] `mvn test` 全绿
- [ ] `mvn -DskipTests package` 成功
- [ ] 新增/修改的 API 已在 `/api-explorer.html` 可见
- [ ] 新增配置已同步 `application.yml`、Helm values、README
- [ ] `system.query_log` 缺失时接口仍返回 200（如涉及）
- [ ] 前端浅色/深色都检查过
- [ ] `helm lint helm/clickhouse-metrics` 通过
- [ ] 没有把真实密码写入 values 或代码

---

## 14. 常见问题

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 4 条异常规则 N/A | 未启用 `system.query_log` | 在 ClickHouse config 加 `<query_log>`，或接受降级 |
| `/api/anomalies/xxx` 404 | rule 不在 5 个 key 中 | 使用合法 key |
| 节点 offline | 地址/端口/凭据错误 | 查日志中的 `unreachable` 与 Secret 内容 |
| 修改前端后页面没变 | 浏览器缓存 | 已配置 no-store；仍异常时 Ctrl+F5 |
| 密码轮换后仍失败 | 挂载用了 `subPath`，文件不更新 | 改为目录挂载 |
| AT 失败在假服务分支 | SQL 片段匹配顺序不对 | 调整 `FakeClickHouseServer.reply()` 的判断顺序 |
| 时间序列报 Unknown identifier 'bucket' | UNION 分支缺少 `AS bucket` | 每个分支都加别名 |

---

## 15. 安全注意事项

- ClickHouse 账号应只读，仅授予 `system.*` 与业务库的 `SELECT`。
- Secret Manager 权限只给需要的 GSA，使用 `secretmanager.secretAccessor`。
- 不要把密码写入 `values.yaml`、镜像或代码；使用 `ExternalSecret`。
- 服务本身无认证，生产必须在 Ingress 层加 TLS 与认证/限流。
- 日志中不要打印完整凭据；当前实现只打印文件路径与刷新间隔。
- 暴露 `/api-explorer.html` 会允许任何访问者发起查询，生产可考虑在 Ingress 限制该路径。

---

## 16. 术语

| 术语 | 含义 |
| --- | --- |
| UT | Unit Test，单元测试，mock 外部依赖 |
| AT | Acceptance Test，验收测试，启动完整应用并走 HTTP |
| GSA / KSA | Google Service Account / Kubernetes ServiceAccount |
| Workload Identity | GKE 将 KSA 映射为 GSA 的机制 |
| ESO | External Secrets Operator |
| TTL | Time To Live，缓存/重读的有效期 |
| FINAL | ClickHouse 查询修饰符，强制合并后再返回 |
| Mutation | ALTER UPDATE/DELETE 产生的后台变更 |
