# ClickHouse Metrics Dashboard

ClickHouse 集群指标与异常监控服务：Java 25 + Spring Boot 4 后端，内置 Web Dashboard，提供按数据库维度的异常统计 API，并支持通过 Google Secret Manager + External Secrets Operator 在 GKE 上安全地管理 ClickHouse 凭据。

## 功能

- **集群指标**：QPS、失败 QPS、平均延迟、运行中查询、连接数、内存、磁盘、节点在线状态、当前慢查询。
- **异常监控**（按 database 聚合，Dashboard 只显示数量，点击进入明细）：
  - `slow_sql`：执行时间超过 1 分钟的查询
  - `error_sql`：执行失败的查询
  - `mutation`：ALTER UPDATE/DELETE Mutation（默认每天 > 50 告警）
  - `non_replicated_table`：非复制 MergeTree 表（默认 > 0 告警）
  - `final_sql`：带 `FINAL` 的查询（默认每天 > 50 告警）
  - `large_join`：关联 ≥ 2 张表且扫描 ≥ 100 万行的 SELECT（默认每天 > 50 告警）；同时标记 fact × fact 关联，便于识别本应在 ETL 中完成的关联
- **元数据治理**：按数据库（租户）统计对象数量，按用户统计访问过的对象数量；点击对象可查看建表语句与列定义，并对命名规范、表/列注释缺失发出告警。
- **历史趋势**：进程内保留最近 30 分钟采样，供折线图使用。
- **工作负载视图**：按用户与按数据库的活跃查询、查询量、耗时、读写行数、存储占用，以及“扫描多、返回少”的低效查询。
- **浅色 / 深色主题**：右上角一键切换，选择保存在浏览器本地。
- **凭据热加载**：凭据文件周期性重读，Secret Manager 轮换密码后无需重启 Pod。

## 目录结构

```
src/main/java/dev/clickhouse/metrics/
  api/            REST Controller 与 DTO
  service/        MetricsService（采样）、AnomalyService（异常规则）、workload（工作负载）、metadata（元数据治理）
  clickhouse/     ClickHouse HTTP 客户端与凭据热加载
  config/         clickhouse / anomaly / workload / metadata 配置属性
src/main/resources/
  static/         Dashboard（index.html / app.js / styles.css）
  application.yml
helm/clickhouse-metrics/   Helm Chart（Deployment、ESO、SecretStore、Ingress...）
Dockerfile
```

## 本地运行

前置要求：JDK 25、Maven 3.9+、可访问的 ClickHouse HTTP 接口（默认 `8123`）。

```bash
mvn -DskipTests package
java -jar target/clickhouse-metrics-dashboard-1.0.0.jar
```

打开 http://localhost:8080 。默认连接 `application.yml` 中配置的 `http://localhost:8123` 和 `http://localhost:8124`。

> 本地没有密码时无需配置 Secret Manager，直接在 `clickhouse.nodes[].user/password` 中留空即可。

## 配置

`application.yml`（Spring Boot 支持通过环境变量覆盖，如 `CLICKHOUSE_TIMEOUT=6s`）：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `clickhouse.nodes[].name` | - | 节点名称，用于 API 展示 |
| `clickhouse.nodes[].url` | - | ClickHouse HTTP 地址，如 `http://clickhouse1:8123` |
| `clickhouse.nodes[].user` / `password` | 空 | 内联凭据；生产环境请改用 Secret Manager |
| `clickhouse.timeout` | `4s` | 单次查询超时 |
| `clickhouse.sample-interval-ms` | `3000` | 后台采样间隔 |
| `clickhouse.retention-minutes` | `30` | 内存历史保留时长 |
| `clickhouse.credentials-file` | 空 | 凭据 JSON 文件路径（K8s 中由 Secret 挂载） |
| `clickhouse.credentials-refresh` | `15s` | 凭据文件重读间隔 |
| `anomaly.window-hours` | `24` | 异常统计窗口，最大 168 |
| `anomaly.slow-sql-ms` | `60000` | 慢查询阈值（毫秒） |
| `anomaly.slow-sql-threshold` | `0` | 慢查询数量告警阈值（count 大于该值才告警） |
| `anomaly.error-sql-threshold` | `0` | 失败查询告警阈值 |
| `anomaly.mutation-threshold` | `50` | Mutation 告警阈值 |
| `anomaly.non-replicated-threshold` | `0` | 非复制表告警阈值 |
| `anomaly.final-sql-threshold` | `50` | FINAL 查询告警阈值 |
| `anomaly.large-join-threshold` | `50` | 大表关联查询告警阈值 |
| `anomaly.large-join-min-tables` | `2` | 大表关联的最少关联表数 |
| `anomaly.large-join-min-read-rows` | `1000000` | 大表关联的单次扫描行数下限 |
| `anomaly.cache-ttl` | `30s` | `/api/anomalies` 汇总缓存时间 |
| `metadata.naming-pattern` | `^[a-z][a-z0-9_]*$` | 列命名规范（Java 正则） |
| `metadata.naming-prefixes` | `stg_,dwd_,dws_,ads_,dim_` | 表/视图必须使用的分层前缀 |
| `metadata.view-suffix` | `_v` | 普通视图名后缀 |
| `metadata.materialized-view-suffix` | `_mv` | 物化视图名后缀 |
| `metadata.replicated-table-suffix` | `_rmt` | 复制表（ReplicatedMergeTree 族）名后缀 |
| `metadata.max-objects` | `2000` | 单次元数据请求最多加载的对象数 |
| `metadata.cache-ttl` | `60s` | 元数据清单缓存时间 |
| `workload.window-hours` | `24` | 用户/数据库工作负载视图窗口 |
| `workload.low-perf-min-read-rows` | `1000000` | 低效查询的扫描行数下限 |
| `workload.low-perf-max-result-ratio` | `0.01` | 低效查询的返回行数占比上限（1%） |
| `workload.cache-ttl` | `30s` | 用户/数据库汇总缓存时间 |

## API

约定：

- Base URL 为 `/api`，全部为 `GET`，返回 `application/json`。
- `database` 为可选参数，不传表示所有数据库；系统库（`system`、`information_schema`）始终排除。
- 分页/窗口参数会被自动收敛：`hours` 限定 1–168，`bucketMinutes` 限定 5–240，`limit` 限定 1–500（`/api/tables` 为 1–50，`/api/metadata/objects` 上限为 `metadata.max-objects`）。
- 查询类异常规则依赖 ClickHouse 的 `system.query_log`；节点未开启时，该规则返回 `count=0`、`historyAvailable=true` 且 `error` 字段说明原因，不会导致整个接口失败（见“ClickHouse 侧准备”）。

### 1) 仅返回指标（集群/节点维度，无 database 参数）

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/health` | - | `{status, nodesOnline, nodesTotal}`，用于 K8s 探针 |
| GET | `/api/snapshot` | - | `{timestamp, nodes[], totals{}, queries[]}` 最新采样 |
| GET | `/api/history` | `minutes=15`，`maxPoints=180` | 集群与各节点的 `queryRate`、`latencyMs`、`memoryBytes`、`runningQueries` 数组 |
| GET | `/api/tables` | `limit=10` | 按磁盘占用排序的表列表：`database`、`table`、`bytes`、`rows`、`parts` |

这些接口只返回指标，不提供按数据库过滤的查询能力；需要 database 维度时使用下一节接口。

### 2) 按数据库查询（异常/审计维度）

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/anomalies` | - | 6 条规则的最新计数，每条规则含 `byDatabase` 数组 |
| GET | `/api/anomalies/{rule}` | `database`、`hours=24`、`limit=200` | 单条规则的按库计数 + 明细（慢查询/失败查询/Mutation/表） |
| GET | `/api/anomalies/timeseries` | `database`、`hours=24`、`bucketMinutes=60` | 过去 N 小时每个时间桶的计数，按规则返回序列 |

`{rule}` 取值：`slow_sql`、`error_sql`、`mutation`、`non_replicated_table`、`final_sql`、`large_join`；未知规则返回 404。

示例：

```bash
# 按数据库查询过去 24 小时、每小时一个桶的计数
curl "http://localhost:8080/api/anomalies/timeseries?database=playground&hours=24&bucketMinutes=60"

# 查询某个数据库的慢 SQL 明细
curl "http://localhost:8080/api/anomalies/slow_sql?database=playground&hours=24&limit=50"

# 汇总（含各库计数）
curl "http://localhost:8080/api/anomalies"
```

汇总响应示例：

```json
{
  "timestamp": 1764360000000,
  "windowHours": 24,
  "rules": [
    {
      "key": "slow_sql",
      "title": "Slow queries",
      "description": "Queries slower than 60s · past 24h",
      "unit": "queries",
      "threshold": 0,
      "count": 3,
      "breached": true,
      "historyAvailable": true,
      "byDatabase": [
        { "database": "playground", "count": 2 },
        { "database": "analytics", "count": 1 }
      ],
      "error": null
    }
  ]
}
```

时间序列响应示例（`counts` 与 `buckets` 一一对应，桶按 epoch 对齐以避免时区偏差）：

```json
{
  "database": "playground",
  "hours": 24,
  "bucketMinutes": 60,
  "buckets": [1764273600000, 1764277200000, "..."],
  "series": [
    { "rule": "slow_sql", "counts": [0, 1, 2, "..." ] },
    { "rule": "error_sql", "counts": [0, 0, 1, "..." ] },
    { "rule": "mutation", "counts": [0, 0, 0, "..." ] },
    { "rule": "final_sql", "counts": [1, 0, 0, "..." ] },
    { "rule": "large_join", "counts": [0, 2, 1, "..." ] }
  ],
  "error": null
}
```

`non_replicated_table` 是点状态（当前表数量），没有历史序列，因此只出现在 `/api/anomalies` 与 `/api/anomalies/non_replicated_table` 中。

### 3) 工作负载指标（按用户 / 按数据库）

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/workload/users` | - | 每个用户的活跃查询/连接数、活跃内存、长查询、查询数、失败数、平均与最大耗时、读取/写入行数、峰值内存、最后活跃时间 |
| GET | `/api/workload/users/{user}` | `hours`、`limit` | 单用户下钻：活跃计数、按数据库拆分、最慢查询 |
| GET | `/api/workload/databases` | - | 每个库的表数、存储大小/行数、活跃查询、查询数、失败数、耗时合计、读取/写入行数、去重用户数 |
| GET | `/api/workload/low-performance` | `database`、`hours=24`、`limit=50` | 扫描行数 ≥ `low-perf-min-read-rows` 且返回行数占比 ≤ `low-perf-max-result-ratio` 的查询，按扫描行数降序 |

说明：

- 活跃计数来自 `system.processes`，存储来自 `system.parts`，历史计数与低效查询来自 `system.query_log`。
- 未开启 `query_log` 时，用户/数据库接口仍返回活跃与存储数据，历史字段显示 `—`，并通过 `historyAvailable=false` 与 `error` 说明原因。
- 低效查询默认定义为：扫描 ≥ 100 万行且返回行数 ≤ 扫描行数的 1%，可通过 `workload.*` 调整。

#### 低效查询的降频逻辑

低效查询需要扫描窗口内（默认 24 小时）的 `system.query_log`，再做过滤和排序，代价明显高于用户/数据库汇总，因此加了两层限制：

| 层 | 行为 |
| --- | --- |
| 自动刷新档位 | Dashboard 仅提供 1 / 5 / 10 分钟三档（另可关闭），默认 1 分钟 |
| 低效查询独立节流 | 浏览器端最多每 5 分钟请求一次 `/api/workload/low-performance`；即使自动刷新设为 1 分钟，该面板也只在第 5 分钟刷新 |
| 手动刷新 | 点击右上角刷新按钮会跳过 5 分钟限制，立即重新扫描 |
| 用户/数据库汇总 | 仍跟随刷新周期加载，但服务端有 30 秒缓存（`workload.cache-ttl`），不会每个请求都打到 ClickHouse |

补充说明：

- 首次打开页面会立即加载一次低效查询，不等待 5 分钟。
- 关闭自动刷新（Off）后不会周期性查询，只有手动刷新会触发。
- 该节流按浏览器页面实例计时；多个访问者/标签页会各自计算。如需全局限制，可在网关层限流，或为 `low-performance` 增加服务端缓存。
- 低效查询结果不做服务端缓存，每次请求都是实时扫描，以保证结果准确。

### 4) 元数据治理（对象清单 / 规范告警）

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/metadata/overview` | `hours=24` | 对象总数（表/视图/字典/列）、存储与行数、命名违规、表/列注释缺失、按库汇总、按用户访问的对象数 |
| GET | `/api/metadata/objects` | `database`、`type=all`、`search`、`limit=100` | 对象清单，含类型、引擎、列数、行数、大小、告警与描述 |
| GET | `/api/metadata/objects/{database}/{table}` | - | 建表语句、列定义（类型/默认值/注释/命名检查）与告警明细；对象不存在返回 404 |
| GET | `/api/metadata/alerts` | `database`(可选)、`type=all`、`limit=200` | 命名前缀/后缀与缺失描述告警列表，可按库与告警类型过滤 |

说明：

- ClickHouse 没有建表人/owner 概念，因此“每个用户多少对象”使用 `system.query_log.tables` 统计**窗口内每个用户访问过的去重对象数**；`query_log` 未开启时该部分返回 `usageAvailable=false` 与友好的 `usageError`，对象清单仍然可用。
- 对象命名规则：表/视图名必须以 `metadata.naming-prefixes` 中的分层前缀开头（默认 `stg_`、`dwd_`、`dws_`、`ads_`、`dim_`），并按对象类型使用后缀：普通视图 `_v`、物化视图 `_mv`、ReplicatedMergeTree 族表 `_rmt`；列名遵循 `metadata.naming-pattern`（默认 `snake_case`）。
- 描述覆盖：表/视图 `comment` 为空产生 `missing_table_comment`，列 `comment` 为空产生 `missing_column_comment`。
- 告警类型：`naming_prefix`、`naming_suffix`、`naming`（列命名）、`missing_table_comment`、`missing_column_comment`；`/api/metadata/alerts?type=naming` 返回全部命名类告警，`type=description` 返回全部描述缺失告警。

## ClickHouse 侧准备

1. **只读账号**：为监控创建一个只读用户（例如 `dashboard`），使用 `readonly` profile，仅授予 `SELECT` 权限；应用只查询 `system.*` 表。
2. **开启 query_log**（5 条依赖它的规则必需）：

```xml
<clickhouse>
  <query_log>
    <database>system</database>
    <table>query_log</table>
    <flush_interval_milliseconds>7500</flush_interval_milliseconds>
  </query_log>
</clickhouse>
```

验证：

```bash
curl "http://localhost:8123/" --data-binary "SELECT count() FROM system.query_log"
```

若返回 `UNKNOWN_TABLE`，说明未开启，Dashboard 上这 4 条规则会显示 N/A；`non_replicated_table` 不依赖它，仍然可用。

## 部署到 GKE

整体架构：GKE Pod（KSA + Workload Identity）→ External Secrets Operator → Secret Manager；凭据以文件挂载，应用定期重读。

### 1. 前置与镜像

```bash
gcloud services enable secretmanager.googleapis.com container.googleapis.com artifactregistry.googleapis.com

gcloud artifacts repositories create clickhouse-metrics \
  --repository-format=docker --location=europe-west1 --project=my-project-prod

gcloud auth configure-docker europe-west1-docker.pkg.dev

mvn -DskipTests package
docker build -t europe-west1-docker.pkg.dev/my-project-prod/clickhouse-metrics/clickhouse-metrics-dashboard:1.0.0 .
docker push europe-west1-docker.pkg.dev/my-project-prod/clickhouse-metrics/clickhouse-metrics-dashboard:1.0.0
```

Dockerfile 基于 `eclipse-temurin:25-jre`，复制 `target/*.jar`，因此必须先执行 Maven 打包。

### 2. 启用 Workload Identity 并创建 GSA

```bash
# 集群开启 Workload Identity
gcloud container clusters update gke-clickhouse-prod \
  --project=my-project-prod --location=europe-west1 \
  --workload-pool=my-project-prod.svc.id.goog

# 创建 Google 服务账号
gcloud iam service-accounts create clickhouse-metrics \
  --project=my-project-prod \
  --display-name="ClickHouse Metrics Dashboard"
```

### 3. 在 Secret Manager 中保存凭据

凭据是一个 JSON 对象，按节点名称索引（与 `values-*.yaml` 中 `clickhouse.nodes[].name` 一致）：

```json
{
  "clickhouse1": { "user": "dashboard", "password": "..." },
  "clickhouse2": { "user": "dashboard", "password": "..." }
}
```

创建 Secret 并授予 GSA 读取权限（遵循最小权限，只绑定到这个 Secret）：

```bash
gcloud secrets create clickhouse-credentials-prod \
  --project=my-project-prod \
  --replication-policy=automatic \
  --data-file=credentials.json

gcloud secrets add-iam-policy-binding clickhouse-credentials-prod \
  --project=my-project-prod \
  --member="serviceAccount:clickhouse-metrics@my-project-prod.iam.gserviceaccount.com" \
  --role="roles/secretmanager.secretAccessor"
```

### 4. 绑定 KSA ↔ GSA

假设命名空间为 `clickhouse-metrics`，Release 名为 `clickhouse-metrics`（Chart 生成的 KSA 名称即 `clickhouse-metrics`）：

```bash
gcloud iam service-accounts add-iam-policy-binding \
  clickhouse-metrics@my-project-prod.iam.gserviceaccount.com \
  --project=my-project-prod \
  --role="roles/iam.workloadIdentityUser" \
  --member="serviceAccount:my-project-prod.svc.id.goog[clickhouse-metrics/clickhouse-metrics]"
```

KSA 的注解在 `values-prod.yaml` 中配置，Chart 会自动写入：

```yaml
serviceAccount:
  annotations:
    iam.gke.io/gcp-service-account: clickhouse-metrics@my-project-prod.iam.gserviceaccount.com
```

### 5. 安装 External Secrets Operator

```bash
helm repo add external-secrets https://charts.external-secrets.io
helm repo update
helm install external-secrets external-secrets/external-secrets \
  --namespace external-secrets --create-namespace \
  --set installCRDs=true
```

Chart 会创建：

- `SecretStore/<fullname>-gcp`：`gcpsm` provider，`auth.workloadIdentity` 引用应用 KSA（`secretManager.createSecretStore=false` 时可复用平台已有的 store）。
- `ExternalSecret/<fullname>-credentials`：`version: latest`，按 `secretManager.refreshInterval` 同步到同名 K8s Secret。
- Deployment 以目录方式挂载 Secret 到 `/etc/clickhouse-credentials/credentials.json`，并设置 `clickhouse.credentials-file`。

### 6. 安装 Chart

```bash
helm upgrade --install clickhouse-metrics ./helm/clickhouse-metrics \
  --namespace clickhouse-metrics --create-namespace \
  --values ./helm/clickhouse-metrics/values-prod.yaml \
  --set image.repository=europe-west1-docker.pkg.dev/my-project-prod/clickhouse-metrics/clickhouse-metrics-dashboard \
  --set image.tag=1.0.0
```

环境差异放在 `values-dev.yaml` / `values-staging.yaml` / `values-prod.yaml`：副本数、镜像仓库、节点列表、Secret 名称、Ingress 域名、资源限额。

### 7. 验证与访问

```bash
kubectl -n clickhouse-metrics get pods
kubectl -n clickhouse-metrics get externalsecret,secret
kubectl -n clickhouse-metrics describe externalsecret clickhouse-metrics-credentials   # 查看同步状态
kubectl -n clickhouse-metrics logs deploy/clickhouse-metrics --tail=100

kubectl -n clickhouse-metrics port-forward svc/clickhouse-metrics 8080:80
# 打开 http://localhost:8080
```

Ingress 通过 `ingress.enabled=true`、`ingress.hosts[].host` 配置（默认 `gce` class），如需 HTTPS 可自行挂载 ManagedCertificate 或使用 Gateway。

### 8. 轮换密码

```bash
# 1) ClickHouse 侧修改用户密码
# 2) 写入新的 Secret 版本（version: latest 会自动跟随）
gcloud secrets versions add clickhouse-credentials-prod \
  --project=my-project-prod \
  --data-file=credentials.json
```

生效链路：Secret Manager（新版本）→ ESO `refreshInterval`（如 30s）→ Kubernetes Secret 更新 → kubelet 刷新挂载文件（通常 1 分钟内）→ 应用 `credentialsRefresh`（10–15s）重读。**全程无需重启 Pod**。应用侧热加载已通过本地文件替换验证。

如果 ESO 尚未完成首次同步，Secret 挂载是 `optional: true`，Pod 仍可启动，但节点会显示离线，直到凭据可用。

## 权限管理

| 主体 | 角色 / 绑定 | 作用域 | 用途 |
| --- | --- | --- | --- |
| GSA `clickhouse-metrics@...` | `roles/secretmanager.secretAccessor` | 单个 Secret（推荐） | 读取凭据 JSON |
| KSA `clickhouse-metrics` | `roles/iam.workloadIdentityUser`（GSA 上的绑定） | GSA | 允许 KSA 以 GSA 身份访问 Secret Manager |
| GKE 节点 SA | 无需 Secret Manager 权限 | - | 凭据走 Workload Identity，不经过节点 SA |
| 应用 KSA | 无需 Kubernetes RBAC | - | 应用只调用 ClickHouse HTTP，不访问 K8s API |

建议：

- 不要给 GSA 授予项目级 `roles/secretmanager.admin` 或 `roles/secretmanager.secretAccessor`；按 Secret 粒度绑定。
- 每个环境使用独立的 GSA、Secret 名称和命名空间（dev / staging / prod 已在 values 文件中区分）。
- 轮换后可用 `gcloud secrets versions destroy` 清理旧版本（保留可回滚版本）。
- 应用容器以非 root（UID 10001）、只读根文件系统、丢弃全部 capabilities 运行。

## Helm 配置参考

| Key | 默认值 | 说明 |
| --- | --- | --- |
| `replicaCount` | `1` | 副本数（staging/prod 为 2） |
| `image.repository` / `image.tag` | - | 镜像地址与版本 |
| `serviceAccount.create` / `name` | `true` / 自动 | KSA 创建与命名 |
| `serviceAccount.annotations` | `{}` | 写入 `iam.gke.io/gcp-service-account` |
| `gcp.projectId` / `region` / `clusterName` | - | SecretStore 的 Workload Identity 参数 |
| `clickhouse.nodes[]` | `clickhouse1` | 节点名称、URL、用户 |
| `clickhouse.timeout` | `4s` | 查询超时 |
| `clickhouse.sampleIntervalMs` | `3000` | 采样间隔 |
| `clickhouse.retentionMinutes` | `30` | 历史保留 |
| `clickhouse.credentialsRefresh` | `15s` | 凭据重读间隔 |
| `anomaly.*` | 见上表 | 异常窗口与阈值 |
| `workload.*` | 见上表 | 工作负载窗口、低效查询阈值 |
| `secretManager.enabled` | `true` | 关闭后使用内联凭据 |
| `secretManager.secretName` | `clickhouse-credentials-dev` | Secret Manager 中的 secret id |
| `secretManager.refreshInterval` | `1m` | ESO 同步间隔 |
| `secretManager.createSecretStore` | `true` | 是否创建 SecretStore |
| `secretManager.mountPath` / `fileName` | `/etc/clickhouse-credentials` / `credentials.json` | 挂载路径 |
| `ingress.enabled` / `hosts` | `false` / `[]` | Ingress 开关与域名 |

常用检查命令：

```bash
helm lint ./helm/clickhouse-metrics
helm template clickhouse-metrics ./helm/clickhouse-metrics -f ./helm/clickhouse-metrics/values-prod.yaml
```

## 安全注意事项

- ClickHouse 凭据只存放于 Secret Manager，Chart 与镜像中不包含任何密码。
- ClickHouse 侧账号应为只读，仅允许访问 `system` 库的查询/表元数据。
- 生产环境务必开启 `system.query_log`，否则 4 条 SQL 审计规则不可用。
- Dashboard 本身未内置登录鉴权；对外暴露时请通过 Ingress/IAP、VPN 或内网访问控制。

## 贡献与测试

开发者指南（系统架构、部署图、实现细节、完整 API 定义、扩展步骤与代码规范）：[CONTRIBUTING.md](CONTRIBUTING.md)

```bash
mvn test                     # 37 个 UT + AT，内置假 ClickHouse，无需外部依赖
mvn -DskipTests package      # 构建可运行 jar
```

测试分为两层：

- **UT**：解析器、凭据热加载、`MetricsService` / `AnomalyService` / `WorkloadService`
- **AT**：启动完整 Spring Boot，通过 HTTP 验证全部 API；另有一套 `query_log` 缺失的降级场景

## 延伸阅读

面向初学者的深入解析（含架构图、密码轮换时序图、Helm 逐文件说明与排障）：

- [Secret Manager 凭据加载与 Helm Chart 完全解析](docs/secret-manager-and-helm-guide.md)

